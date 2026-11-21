package dev.minimal.tvhome.aqi

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Fetches outdoor air quality. With an IQAir key, IQAir's nearest-city US AQI is the source; the
 * free Community plan gives no PM concentrations, so PM2.5 and PM10 come from Open-Meteo's model
 * for the same spot. Through IQAir failures its last reading stays up for 3 hours. Open-Meteo's modelled PM2.5/PM10 (free, no key, put through [AqiCalculator]) is used
 * only without a key or when IQAir has had nothing for that long. Temperature and humidity
 * come from Open-Meteo's weather model either way.
 * Location comes from saved coordinates, a geocoded city, or the TV's IP.
 */
class OutdoorAqiClient(
    /** Where the last IQAir reading is kept, so a restart (Fire OS stops the app after every screensaver) doesn't spend a call. */
    private val cacheFile: File? = null
) {

    private var cachedLat: Double? = null
    private var cachedLon: Double? = null
    private var cachedCityName: String? = null
    /** What the overlay shows. Kept through failures so the reading never blanks. */
    private var lastReading: AqiReading? = null
    /** The last IQAir reading (with weather), shown through IQAir hiccups for up to [IQAIR_STALE_MS]. */
    private var lastIqair: AqiReading? = null
    private var lastIqairTime = 0L
    private var nextAttemptAt = 0L
    private var lastRequestKey: String? = null
    // Callers ask every 2 s; one request at a time, or a slow IQAir reply turns into a burst of calls.
    private val mutex = Mutex()

    suspend fun fetch(
        city: String?,
        lat: Double?,
        lon: Double?,
        iqairApiKey: String = "",
        forceRefresh: Boolean = false
    ): AqiReading? = withContext(Dispatchers.IO) { mutex.withLock {
        val now = System.currentTimeMillis()
        val key = iqairApiKey.trim()
        // New settings (city, coordinates or key) invalidate the cache.
        val requestKey = "$city|$lat|$lon|$key"
        if (requestKey != lastRequestKey) {
            lastRequestKey = requestKey
            lastReading = null
            lastIqair = null
            lastIqairTime = 0L
            nextAttemptAt = 0L
            if (key.isNotEmpty()) restoreIqairCache(requestKey, now)
        }
        if (!forceRefresh && now < nextAttemptAt) return@withLock lastReading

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
            nextAttemptAt = now + RETRY_AFTER_FAILURE_MS
            return@withLock lastReading
        }

        // Temperature and humidity always come from Open-Meteo's weather model: IQAir's weather
        // readings were well off (21°C / 28% against Google's 18°C / 67% on 2026-11-20).
        val weather = queryOpenMeteoWeather(targetLat, targetLon)
        fun withWeather(r: AqiReading) = r.copy(
            temperatureC = weather?.first ?: r.temperatureC,
            humidityPercent = weather?.second ?: r.humidityPercent
        )
        fun openMeteo() = queryOpenMeteo(
            "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$targetLat&longitude=$targetLon&current=pm2_5,pm10",
            resolvedCity ?: "Outdoors"
        )?.let(::withWeather)

        // IQAir is the source when there's a key. Open-Meteo's model stands in only when there's
        // no key, or IQAir has had nothing for [IQAIR_STALE_MS].
        val reading: AqiReading?
        if (key.isNotEmpty()) {
            val result = queryIqair(targetLat, targetLon, key)
            val iq = result.reading
            // IQAir's free plan gives only the AQI, so PM2.5 and PM10 for the same spot come from
            // Open-Meteo's model. The AQI stays IQAir's.
            fun withPm(r: AqiReading) = openMeteo()?.let { r.copy(pm25 = it.pm25, pm10 = it.pm10) } ?: r
            if (iq != null) {
                reading = withPm(withWeather(iq))
                lastIqair = reading
                lastIqairTime = now
                saveIqairCache(requestKey, reading, now)
                nextAttemptAt = now + REFRESH_MS
            } else {
                nextAttemptAt = now + if (result.rateLimited) RETRY_AFTER_RATE_LIMIT_MS else RETRY_AFTER_FAILURE_MS
                val recent = lastIqair?.takeIf { now - lastIqairTime < IQAIR_STALE_MS }
                reading = if (recent != null) {
                    Log.i(TAG, "IQAir failed; keeping its reading from ${(now - lastIqairTime) / 60_000} min ago")
                    withPm(withWeather(recent))
                } else {
                    Log.i(TAG, "IQAir failed and has no recent reading; using Open-Meteo until it answers")
                    openMeteo()
                }
            }
        } else {
            reading = openMeteo()
            nextAttemptAt = now + if (reading != null) REFRESH_MS else RETRY_AFTER_FAILURE_MS
        }
        if (reading != null) lastReading = reading
        lastReading
    } }

    private class IqairResult(val reading: AqiReading?, val rateLimited: Boolean = false)

    private fun restoreIqairCache(requestKey: String, now: Long) {
        val file = cacheFile ?: return
        runCatching {
            if (!file.exists()) return
            val json = JSONObject(file.readText())
            if (json.optString("requestHash") != requestKey.hashCode().toString()) return
            val time = json.getLong("time")
            if (now - time > IQAIR_STALE_MS) return
            val reading = AqiReading(
                sourceName = json.getString("sourceName"),
                aqi = json.getInt("aqi"),
                temperatureC = json.optDouble("temperatureC").takeUnless { it.isNaN() },
                humidityPercent = json.optInt("humidityPercent", -1).takeIf { it >= 0 },
                pm25 = json.optDouble("pm25").takeUnless { it.isNaN() },
                pm10 = json.optDouble("pm10").takeUnless { it.isNaN() },
                updatedAt = time,
                status = DeviceConnectionStatus.Connected,
                outdoor = true
            )
            lastIqair = reading
            lastIqairTime = time
            lastReading = reading
            // Fresh enough: wait out the rest of the refresh interval instead of calling IQAir again.
            if (now - time < REFRESH_MS) nextAttemptAt = time + REFRESH_MS
        }.onFailure { Log.w(TAG, "Could not read the IQAir cache: ${it.message}") }
    }

    private fun saveIqairCache(requestKey: String, reading: AqiReading, time: Long) {
        val file = cacheFile ?: return
        runCatching {
            file.writeText(JSONObject().apply {
                // A hash, so the key itself isn't written to the cache.
                put("requestHash", requestKey.hashCode().toString())
                put("time", time)
                put("sourceName", reading.sourceName)
                put("aqi", reading.aqi)
                reading.temperatureC?.let { put("temperatureC", it) }
                reading.humidityPercent?.let { put("humidityPercent", it) }
                reading.pm25?.let { put("pm25", it) }
                reading.pm10?.let { put("pm10", it) }
            }.toString())
        }.onFailure { Log.w(TAG, "Could not save the IQAir cache: ${it.message}") }
    }

    /** IQAir's nearest city to the coordinates. Named after IQAir's city, since that's whose data it is. */
    private fun queryIqair(lat: Double, lon: Double, key: String): IqairResult {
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
                val message = root.optJSONObject("data")?.optString("message") ?: root.optString("data")
                Log.w(TAG, "IQAir returned HTTP $code: $message")
                val limited = code == 429 || message.contains("limit", ignoreCase = true) ||
                    message.contains("too_many", ignoreCase = true)
                return IqairResult(null, rateLimited = limited)
            }
            val data = root.getJSONObject("data")
            val current = data.getJSONObject("current")
            val pollution = current.getJSONObject("pollution")
            val weather = current.optJSONObject("weather")
            IqairResult(AqiReading(
                sourceName = data.optString("city").ifBlank { "Outdoors" },
                aqi = pollution.getInt("aqius"),
                temperatureC = weather?.takeIf { it.has("tp") }?.optDouble("tp"),
                humidityPercent = weather?.takeIf { it.has("hu") }?.optInt("hu"),
                status = DeviceConnectionStatus.Connected,
                outdoor = true,
                updatedAt = System.currentTimeMillis()
            ))
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching IQAir: ${e.message}")
            IqairResult(null)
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
                // optDouble gives NaN when a field is missing, and NaN != 0.0, so check the range.
                if (lat in -90.0..90.0 && lon in -180.0..180.0 && lat != 0.0 && lon != 0.0) {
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
        /** IQAir updates hourly; two TVs at this rate use ~190 of the free plan's 500 calls a day. */
        private const val REFRESH_MS = 15 * 60 * 1000L
        private const val RETRY_AFTER_FAILURE_MS = 2 * 60 * 1000L
        /** The free plan allows 5 calls a minute; a limit hit waits well past that. */
        private const val RETRY_AFTER_RATE_LIMIT_MS = 10 * 60 * 1000L
        /** How long an IQAir reading is shown through failures before Open-Meteo stands in. */
        private const val IQAIR_STALE_MS = 3 * 60 * 60 * 1000L
    }
}
