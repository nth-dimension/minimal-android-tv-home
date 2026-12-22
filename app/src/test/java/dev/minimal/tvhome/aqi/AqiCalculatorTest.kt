package dev.minimal.tvhome.aqi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AqiCalculatorTest {

    @Test
    fun pm25Epa2024Breakpoints() {
        assertEquals(0, AqiCalculator.pm25ToAqi(0.0))
        assertEquals(50, AqiCalculator.pm25ToAqi(9.0))
        assertEquals(51, AqiCalculator.pm25ToAqi(9.1))
        assertEquals(100, AqiCalculator.pm25ToAqi(35.4))
        assertEquals(101, AqiCalculator.pm25ToAqi(35.5))
        assertEquals(150, AqiCalculator.pm25ToAqi(55.4))
        assertEquals(151, AqiCalculator.pm25ToAqi(55.5))
        assertEquals(200, AqiCalculator.pm25ToAqi(125.4))
        assertEquals(201, AqiCalculator.pm25ToAqi(125.5))
        assertEquals(300, AqiCalculator.pm25ToAqi(225.4))
        assertEquals(301, AqiCalculator.pm25ToAqi(225.5))
        assertEquals(500, AqiCalculator.pm25ToAqi(325.4))
        assertEquals(500, AqiCalculator.pm25ToAqi(600.0))
        // Truncated to 0.1 before lookup, so 9.05 is 9.0, not a gap value.
        assertEquals(50, AqiCalculator.pm25ToAqi(9.05))
    }

    @Test
    fun pm10EpaBreakpoints() {
        assertEquals(50, AqiCalculator.pm10ToAqi(54.0))
        assertEquals(51, AqiCalculator.pm10ToAqi(55.0))
        assertEquals(100, AqiCalculator.pm10ToAqi(154.0))
        assertEquals(150, AqiCalculator.pm10ToAqi(254.0))
        assertEquals(200, AqiCalculator.pm10ToAqi(354.0))
        assertEquals(300, AqiCalculator.pm10ToAqi(424.0))
        assertEquals(301, AqiCalculator.pm10ToAqi(425.0))
        assertEquals(500, AqiCalculator.pm10ToAqi(604.0))
        assertEquals(50, AqiCalculator.pm10ToAqi(54.9))
    }

    @Test
    fun aqiIsWorstSubIndex() {
        // Readings from 2026-11-20, as shown in the MyDyson app.
        assertEquals(185, AqiCalculator.aqi(104.0, 108.0)) // dining room: PM2.5 dominates
        assertEquals(102, AqiCalculator.aqi(36.0, 36.0))   // bedroom
        assertEquals(81, AqiCalculator.aqi(20.0, 115.0))   // PM10 dominates
        assertEquals(81, AqiCalculator.aqi(25.0, null))
        assertNull(AqiCalculator.aqi(null, null))
    }

    @Test
    fun aqiLevelCategories() {
        assertEquals(AqiLevel.Good, AqiLevel.fromAqi(50))
        assertEquals(AqiLevel.Moderate, AqiLevel.fromAqi(75))
        assertEquals(AqiLevel.UnhealthySensitive, AqiLevel.fromAqi(125))
        assertEquals(AqiLevel.Unhealthy, AqiLevel.fromAqi(185))
        assertEquals(AqiLevel.VeryUnhealthy, AqiLevel.fromAqi(240))
        assertEquals(AqiLevel.Hazardous, AqiLevel.fromAqi(350))
        assertEquals(AqiLevel.Unknown, AqiLevel.fromAqi(null))
    }

    @Test
    fun pactToAqiMapping() {
        assertEquals(15, AqiCalculator.pactToAqi(1))
        assertEquals(45, AqiCalculator.pactToAqi(3))
        assertEquals(80, AqiCalculator.pactToAqi(5))
        assertEquals(120, AqiCalculator.pactToAqi(7))
        assertEquals(165, AqiCalculator.pactToAqi(9))
    }
}
