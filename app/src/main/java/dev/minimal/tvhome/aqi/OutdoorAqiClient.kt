package dev.minimal.tvhome.aqi

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Fetches outdoor air quality from Open-Meteo Air Quality API (free, open, no API key required).
 * Supports city geocoding or auto-IP location fallback.
 */
class OutdoorAqiClient {

    private var cachedLat: Double? = null
    private var cachedLon: Double? = null
    private var cachedCityName: String? = null
    private var lastReading: AqiReading? = null
    private var lastFetchTime = 0L

    suspend fun fetch(
        city: String?,
        lat: Double?,
        lon: Double?,
        forceRefresh: Boolean = false
    ): AqiReading? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && lastReading != null && (now - lastFetchTime) < CACHE_DURATION_MS) {
            return@withContext lastReading
        }

        var targetLat = lat?.takeIf { it != 0.0 }
        var targetLon = lon?.takeIf { it != 0.0 }
        var resolvedCity = city?.trim()?.takeIf { it.isNotEmpty() }

        // Geocode city if provided but no coords
        if ((targetLat == null || targetLon == null) && resolvedCity != null) {
            val coords = geocodeCity(resolvedCity)
            if (coords != null) {
                targetLat = coords.first
                targetLon = coords.second
            }
        }

        // Auto-detect from IP if nothing configured
        if (targetLat == null || targetLon == null) {
            if (cachedLat != null && cachedLon != null) {
                targetLat = cachedLat
                targetLon = cachedLon
                resolvedCity = resolvedCity ?: cachedCityName
            } else {
                val autoLoc = detectLocationFromIp()
                if (autoLoc != null) {
                    targetLat = autoLoc.first
                    targetLon = autoLoc.second
                    resolvedCity = resolvedCity ?: autoLoc.third
                    cachedLat = targetLat
                    cachedLon = targetLon
                    cachedCityName = resolvedCity
                }
            }
        }

        if (targetLat == null || targetLon == null) {
            Log.w(TAG, "No coordinates or city available for outdoor AQI")
            return@withContext null
        }

        val urlString = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$targetLat&longitude=$targetLon&current=us_aqi,pm2_5,pm10"
        val reading = queryOpenMeteo(urlString, resolvedCity ?: "Outdoors")
        if (reading != null) {
            lastReading = reading
            lastFetchTime = now
        }
        reading
    }

    private fun queryOpenMeteo(urlString: String, sourceName: String): AqiReading? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MinimalHomeAndroidTV/1.0")
            }
            if (conn.responseCode in 200..299) {
                val jsonText = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(jsonText)
                val current = root.optJSONObject("current") ?: return null

                val usAqi = if (current.has("us_aqi") && !current.isNull("us_aqi")) current.getInt("us_aqi") else null
                val pm25 = if (current.has("pm2_5") && !current.isNull("pm2_5")) current.getDouble("pm2_5") else null
                val pm10 = if (current.has("pm10") && !current.isNull("pm10")) current.getDouble("pm10") else null

                val finalAqi = usAqi ?: pm25?.let { AqiCalculator.pm25ToAqi(it) }

                AqiReading(
                    sourceName = sourceName,
                    aqi = finalAqi,
                    pm25 = pm25,
                    pm10 = pm10,
                    status = DeviceConnectionStatus.Connected,
                    updatedAt = System.currentTimeMillis()
                )
            } else {
                Log.w(TAG, "Open-Meteo returned HTTP ${conn.responseCode}")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching outdoor AQI: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun geocodeCity(city: String): Pair<Double, Double>? {
        var conn: HttpURLConnection? = null
        return try {
            val encoded = URLEncoder.encode(city, "UTF-8")
            val urlString = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1"
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 6_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MinimalHomeAndroidTV/1.0")
            }
            if (conn.responseCode in 200..299) {
                val jsonText = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(jsonText)
                val results = root.optJSONArray("results")
                if (results != null && results.length() > 0) {
                    val first = results.getJSONObject(0)
                    Pair(first.getDouble("latitude"), first.getDouble("longitude"))
                } else null
            } else null
        } catch (e: Exception) {
            Log.w(TAG, "Geocoding failed for $city: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun detectLocationFromIp(): Triple<Double, Double, String>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://freeipapi.com/api/json").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MinimalHomeAndroidTV/1.0")
            }
            if (conn.responseCode in 200..299) {
                val jsonText = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(jsonText)
                val lat = root.optDouble("latitude")
                val lon = root.optDouble("longitude")
                val city = root.optString("cityName", "Outdoors")
                if (lat != 0.0 && lon != 0.0) {
                    Triple(lat, lon, city)
                } else null
            } else null
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val TAG = "OutdoorAqiClient"
        private const val CACHE_DURATION_MS = 15 * 60 * 1000L // 15 minutes
    }
}
