package dev.minimal.tvhome.aqi

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Finds a Dyson's current IP on the local network by its serial number.
 *
 * Dysons announce themselves over mDNS as `_dyson_mqtt._tcp` services named
 * "<productType>_<serial>" (e.g. "897_16Y-IN-VHA5018A"), so the router can hand
 * them a new address and they can still be found.
 */
class DysonDiscovery(context: Context) {
    private val nsd: NsdManager? = context.applicationContext.getSystemService(NsdManager::class.java)

    // Older Android versions allow only one resolve at a time, so lookups take turns.
    private val mutex = Mutex()

    /** The Dyson's IPv4 address, or null if it didn't answer within [timeoutMs]. */
    suspend fun findIp(serial: String, timeoutMs: Long = 10_000L): String? = mutex.withLock {
        val target = serial.trim()
        val manager = nsd ?: return@withLock null
        if (target.isEmpty()) return@withLock null
        val service = withTimeoutOrNull(timeoutMs) { discover(manager, target) }
        if (service == null) {
            Log.i(TAG, "No Dyson $target announced on the network")
            return@withLock null
        }
        val ip = withTimeoutOrNull(5_000L) { resolve(manager, service) }
        Log.i(TAG, "Dyson $target is at ${ip ?: "(could not resolve)"}")
        ip
    }

    private suspend fun discover(manager: NsdManager, serial: String): NsdServiceInfo? =
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    if (info.serviceName.endsWith(serial, ignoreCase = true) && done.compareAndSet(false, true)) {
                        runCatching { manager.stopServiceDiscovery(this) }
                        cont.resume(info)
                    }
                }

                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    Log.w(TAG, "mDNS discovery failed to start: $errorCode")
                    if (done.compareAndSet(false, true)) cont.resume(null)
                }

                override fun onDiscoveryStarted(serviceType: String?) {}
                override fun onServiceLost(info: NsdServiceInfo?) {}
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            }
            cont.invokeOnCancellation {
                if (done.compareAndSet(false, true)) runCatching { manager.stopServiceDiscovery(listener) }
            }
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }

    @Suppress("DEPRECATION") // resolveService and host are the only options below API 34.
    private suspend fun resolve(manager: NsdManager, service: NsdServiceInfo): String? =
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            manager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                    val ip = (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress
                    if (done.compareAndSet(false, true)) cont.resume(ip)
                }

                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                    Log.w(TAG, "Could not resolve ${info?.serviceName}: $errorCode")
                    if (done.compareAndSet(false, true)) cont.resume(null)
                }
            })
        }

    companion object {
        private const val TAG = "DysonDiscovery"
        private const val SERVICE_TYPE = "_dyson_mqtt._tcp."
    }
}
