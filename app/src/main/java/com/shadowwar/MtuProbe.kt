package com.shadowwar

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

data class MtuProbeResult(
    val mtu: Int?,
    val detail: String
)

object MtuProbe {
    private const val MIN_MTU = 576
    private const val MAX_MTU = 1500
    private const val ATTEMPTS = 5

    // Exactly the three destinations supplied by the user.
    private val targets = listOf(
        "78.46.58.246",
        "213.42.0.1",
        "23.52.181.143"
    )

    private data class Sample(
        val transmitted: Int,
        val received: Int
    )

    private data class RoundResult(
        val mtu: Int,
        val responders: Int,
        val successfulPackets: Int,
        val sentPackets: Int
    ) {
        val passed: Boolean
            get() = responders >= 2 &&
                sentPackets > 0 &&
                successfulPackets * 100 >= sentPackets * 80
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

            if (!process.waitFor(7, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }

            val output = process.inputStream.bufferedReader().use {
                it.readText()
            }

            val summary = Regex(
                "(?i)(\\d+)\\s+packets transmitted,\\s*(\\d+)\\s+(?:packets\\s+)?received"
            ).find(output)

            val sent = summary?.groupValues?.get(1)?.toIntOrNull()
                ?: ATTEMPTS

            val received = summary?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(?m)^\\s*\\d+ bytes from ")
                    .findAll(output).count()

            Sample(
                transmitted = max(1, sent),
                received = received.coerceIn(0, sent)
            )
        } catch (_: InterruptedException) {
            process?.destroyForcibly()
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            process?.destroyForcibly()
            null
        }
    }

    private fun testSize(
        mtu: Int,
        executor: java.util.concurrent.ExecutorService
    ): RoundResult? {
        if (Thread.currentThread().isInterrupted) return null

        val futures = targets.map { host ->
            executor.submit<Sample?> {
                pingDf(host, mtu)
            }
        }

        val samples = futures.map { future ->
            try {
                future.get(9, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (_: Exception) {
                null
            }
        }

        if (Thread.currentThread().isInterrupted) return null

        val valid = samples.filterNotNull()
        val responders = valid.count { it.received > 0 }

        return RoundResult(
            mtu = mtu,
            responders = responders,
            successfulPackets = valid.sumOf { it.received },
            sentPackets = valid.sumOf { it.transmitted }
        )
    }

    fun findPathMtu(reportedUnderlayMtu: Int): MtuProbeResult {
        val maximum = reportedUnderlayMtu.coerceIn(MIN_MTU, MAX_MTU)

        if (!File("/system/bin/ping").canExecute()) {
            return MtuProbeResult(
                null,
                "ICMP DF unavailable; no MTU confirmation"
            )
        }

        val executor = Executors.newFixedThreadPool(targets.size)

        try {
            // Wait for at least two of the three endpoints to respond.
            // No global one-minute timeout is used.
            var baseline: RoundResult? = null
            var retry = 0

            while (!Thread.currentThread().isInterrupted) {
                baseline = testSize(MIN_MTU, executor)

                if (baseline?.passed == true) break

                retry++
                Thread.sleep(min(15000L, 3000L + retry * 1000L))
            }

            if (Thread.currentThread().isInterrupted) {
                return MtuProbeResult(null, "MTU scan stopped")
            }

            if (baseline == null || baseline.responders < 2) {
                return MtuProbeResult(null, "No valid baseline")
            }

            // Binary search for the largest packet size that passes
            // on at least two of the three endpoints.
            var low = MIN_MTU
            var high = maximum
            var best = MIN_MTU

            while (low <= high && !Thread.currentThread().isInterrupted) {
                val middle = low + (high - low) / 2
                val result = testSize(middle, executor)

                if (result?.passed == true) {
                    best = middle
                    low = middle + 1
                } else {
                    high = middle - 1
                }
            }

            if (Thread.currentThread().isInterrupted) {
                return MtuProbeResult(null, "MTU scan stopped")
            }

            // Stability verification: six rounds, repeated until stable.
            // There is no global timeout that cancels the scan.
            var stableCandidate = best

            while (!Thread.currentThread().isInterrupted) {
                var passedRounds = 0
                var completedRounds = 0

                repeat(6) { index ->
                    if (Thread.currentThread().isInterrupted) return@repeat

                    val check = testSize(stableCandidate, executor)
                    if (check != null) {
                        completedRounds++
                        if (check.passed) passedRounds++
                    }

                    if (index < 5 && !Thread.currentThread().isInterrupted) {
                        Thread.sleep(15000L)
                    }
                }

                if (Thread.currentThread().isInterrupted) {
                    return MtuProbeResult(null, "MTU scan stopped")
                }

                if (completedRounds == 6 && passedRounds >= 5) {
                    return MtuProbeResult(
                        stableCandidate,
                        "DF path-MTU estimate: $stableCandidate bytes; " +
                            "stable rounds: $passedRounds/$completedRounds; " +
                            "responders required: 2/3; " +
                            "targets: ${targets.joinToString()}; " +
                            "ICMP endpoint estimate, not game-server MTU"
                    )
                }

                // If this candidate is unstable, step down and verify again.
                // At the minimum, keep retrying rather than reporting a guess.
                stableCandidate = (stableCandidate - 32).coerceAtLeast(MIN_MTU)
                if (stableCandidate == MIN_MTU) {
                    Thread.sleep(15000L)
                }
            }

            return MtuProbeResult(null, "MTU scan stopped")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return MtuProbeResult(null, "MTU scan stopped")
        } finally {
            executor.shutdownNow()
        }
    }
}
