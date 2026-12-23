package com.shadowwar

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class MtuProbeResult(
    val mtu: Int?,
    val detail: String
)

/**
 * IPv4 Path-MTU discovery using ICMP Echo with Don't Fragment.
 * Requires successful replies from both independent targets.
 * This is not a measurement of game UDP loss or COD ping.
 */
object MtuProbe {
    private val targets = listOf("1.1.1.1", "8.8.8.8")

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(576, 1500)

        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(
                null,
                "ICMP DF unavailable; conservative fallback used"
            )
        }

        if (!testMtu(576)) {
            return MtuProbeResult(
                null,
                "ICMP DF blocked or targets not responding; fallback used"
            )
        }

        var low = 576 / 4
        var high = maximum / 4
        var best = low * 4

        repeat(8) {
            if (high - low <= 1) return@repeat

            val candidateUnits = (low + high) / 2
            val candidate = candidateUnits * 4

            if (testMtu(candidate)) {
                best = candidate
                low = candidateUnits
            } else {
                high = candidateUnits
            }
        }

        if (!testMtu(best)) {
            return MtuProbeResult(
                null,
                "Final PMTU confirmation failed; fallback used"
            )
        }

        return MtuProbeResult(
            best,
            "ICMP DF path MTU confirmed: $best bytes on both targets"
        )
    }

    private fun testMtu(mtu: Int): Boolean {
        if (mtu !in 576..1500) return false

        val executor = Executors.newFixedThreadPool(targets.size)

        return try {
            val checks = targets.map { host ->
                executor.submit<Boolean> {
                    pingDf(host, mtu)
                }
            }

            checks.all { future ->
                try {
                    future.get(5, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    false
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun pingDf(host: String, mtu: Int): Boolean {
        val payload = mtu - 28
        var process: Process? = null

        return try {
            process = ProcessBuilder(
                "/system/bin/ping",
                "-4",
                "-M", "do",
                "-s", payload.toString(),
                "-c", "2",
                "-W", "1",
                host
            ).redirectErrorStream(true).start()

            if (!process.waitFor(4, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return false
            }

            val output =
                process.inputStream.bufferedReader().use { it.readText() }

            val summary = Regex(
                "(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received"
            ).find(output)

            val received = summary?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(?m)^\\s*\\d+ bytes from ")
                    .findAll(output).count()

            process.exitValue() == 0 && received >= 2
        } catch (_: Throwable) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            false
        }
    }
}
