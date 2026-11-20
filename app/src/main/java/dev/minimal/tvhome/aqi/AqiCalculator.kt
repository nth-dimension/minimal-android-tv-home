package dev.minimal.tvhome.aqi

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * US EPA AQI from PM2.5 and PM10, the scale IQAir and AQI.in show, using the PM2.5
 * breakpoints EPA revised in 2024. Applied to the live reading, as those apps do.
 */
object AqiCalculator {

    /** PM2.5 in µg/m³ to the US AQI sub-index (0 - 500). EPA truncates to 0.1 µg/m³. */
    fun pm25ToAqi(pm25: Double): Int {
        val c = floor(pm25 * 10.0) / 10.0
        return when {
            c <= 0.0 -> 0
            c <= 9.0 -> linear(c, 0, 50, 0.0, 9.0)
            c <= 35.4 -> linear(c, 51, 100, 9.1, 35.4)
            c <= 55.4 -> linear(c, 101, 150, 35.5, 55.4)
            c <= 125.4 -> linear(c, 151, 200, 55.5, 125.4)
            c <= 225.4 -> linear(c, 201, 300, 125.5, 225.4)
            c <= 325.4 -> linear(c, 301, 500, 225.5, 325.4)
            else -> 500
        }
    }

    /** PM10 in µg/m³ to the US AQI sub-index (0 - 500). EPA truncates to whole µg/m³. */
    fun pm10ToAqi(pm10: Double): Int {
        val c = floor(pm10)
        return when {
            c <= 0.0 -> 0
            c <= 54.0 -> linear(c, 0, 50, 0.0, 54.0)
            c <= 154.0 -> linear(c, 51, 100, 55.0, 154.0)
            c <= 254.0 -> linear(c, 101, 150, 155.0, 254.0)
            c <= 354.0 -> linear(c, 151, 200, 255.0, 354.0)
            c <= 424.0 -> linear(c, 201, 300, 355.0, 424.0)
            c <= 604.0 -> linear(c, 301, 500, 425.0, 604.0)
            else -> 500
        }
    }

    /** The AQI is the worst of the available sub-indices. */
    fun aqi(pm25: Double?, pm10: Double?): Int? =
        listOfNotNull(pm25?.let(::pm25ToAqi), pm10?.let(::pm10ToAqi)).maxOrNull()

    /**
     * Older Dyson Link machines report `pact` as an internal 1-10 index with no
     * concentration; spread it roughly across the US AQI bands.
     */
    fun pactToAqi(pact: Int): Int = when (pact) {
        in 0..1 -> 15
        2 -> 30
        3 -> 45
        4 -> 65
        5 -> 80
        6 -> 95
        7 -> 120
        8 -> 140
        9 -> 165
        else -> 220
    }

    /** EPA's piecewise linear interpolation: Ip = (Ihi - Ilo) / (BPhi - BPlo) * (Cp - BPlo) + Ilo. */
    private fun linear(c: Double, iLow: Int, iHigh: Int, bpLow: Double, bpHigh: Double): Int {
        val result = (iHigh - iLow).toDouble() / (bpHigh - bpLow) * (c - bpLow) + iLow
        return result.roundToInt().coerceIn(0, 500)
    }
}
