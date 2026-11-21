package dev.minimal.tvhome.aqi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Broadcast receiver for updating Dyson and outdoor AQI settings via ADB:
 *
 * adb shell am broadcast -a dev.minimal.tvhome.SET_AQI_CONFIG \
 *   --es outdoor_city "Seattle" \
 *   --es dyson1 "Living Room,192.168.1.101,NN2-US-KKA1234A,password" \
 *   --es dyson2 "Bedroom,192.168.1.102,VS8-US-KKB5678B,password" \
 *   --es dyson3 "Office,192.168.1.103,PH04-US-KKC9012C,password,358E"
 *
 * Each dysonN is "name,ip,serial,password[,productType]". Extras left out keep their saved values.
 * The receiver requires android.permission.DUMP, which adb's shell holds and ordinary apps can't get.
 */
class AqiBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SET_AQI_CONFIG) return
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val mgr = AqiManager.getInstance(context)
                val jsonStr = intent.getStringExtra("json")
                if (!jsonStr.isNullOrBlank()) {
                    val settings = AqiSettings.parseStrict(jsonStr)
                    if (settings == null) {
                        Log.w(TAG, "Ignoring the json extra: not valid AQI settings JSON")
                        return@launch
                    }
                    mgr.updateSettings(settings)
                    Log.i(TAG, "Updated AQI settings from broadcast JSON")
                    return@launch
                }

                // Start from what is saved, so setting one device keeps the others and the city.
                val current = mgr.savedSettings()
                val outdoorCity = intent.getStringExtra("outdoor_city") ?: current.outdoorCity
                val enabled = intent.getBooleanExtra("overlay_enabled", current.overlayEnabled)

                val devices = current.devices.toMutableList()
                parseDeviceExtra(intent.getStringExtra("dyson1"), 0, devices)
                parseDeviceExtra(intent.getStringExtra("dyson2"), 1, devices)
                parseDeviceExtra(intent.getStringExtra("dyson3"), 2, devices)

                val newSettings = current.copy(
                    overlayEnabled = enabled,
                    outdoorCity = outdoorCity,
                    devices = devices
                )
                mgr.updateSettings(newSettings)
                Log.i(TAG, "Updated AQI settings from broadcast intent")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to apply AQI broadcast config", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun parseDeviceExtra(raw: String?, index: Int, list: MutableList<DysonDeviceConfig>) {
        if (raw.isNullOrBlank()) return
        val parts = raw.split(",").map { it.trim() }
        if (parts.size >= 4) {
            val config = DysonDeviceConfig(
                name = parts[0],
                ip = parts[1],
                serial = parts[2],
                password = parts[3],
                productType = if (parts.size >= 5) parts[4] else "",
                enabled = true
            )
            while (list.size <= index) {
                list.add(DysonDeviceConfig())
            }
            list[index] = config
        }
    }

    companion object {
        const val ACTION_SET_AQI_CONFIG = "dev.minimal.tvhome.SET_AQI_CONFIG"
        private const val TAG = "AqiBroadcastReceiver"
    }
}
