package com.shadowwar

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object NetworkDiagnostics {
    fun networkSummary(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return "No active network"
        val caps = cm.getNetworkCapabilities(network) ?: return "Network unavailable"
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return "Transport: $transport\nValidated internet: ${if (validated) "Yes" else "Unknown / No"}\n" +
            "Metered: ${if (metered) "Yes" else "No"}\n" +
            "VPN: ${if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) "Active" else "Inactive"}\n" +
            "Probe mode: lightweight; no per-packet logging"
    }

    fun dnsProbe(server: String): String {
        val id = Random.nextInt(0, 65536)
        val query = buildDnsQuery(id, "example.com")
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 1800
                val address = InetAddress.getByName(server)
                val request = DatagramPacket(query, query.size, address, 53)
                val start = System.nanoTime()
                socket.send(request)
                val buffer = ByteArray(1500)
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                if (response.length < 12) return "Invalid response"
                val responseId = ((buffer[0].toInt() and 0xff) shl 8) or (buffer[1].toInt() and 0xff)
                val flags = ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
                if (responseId != id || (flags and 0x8000) == 0) "Invalid DNS reply"
                else if ((flags and 0x000f) != 0) "DNS error (${flags and 0x000f})"
                else "$elapsed ms"
            }
        } catch (_: Exception) {
            "Timeout / blocked"
        }
    }

    fun tcpConnect(host: String, port: Int): String {
        return try {
            Socket().use { socket ->
                val start = System.nanoTime()
                socket.connect(InetSocketAddress(host, port), 2200)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                "$elapsed ms"
            }
        } catch (_: Exception) {
            "Unavailable"
        }
    }

    private fun buildDnsQuery(id: Int, domain: String): ByteArray {
        val out = ArrayList<Byte>()
        out.add((id shr 8).toByte()); out.add(id.toByte())
        out.add(0x01); out.add(0x00) // recursion desired
        out.add(0x00); out.add(0x01) // QDCOUNT
        out.add(0x00); out.add(0x00)
        out.add(0x00); out.add(0x00)
        out.add(0x00); out.add(0x00)
        domain.split(".").forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.add(bytes.size.toByte())
            bytes.forEach { out.add(it) }
        }
        out.add(0x00)
        out.add(0x00); out.add(0x01) // A
        out.add(0x00); out.add(0x01) // IN
        return out.toByteArray()
    }
}
