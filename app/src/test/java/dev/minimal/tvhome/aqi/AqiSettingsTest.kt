package dev.minimal.tvhome.aqi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AqiSettingsTest {

    @Test
    fun defaultSettingsContainThreeDevices() {
        val s = AqiSettings.defaultSettings()
        assertEquals(3, s.devices.size)
        assertEquals("Living Room", s.devices[0].name)
        assertEquals("Bedroom", s.devices[1].name)
        assertEquals("Office", s.devices[2].name)
        assertTrue(s.overlayEnabled)
    }

    @Test
    fun jsonRoundTrip() {
        val s = AqiSettings(
            overlayEnabled = true,
            outdoorCity = "Seattle",
            outdoorLat = 47.6062,
            outdoorLon = -122.3321,
            devices = listOf(
                DysonDeviceConfig(name = "Living Room", ip = "192.168.1.10", serial = "SR1", password = "P1"),
                DysonDeviceConfig(name = "Bedroom", ip = "192.168.1.11", serial = "SR2", password = "P2"),
                DysonDeviceConfig(name = "Office", ip = "192.168.1.12", serial = "SR3", password = "P3")
            )
        )

        val jsonStr = s.toJson()
        val parsed = AqiSettings.fromJson(jsonStr)

        assertEquals("Seattle", parsed.outdoorCity)
        assertEquals(47.6062, parsed.outdoorLat, 0.0001)
        assertEquals(3, parsed.devices.size)
        assertEquals("192.168.1.10", parsed.devices[0].ip)
        assertEquals("SR1", parsed.devices[0].serial)
        assertEquals("P1", parsed.devices[0].password)
    }
}
