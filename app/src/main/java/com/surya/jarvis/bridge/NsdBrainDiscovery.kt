package com.surya.jarvis.bridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.surya.jarvis.shared.protocol.ProtocolConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand mDNS (NsdManager) discovery fallback for _jarvis-brain._tcp.
 * Used only during initial pairing UI lookup or background recovery when cached direct IP fails.
 */
object NsdBrainDiscovery {

    private const val TAG = "NsdBrainDiscovery"

    data class DiscoveredBrain(
        val serviceName: String,
        val hostIp: String,
        val port: Int,
        val serverId: String
    )

    @Suppress("DEPRECATION")
    suspend fun discoverFirst(
        context: Context,
        expectedServerId: String? = null,
        timeoutMs: Long = 4_000L
    ): DiscoveredBrain? = withContext(Dispatchers.IO) {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return@withContext null
        val found = CompletableDeferred<DiscoveredBrain?>()
        val resolving = AtomicBoolean(false)

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (found.isCompleted) return
                if (!serviceInfo.serviceType.contains("jarvis-brain")) return
                if (!resolving.compareAndSet(false, true)) return
                try {
                    nsd.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                resolving.set(false)
                                Log.w(TAG, "mDNS resolve failed errorCode=$errorCode")
                            }

                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                resolving.set(false)
                                val host = resolved.host?.hostAddress.orEmpty()
                                val serverId = resolved.attributes["serverId"]
                                    ?.toString(Charsets.UTF_8)
                                    .orEmpty()
                                if (host.isNotBlank() && resolved.port > 0) {
                                    if (expectedServerId.isNullOrBlank() || serverId.isBlank() || serverId == expectedServerId) {
                                        found.complete(
                                            DiscoveredBrain(
                                                serviceName = resolved.serviceName,
                                                hostIp = host,
                                                port = resolved.port,
                                                serverId = serverId
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    )
                } catch (t: Throwable) {
                    resolving.set(false)
                    Log.w(TAG, "mDNS resolveService threw: ${t.message}")
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS startDiscovery failed errorCode=$errorCode")
                found.complete(null)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        try {
            nsd.discoverServices(ProtocolConstants.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            withTimeoutOrNull(timeoutMs) { found.await() }
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS discoverServices error: ${t.message}")
            null
        } finally {
            try {
                nsd.stopServiceDiscovery(discoveryListener)
            } catch (_: Throwable) {
            }
        }
    }
}
