package dev.minimal.tvhome.aqi

import kotlin.math.roundToInt

/**
 * Standard US EPA Air Quality Index (AQI) calculation for PM2.5 and PM10,
 * and mapping for older Dyson particulate index scales.
 */
object AqiCalculator {

    /**
     * Converts PM2.5 concentration in µg/m³ to US EPA AQI (0 - 500).
     */
    fun pm25ToAqi(pm25: Double): Int {
        val c = (pm25 * 10.0).roundToInt() / 10.0 // truncate to 1 decimal place per EPA spec
        return when {
            c < 0.0 -> 0
            c <= 12.0 -> linear(c, 0, 50, 0.0, 12.0)
            c <= 35.4 -> linear(c, 51, 100, 12.1, 35.4)
            c <= 55.4 -> linear(c, 101, 150, 35.5, 55.4)
            c <= 150.4 -> linear(c, 151, 200, 55.5, 150.4)
            c <= 250.4 -> linear(c, 201, 300, 150.5, 250.4)
            c <= 350.4 -> linear(c, 301, 400, 250.5, 350.4)
            c <= 500.4 -> linear(c, 401, 500, 350.5, 500.4)
            else -> 500
        }
    }

    /**
     * Converts PM10 concentration in µg/m³ to US EPA AQI (0 - 500).
     */
    fun pm10ToAqi(pm10: Double): Int {
        val c = pm10.roundToInt().toDouble()
        return when {
            c < 0.0 -> 0
            c <= 54.0 -> linear(c, 0, 50, 0.0, 54.0)
            c <= 154.0 -> linear(c, 51, 100, 55.0, 154.0)
            c <= 254.0 -> linear(c, 101, 150, 155.0, 254.0)
            c <= 354.0 -> linear(c, 151, 200, 255.0, 354.0)
            c <= 424.0 -> linear(c, 201, 300, 355.0, 424.0)
            c <= 504.0 -> linear(c, 301, 400, 425.0, 504.0)
            c <= 604.0 -> linear(c, 401, 500, 505.0, 604.0)
            else -> 500
        }
    }

    /**
     * Older Dyson Link machines report `pact` as an internal 1-10 index.
     * We map this into equivalent US AQI ranges for consistency.
     */
    fun pactToAqi(pact: Int): Int {
        return when (pact) {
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
    }

    /**
     * Standard EPA piecewise linear interpolation equation:
     * Ip = ((Ihi - Ilo) / (BPhi - BPlo)) * (Cp - BPlo) + Ilo
     */
    private fun linear(c: Double, iLow: Int, iHigh: Int, bpLow: Double, bpHigh: Double): Int {
        val result = ((iHigh - iLow).toDouble() / (bpHigh - bpLow)) * (c - bpLow) + iLow
        return result.roundToInt().coerceIn(0, 500)
    }
}
