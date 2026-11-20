package dev.minimal.tvhome.aqi

import org.junit.Assert.assertEquals
import org.junit.Test

class AqiCalculatorTest {

    @Test
    fun pm25StandardBreakpoints() {
        assertEquals(0, AqiCalculator.pm25ToAqi(0.0))
        assertEquals(25, AqiCalculator.pm25ToAqi(6.0))
        assertEquals(50, AqiCalculator.pm25ToAqi(12.0))

        assertEquals(51, AqiCalculator.pm25ToAqi(12.1))
        assertEquals(100, AqiCalculator.pm25ToAqi(35.4))

        assertEquals(101, AqiCalculator.pm25ToAqi(35.5))
        assertEquals(150, AqiCalculator.pm25ToAqi(55.4))

        assertEquals(151, AqiCalculator.pm25ToAqi(55.5))
        assertEquals(200, AqiCalculator.pm25ToAqi(150.4))

        assertEquals(201, AqiCalculator.pm25ToAqi(150.5))
        assertEquals(300, AqiCalculator.pm25ToAqi(250.4))

        assertEquals(301, AqiCalculator.pm25ToAqi(250.5))
        assertEquals(400, AqiCalculator.pm25ToAqi(350.4))

        assertEquals(401, AqiCalculator.pm25ToAqi(350.5))
        assertEquals(500, AqiCalculator.pm25ToAqi(500.4))
        assertEquals(500, AqiCalculator.pm25ToAqi(600.0))
    }

    @Test
    fun pm10StandardBreakpoints() {
        assertEquals(0, AqiCalculator.pm10ToAqi(0.0))
        assertEquals(50, AqiCalculator.pm10ToAqi(54.0))
        assertEquals(100, AqiCalculator.pm10ToAqi(154.0))
        assertEquals(150, AqiCalculator.pm10ToAqi(254.0))
        assertEquals(200, AqiCalculator.pm10ToAqi(354.0))
    }

    @Test
    fun aqiLevelCategories() {
        assertEquals(AqiLevel.Good, AqiLevel.fromAqi(15))
        assertEquals(AqiLevel.Moderate, AqiLevel.fromAqi(75))
        assertEquals(AqiLevel.UnhealthySensitive, AqiLevel.fromAqi(125))
        assertEquals(AqiLevel.Unhealthy, AqiLevel.fromAqi(160))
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
