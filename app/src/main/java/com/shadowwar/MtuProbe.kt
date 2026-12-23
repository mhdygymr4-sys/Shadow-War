package com.shadowwar

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class MtuProbeResult(
    val mtu: Int?,
    val detail: String
)

/**
 * IPv4-only ICMP/DF path-MTU estimate. It is not a UDP game-path measurement.
 * A null result means the probe was unavailable or inconclusive; callers must
 * use a conservative fallback rather than treating failure as a low MTU.
 */
object MtuProbe {
    private val targets = listOf("1.1.1.1", "8.8.8.8")

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(576, 1500)
        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(null, "IPv4 ICMP DF probe unavailable; conservative fallback used")
        }
        if (!testMtu(576)) {
            return MtuProbeResult(null, "IPv4 ICMP DF blocked or endpoints unreachable; conservative fallback used")
        }

        var low = 576
        var high = maximum
        var best = 576
        while (low <= high) {
            if (Thread.currentThread().isInterrupted) {
                return MtuProbeResult(null, "MTU probe cancelled; conservative fallback used")
            }
            val candidate = low + (high - low) / 2
            if (testMtu(candidate)) {
                best = candidate
                low = candidate + 1
            } else {
                high = candidate - 1
            }
        }

        if (!testMtu(best)) {
            return MtuProbeResult(null, "Final IPv4 PMTU confirmation failed; conservative fallback used")
        }
        return MtuProbeResult(best, "IPv4 ICMP DF estimate confirmed: $best bytes on both endpoints; not game UDP MTU")
    }

    private fun testMtu(mtu: Int): Boolean {
        if (mtu !in 576..1500 || Thread.currentThread().isInterrupted) return false
        val executor = Executors.newFixedThreadPool(targets.size)
        return try {
            val checks = targets.map { host -> executor.submit<Boolean> { pingDf(host, mtu) } }
            checks.all { future ->
                try { future.get(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                } catch (_: Exception) { false }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun pingDf(host: String, mtu: Int): Boolean {
        val payload = mtu - 28 // IPv4 + ICMP headers
        var process: Process? = null
        return try {
            process = ProcessBuilder(
                "/system/bin/ping", "-4", "-M", "do",
                "-s", payload.toString(), "-c", "2", "-W", "1", host
            ).redirectErrorStream(true).start()
            if (!process.waitFor(4, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return false
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val summary = Regex("(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received").find(output)
            val received = summary?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(?m)^\\s*\\d+ bytes from ").findAll(output).count()
            process.exitValue() == 0 && received >= 2
        } catch (_: InterruptedException) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            Thread.currentThread().interrupt()
            false
        } catch (_: Throwable) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            false
        }
    }
}
