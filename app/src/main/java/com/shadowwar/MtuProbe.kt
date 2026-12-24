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
    private const val ATTEMPTS = 7

    private val targets = listOf(
        "1.1.1.1", "8.8.8.8", "9.9.9.9",
        "208.67.222.222", "4.2.2.2", "23.52.181.143",
        "193.251.144.148", "85.132.90.121", "193.251.132.74"
    )

    private data class Sample(
        val transmitted: Int,
        val received: Int,
        val rtts: List<Double>
    )

    private data class Candidate(
        val mtu: Int,
        val medianRttMs: Double,
        val jitterMs: Double,
        val lossPercent: Double
    )

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        if (sorted.isEmpty()) return Double.POSITIVE_INFINITY
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        } else {
            sorted[middle]
        }
    }

    private fun jitter(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        return values.zipWithNext { a, b -> kotlin.math.abs(b - a) }.average()
    }

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(MIN_MTU, MAX_MTU)

        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(null, "ICMP DF unavailable; fallback used")
        }

        val executor = Executors.newFixedThreadPool(targets.size)

        try {
            // Establish which destinations actually respond at a small packet size.
            val baseline = targets.mapNotNull { host ->
                val sample = pingDf(host, MIN_MTU)
                if (sample != null && sample.received > 0) host else null
            }

            if (baseline.size < 3) {
                return MtuProbeResult(
                    null,
                    "MTU probe inconclusive: fewer than 3 baseline responders"
                )
            }

            val coarseValues = mutableListOf<Int>()
            var value = MIN_MTU
            while (value < maximum) {
                coarseValues.add(value)
                value += 256
            }
            if (coarseValues.lastOrNull() != maximum) coarseValues.add(maximum)

            val coarseResults = coarseValues.mapNotNull {
                if (Thread.currentThread().isInterrupted) return@mapNotNull null
                evaluate(it, baseline, executor)
            }

            val leaders = coarseResults
                .sortedWith(
                    compareBy<Candidate> { it.jitterMs }
                        .thenBy { it.lossPercent }
                        .thenBy { it.medianRttMs }
                        .thenByDescending { it.mtu }
                )
                .take(3)

            if (leaders.isEmpty()) {
                return MtuProbeResult(null, "MTU quality scan inconclusive")
            }

            val refinedValues = mutableListOf<Int>()
            for (leader in leaders) {
                var candidate = (leader.mtu - 32).coerceAtLeast(MIN_MTU)
                val upper = (leader.mtu + 32).coerceAtMost(maximum)
                while (candidate <= upper) {
                    refinedValues.add(candidate)
                    candidate += 16
                }
                refinedValues.add(leader.mtu)
            }

            val qualityPool = (
                coarseResults + refinedValues.distinct().mapNotNull {
                    if (Thread.currentThread().isInterrupted) return@mapNotNull null
                    evaluate(it, baseline, executor)
                }
            ).distinctBy { it.mtu }

            if (qualityPool.isEmpty()) {
                return MtuProbeResult(null, "MTU refinement inconclusive")
            }

            val bestJitter = qualityPool.minOf { it.jitterMs }
            val jitterLimit = bestJitter + 2.0
            val stableJitter = qualityPool.filter { it.jitterMs <= jitterLimit }

            val bestLoss = stableJitter.minOf { it.lossPercent }
            val lossLimit = bestLoss + (100.0 / (baseline.size * ATTEMPTS))
            val stableLoss = stableJitter.filter { it.lossPercent <= lossLimit }

            val bestRtt = stableLoss.minOf { it.medianRttMs }
            val rttLimit = bestRtt * 1.10 + 2.0

            // Prefer a larger MTU only among candidates with comparable quality.
            val finalists = stableLoss
                .filter { it.medianRttMs <= rttLimit }
                .sortedByDescending { it.mtu }

            for (candidate in finalists) {
                if (Thread.currentThread().isInterrupted) {
                    return MtuProbeResult(null, "Probe cancelled")
                }

                var stable = true
                repeat(2) {
                    val check = evaluate(candidate.mtu, baseline, executor)
                    if (
                        check == null ||
                        check.jitterMs > jitterLimit ||
                        check.lossPercent > lossLimit ||
                        check.medianRttMs > rttLimit
                    ) {
                        stable = false
                    }
                }

                if (stable) {
                    return MtuProbeResult(
                        candidate.mtu,
                        "Quality-selected MTU: ${candidate.mtu} bytes; " +
                            "median RTT ${String.format(Locale.US, "%.1f", candidate.medianRttMs)} ms; " +
                            "jitter ${String.format(Locale.US, "%.1f", candidate.jitterMs)} ms; " +
                            "loss ${String.format(Locale.US, "%.1f", candidate.lossPercent)}%; " +
                            "${baseline.size}/${targets.size} baseline responders; " +
                            "7 attempts per endpoint; 2 repeat confirmations; " +
                            "ICMP estimate, not game-server MTU"
                    )
                }
            }

            return MtuProbeResult(null, "No MTU passed repeat quality confirmation")
        } finally {
            executor.shutdownNow()
        }
    }

    private fun evaluate(
        mtu: Int,
        hosts: List<String>,
        executor: java.util.concurrent.ExecutorService
    ): Candidate? {
        if (mtu !in MIN_MTU..MAX_MTU || Thread.currentThread().isInterrupted) {
            return null
        }

        val futures = hosts.map { host ->
            executor.submit<Sample?> { pingDf(host, mtu) }
        }

        val samples = futures.map { future ->
            try {
                future.get(11000, TimeUnit.MILLISECONDS)
                    ?: Sample(ATTEMPTS, 0, emptyList())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Sample(ATTEMPTS, 0, emptyList())
            } catch (_: Exception) {
                Sample(ATTEMPTS, 0, emptyList())
            }
        }

        val responders = samples.count { it.received > 0 && it.rtts.isNotEmpty() }
        if (responders < 3) return null

        val totalSent = samples.sumOf { it.transmitted }.coerceAtLeast(1)
        val totalReceived = samples.sumOf { it.received }
        val lossPercent =
            ((totalSent - totalReceived).coerceAtLeast(0) * 100.0) / totalSent

        if (lossPercent > 20.0) return null

        val endpointRtts = samples
            .filter { it.received > 0 && it.rtts.isNotEmpty() }
            .map { median(it.rtts) }

        val endpointJitters = samples
            .filter { it.received > 0 && it.rtts.size >= 2 }
            .map { jitter(it.rtts) }

        if (endpointJitters.isEmpty()) return null

        return Candidate(
            mtu = mtu,
            medianRttMs = median(endpointRtts),
            jitterMs = median(endpointJitters),
            lossPercent = lossPercent
        )
    }

    private fun pingDf(host: String, mtu: Int): Sample? {
        val payload = mtu - 28
        var process: Process? = null

        return try {
            process = ProcessBuilder(
                "/system/bin/ping",
                "-M", "do",
                "-s", payload.toString(),
                "-c", ATTEMPTS.toString(),
                "-W", "1",
                host
            ).redirectErrorStream(true).start()

            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }

            val output = process.inputStream.bufferedReader().use { it.readText() }

            val summary = Regex(
                "(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received"
            ).find(output)

            val transmitted = summary?.groupValues?.get(1)?.toIntOrNull()
                ?: ATTEMPTS
            val received = summary?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(?m)^\\s*\\d+ bytes from ").findAll(output).count()

            val rtts = Regex(
                "(?i)time[=<]([\\d.]+)\\s*ms"
            ).findAll(output).mapNotNull {
                it.groupValues[1].toDoubleOrNull()?.takeIf { v ->
                    v.isFinite() && v >= 0.0
                }
            }.toList()

            Sample(
                transmitted = transmitted.coerceAtLeast(received).coerceAtLeast(1),
                received = received.coerceAtLeast(0),
                rtts = rtts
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
