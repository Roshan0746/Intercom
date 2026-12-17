package com.intercom.app.util

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: return "No Wi-Fi"
            val sorted = interfaces.sortedByDescending { iface ->
                val name = iface.name.lowercase()
                when {
                    name.contains("ap") || name.contains("swlan") || name.contains("wlan") -> 3
                    name.contains("rndis") || name.contains("eth") -> 2
                    else -> 1
                }
            }
            for (iface in sorted) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("127.")) return ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return "No Wi-Fi"
    }

    fun getBroadcastCandidates(localIp: String): List<String> {
        val list = linkedSetOf<String>()
        list.add("255.255.255.255")
        val parts = localIp.split(".")
        if (parts.size == 4) {
            list.add("${parts[0]}.${parts[1]}.${parts[2]}.255")
            list.add("${parts[0]}.${parts[1]}.${parts[2]}.1")
        }
        list.add("192.168.43.1")
        list.add("192.168.137.1")
        list.add("192.168.49.1")
        list.add("172.20.10.1")
        return list.toList()
    }
}
