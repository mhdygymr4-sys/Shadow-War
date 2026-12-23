package com.shadowwar

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class MtuProbeResult(
    val mtu: Int?,
    val detail: String
)

object MtuProbe {
    private val targets = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")

    private data class Check(val passed: Boolean, val responders: Int)

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(576, 1500)

        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(null, "ICMP DF unavailable; conservative fallback")
        }

        val executor = Executors.newFixedThreadPool(targets.size)
        try {
            val baseline = testMtu(576, executor)
            if (!baseline.passed) {
                return MtuProbeResult(
                    null,
                    "ICMP inconclusive: ${baseline.responders}/3 endpoints responded; fallback used"
                )
            }

            var low = 576
            var high = maximum
            var best = 576

            while (low <= high) {
                if (Thread.currentThread().isInterrupted) {
                    return MtuProbeResult(null, "Probe cancelled; fallback used")
                }

                val candidate = low + (high - low) / 2
                val result = testMtu(candidate, executor)

                if (result.passed) {
                    best = candidate
                    low = candidate + 1
                } else {
                    high = candidate - 1
                }
            }

            repeat(2) {
                if (Thread.currentThread().isInterrupted ||
                    !testMtu(best, executor).passed) {
                    return MtuProbeResult(null, "MTU boundary unstable; fallback used")
                }
            }

            return MtuProbeResult(
                best,
                "IPv4 ICMP DF estimate: $best bytes; 3 probes per endpoint, 2/3 quorum, repeated confirmation; NOT game UDP MTU"
            )
        } finally {
            executor.shutdownNow()
        }
    }

    private fun testMtu(
        mtu: Int,
        executor: java.util.concurrent.ExecutorService
    ): Check {
        if (mtu !in 576..1500 || Thread.currentThread().isInterrupted) {
            return Check(false, 0)
        }

        val futures = targets.map { host ->
            executor.submit<Boolean> { pingDf(host, mtu) }
        }

        val passed = futures.count {
            try {
                it.get(6, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (_: Exception) {
                false
            }
        }

        return Check(passed >= 2, passed)
    }

    private fun pingDf(host: String, mtu: Int): Boolean {
        val payload = mtu - 28
        var process: Process? = null

        return try {
            process = ProcessBuilder(
                "/system/bin/ping", "-4", "-M", "do",
                "-s", payload.toString(), "-c", "3", "-W", "1", host
            ).redirectErrorStream(true).start()

            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return false
            }

            val output = process.inputStream.bufferedReader().use { it.readText() }
            val summary = Regex(
                "(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received"
            ).find(output)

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
