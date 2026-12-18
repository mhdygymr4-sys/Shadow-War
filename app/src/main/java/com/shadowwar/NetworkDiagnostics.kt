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

data class DnsResult(val name: String, val address: String, val latencyMs: Long?, val detail: String) {
    val reachable: Boolean get() = latencyMs != null
}

data class TcpResult(val host: String, val latencyMs: Long?, val detail: String)

object NetworkDiagnostics {
    private val dnsServers = listOf(
        "Cloudflare" to "1.1.1.1",
        "Google" to "8.8.8.8",
        "Quad9" to "9.9.9.9",
        "AdGuard" to "94.140.14.14"
    )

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
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        return "LINK       $transport\\nINTERNET   ${if (validated) "Validated" else "Not validated"}\\nMETERED    ${if (metered) "Yes" else "No"}\\nVPN        ${if (vpn) "Detected" else "Not detected"}"
    }

    fun benchmarkDns(): List<DnsResult> = dnsServers.map { (name, address) ->
        val result = dnsProbe(address)
        DnsResult(name, address, result.first, result.second)
    }.sortedWith(compareBy<DnsResult> { !it.reachable }.thenBy { it.latencyMs ?: Long.MAX_VALUE })

    private fun dnsProbe(server: String): Pair<Long?, String> {
        val id = Random.nextInt(0, 65536)
        val query = buildDnsQuery(id, "example.com")
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 1800
                socket.connect(InetAddress.getByName(server), 53)
                val request = DatagramPacket(query, query.size)
                val start = System.nanoTime()
                socket.send(request)
                val buffer = ByteArray(1500)
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                if (response.length < 12) return null to "Short DNS reply"
                val responseId = ((buffer[0].toInt() and 0xff) shl 8) or (buffer[1].toInt() and 0xff)
                val flags = ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
                val sourceOk = response.address == socket.inetAddress && response.port == 53
                when {
                    !sourceOk -> null to "Unexpected DNS source"
                    responseId != id -> null to "Transaction mismatch"
                    (flags and 0x8000) == 0 -> null to "Not a DNS response"
                    (flags and 0x000f) != 0 -> null to "DNS error ${flags and 0x000f}"
                    else -> elapsed to "DNS response received"
                }
            }
        } catch (_: Exception) {
            null to "Timeout or blocked"
        }
    }

    fun tcpProbe(host: String, port: Int = 443): TcpResult {
        return try {
            Socket().use { socket ->
                val start = System.nanoTime()
                socket.connect(InetSocketAddress(host, port), 2200)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                TcpResult(host, elapsed, "TCP handshake completed")
            }
        } catch (_: Exception) {
            TcpResult(host, null, "Connection unavailable")
        }
    }

    private fun buildDnsQuery(id: Int, domain: String): ByteArray {
        val out = ArrayList<Byte>()
        out.add((id shr 8).toByte()); out.add(id.toByte())
        out.add(0x01); out.add(0x00)
        out.add(0x00); out.add(0x01)
        out.add(0x00); out.add(0x00)
        out.add(0x00); out.add(0x00)
        out.add(0x00); out.add(0x00)
        domain.split(".").forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.add(bytes.size.toByte())
            bytes.forEach { out.add(it) }
        }
        out.add(0x00)
        out.add(0x00); out.add(0x01)
        out.add(0x00); out.add(0x01)
        return out.toByteArray()
    }
}
