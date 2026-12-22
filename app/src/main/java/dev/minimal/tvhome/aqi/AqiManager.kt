package dev.minimal.tvhome.aqi

import android.content.Context
import android.os.Environment
import android.util.Log
import dev.minimal.tvhome.data.HomePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Singleton orchestrator for indoor Dyson monitoring and outdoor air quality.
 * Coordinates 3 Dyson MQTT clients, outdoor Open-Meteo polling, and local web config.
 */
class AqiManager private constructor(private val context: Context) {
    // Everything that touches the Dyson clients, jobs and settings runs on this one thread, in
    // turn: start/stop come from the main thread, the settings collector and the 2-second
    // refresh from here. (Network calls switch to IO themselves and give the thread back.)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val prefs = HomePrefs(context)
    private val outdoorClient = OutdoorAqiClient(File(context.cacheDir, "outdoor_iqair.json"))
    private val discovery = DysonDiscovery(context)

    private val _readings = MutableStateFlow<List<AqiReading>>(emptyList())
    val readings: StateFlow<List<AqiReading>> = _readings.asStateFlow()

    private val dysonClients = mutableListOf<DysonMqttClient>()
    private var outdoorJob: Job? = null
    private var monitorJob: Job? = null
    @Volatile private var currentSettings: AqiSettings = AqiSettings.defaultSettings()

    /** The settings in use; the screensaver reads the layout from here. */
    val settings: AqiSettings get() = currentSettings
    private val _layout = MutableStateFlow(AqiLayout.Carousel)
    /** The overlay redraws when this changes. */
    val layout: StateFlow<AqiLayout> = _layout.asStateFlow()
    private var isStarted = false

    val configServer: AqiConfigServer = AqiConfigServer(
        getCurrentSettings = { currentSettings },
        saveSettings = { newSettings -> updateSettings(newSettings) },
        getCurrentReadings = { _readings.value },
        findDysonIp = { serial -> discovery.findIp(serial) }
    )

    init {
        // Start web configuration server
        configServer.start()

        // Check for adb pushed config file on storage
        importStorageConfigIfPresent()

        // Observe settings changes
        scope.launch {
            prefs.aqiSettings.collectLatest { settings ->
                // A Dyson found at a new address is saved without reconnecting: its client already uses it.
                // A layout change only affects drawing, so it doesn't reconnect either.
                val onlyIpsCaughtUp = settings.withoutIps() == currentSettings.withoutIps() &&
                    settings.devices.take(3).all { dev ->
                        dysonClients.find { it.config.id == dev.id }?.currentIp == dev.ip.trim()
                    }
                currentSettings = settings
                _layout.value = settings.layout
                if (isStarted && !onlyIpsCaughtUp) {
                    restartMonitoring()
                }
            }
        }
    }

    fun start() {
        scope.launch {
            if (isStarted) return@launch
            isStarted = true
            restartMonitoring()
        }
    }

    fun stop() {
        scope.launch { stopMonitoring() }
    }

    private fun stopMonitoring() {
        isStarted = false
        monitorJob?.cancel()
        monitorJob = null
        outdoorJob?.cancel()
        outdoorJob = null
        for (client in dysonClients) {
            client.stop()
        }
    }

    fun release() {
        scope.launch {
            stopMonitoring()
            for (client in dysonClients) {
                client.release()
            }
            dysonClients.clear()
            configServer.release()
        }.invokeOnCompletion { scope.cancel() }
    }

    /** The settings as saved, read from storage rather than the in-memory copy, which may not have loaded yet. */
    suspend fun savedSettings(): AqiSettings = prefs.aqiSettings.first()

    suspend fun updateSettings(newSettings: AqiSettings) {
        prefs.setAqiSettings(newSettings)
    }

    private fun AqiSettings.withoutIps() = copy(layout = AqiLayout.Carousel, devices = devices.map { it.copy(ip = "") })

    /** Keeps the setup page showing where the Dyson is now. */
    private fun saveDysonIp(deviceId: String, ip: String) {
        scope.launch {
            prefs.updateAqiSettings { saved ->
                saved.copy(devices = saved.devices.map { if (it.id == deviceId) it.copy(ip = ip) else it })
            }
        }
    }

    private fun restartMonitoring() {
        monitorJob?.cancel()
        outdoorJob?.cancel()
        for (client in dysonClients) {
            client.stop()
        }
        dysonClients.clear()

        if (!currentSettings.overlayEnabled) {
            _readings.value = emptyList()
            return
        }

        // Setup clients for up to 3 Dyson devices
        val devices = currentSettings.devices.take(3)
        for (dev in devices) {
            val client = DysonMqttClient(
                dev,
                findIp = { serial -> discovery.findIp(serial) },
                onIpChanged = { ip -> saveDysonIp(dev.id, ip) }
            )
            dysonClients.add(client)
            client.start()
        }

        // Start outdoor polling loop (every 15 minutes)
        outdoorJob = scope.launch {
            while (isActive && isStarted) {
                outdoorClient.fetch(
                    city = currentSettings.outdoorCity,
                    lat = currentSettings.outdoorLat,
                    lon = currentSettings.outdoorLon,
                    iqairApiKey = currentSettings.iqairApiKey
                )
                combineReadings()
                delay(15 * 60 * 1000L)
            }
        }

        // Combine readings continuously
        monitorJob = scope.launch {
            while (isActive && isStarted) {
                combineReadings()
                delay(2_000L)
            }
        }
    }

    private suspend fun combineReadings() {
        val list = mutableListOf<AqiReading>()

        // 1. Dyson indoor devices
        for (client in dysonClients) {
            list.add(client.reading.value)
        }

        // 2. Outdoor
        val outdoor = outdoorClient.fetch(
            city = currentSettings.outdoorCity,
            lat = currentSettings.outdoorLat,
            lon = currentSettings.outdoorLon,
            iqairApiKey = currentSettings.iqairApiKey
        )
        if (outdoor != null) {
            list.add(outdoor)
        } else {
            list.add(
                AqiReading(
                    sourceName = currentSettings.outdoorCity.ifBlank { "Outdoors" },
                    aqi = null,
                    status = DeviceConnectionStatus.Connecting,
                    statusDetail = "Loading outdoor AQI…",
                    outdoor = true
                )
            )
        }

        _readings.value = list
    }

    private fun importStorageConfigIfPresent() {
        scope.launch {
            try {
                val candidateDirs = listOf(
                    context.getExternalFilesDir(null),
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    Environment.getExternalStorageDirectory()
                )
                for (dir in candidateDirs) {
                    if (dir == null) continue
                    val file = File(dir, "dyson_config.json")
                    if (file.exists() && file.canRead()) {
                        // Import each version of the file once. Fire OS restarts the app after every
                        // screensaver, and re-importing would undo changes made since on the setup page.
                        val stamp = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
                        val importState = context.getSharedPreferences("aqi_import", Context.MODE_PRIVATE)
                        if (importState.getString("lastImported", null) == stamp) break
                        val parsed = AqiSettings.parseStrict(file.readText().trim())
                        if (parsed == null) {
                            Log.w(TAG, "Ignoring ${file.absolutePath}: not valid AQI settings JSON")
                            break
                        }
                        updateSettings(parsed)
                        importState.edit().putString("lastImported", stamp).apply()
                        Log.i(TAG, "Imported AQI configuration from ${file.absolutePath}")
                        break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read storage config: ${e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "AqiManager"

        @Volatile
        private var instance: AqiManager? = null

        fun getInstance(context: Context): AqiManager {
            return instance ?: synchronized(this) {
                instance ?: AqiManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
