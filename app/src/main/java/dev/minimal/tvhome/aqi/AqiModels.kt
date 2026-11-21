package dev.minimal.tvhome.aqi

import org.json.JSONArray
import org.json.JSONObject

enum class DeviceConnectionStatus {
    NotConfigured,
    Connecting,
    Connected,
    Disconnected,
    Error
}

enum class AqiLevel(val label: String, val colorRgb: Int, val description: String) {
    // US EPA AQI categories and colours, as IQAir shows them.
    Good("Good", 0xFF10B981.toInt(), "Air quality is satisfactory"),
    Moderate("Moderate", 0xFFEAB308.toInt(), "Acceptable; a risk for unusually sensitive people"),
    UnhealthySensitive("Unhealthy for sensitive groups", 0xFFF97316.toInt(), "Sensitive groups may experience health effects"),
    Unhealthy("Unhealthy", 0xFFEF4444.toInt(), "Everyone may begin to experience health effects"),
    VeryUnhealthy("Very unhealthy", 0xFF8B5CF6.toInt(), "Health alert: increased risk for everyone"),
    Hazardous("Hazardous", 0xFF9F1239.toInt(), "Health warning of emergency conditions"),
    Unknown("Offline", 0xFF6B7280.toInt(), "No data");

    /** For coloured numbers on the dark overlay: the darkest EPA colours lightened so they stay readable. */
    val textColorRgb: Int
        get() = when (this) {
            VeryUnhealthy -> 0xFFB39DFA.toInt()
            Hazardous -> 0xFFF0587A.toInt()
            else -> colorRgb
        }

    companion object {
        fun fromAqi(aqi: Int?): AqiLevel {
            if (aqi == null || aqi < 0) return Unknown
            return when {
                aqi <= 50 -> Good
                aqi <= 100 -> Moderate
                aqi <= 150 -> UnhealthySensitive
                aqi <= 200 -> Unhealthy
                aqi <= 300 -> VeryUnhealthy
                else -> Hazardous
            }
        }
    }
}

data class DysonDeviceConfig(
    val id: String = java.util.UUID.randomUUID().toString(),
    val name: String = "",
    val ip: String = "",
    val serial: String = "",
    val password: String = "",
    val productType: String = "", // e.g. "438", "527", "475" or empty for auto
    val enabled: Boolean = true
) {
    /** The IP is optional: the Dyson is found on the network by its serial. */
    fun isConfigured(): Boolean = serial.isNotBlank()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("ip", ip)
        put("serial", serial)
        put("password", password)
        put("productType", productType)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(json: JSONObject): DysonDeviceConfig = DysonDeviceConfig(
            id = json.optString("id", java.util.UUID.randomUUID().toString()),
            name = json.optString("name", ""),
            ip = json.optString("ip", ""),
            serial = json.optString("serial", ""),
            password = json.optString("password", ""),
            productType = json.optString("productType", ""),
            enabled = json.optBoolean("enabled", true)
        )
    }
}

/** How the screensaver shows the air-quality sources. */
enum class AqiLayout(val label: String) {
    /** One source at a time, moving on every 15 seconds. */
    Carousel("Carousel"),
    /** Every source side by side in one box. */
    Single("Single widget"),
}

data class AqiSettings(
    val overlayEnabled: Boolean = true,
    val layout: AqiLayout = AqiLayout.Carousel,
    val outdoorCity: String = "",
    val outdoorLat: Double = 0.0,
    val outdoorLon: Double = 0.0,
    /** Optional free IQAir key; with it, outdoor AQI comes from IQAir's nearest city. */
    val iqairApiKey: String = "",
    val devices: List<DysonDeviceConfig> = defaultDevices()
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("overlayEnabled", overlayEnabled)
        root.put("layout", layout.name)
        root.put("outdoorCity", outdoorCity)
        root.put("outdoorLat", outdoorLat)
        root.put("outdoorLon", outdoorLon)
        root.put("iqairApiKey", iqairApiKey)
        val array = JSONArray()
        devices.forEach { array.put(it.toJson()) }
        root.put("devices", array)
        return root.toString()
    }

    companion object {
        fun defaultDevices(): List<DysonDeviceConfig> = listOf(
            DysonDeviceConfig(name = "Living Room"),
            DysonDeviceConfig(name = "Bedroom"),
            DysonDeviceConfig(name = "Office")
        )

        /**
         * For input from outside (the setup page, adb, a pushed file): null if it isn't settings
         * JSON, so a typo is rejected instead of saved as the defaults, wiping every credential.
         */
        fun parseStrict(jsonStr: String?): AqiSettings? {
            if (jsonStr.isNullOrBlank()) return null
            return try {
                val root = JSONObject(jsonStr)
                if (!root.has("devices") || root.optJSONArray("devices") == null) return null
                fromJson(jsonStr)
            } catch (e: Exception) {
                null
            }
        }

        /** For what's already saved: anything unreadable falls back to the defaults. */
        fun fromJson(jsonStr: String?): AqiSettings {
            if (jsonStr.isNullOrBlank()) return defaultSettings()
            return try {
                val root = JSONObject(jsonStr)
                val devicesList = mutableListOf<DysonDeviceConfig>()
                val array = root.optJSONArray("devices")
                if (array != null) {
                    for (i in 0 until array.length()) {
                        devicesList.add(DysonDeviceConfig.fromJson(array.getJSONObject(i)))
                    }
                }
                while (devicesList.size < 3) {
                    val defaultNames = listOf("Living Room", "Bedroom", "Office")
                    val idx = devicesList.size
                    devicesList.add(DysonDeviceConfig(name = defaultNames.getOrElse(idx) { "Dyson ${idx + 1}" }))
                }
                AqiSettings(
                    overlayEnabled = root.optBoolean("overlayEnabled", true),
                    layout = AqiLayout.entries.firstOrNull { it.name == root.optString("layout") } ?: AqiLayout.Carousel,
                    outdoorCity = root.optString("outdoorCity", ""),
                    outdoorLat = root.optDouble("outdoorLat", 0.0),
                    outdoorLon = root.optDouble("outdoorLon", 0.0),
                    iqairApiKey = root.optString("iqairApiKey", "").trim(),
                    devices = devicesList
                )
            } catch (e: Exception) {
                defaultSettings()
            }
        }

        fun defaultSettings(): AqiSettings = AqiSettings(
            overlayEnabled = true,
            outdoorCity = "",
            outdoorLat = 0.0,
            outdoorLon = 0.0,
            devices = defaultDevices()
        )
    }
}

data class AqiReading(
    val sourceName: String,
    val aqi: Int?,
    val pm25: Double? = null,
    val pm10: Double? = null,
    val voc: Int? = null,
    val temperatureC: Double? = null,
    val humidityPercent: Int? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val status: DeviceConnectionStatus = DeviceConnectionStatus.Disconnected,
    val statusDetail: String = "",
    val outdoor: Boolean = false
) {
    val level: AqiLevel get() = if (status == DeviceConnectionStatus.Connected) AqiLevel.fromAqi(aqi) else AqiLevel.Unknown
}
