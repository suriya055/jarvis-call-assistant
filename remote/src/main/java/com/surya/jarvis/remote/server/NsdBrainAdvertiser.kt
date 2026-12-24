package com.surya.jarvis.remote.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.surya.jarvis.shared.protocol.ProtocolConstants

/**
 * Registers _jarvis-brain._tcp on Android NsdManager so the Redmi bridge can discover or recover
 * POCO's IP when multicast is available.
 */
class NsdBrainAdvertiser(private val context: Context) {

    private var listener: NsdManager.RegistrationListener? = null

    fun start(port: Int, serverId: String, serviceLabel: String = "JarvisBrain") {
        stop()
        val nsd = context.applicationContext.getSystemService(NsdManager::class.java) ?: return
        val info = NsdServiceInfo().apply {
            serviceName = serviceLabel
            serviceType = ProtocolConstants.NSD_SERVICE_TYPE
            setPort(port)
            setAttribute("serverId", serverId)
        }
        val regListener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed errorCode=$errorCode")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered ${serviceInfo.serviceName} port=$port")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS unregistered")
            }
        }
        listener = regListener
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (t: Throwable) {
            Log.w(TAG, "mDNS registerService error: ${t.message}")
        }
    }

    fun stop() {
        val current = listener ?: return
        listener = null
        try {
            context.applicationContext.getSystemService(NsdManager::class.java)?.unregisterService(current)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "NsdBrainAdvertiser"
    }
}
