package com.shadowwar

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

object NetworkDiagnostics {

    data class Measurement(
        val success: Boolean,
        val latencyMs: Long?,
        val error: String = ""
    )

    data class LatencyReport(
        val host: String,
        val attempts: Int,
        val successes: Int,
        val averageMs: Double?,
        val minMs: Long?,
        val maxMs: Long?,
        val jitterMs: Double?,
        val lossPercent: Double
    )

    data class DnsReport(
        val server: String,
        val attempts: Int,
        val successes: Int,
        val averageMs: Double?,
        val lossPercent: Double
    )

    data class DnsServer(
        val name: String,
        val address: String
    )

    private val dnsServers = listOf(
        DnsServer("Cloudflare", "1.1.1.1"),
        DnsServer("Google", "8.8.8.8"),
        DnsServer("Quad9", "9.9.9.9"),
        DnsServer("AdGuard", "94.140.14.14")
    )

    fun networkSummary(context: Context): String {
        val cm = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager

        val network = cm.activeNetwork
            ?: return "No active network"

        val caps = cm.getNetworkCapabilities(network)
            ?: return "Network unavailable"

        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                "Mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ->
                "VPN"
            else -> "Other"
        }

        val validated = caps.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        )

        val metered = !caps.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        )

        return "Transport: $transport\n" +
            "Validated internet: ${if (validated) "Yes" else "No / Unknown"}\n" +
            "Metered: ${if (metered) "Yes" else "No"}\n" +
            "VPN: ${if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) "Active" else "Inactive"}\n" +
            "Diagnostics: TCP + DNS probes"
    }

    fun measureTcp(
        context: Context,
        host: String,
        port: Int = 443,
        attempts: Int = 5
    ): LatencyReport {
        val cm = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager

        val network = cm.activeNetwork

        val results = mutableListOf<Long>()

        repeat(attempts.coerceIn(1, 10)) {
            val result = tcpOnce(network, host, port)
            if (result.success && result.latencyMs != null) {
                results.add(result.latencyMs)
            }
        }

        return latencyReport(host, attempts.coerceIn(1, 10), results)
    }

    private fun tcpOnce(
        network: Network?,
        host: String,
        port: Int
    ): Measurement {
        return try {
            val socket = if (network != null) {
                network.socketFactory.createSocket()
            } else {
                Socket()
            }

            socket.use {
                val start = System.nanoTime()
                it.connect(InetSocketAddress(host, port), 2500)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - start
                )
                Measurement(true, elapsed)
            }
        } catch (e: Exception) {
            Measurement(false, null, e.javaClass.simpleName)
        }
    }

    fun benchmarkDns(
        context: Context,
        attempts: Int = 3
    ): List<DnsReport> {
        val cm = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager

        val network = cm.activeNetwork
        val count = attempts.coerceIn(1, 5)

        val timesByServer = dnsServers.associate { it.address to mutableListOf<Long>() }

        repeat(count) {
            dnsServers.shuffled().forEach { server ->
                val result = dnsOnce(network, server.address)
                if (result.success && result.latencyMs != null) {
                    timesByServer[server.address]?.add(result.latencyMs)
                }
            }
        }

        return dnsServers.map { server ->
            val times = timesByServer[server.address].orEmpty()

            DnsReport(
                server = server.name + " (" + server.address + ")",
                attempts = count,
                successes = times.size,
                averageMs = if (times.isEmpty()) null else times.average(),
                lossPercent = (count - times.size) * 100.0 / count
            )
        }
    }

    private fun dnsOnce(
        network: Network?,
        server: String
    ): Measurement {
        val id = Random.nextInt(0, 65536)
        val query = buildDnsQuery(id, "example.com")

        return try {
            DatagramSocket(null).use { socket ->
                socket.soTimeout = 1800
                socket.bind(InetSocketAddress(0))

                if (network != null) {
                    network.bindSocket(socket)
                }

                val address = InetAddress.getByName(server)
                socket.connect(address, 53)

                val request = DatagramPacket(query, query.size)
                val start = System.nanoTime()

                socket.send(request)

                val buffer = ByteArray(1500)
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)

                val elapsed = TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - start
                )

                if (response.length < 12) {
                    return Measurement(false, null, "Short DNS reply")
                }

                val responseId =
                    ((buffer[0].toInt() and 0xff) shl 8) or
                    (buffer[1].toInt() and 0xff)

                val flags =
                    ((buffer[2].toInt() and 0xff) shl 8) or
                    (buffer[3].toInt() and 0xff)

                val answers =
                    ((buffer[6].toInt() and 0xff) shl 8) or
                    (buffer[7].toInt() and 0xff)

                val isResponse = (flags and 0x8000) != 0
                val responseCode = flags and 0x000f

                if (responseId != id || !isResponse) {
                    Measurement(false, null, "Invalid DNS reply")
                } else if (responseCode != 0) {
                    Measurement(false, null, "DNS code $responseCode")
                } else if (answers == 0) {
                    Measurement(false, null, "No DNS answer")
                } else {
                    Measurement(true, elapsed)
                }
            }
        } catch (e: Exception) {
            Measurement(false, null, e.javaClass.simpleName)
        }
    }

    private fun latencyReport(
        host: String,
        attempts: Int,
        values: List<Long>
    ): LatencyReport {
        val average = if (values.isEmpty()) null
            else values.average()

        val jitter = if (values.size < 2) null else {
            values.zipWithNext { a, b ->
                abs(b - a).toDouble()
            }.average()
        }

        return LatencyReport(
            host = host,
            attempts = attempts,
            successes = values.size,
            averageMs = average,
            minMs = values.minOrNull(),
            maxMs = values.maxOrNull(),
            jitterMs = jitter,
            lossPercent = (attempts - values.size) * 100.0 / attempts
        )
    }

    fun linkMtuSummary(context: Context): String {
        val cm = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager

        val network = cm.activeNetwork
            ?: return "No active network"

        val links = cm.getLinkProperties(network)
            ?: return "Link properties unavailable"

        val mtu = if (android.os.Build.VERSION.SDK_INT >= 29) {
            links.mtu.takeIf { it > 0 }?.toString() ?: "Unknown"
        } else {
            "Not exposed on Android 9"
        }

        val addresses = links.linkAddresses
            .map { it.address.hostAddress ?: "Unknown" }
            .joinToString(", ")
            .ifEmpty { "Unavailable" }

        return "Interface: ${links.interfaceName ?: "Unknown"}\n" +
            "Reported interface MTU: $mtu\n" +
            "IP addresses: $addresses"
    }

    fun recommendedTunMtu(context: Context): Int {
        if (android.os.Build.VERSION.SDK_INT < 29) return 1280
        return runCatching {
            val cm = context.getSystemService(
                Context.CONNECTIVITY_SERVICE
            ) as ConnectivityManager
            val network = cm.activeNetwork ?: return@runCatching 1280
            val mtu = cm.getLinkProperties(network)?.mtu ?: 0
            if (mtu > 0) mtu.coerceIn(1280, 1500) else 1280
        }.getOrDefault(1280)
    }

    fun dnsProbe(server: String): String {
        val result = dnsOnce(null, server)
        return if (result.success) "${result.latencyMs} ms"
            else "Unavailable"
    }

    fun tcpConnect(host: String, port: Int): String {
        val result = tcpOnce(null, host, port)
        return if (result.success) "${result.latencyMs} ms"
            else "Unavailable"
    }

    private fun buildDnsQuery(id: Int, domain: String): ByteArray {
        val output = ByteArrayOutputStream()
        val data = DataOutputStream(output)

        data.writeShort(id)
        data.writeShort(0x0100)
        data.writeShort(1)
        data.writeShort(0)
        data.writeShort(0)
        data.writeShort(0)

        domain.split(".").forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            data.writeByte(bytes.size)
            data.write(bytes)
        }

        data.writeByte(0)
        data.writeShort(1)
        data.writeShort(1)

        return output.toByteArray()
    }
}
