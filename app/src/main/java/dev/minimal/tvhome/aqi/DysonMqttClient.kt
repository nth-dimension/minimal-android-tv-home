package dev.minimal.tvhome.aqi

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * Handles MQTT communication with a local Dyson air purifier (port 1883).
 * Subscribes to status streams and requests real-time environmental telemetry.
 */
class DysonMqttClient(
    val config: DysonDeviceConfig,
    /** Looks a Dyson up on the network by serial; used when the saved IP doesn't answer. */
    private val findIp: (suspend (serial: String) -> String?)? = null,
    /** Called with the new address after a lookup finds the Dyson somewhere else. */
    private val onIpChanged: ((String) -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val _reading = MutableStateFlow(
        AqiReading(
            sourceName = config.name.ifBlank { "Dyson" },
            aqi = null,
            status = if (config.isConfigured()) DeviceConnectionStatus.Disconnected else DeviceConnectionStatus.NotConfigured
        )
    )
    val reading: StateFlow<AqiReading> = _reading.asStateFlow()

    private var client: MqttAsyncClient? = null
    private var pollJob: Job? = null
    private var connectionJob: Job? = null
    private var isRunning = false
    private var triedRawPassword = false
    @Volatile private var learnedProductType: String? = null

    /** The address in use: the saved one until a lookup finds the Dyson elsewhere. */
    @Volatile var currentIp: String = config.ip.trim()
        private set

    fun start() {
        if (!config.isConfigured() || !config.enabled) {
            _reading.value = _reading.value.copy(
                sourceName = config.name.ifBlank { "Dyson" },
                status = DeviceConnectionStatus.NotConfigured
            )
            return
        }
        isRunning = true
        connectLoop()
    }

    fun stop() {
        isRunning = false
        pollJob?.cancel()
        pollJob = null
        connectionJob?.cancel()
        connectionJob = null
        disconnectClient()
        _reading.value = _reading.value.copy(status = DeviceConnectionStatus.Disconnected)
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun connectLoop() {
        connectionJob?.cancel()
        connectionJob = scope.launch {
            var backoffMs = 2_000L
            while (isActive && isRunning) {
                try {
                    _reading.value = _reading.value.copy(
                        sourceName = config.name.ifBlank { "Dyson" },
                        status = DeviceConnectionStatus.Connecting
                    )
                    if (currentIp.isBlank() && !rediscover()) {
                        throw IllegalStateException("Dyson ${config.serial.trim()} not found on the network")
                    }
                    val connected = connectInternal()
                    // stop() may have run while the connect was blocking. It cleared `client` then,
                    // so close the one this connect made, or it stays connected to the Dyson.
                    if (!isRunning) {
                        closeQuietly(connected)
                        if (client === connected) client = null
                        break
                    }
                    backoffMs = 2_000L
                    // While connected, keep monitoring
                    while (isActive && isRunning && client?.isConnected == true) {
                        delay(5_000L)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Dyson (${config.name} at $currentIp) connection failed: ${e.message}")
                    _reading.value = _reading.value.copy(
                        status = DeviceConnectionStatus.Error,
                        statusDetail = e.message ?: "Connection error"
                    )
                    // A wrong password won't be fixed by a new address; anything else may mean the IP moved.
                    if (!isAuthFailure(e) && isRunning && rediscover()) {
                        backoffMs = 2_000L
                        continue
                    }
                }
                if (!isRunning) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    /** Looks the Dyson up by serial; true if it was found at a different address. */
    private suspend fun rediscover(): Boolean {
        val lookup = findIp ?: return false
        val found = runCatching { lookup(config.serial) }.getOrNull()?.trim()
        if (found.isNullOrBlank() || found == currentIp) return false
        Log.i(TAG, "Dyson ${config.name} moved from ${currentIp.ifBlank { "(no IP)" }} to $found")
        currentIp = found
        onIpChanged?.invoke(found)
        return true
    }

    private fun isAuthFailure(e: Exception): Boolean =
        e is MqttException && (e.reasonCode == MqttException.REASON_CODE_FAILED_AUTHENTICATION.toInt() ||
            e.reasonCode == MqttException.REASON_CODE_NOT_AUTHORIZED.toInt())

    private fun closeQuietly(c: MqttAsyncClient) {
        runCatching { if (c.isConnected) c.disconnectForcibly(1000L, 1000L) }
        runCatching { c.close() }
    }

    /** Connects and returns the client it made. */
    private fun connectInternal(): MqttAsyncClient {
        val serverUri = "tcp://$currentIp:1883"
        val clientId = "tv_${config.serial.takeLast(4)}_${Random.nextInt(1000, 9999)}"
        disconnectClient()

        val asyncClient = MqttAsyncClient(serverUri, clientId, MemoryPersistence())
        client = asyncClient

        val pwd = if (triedRawPassword) config.password.trim() else formatPassword(config.password.trim())

        val options = MqttConnectOptions().apply {
            isCleanSession = true
            keepAliveInterval = 30
            connectionTimeout = 8
            userName = config.serial.trim()
            password = pwd.toCharArray()
            mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
            // Room for a subscribe and a request per known product type when auto-detecting (Paho defaults to 10).
            maxInflight = 64
        }

        asyncClient.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                Log.i(TAG, "Connected to Dyson ${config.name} at $currentIp")
                _reading.value = _reading.value.copy(status = DeviceConnectionStatus.Connected)
                subscribeToTopics(asyncClient)
                requestSensorData(asyncClient)
                startPolling(asyncClient)
            }

            override fun connectionLost(cause: Throwable?) {
                Log.w(TAG, "Connection lost to Dyson at $currentIp: ${cause?.message}")
                _reading.value = _reading.value.copy(
                    status = DeviceConnectionStatus.Disconnected,
                    statusDetail = cause?.message ?: "Disconnected"
                )
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {
                val payload = message?.payload?.let { String(it, Charsets.UTF_8) } ?: return
                if (learnedProductType == null && topic != null) {
                    learnedProductType = topic.substringBefore('/').takeIf { it.isNotBlank() }
                }
                val parsed = DysonParser.parsePayload(payload, config.name.ifBlank { "Dyson" })
                if (parsed != null) {
                    _reading.value = parsed.copy(
                        status = DeviceConnectionStatus.Connected
                    )
                }
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })

        try {
            val token = asyncClient.connect(options)
            token.waitForCompletion(10_000L)
            return asyncClient
        } catch (e: MqttException) {
            // If authentication failed and we haven't tried the alternative password form, flip it
            if ((e.reasonCode == MqttException.REASON_CODE_FAILED_AUTHENTICATION.toInt()) && !triedRawPassword) {
                triedRawPassword = true
                Log.i(TAG, "Auth failed with hashed password for ${config.name}, retrying with raw password")
            }
            throw e
        }
    }

    /** The configured type, else the one a message arrived on, else every known type. */
    private fun productTypesToTry(): List<String> =
        config.productType.trim().ifBlank { learnedProductType ?: "" }
            .let { if (it.isNotBlank()) listOf(it) else KNOWN_PRODUCT_TYPES }

    // Dyson's broker refuses wildcard subscriptions (#, +/+/...), so subscribe to exact topics only.
    private fun subscribeToTopics(c: MqttAsyncClient) {
        val serial = config.serial.trim()
        for (pt in productTypesToTry()) {
            runCatching {
                c.subscribe("$pt/$serial/status/current", 0)?.waitForCompletion(2000L)
            }
        }
    }

    private fun startPolling(c: MqttAsyncClient) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && isRunning && c.isConnected) {
                delay(60_000L) // Refresh environmental data every 60s
                requestSensorData(c)
            }
        }
    }

    private fun requestSensorData(c: MqttAsyncClient) {
        val serial = config.serial.trim()
        val targetTypes = productTypesToTry()

        val timeString = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
        val envJson = JSONObject().apply {
            put("msg", "REQUEST-PRODUCT-ENVIRONMENT-CURRENT-SENSOR-DATA")
            put("time", timeString)
        }.toString().toByteArray(Charsets.UTF_8)

        val stateJson = JSONObject().apply {
            put("msg", "REQUEST-CURRENT-STATE")
            put("time", timeString)
        }.toString().toByteArray(Charsets.UTF_8)

        for (pt in targetTypes) {
            val topic = "$pt/$serial/command"
            runCatching {
                c.publish(topic, MqttMessage(envJson).apply { qos = 0 })
                c.publish(topic, MqttMessage(stateJson).apply { qos = 0 })
            }
        }
    }

    private fun disconnectClient() {
        try {
            client?.let {
                if (it.isConnected) it.disconnectForcibly(1000L, 1000L)
                it.close()
            }
        } catch (e: Exception) {
            // Ignore
        } finally {
            client = null
        }
    }

    companion object {
        private const val TAG = "DysonMqttClient"

        /**
         * MQTT topic prefixes, tried in turn when no product type is set. Newer machines add a
         * variant letter (an HP07 can be 527K); 897 is the SP01 Purifier. The exact type is printed
         * by scripts/dyson_credentials.py.
         */
        val KNOWN_PRODUCT_TYPES = listOf(
            "438", "438E", "438K", "438M",
            "527", "527E", "527K", "527M",
            "358", "358E", "358K", "358M",
            "455", "469", "475", "520", "664", "897",
        )

        /**
         * Formats or hashes the password. Older models (Link series) use Base64(SHA-512(wifi_password)),
         * while newer models provisioned via cloud often use a 32-character or base64 token directly.
         */
        fun formatPassword(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length == 88 && (trimmed.endsWith("=") || trimmed.endsWith("=="))) {
                return trimmed
            }
            return try {
                val md = MessageDigest.getInstance("SHA-512")
                val digest = md.digest(trimmed.toByteArray(Charsets.UTF_8))
                Base64.encodeToString(digest, Base64.NO_WRAP)
            } catch (e: Exception) {
                trimmed
            }
        }
    }
}
