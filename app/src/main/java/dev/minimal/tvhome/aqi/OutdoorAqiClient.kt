package dev.minimal.tvhome.aqi

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Fetches outdoor air quality. With an IQAir key: IQAir's nearest-city US AQI (the free
 * Community plan gives no PM concentrations). Without one, or if IQAir fails: Open-Meteo's
 * modelled PM2.5/PM10 (free, no key), put through [AqiCalculator]. Temperature and humidity
 * come from Open-Meteo's weather model either way.
 * Location comes from saved coordinates, a geocoded city, or the TV's IP.
 */
class OutdoorAqiClient {

    private var cachedLat: Double? = null
    private var cachedLon: Double? = null
    private var cachedCityName: String? = null
    private var lastReading: AqiReading? = null
    private var lastFetchTime = 0L
    private var lastFailureTime = 0L
    private var lastRequestKey: String? = null

    suspend fun fetch(
        city: String?,
        lat: Double?,
        lon: Double?,
        iqairApiKey: String = "",
        forceRefresh: Boolean = false
    ): AqiReading? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        // New settings (city, coordinates or key) invalidate the cache.
        val requestKey = "$city|$lat|$lon|$iqairApiKey"
        if (requestKey != lastRequestKey) {
            lastRequestKey = requestKey
            lastReading = null
            lastFailureTime = 0L
        }
        if (!forceRefresh) {
            if (lastReading != null && (now - lastFetchTime) < CACHE_DURATION_MS) return@withContext lastReading
            // Callers ask every 2 s; after a failure wait before trying again, so a bad IQAir key
            // or an outage doesn't burn through the free plan's call limit.
            if ((now - lastFailureTime) < RETRY_AFTER_FAILURE_MS) return@withContext lastReading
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
            lastFailureTime = now
            return@withContext null
        }

        // Air quality from IQAir when there's a key, else Open-Meteo's model. Temperature and
        // humidity always come from Open-Meteo's weather model: IQAir's weather readings were well
        // off (21°C / 28% against Google's 18°C / 67% on 2026-11-20).
        val weather = queryOpenMeteoWeather(targetLat, targetLon)
        val reading = (iqairApiKey.trim().takeIf { it.isNotEmpty() }?.let { queryIqair(targetLat, targetLon, it) }
            ?: run {
                val urlString = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$targetLat&longitude=$targetLon&current=pm2_5,pm10"
                queryOpenMeteo(urlString, resolvedCity ?: "Outdoors")
            })?.copy(temperatureC = weather?.first, humidityPercent = weather?.second)
        if (reading != null) {
            lastReading = reading
            lastFetchTime = now
        } else {
            lastFailureTime = now
        }
        reading
    }

    /** IQAir's nearest city to the coordinates. Named after IQAir's city, since that's whose data it is. */
    private fun queryIqair(lat: Double, lon: Double, key: String): AqiReading? {
        var conn: HttpURLConnection? = null
        return try {
            val url = "https://api.airvisual.com/v2/nearest_city?lat=$lat&lon=$lon&key=${URLEncoder.encode(key, "UTF-8")}"
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MinimalHomeAndroidTV/1.0")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val root = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
            if (root.optString("status") != "success") {
                // e.g. incorrect_api_key, call_limit_reached, api_key_expired
                Log.w(TAG, "IQAir returned HTTP $code: ${root.optJSONObject("data")?.optString("message") ?: root}")
                return null
            }
            val data = root.getJSONObject("data")
            val current = data.getJSONObject("current")
            val pollution = current.getJSONObject("pollution")
            val weather = current.optJSONObject("weather")
            AqiReading(
                sourceName = data.optString("city").ifBlank { "Outdoors" },
                aqi = pollution.getInt("aqius"),
                temperatureC = weather?.takeIf { it.has("tp") }?.optDouble("tp"),
                humidityPercent = weather?.takeIf { it.has("hu") }?.optInt("hu"),
                status = DeviceConnectionStatus.Connected,
                outdoor = true,
                updatedAt = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching IQAir: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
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

                val pm25 = if (current.has("pm2_5") && !current.isNull("pm2_5")) current.getDouble("pm2_5") else null
                val pm10 = if (current.has("pm10") && !current.isNull("pm10")) current.getDouble("pm10") else null

                // Same calculation as the indoor readings (US AQI, 2024 EPA bands) from the live PM values.
                val finalAqi = AqiCalculator.aqi(pm25, pm10)

                AqiReading(
                    sourceName = sourceName,
                    aqi = finalAqi,
                    pm25 = pm25,
                    pm10 = pm10,
                    status = DeviceConnectionStatus.Connected,
                    outdoor = true,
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

    /** Current temperature (°C) and relative humidity (%) from Open-Meteo's forecast API. */
    private fun queryOpenMeteoWeather(lat: Double, lon: Double): Pair<Double, Int>? {
        var conn: HttpURLConnection? = null
        return try {
            val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,relative_humidity_2m"
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MinimalHomeAndroidTV/1.0")
            }
            if (conn.responseCode !in 200..299) return null
            val current = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getJSONObject("current")
            Pair(current.getDouble("temperature_2m"), current.getDouble("relative_humidity_2m").toInt())
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching outdoor weather: ${e.message}")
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
        private const val RETRY_AFTER_FAILURE_MS = 2 * 60 * 1000L
    }
}
