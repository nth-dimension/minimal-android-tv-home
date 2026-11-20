package dev.minimal.tvhome.aqi

import android.util.Log
import org.json.JSONObject

object DysonParser {
    private const val TAG = "DysonParser"

    fun parsePayload(payload: String, sourceName: String): AqiReading? {
        try {
            val root = JSONObject(payload)
            val msg = root.optString("msg")
            val data = when {
                root.has("data") -> root.optJSONObject("data")
                root.has("product-state") -> root.optJSONObject("product-state")
                else -> root
            } ?: return null

            val pm25 = parseDouble(data, "pm25") ?: parseDouble(data, "p25r")
            val pm10 = parseDouble(data, "pm10") ?: parseDouble(data, "p10r")
            val pact = parseInt(data, "pact")

            // "tact" is temperature in decikelvins: 2982 -> 298.2K -> 25.05 C
            val tact = parseDouble(data, "tact")
            val tempC = tact?.let { (it / 10.0) - 273.15 }?.takeIf { it in -40.0..60.0 }

            // "hact" is relative humidity in percentage: "0052" -> 52%
            val humidity = parseInt(data, "hact")?.takeIf { it in 0..100 }

            val voc = parseInt(data, "va10") ?: parseInt(data, "vact")

            val aqi = when {
                pm25 != null && pm10 != null -> maxOf(AqiCalculator.pm25ToAqi(pm25), AqiCalculator.pm10ToAqi(pm10))
                pm25 != null -> AqiCalculator.pm25ToAqi(pm25)
                pm10 != null -> AqiCalculator.pm10ToAqi(pm10)
                pact != null -> AqiCalculator.pactToAqi(pact)
                else -> null
            }

            if (aqi != null || pm25 != null || tempC != null || humidity != null) {
                return AqiReading(
                    sourceName = sourceName,
                    aqi = aqi,
                    pm25 = pm25,
                    pm10 = pm10,
                    voc = voc,
                    temperatureC = tempC,
                    humidityPercent = humidity,
                    updatedAt = System.currentTimeMillis(),
                    status = DeviceConnectionStatus.Connected
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse Dyson MQTT payload: $payload", e)
        }
        return null
    }

    private fun parseDouble(json: JSONObject, key: String): Double? {
        if (!json.has(key)) return null
        val raw = json.opt(key) ?: return null
        if (raw is Number) return raw.toDouble()
        val str = raw.toString().trim()
        if (str.isEmpty() || str.equals("INIT", ignoreCase = true) || str.equals("OFF", ignoreCase = true)) {
            return null
        }
        return str.toDoubleOrNull()
    }

    private fun parseInt(json: JSONObject, key: String): Int? {
        if (!json.has(key)) return null
        val raw = json.opt(key) ?: return null
        if (raw is Number) return raw.toInt()
        val str = raw.toString().trim()
        if (str.isEmpty() || str.equals("INIT", ignoreCase = true) || str.equals("OFF", ignoreCase = true)) {
            return null
        }
        return str.toIntOrNull()
    }
}
