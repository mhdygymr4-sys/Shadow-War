package com.shadowwar

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class MtuProbeResult(
    val mtu: Int?,
    val detail: String
)

object MtuProbe {
    private val targets = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")

    private data class HostResult(
        val transmitted: Int,
        val received: Int,
        val times: List<Double>
    )

    private data class CandidateResult(
        val mtu: Int,
        val successRatio: Double,
        val medianRtt: Double,
        val jitter: Double,
        val responders: Int
    )

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(576, 1500)

        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(null, "ICMP DF unavailable; conservative fallback")
        }

        val candidates = (
            listOf(1200, 1280, 1360, 1440, 1500, maximum)
                .filter { it <= maximum && it >= 576 } + maximum
            ).distinct().sorted()

        val executor = Executors.newFixedThreadPool(targets.size)

        try {
            if (Thread.currentThread().isInterrupted) {
                return MtuProbeResult(null, "Probe cancelled; fallback used")
            }

            val results = candidates.mapNotNull { mtu ->
                if (Thread.currentThread().isInterrupted) return@mapNotNull null
                testCandidate(mtu, executor)
            }

            if (Thread.currentThread().isInterrupted) {
                return MtuProbeResult(null, "Probe cancelled; fallback used")
            }

            val eligible = results.filter {
                it.successRatio >= 0.80 && it.responders >= 2
            }

            if (eligible.isEmpty()) {
                return MtuProbeResult(
                    null,
                    "ICMP measurements inconclusive; conservative fallback used"
                )
            }

            // Loss is the primary criterion. RTT stability and median latency
            // break close results; MTU size itself receives no performance bonus.
            val best = eligible.minWithOrNull(
                compareBy<CandidateResult> { 1.0 - it.successRatio }
                    .thenBy { it.jitter }
                    .thenBy { it.medianRtt }
                    .thenBy { abs(it.mtu - 1280) }
                    .thenBy { it.mtu }
            ) ?: return MtuProbeResult(null, "No stable candidate; fallback used")

            val confirmation = testCandidate(best.mtu, executor)
                ?: return MtuProbeResult(null, "MTU confirmation failed; fallback used")

            if (confirmation.successRatio < 0.80 ||
                confirmation.responders < 2
            ) {
                return MtuProbeResult(
                    null,
                    "Selected MTU failed confirmation; conservative fallback used"
                )
            }

            val lossPercent = ((1.0 - best.successRatio) * 100.0).toInt()

            return MtuProbeResult(
                best.mtu,
                "ICMP DF estimate: ${best.mtu}B; loss=${lossPercent}%, " +
                    "median RTT=${best.medianRtt.toInt()}ms, " +
                    "jitter=${best.jitter.toInt()}ms; " +
                    "3 endpoints; confirmed; NOT game UDP ping"
            )
        } finally {
            executor.shutdownNow()
        }
    }

    private fun testCandidate(
        mtu: Int,
        executor: java.util.concurrent.ExecutorService
    ): CandidateResult? {
        if (mtu !in 576..1500 || Thread.currentThread().isInterrupted) {
            return null
        }

        val futures = targets.map { host ->
            executor.submit<HostResult?> { pingDf(host, mtu) }
        }

        val hostResults = futures.mapNotNull {
            try {
                it.get(7, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (_: Exception) {
                // A failed endpoint must count as packet loss.
                HostResult(4, 0, emptyList())
            }
        }

        if (Thread.currentThread().isInterrupted || hostResults.isEmpty()) {
            return null
        }

        val transmitted = hostResults.sumOf { it.transmitted }
        val received = hostResults.sumOf { it.received }

        if (transmitted <= 0) return null

        val allTimes = hostResults.flatMap { it.times }.sorted()
        if (allTimes.isEmpty()) return null

        // Measure variation within each endpoint to avoid treating
        // different endpoint distances as packet jitter.
        val hostJitters = hostResults.mapNotNull { result ->
            if (result.times.size < 2) {
                null
            } else {
                // Preserve packet arrival order when measuring jitter.
                val differences = result.times.zipWithNext { a, b ->
                    abs(b - a)
                }
                median(differences)
            }
        }

        val jitter = if (hostJitters.isEmpty()) {
            Double.MAX_VALUE
        } else {
            median(hostJitters)
        }

        return CandidateResult(
            mtu = mtu,
            successRatio = received.toDouble() / transmitted,
            medianRtt = median(allTimes),
            jitter = jitter,
            responders = hostResults.count { it.received > 0 }
        )
    }

    private fun pingDf(host: String, mtu: Int): HostResult? {
        val payload = mtu - 28
        var process: Process? = null

        return try {
            process = ProcessBuilder(
                "/system/bin/ping",
                "-4", "-M", "do",
                "-s", payload.toString(),
                "-c", "4", "-W", "1",
                host
            ).redirectErrorStream(true).start()

            if (!process.waitFor(6, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return HostResult(4, 0, emptyList())
            }

            val output = process.inputStream.bufferedReader().use { it.readText() }

            val summary = Regex(
                "(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received"
            ).find(output)

            val transmitted = summary?.groupValues?.get(1)?.toIntOrNull() ?: 4
            val received = summary?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(?m)^\\s*\\d+ bytes from ")
                    .findAll(output).count()

            val times = Regex(
                "(?i)time[=<]([0-9]+(?:\\.[0-9]+)?)\\s*ms"
            ).findAll(output).mapNotNull {
                it.groupValues[1].toDoubleOrNull()
            }.toList()

            if (transmitted <= 0) return HostResult(4, 0, emptyList())

            HostResult(
                transmitted = transmitted,
                received = received.coerceIn(0, transmitted),
                times = times
            )
        } catch (_: InterruptedException) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            HostResult(4, 0, emptyList())
        }
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return Double.MAX_VALUE
        val sorted = values.sorted()
        val middle = sorted.size / 2

        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        } else {
            sorted[middle]
        }
    }
}
