package com.shadowwar

import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class MtuProbeResult(
    val mtu: Int?,
    val detail: String
)

object MtuProbe {
    private const val MIN_MTU = 576
    private const val MAX_MTU = 1500
    private val targets = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")

    private data class Sample(
        val transmitted: Int,
        val received: Int,
        val averageRttMs: Double?
    )

    private data class Candidate(
        val mtu: Int,
        val medianRttMs: Double,
        val lossPercent: Double,
        val score: Double
    )

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(MIN_MTU, MAX_MTU)

        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(null, "ICMP DF unavailable; conservative fallback used")
        }

        val executor = Executors.newFixedThreadPool(targets.size)

        try {
            val coarseValues = mutableListOf<Int>()
            var value = MIN_MTU

            while (value < maximum) {
                coarseValues.add(value)
                value += 256
            }

            if (coarseValues.lastOrNull() != maximum) {
                coarseValues.add(maximum)
            }

            val coarseResults = coarseValues.mapNotNull {
                if (Thread.currentThread().isInterrupted) return@mapNotNull null
                evaluate(it, executor)
            }

            val coarseLeaders = coarseResults
                .sortedBy { it.score }
                .take(3)

            if (coarseLeaders.isEmpty()) {
                return MtuProbeResult(
                    null,
                    "ICMP tests inconclusive; conservative fallback used"
                )
            }

            val refinedValues = mutableListOf<Int>()

            for (leader in coarseLeaders) {
                val lower = (leader.mtu - 32).coerceAtLeast(MIN_MTU)
                val upper = (leader.mtu + 32).coerceAtMost(maximum)
                var candidate = lower

                while (candidate <= upper) {
                    refinedValues.add(candidate)
                    candidate += 16
                }

                refinedValues.add(leader.mtu)
            }

            val refinedResults = refinedValues.distinct().mapNotNull {
                if (Thread.currentThread().isInterrupted) return@mapNotNull null
                evaluate(it, executor)
            }

            val qualityPool = (coarseResults + refinedResults)
                .distinctBy { it.mtu }

            if (qualityPool.isEmpty()) {
                return MtuProbeResult(
                    null,
                    "MTU quality scan inconclusive; conservative fallback used"
                )
            }

            val bestLoss = qualityPool.minOf { it.lossPercent }
            val lossLimit = bestLoss + (100.0 / 15.0)
            val lowLoss = qualityPool.filter { it.lossPercent <= lossLimit }

            val bestRtt = lowLoss.minOf { it.medianRttMs }
            val rttLimit = bestRtt * 1.10 + 2.0

            val finalists = lowLoss
                .filter { it.medianRttMs <= rttLimit }
                .sortedByDescending { it.mtu }

            var best: Candidate? = null

            for (candidate in finalists) {
                if (Thread.currentThread().isInterrupted) {
                    return MtuProbeResult(null, "Probe cancelled; fallback used")
                }

                var stable = true

                repeat(2) {
                    val check = evaluate(candidate.mtu, executor)
                    if (check == null ||
                        check.lossPercent > lossLimit ||
                        check.medianRttMs > rttLimit) {
                        stable = false
                    }
                }

                if (stable) {
                    best = candidate
                    break
                }
            }

            val selected = best ?: return MtuProbeResult(
                null,
                "No MTU passed repeat quality confirmation; conservative fallback used"
            )

            return MtuProbeResult(
                selected.mtu,
                "Quality-selected IPv4 ICMP DF estimate: ${selected.mtu} bytes; " +
                    "median endpoint RTT ${String.format(Locale.US, "%.1f", selected.medianRttMs)} ms; " +
                    "estimated probe loss ${String.format(Locale.US, "%.1f", selected.lossPercent)}%; " +
                    "3 endpoints, broad scan + 16-byte refinement, 2 confirmations; " +
                    "not game-server MTU or separate TCP/UDP MTU"
            )
        } finally {
            executor.shutdownNow()
        }
    }

    private fun evaluate(
        mtu: Int,
        executor: java.util.concurrent.ExecutorService
    ): Candidate? {
        if (mtu !in MIN_MTU..MAX_MTU || Thread.currentThread().isInterrupted) {
            return null
        }

        val futures = targets.map { host ->
            executor.submit<Sample?> { pingDf(host, mtu) }
        }

        val samples = futures.map { future ->
            try {
                future.get(7000, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (_: Exception) {
                null
            }
        }

        val responders = samples.count { (it?.received ?: 0) > 0 }
        if (responders < 2) return null

        val rtts = samples.mapNotNull {
            it?.averageRttMs?.takeIf { value -> value.isFinite() && value >= 0.0 }
        }

        if (rtts.size < 2) return null

        val sorted = rtts.sorted()
        val middle = sorted.size / 2
        val medianRtt = if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        } else {
            sorted[middle]
        }

        val totalSent = samples.sumOf { it?.transmitted ?: 5 }.coerceAtLeast(1)
        val totalReceived = samples.sumOf { it?.received ?: 0 }
        val lossPercent =
            ((totalSent - totalReceived).coerceAtLeast(0) * 100.0) / totalSent

        if (lossPercent > 20.0) return null

        val score = medianRtt + lossPercent * 2.0 + (mtu - MIN_MTU) * 0.002

        return Candidate(mtu, medianRtt, lossPercent, score)
    }

    private fun pingDf(host: String, mtu: Int): Sample? {
        val payload = mtu - 28
        var process: Process? = null

        return try {
            process = ProcessBuilder(
                "/system/bin/ping",
                "-4",
                "-M", "do",
                "-s", payload.toString(),
                "-c", "5",
                "-W", "1",
                host
            ).redirectErrorStream(true).start()

            if (!process.waitFor(7, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }

            val output = process.inputStream.bufferedReader().use { it.readText() }

            val summary = Regex(
                "(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received"
            ).find(output)

            val transmitted = summary?.groupValues?.get(1)?.toIntOrNull() ?: 5
            val received = summary?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(?m)^\\s*\\d+ bytes from ").findAll(output).count()

            val averageRtt = Regex(
                "(?i)(?:rtt|round-trip).*?=\\s*[\\d.]+/([\\d.]+)/[\\d.]+"
            ).find(output)?.groupValues?.get(1)?.toDoubleOrNull()

            if (received <= 0) null
            else Sample(
                transmitted.coerceAtLeast(received),
                received,
                averageRtt
            )
        } catch (_: InterruptedException) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            null
        }
    }
}
