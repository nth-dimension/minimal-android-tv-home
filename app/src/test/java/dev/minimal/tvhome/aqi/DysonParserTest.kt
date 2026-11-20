package dev.minimal.tvhome.aqi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DysonParserTest {

    @Test
    fun parseEnvironmentalDataStandard() {
        val json = """
            {
              "msg": "ENVIRONMENTAL-CURRENT-SENSOR-DATA",
              "time": "2026-11-20T12:00:00.000Z",
              "data": {
                "tact": "2982",
                "hact": "0052",
                "pm25": "0008",
                "pm10": "0012",
                "va10": "0002",
                "noxl": "0001"
              }
            }
        """.trimIndent()

        val reading = DysonParser.parsePayload(json, "Living Room")
        assertNotNull(reading)
        assertEquals("Living Room", reading?.sourceName)
        assertEquals(8.0, reading?.pm25 ?: 0.0, 0.01)
        assertEquals(12.0, reading?.pm10 ?: 0.0, 0.01)
        assertEquals(44, reading?.aqi) // US 2024: pm25 8.0 -> 44
        assertEquals(AqiLevel.Good, reading?.level)
        assertEquals(25.05, reading?.temperatureC ?: 0.0, 0.1) // 298.2 - 273.15
        assertEquals(52, reading?.humidityPercent)
        assertEquals(2, reading?.voc)
    }

    @Test
    fun parseEnvironmentalDataWithInit() {
        val json = """
            {
              "msg": "ENVIRONMENTAL-CURRENT-SENSOR-DATA",
              "data": {
                "tact": "2950",
                "hact": "0040",
                "pm25": "INIT",
                "pm10": "INIT"
              }
            }
        """.trimIndent()

        val reading = DysonParser.parsePayload(json, "Bedroom")
        assertNotNull(reading)
        assertNull(reading?.pm25)
        assertNull(reading?.pm10)
        assertNull(reading?.aqi)
        assertEquals(40, reading?.humidityPercent)
    }

    @Test
    fun parseEnvironmentalDataWithRawP25r() {
        val json = """
            {
              "msg": "ENVIRONMENTAL-CURRENT-SENSOR-DATA",
              "data": {
                "p25r": "0025",
                "p10r": "0030"
              }
            }
        """.trimIndent()

        val reading = DysonParser.parsePayload(json, "Office")
        assertNotNull(reading)
        assertEquals(25.0, reading?.pm25 ?: 0.0, 0.01)
        assertEquals(81, reading?.aqi) // US 2024: pm25 25 -> 81
        assertEquals(AqiLevel.Moderate, reading?.level)
    }

    @Test
    fun parseOlderLinkPactModel() {
        val json = """
            {
              "msg": "ENVIRONMENTAL-CURRENT-SENSOR-DATA",
              "data": {
                "pact": "0003",
                "vact": "0001"
              }
            }
        """.trimIndent()

        val reading = DysonParser.parsePayload(json, "Link Purifier")
        assertNotNull(reading)
        assertEquals(45, reading?.aqi)
        assertEquals(AqiLevel.Good, reading?.level)
    }

    @Test
    fun parseSp01ParticulatesOnly() {
        // Captured from an SP01-A (product type 897): particulates, no temperature or humidity.
        // p25r/p10r are the values the MyDyson app shows, so they win over pm25/pm10.
        val json = """
            {"msg":"ENVIRONMENTAL-CURRENT-SENSOR-DATA","time":"2026-11-20T14:24:42.000Z",
             "data":{"sltm":"OFF","p10r":"0074","p25r":"0072","pm10":"0067","pm25":"0090"}}
        """.trimIndent()

        val reading = DysonParser.parsePayload(json, "Living room")
        assertNotNull(reading)
        assertEquals(72.0, reading?.pm25 ?: 0.0, 0.01)
        assertEquals(74.0, reading?.pm10 ?: 0.0, 0.01)
        assertNull(reading?.temperatureC)
        assertNull(reading?.humidityPercent)
        assertEquals(163, reading?.aqi) // US 2024: pm25 72 -> 163
        assertEquals(AqiLevel.Unhealthy, reading?.level)
    }

    @Test
    fun ignoreCurrentStateWithoutSensors() {
        val json = """
            {"msg":"CURRENT-STATE","product-state":{"auto":"ON","fnsp":"AUTO","fpwr":"ON","hflr":"0100"}}
        """.trimIndent()
        assertNull(DysonParser.parsePayload(json, "Living room"))
    }
}
