package com.surya.jarvis.call

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ActiveNetworkSnapshot(
    val transport: String,
    val wifiRssiDbm: Int?,
    val wifiLinkSpeedMbps: Int?,
    val cellularNetworkType: String?
)

data class NetworkRttResult(
    val healthy: Boolean,
    val rttMs: Long?,
    val httpCode: Int?,
    val failure: String? = null
)

class ScreeningNetworkTelemetry(context: Context) {
    private val appContext = context.applicationContext
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.SECONDS)
        .build()

    fun snapshot(): ActiveNetworkSnapshot {
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
        val network = connectivity?.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        val isWifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val isCellular = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val transport = when {
            isWifi -> "WIFI"
            isCellular -> "CELLULAR"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ETHERNET"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "VPN"
            capabilities == null -> "NONE"
            else -> "OTHER"
        }

        val wifiStats = if (isWifi) wifiStats() else null
        val cellularType = if (isCellular) cellularNetworkType() else null
        return ActiveNetworkSnapshot(
            transport = transport,
            wifiRssiDbm = wifiStats?.first,
            wifiLinkSpeedMbps = wifiStats?.second,
            cellularNetworkType = cellularType
        )
    }

    fun probeRtt(): NetworkRttResult {
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/")
            .head()
            .build()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        return try {
            probeClient.newCall(request).execute().use { response ->
                val rtt = android.os.SystemClock.elapsedRealtime() - startedAt
                NetworkRttResult(
                    healthy = response.code < 500,
                    rttMs = rtt,
                    httpCode = response.code
                )
            }
        } catch (e: IOException) {
            NetworkRttResult(
                healthy = false,
                rttMs = null,
                httpCode = null,
                failure = e.javaClass.simpleName
            )
        }
    }

    private fun wifiStats(): Pair<Int, Int>? {
        return try {
            val wifiManager = appContext.getSystemService(WifiManager::class.java) ?: return null
            val info = wifiManager.connectionInfo ?: return null
            info.rssi to info.linkSpeed
        } catch (e: SecurityException) {
            null
        }
    }

    private fun cellularNetworkType(): String {
        return try {
            val telephony = appContext.getSystemService(TelephonyManager::class.java)
                ?: return "unknown"
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                telephony.dataNetworkType
            } else {
                @Suppress("DEPRECATION")
                telephony.networkType
            }
            networkTypeName(type)
        } catch (e: SecurityException) {
            "permission_denied"
        }
    }

    private fun networkTypeName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
        TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
        TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
        TelephonyManager.NETWORK_TYPE_CDMA -> "CDMA"
        TelephonyManager.NETWORK_TYPE_EVDO_0 -> "EVDO_0"
        TelephonyManager.NETWORK_TYPE_EVDO_A -> "EVDO_A"
        TelephonyManager.NETWORK_TYPE_1xRTT -> "1xRTT"
        TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
        TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
        TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
        TelephonyManager.NETWORK_TYPE_IDEN -> "IDEN"
        TelephonyManager.NETWORK_TYPE_EVDO_B -> "EVDO_B"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_EHRPD -> "EHRPD"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPAP"
        TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD_SCDMA"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        else -> "UNKNOWN($type)"
    }
}
