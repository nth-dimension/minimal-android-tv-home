package dev.minimal.tvhome.aqi

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Lightweight local HTTP configuration server (running on port 8080 / 8088).
 * Allows the user to comfortably configure the 3 Dyson devices and outdoor location
 * from their phone or computer browser on the same home network.
 */
class AqiConfigServer(
    private val getCurrentSettings: () -> AqiSettings,
    private val saveSettings: suspend (AqiSettings) -> Unit,
    private val getCurrentReadings: () -> List<AqiReading>,
    private val findDysonIp: suspend (serial: String) -> String? = { null },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    var boundPort = 8080
        private set

    fun start() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch {
            try {
                // Try 8080, then 8088
                serverSocket = runCatching { ServerSocket(8080) }.getOrElse { ServerSocket(8088) }
                boundPort = serverSocket?.localPort ?: 8080
                Log.i(TAG, "AQI Config Web Server listening on port $boundPort")

                while (isActive) {
                    val socket = try {
                        serverSocket?.accept() ?: break
                    } catch (e: Exception) {
                        break
                    }
                    launch(Dispatchers.IO) {
                        handleConnection(socket)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Config server error: ${e.message}")
            }
        }
    }

    fun stop() {
        serverJob?.cancel()
        serverJob = null
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // Ignore
        }
        serverSocket = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private suspend fun handleConnection(socket: Socket) = withContext(Dispatchers.IO) {
        try {
            socket.soTimeout = 8_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            // Read the head byte by byte up to the blank line, then exactly Content-Length bytes of
            // body. (Content-Length counts bytes: reading it as characters stalled on "Zürich".)
            val head = readHead(input) ?: return@withContext
            val lines = head.split("\r\n")
            val parts = lines.first().split(" ")
            if (parts.size < 2) return@withContext
            val method = parts[0]
            val path = parts[1]
            val contentLength = lines.drop(1)
                .firstOrNull { it.substringBefore(':').trim().equals("content-length", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                sendResponse(output, 413, "text/plain", "Request too large".toByteArray())
                return@withContext
            }
            val bodyBytes = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val r = input.read(bodyBytes, read, contentLength - read)
                if (r < 0) break
                read += r
            }
            val body = String(bodyBytes, 0, read, Charsets.UTF_8)

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    sendHtmlResponse(output, buildConfigHtml(getCurrentSettings()))
                }
                method == "GET" && path == "/api/config" -> {
                    sendJsonResponse(output, 200, getCurrentSettings().toJson())
                }
                method == "GET" && path == "/api/status" -> {
                    val readings = getCurrentReadings()
                    val array = JSONArray()
                    for (r in readings) {
                        array.put(JSONObject().apply {
                            put("name", r.sourceName)
                            put("aqi", r.aqi ?: -1)
                            put("pm25", r.pm25 ?: -1.0)
                            put("tempC", r.temperatureC ?: -1.0)
                            put("status", r.status.name)
                            put("level", r.level.label)
                        })
                    }
                    sendJsonResponse(output, 200, array.toString())
                }
                method == "POST" && path == "/api/save" -> {
                    try {
                        val newSettings = AqiSettings.parseStrict(body)
                        if (newSettings == null) {
                            sendJsonResponse(output, 400, JSONObject().put("error", "Not valid settings JSON").toString())
                        } else {
                            saveSettings(newSettings)
                            sendJsonResponse(output, 200, JSONObject().put("status", "ok").toString())
                        }
                    } catch (e: Exception) {
                        sendJsonResponse(output, 400, JSONObject().put("error", e.message).toString())
                    }
                }
                method == "POST" && path == "/api/test" -> {
                    val testResult = testDysonConnection(body)
                    sendJsonResponse(output, 200, testResult.toString())
                }
                else -> {
                    sendResponse(output, 404, "text/plain", "Not Found".toByteArray())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Request handling failed", e)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun testDysonConnection(jsonBody: String): JSONObject {
        return try {
            val req = JSONObject(jsonBody)
            val serial = req.optString("serial").trim()
            if (serial.isEmpty()) {
                return JSONObject().put("success", false).put("error", "Serial number required")
            }
            // Look the Dyson up by serial; fall back to the typed IP if it doesn't announce itself.
            val typedIp = req.optString("ip").trim()
            val ip = runBlocking { findDysonIp(serial) } ?: typedIp
            val rawPwd = req.optString("password").trim()
            val pt = req.optString("productType").trim()
            val types = if (pt.isNotBlank()) listOf(pt) else DysonMqttClient.KNOWN_PRODUCT_TYPES

            if (ip.isEmpty()) {
                return JSONObject().put("success", false)
                    .put("error", "Dyson $serial not found on the network. Check the serial, or enter its IP.")
            }

            val latch = CountDownLatch(1)
            var responseReading: AqiReading? = null
            var errorMsg: String? = null
            var foundType: String? = null

            val asyncClient = MqttAsyncClient("tcp://$ip:1883", "test_${Random.nextInt(1000, 9999)}", MemoryPersistence())
            val pwd = DysonMqttClient.formatPassword(rawPwd)

            val options = MqttConnectOptions().apply {
                isCleanSession = true
                keepAliveInterval = 10
                connectionTimeout = 5
                userName = serial
                password = pwd.toCharArray()
                mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
                // Room for a subscribe and a request per known product type when auto-detecting (Paho defaults to 10).
                maxInflight = 64
            }

            asyncClient.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                    // Dyson's broker refuses wildcards, so subscribe to each candidate's exact topic.
                    val timeStr = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
                    val payload = JSONObject().apply {
                        put("msg", "REQUEST-PRODUCT-ENVIRONMENT-CURRENT-SENSOR-DATA")
                        put("time", timeStr)
                    }.toString().toByteArray(Charsets.UTF_8)
                    for (t in types) {
                        runCatching {
                            asyncClient.subscribe("$t/$serial/status/current", 0)
                            asyncClient.publish("$t/$serial/command", MqttMessage(payload))
                        }
                    }
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val p = message?.payload?.let { String(it, Charsets.UTF_8) } ?: return
                    val parsed = DysonParser.parsePayload(p, "Test")
                    if (parsed != null && (parsed.aqi != null || parsed.pm25 != null)) {
                        foundType = topic?.substringBefore('/')
                        responseReading = parsed
                        latch.countDown()
                    }
                }

                override fun connectionLost(cause: Throwable?) {}
                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })

            asyncClient.connect(options).waitForCompletion(5000L)
            latch.await(8000L, TimeUnit.MILLISECONDS)
            runCatching {
                if (asyncClient.isConnected) asyncClient.disconnectForcibly(500L, 500L)
                asyncClient.close()
            }

            val reading = responseReading
            if (reading != null) {
                JSONObject().apply {
                    put("success", true)
                    put("ip", ip)
                    put("aqi", reading.aqi ?: -1)
                    put("pm25", reading.pm25 ?: -1.0)
                    put("tempC", reading.temperatureC ?: -1.0)
                    put("productType", foundType ?: pt)
                    put("message", "Connected successfully! Live AQI: ${reading.aqi ?: "OK"}, PM2.5: ${reading.pm25 ?: "--"} µg/m³" +
                        (foundType?.takeIf { pt.isBlank() }?.let { " (product type $it)" } ?: ""))
                }
            } else {
                JSONObject().apply {
                    put("success", false)
                    put("error", "Logged in to $ip, but no sensor data arrived. " +
                        if (pt.isBlank()) "No known product type answered; enter it from scripts/dyson_credentials.py."
                        else "Check the product type ($pt).")
                }
            }
        } catch (e: Exception) {
            JSONObject().apply {
                put("success", false)
                put("error", e.message ?: "Connection timed out")
            }
        }
    }

    /** The request line and headers, without the blank line; null if the client sent nothing. */
    private fun readHead(input: InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        var matched = 0 // how much of \r\n\r\n has been seen
        while (buf.size() < MAX_HEAD_BYTES) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            matched = when {
                b == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                b == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return buf.toString(Charsets.UTF_8.name()).removeSuffix("\r\n\r\n")
        }
        return buf.toString(Charsets.UTF_8.name()).takeIf { it.isNotBlank() }
    }

    /** Escapes a saved value for the setup page's HTML, so a quote in a room name can't break it. */
    private fun h(value: String): String = buildString {
        for (c in value) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }

    private fun sendJsonResponse(out: OutputStream, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        sendResponse(out, code, "application/json; charset=utf-8", bytes)
    }

    private fun sendHtmlResponse(out: OutputStream, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        sendResponse(out, 200, "text/html; charset=utf-8", bytes)
    }

    private fun sendResponse(out: OutputStream, code: Int, contentType: String, data: ByteArray) {
        val statusText = when (code) { 200 -> "OK"; 404 -> "Not Found"; 413 -> "Payload Too Large"; else -> "Bad Request" }
        val header = "HTTP/1.1 $code $statusText\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${data.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(data)
        out.flush()
    }

    private fun buildConfigHtml(settings: AqiSettings): String {
        val devices = settings.devices
        val d1 = devices.getOrElse(0) { DysonDeviceConfig(name = "Living Room") }
        val d2 = devices.getOrElse(1) { DysonDeviceConfig(name = "Bedroom") }
        val d3 = devices.getOrElse(2) { DysonDeviceConfig(name = "Office") }

        return """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Air Quality Screensaver Setup</title>
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    body {
      background-color: #0b0f17;
      color: #e2e8f0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
      padding: 24px 16px;
      line-height: 1.5;
    }
    .container { max-width: 640px; margin: 0 auto; }
    h1 { font-size: 24px; font-weight: 700; color: #f8fafc; margin-bottom: 6px; }
    p.lead { color: #94a3b8; font-size: 14px; margin-bottom: 24px; }
    .card {
      background: #151d2c;
      border: 1px solid #243048;
      border-radius: 14px;
      padding: 20px;
      margin-bottom: 20px;
    }
    .card-title {
      font-size: 16px;
      font-weight: 600;
      color: #38bdf8;
      display: flex;
      align-items: center;
      gap: 8px;
      margin-bottom: 14px;
    }
    .field { margin-bottom: 14px; }
    .field:last-child { margin-bottom: 0; }
    label { display: block; font-size: 12px; font-weight: 500; color: #94a3b8; margin-bottom: 5px; text-transform: uppercase; letter-spacing: 0.04em; }
    input[type="text"], input[type="password"], select {
      width: 100%;
      background: #0b0f17;
      border: 1px solid #334155;
      color: #f8fafc;
      padding: 10px 12px;
      border-radius: 8px;
      font-size: 14px;
      outline: none;
      transition: border-color 0.15s;
    }
    input:focus, select:focus { border-color: #38bdf8; }
    .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
    button.btn {
      background: #0284c7;
      color: white;
      border: none;
      border-radius: 8px;
      padding: 12px 20px;
      font-size: 15px;
      font-weight: 600;
      cursor: pointer;
      width: 100%;
      transition: background 0.15s;
    }
    button.btn:hover { background: #0369a1; }
    button.test-btn {
      background: #1e293b;
      color: #94a3b8;
      border: 1px solid #334155;
      padding: 7px 12px;
      font-size: 12px;
      border-radius: 6px;
      cursor: pointer;
      margin-top: 8px;
    }
    button.test-btn:hover { background: #334155; color: #f8fafc; }
    .test-result { font-size: 12px; margin-top: 6px; }
    .success { color: #34d399; }
    .error { color: #f87171; }
    .banner {
      display: none;
      padding: 12px;
      border-radius: 8px;
      margin-bottom: 16px;
      font-size: 14px;
      font-weight: 500;
    }
    .banner.show { display: block; }
    .banner.ok { background: #064e3b; color: #6ee7b7; border: 1px solid #059669; }
    .banner.err { background: #7f1d1d; color: #fca5a5; border: 1px solid #b91c1c; }
    .hint { font-size: 11px; color: #64748b; margin-top: 4px; }
  </style>
</head>
<body>
  <div class="container">
    <h1>Air Quality Screensaver</h1>
    <p class="lead">Configure your 3 Dyson purifiers and outdoor location to show on the TV screensaver.</p>

    <div id="banner" class="banner"></div>

    <form id="aqiForm">
      <!-- Outdoor Location -->
      <div class="card">
        <div class="card-title">
          <span>🌍</span> Outdoor Air Quality
        </div>
        <div class="field">
          <label for="outdoorCity">City Name or Region</label>
          <input type="text" id="outdoorCity" value="${h(settings.outdoorCity)}" placeholder="e.g. Seattle, Bengaluru, London">
          <div class="hint">Used to find your location. Leave blank to auto-detect from the TV's IP.</div>
        </div>
        <div class="field" style="margin-top: 10px;">
          <label for="iqairKey">IQAir API Key (optional)</label>
          <input type="text" id="iqairKey" value="${h(settings.iqairApiKey)}" placeholder="Free Community key from iqair.com" autocomplete="off">
          <div class="hint">With a key, outdoor AQI, temperature and humidity come from IQAir's nearest city. Without one, from Open-Meteo's model.</div>
        </div>
      </div>

      <!-- Dyson 1 -->
      <div class="card">
        <div class="card-title">
          <span>💨</span> Dyson 1 (${h(d1.name.ifBlank { "Room 1" })})
        </div>
        <div class="grid">
          <div class="field">
            <label>Room Name</label>
            <input type="text" id="d1_name" value="${h(d1.name)}" placeholder="e.g. Living Room">
          </div>
          <div class="field">
            <label>IP Address (found automatically)</label>
            <input type="text" id="d1_ip" value="${h(d1.ip)}" placeholder="Found by serial">
          </div>
        </div>
        <div class="grid" style="margin-top: 10px;">
          <div class="field">
            <label>Serial Number (Username)</label>
            <input type="text" id="d1_serial" value="${h(d1.serial)}" placeholder="Found on device sticker">
          </div>
          <div class="field">
            <label>Password / Credentials</label>
            <input type="password" id="d1_pwd" value="${h(d1.password)}" placeholder="Local credential or Wi-Fi sticker pwd">
          </div>
        </div>
        <div class="grid" style="margin-top: 10px;">
          <div class="field">
            <label>Product Type (MQTT topic)</label>
            <input type="text" id="d1_pt" value="${h(d1.productType)}" placeholder="e.g. 527K or 897; blank tries all">
          </div>
        </div>
        <button type="button" class="test-btn" onclick="testDevice(1)">Test Connection</button>
        <div id="d1_res" class="test-result"></div>
      </div>

      <!-- Dyson 2 -->
      <div class="card">
        <div class="card-title">
          <span>💨</span> Dyson 2 (${h(d2.name.ifBlank { "Room 2" })})
        </div>
        <div class="grid">
          <div class="field">
            <label>Room Name</label>
            <input type="text" id="d2_name" value="${h(d2.name)}" placeholder="e.g. Bedroom">
          </div>
          <div class="field">
            <label>IP Address (found automatically)</label>
            <input type="text" id="d2_ip" value="${h(d2.ip)}" placeholder="Found by serial">
          </div>
        </div>
        <div class="grid" style="margin-top: 10px;">
          <div class="field">
            <label>Serial Number (Username)</label>
            <input type="text" id="d2_serial" value="${h(d2.serial)}" placeholder="Found on device sticker">
          </div>
          <div class="field">
            <label>Password / Credentials</label>
            <input type="password" id="d2_pwd" value="${h(d2.password)}" placeholder="Local credential or Wi-Fi sticker pwd">
          </div>
        </div>
        <div class="grid" style="margin-top: 10px;">
          <div class="field">
            <label>Product Type (MQTT topic)</label>
            <input type="text" id="d2_pt" value="${h(d2.productType)}" placeholder="e.g. 527K or 897; blank tries all">
          </div>
        </div>
        <button type="button" class="test-btn" onclick="testDevice(2)">Test Connection</button>
        <div id="d2_res" class="test-result"></div>
      </div>

      <!-- Dyson 3 -->
      <div class="card">
        <div class="card-title">
          <span>💨</span> Dyson 3 (${h(d3.name.ifBlank { "Room 3" })})
        </div>
        <div class="grid">
          <div class="field">
            <label>Room Name</label>
            <input type="text" id="d3_name" value="${h(d3.name)}" placeholder="e.g. Office">
          </div>
          <div class="field">
            <label>IP Address (found automatically)</label>
            <input type="text" id="d3_ip" value="${h(d3.ip)}" placeholder="Found by serial">
          </div>
        </div>
        <div class="grid" style="margin-top: 10px;">
          <div class="field">
            <label>Serial Number (Username)</label>
            <input type="text" id="d3_serial" value="${h(d3.serial)}" placeholder="Found on device sticker">
          </div>
          <div class="field">
            <label>Password / Credentials</label>
            <input type="password" id="d3_pwd" value="${h(d3.password)}" placeholder="Local credential or Wi-Fi sticker pwd">
          </div>
        </div>
        <div class="grid" style="margin-top: 10px;">
          <div class="field">
            <label>Product Type (MQTT topic)</label>
            <input type="text" id="d3_pt" value="${h(d3.productType)}" placeholder="e.g. 527K or 897; blank tries all">
          </div>
        </div>
        <button type="button" class="test-btn" onclick="testDevice(3)">Test Connection</button>
        <div id="d3_res" class="test-result"></div>
      </div>

      <button type="button" class="btn" onclick="saveConfig()">Save Configuration</button>
    </form>
  </div>

  <script>
    async function testDevice(idx) {
      const resEl = document.getElementById('d' + idx + '_res');
      resEl.textContent = 'Connecting to Dyson...';
      resEl.className = 'test-result';
      const ip = document.getElementById('d' + idx + '_ip').value.trim();
      const serial = document.getElementById('d' + idx + '_serial').value.trim();
      const pwd = document.getElementById('d' + idx + '_pwd').value.trim();
      const productType = document.getElementById('d' + idx + '_pt').value.trim();
      try {
        const resp = await fetch('/api/test', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ ip, serial, password: pwd, productType })
        });
        const data = await resp.json();
        if (data.success) {
          const ptEl = document.getElementById('d' + idx + '_pt');
          if (!ptEl.value.trim() && data.productType) ptEl.value = data.productType;
          if (data.ip) document.getElementById('d' + idx + '_ip').value = data.ip;
          resEl.textContent = '✓ ' + (data.message || 'Connected!');
          resEl.className = 'test-result success';
        } else {
          resEl.textContent = '✗ ' + (data.error || 'Connection failed');
          resEl.className = 'test-result error';
        }
      } catch (e) {
        resEl.textContent = '✗ Request failed: ' + e.message;
        resEl.className = 'test-result error';
      }
    }

    async function saveConfig() {
      const banner = document.getElementById('banner');
      banner.className = 'banner';
      banner.textContent = 'Saving settings...';
      banner.style.display = 'block';

      const settings = {
        // Set on the TV (Options); the page keeps them as they are.
        overlayEnabled: ${settings.overlayEnabled},
        layout: ${JSONObject.quote(settings.layout.name)},
        outdoorCity: document.getElementById('outdoorCity').value.trim(),
        // Coordinates can only be set over adb or the API; keep them while the city label is unchanged.
        outdoorLat: document.getElementById('outdoorCity').value.trim() === ${JSONObject.quote(settings.outdoorCity.trim())} ? ${settings.outdoorLat} : 0.0,
        outdoorLon: document.getElementById('outdoorCity').value.trim() === ${JSONObject.quote(settings.outdoorCity.trim())} ? ${settings.outdoorLon} : 0.0,
        iqairApiKey: document.getElementById('iqairKey').value.trim(),
        devices: [
          {
            name: document.getElementById('d1_name').value.trim() || 'Living Room',
            ip: document.getElementById('d1_ip').value.trim(),
            serial: document.getElementById('d1_serial').value.trim(),
            password: document.getElementById('d1_pwd').value.trim(),
            productType: document.getElementById('d1_pt').value.trim(),
            enabled: true
          },
          {
            name: document.getElementById('d2_name').value.trim() || 'Bedroom',
            ip: document.getElementById('d2_ip').value.trim(),
            serial: document.getElementById('d2_serial').value.trim(),
            password: document.getElementById('d2_pwd').value.trim(),
            productType: document.getElementById('d2_pt').value.trim(),
            enabled: true
          },
          {
            name: document.getElementById('d3_name').value.trim() || 'Office',
            ip: document.getElementById('d3_ip').value.trim(),
            serial: document.getElementById('d3_serial').value.trim(),
            password: document.getElementById('d3_pwd').value.trim(),
            productType: document.getElementById('d3_pt').value.trim(),
            enabled: true
          }
        ]
      };

      try {
        const resp = await fetch('/api/save', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(settings)
        });
        const data = await resp.json();
        if (data.status === 'ok') {
          banner.textContent = '✓ Settings saved! TV screensaver is updating...';
          banner.className = 'banner ok show';
        } else {
          banner.textContent = '✗ Error saving: ' + (data.error || 'Unknown error');
          banner.className = 'banner err show';
        }
      } catch (e) {
        banner.textContent = '✗ Request failed: ' + e.message;
        banner.className = 'banner err show';
      }
    }
  </script>
</body>
</html>
""".trimIndent()
    }

    companion object {
        private const val TAG = "AqiConfigServer"
        private const val MAX_HEAD_BYTES = 16 * 1024
        /** The settings JSON is a few KB; anything far bigger is refused before allocating. */
        private const val MAX_BODY_BYTES = 64 * 1024
    }
}
