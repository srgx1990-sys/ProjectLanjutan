package com.timesync.engine

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A clock lock is accepted only when the configured quorum is complete and
 * the selected servers agree within the allowed spread/RTT bounds.
 */
object NtpQualityPolicy {
    fun isAcceptable(
        quorumCount: Int,
        quorumTarget: Int,
        spreadMs: Long,
        bestRttMs: Long
    ): Boolean =
        quorumTarget > 0 &&
            quorumCount >= quorumTarget &&
            spreadMs in 0L..250L &&
            bestRttMs in 0L..250L
}

data class NtpProbeResult(
    val valid: Boolean,
    val quorumCount: Int,
    val quorumTarget: Int,
    val offsetMs: Long,
    val rttMs: Long,
    val spreadMs: Long,
    val jitterMs: Double,
    val bestServer: String,
    val probedAtElapsedMs: Long,
    val state: LockedClockState?
) {
    fun toOneLineSummary(): String {
        val status = if (valid) "NTP valid" else "NTP weak/fail"
        return String.format(
            Locale.US,
            "%s • Off:%+dms • RTT:%dms • Q:%d/%d • Sp:%dms",
            status, offsetMs, rttMs, quorumCount, quorumTarget, spreadMs
        )
    }
}

class NtpLatencyOptimizer(
    private val servers: List<String> = listOf(
        "time.google.com",
        "time.cloudflare.com",
        "id.pool.ntp.org",
        "time.nist.gov"
    ),
    private val samplesPerServer: Int = 5,
    private val timeoutMs: Int = 650
) {
    @Volatile
    private var lockedState: LockedClockState? = null

    @Volatile
    private var lastProbe: NtpProbeResult? = null

    fun currentLock(): LockedClockState? = lockedState

    fun currentProbe(): NtpProbeResult? = lastProbe

    fun clearLock() {
        lockedState = null
    }

    /**
     * Tahap 1 (Probe): mencari kandidat terbaik berdasarkan quorum, RTT terendah, dan spread ketat.
     */
    fun probeBestCandidate(rounds: Int = 2): NtpProbeResult {
        var bestResult: NtpProbeResult? = null

        repeat(rounds.coerceAtLeast(1)) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(
                servers.size.coerceAtLeast(1)
            )
            val reports = try {
                val tasks = servers.map { host ->
                    java.util.concurrent.Callable {
                        host to (0 until samplesPerServer).mapNotNull { queryOnce(host) }
                    }
                }
                val timeout = (timeoutMs.toLong() * samplesPerServer + 1_000L)
                    .coerceAtLeast(timeoutMs.toLong())
                val futures = pool.invokeAll(
                    tasks,
                    timeout,
                    java.util.concurrent.TimeUnit.MILLISECONDS
                )

                futures.mapNotNull { future ->
                    val (host, samples) = try {
                        future.get()
                    } catch (_: Exception) {
                        return@mapNotNull null
                    }
                    if (samples.isEmpty()) return@mapNotNull null

                    val rtts = samples.map { it.rttMs }.sorted()
                    val medianRtt = rtts[rtts.size / 2]
                    val cap = maxOf(180L, (medianRtt * 1.8).toLong())
                    val clean = samples.filter { it.rttMs <= cap }.ifEmpty { samples }

                    val offsets = clean.map { it.offsetMs }.sorted()
                    val medianOffset = offsets[offsets.size / 2]
                    val spread = offsets.last() - offsets.first()
                    val bestRtt = clean.minOf { it.rttMs }
                    val jitter = jitterMs(clean.map { it.offsetMs.toDouble() })
                    val score = (bestRtt * 1.2) + (spread * 0.9) + (jitter * 1.5)

                    ServerReport(host, medianOffset, bestRtt, spread, jitter, score)
                }.sortedBy { it.score }
            } finally {
                pool.shutdownNow()
            }

            if (reports.isNotEmpty()) {
                val quorumTarget = minOf(3, servers.size)
                val quorumSlice = reports.take(quorumTarget)
                val quorumOffsets = quorumSlice.map { it.medianOffsetMs }.sorted()
                val quorumOffset = quorumOffsets[quorumOffsets.size / 2]
                val quorumSpread = if (quorumOffsets.size > 1) {
                    quorumOffsets.last() - quorumOffsets.first()
                } else {
                    0L
                }
                val winner = reports.first()
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowWall = System.currentTimeMillis()
                val combinedSpread = maxOf(winner.spreadMs, quorumSpread)
                val valid = NtpQualityPolicy.isAcceptable(
                    quorumCount = quorumSlice.size,
                    quorumTarget = quorumTarget,
                    spreadMs = combinedSpread,
                    bestRttMs = winner.bestRttMs
                )

                val state = if (valid) {
                    LockedClockState(
                        bestServer = winner.server,
                        lockedWallEpochMs = nowWall,
                        lockedOffsetMs = quorumOffset,
                        lockedAtElapsedMs = nowElapsed,
                        rttMs = winner.bestRttMs,
                        spreadMs = combinedSpread,
                        jitterMs = winner.jitterMs
                    )
                } else {
                    null
                }
                val candidate = NtpProbeResult(
                    valid = valid,
                    quorumCount = quorumSlice.size,
                    quorumTarget = quorumTarget,
                    offsetMs = quorumOffset,
                    rttMs = winner.bestRttMs,
                    spreadMs = combinedSpread,
                    jitterMs = winner.jitterMs,
                    bestServer = winner.server,
                    probedAtElapsedMs = nowElapsed,
                    state = state
                )
                val currentBest = bestResult
                if (currentBest == null || scoreProbe(candidate) < scoreProbe(currentBest)) {
                    bestResult = candidate
                }
            }
        }

        val finalResult = bestResult ?: NtpProbeResult(
            valid = false,
            quorumCount = 0,
            quorumTarget = minOf(3, servers.size),
            offsetMs = 0L,
            rttMs = -1L,
            spreadMs = -1L,
            jitterMs = 0.0,
            bestServer = "NONE",
            probedAtElapsedMs = SystemClock.elapsedRealtime(),
            state = null
        )
        lastProbe = finalResult
        return finalResult
    }

    private fun scoreProbe(p: NtpProbeResult): Double {
        val invalidPenalty = if (p.valid) 0.0 else 10_000.0
        val quorumPenalty = (p.quorumTarget - p.quorumCount).coerceAtLeast(0) * 500.0
        return invalidPenalty + quorumPenalty + (p.rttMs.coerceAtLeast(0L) * 1.2) + (p.spreadMs.coerceAtLeast(0L) * 0.9) + (p.jitterMs * 1.5)
    }

    /**
     * Tahap 2 (Lock saat Launch): pakai hasil probe segar jika tersedia, atau probe + lock langsung.
     */
    fun lockFromProbeOrFresh(maxAgeMs: Long = 120_000L): NtpProbeResult {
        val nowElapsed = SystemClock.elapsedRealtime()
        val existing = lastProbe
        val freshState = existing?.state
        if (existing != null && freshState != null && (nowElapsed - existing.probedAtElapsedMs) <= maxAgeMs) {
            lockedState = freshState
            return existing
        }
        val fresh = probeBestCandidate(rounds = 2)
        // Clear any previous lock when a fresh probe fails quality validation.
        // A stale lock must never remain usable after a failed re-lock attempt.
        lockedState = fresh.state
        return fresh
    }

    fun findBestAndLock(): LockedClockState? = lockFromProbeOrFresh(maxAgeMs = 0L).state

    fun probeAgeMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long? {
        val p = lastProbe ?: return null
        return (nowElapsedMs - p.probedAtElapsedMs).coerceAtLeast(0L)
    }

    fun readinessBadge(staleAfterMs: Long = 60_000L): String {
        val lock = lockedState ?: return "NO-LOCK"
        val p = lastProbe
        if (p == null || !p.valid) return "WEAK"
        val age = probeAgeMs() ?: return "STALE"
        return if (age <= staleAfterMs) "SIAP" else "STALE (${age / 1000L}s)"
    }

    private fun jitterMs(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val diffs = values.zipWithNext { a, b -> abs(b - a) }
        val mean = diffs.average()
        return sqrt(diffs.map { (it - mean) * (it - mean) }.average())
    }

    private data class Sample(val offsetMs: Long, val rttMs: Long)

    private fun queryOnce(host: String): Sample? {
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val addr = InetAddress.getByName(host)
                val req = ByteArray(48).apply { this[0] = 0x1B }
                val t1Elapsed = SystemClock.elapsedRealtime()
                val t1Wall = System.currentTimeMillis()
                socket.send(DatagramPacket(req, req.size, addr, 123))

                val resp = DatagramPacket(ByteArray(48), 48)
                socket.receive(resp)
                val t4Elapsed = SystemClock.elapsedRealtime()

                val rtt = (t4Elapsed - t1Elapsed).coerceAtLeast(1L)
                val t4Wall = t1Wall + rtt
                val data = resp.data
                val stratum = data[1].toInt() and 0xFF
                if (stratum == 0 || stratum >= 16) return null

                val t2Server = readNtpMs(data, 32)
                val t3Server = readNtpMs(data, 40)
                if (t3Server <= 0L) return null
                val rx = if (t2Server > 0L) t2Server else t3Server

                val offset = ((rx - t1Wall) + (t3Server - t4Wall)) / 2L
                Sample(offset, rtt)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readNtpMs(buf: ByteArray, off: Int): Long {
        var sec = 0L
        var frac = 0L
        for (i in 0 until 4) sec = (sec shl 8) or (buf[off + i].toLong() and 0xFFL)
        for (i in 4 until 8) frac = (frac shl 8) or (buf[off + i].toLong() and 0xFFL)
        return ((sec * 1000L) + ((frac * 1000L) ushr 32)) - 2_208_988_800_000L
    }
}
