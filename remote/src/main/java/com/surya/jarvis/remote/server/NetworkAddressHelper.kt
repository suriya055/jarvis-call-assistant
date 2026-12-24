package com.surya.jarvis.remote.server

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkAddressHelper {

    fun localIpv4Addresses(): List<String> {
        val out = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        addr.hostAddress?.let { ip ->
                            if (!out.contains(ip)) out.add(ip)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }
}
