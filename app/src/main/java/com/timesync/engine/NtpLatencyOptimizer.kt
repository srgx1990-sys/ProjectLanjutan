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
        quorumCount: Int, quorumTarget: Int, spreadMs: Long, bestRttMs: Long
    ): Boolean = quorumTarget > 0 && quorumCount >= quorumTarget &&
        spreadMs in 0L..250L && bestRttMs in 0L..250L

    fun isOffsetJump(previousMs: Long?, currentMs: Long, thresholdMs: Long = 500L): Boolean =
        previousMs != null && abs(currentMs - previousMs) > thresholdMs

    fun filterOffsetOutliers(offsets: List<Long>, minimumDeviationMs: Long = 150L): List<Long> {
        if (offsets.size < 3) return offsets
        val sorted = offsets.sorted()
        val median = sorted[sorted.size / 2]
        val deviations = offsets.map { abs(it - median) }.sorted()
        val mad = deviations[deviations.size / 2]
        val limit = maxOf(minimumDeviationMs, mad * 3L)
        return offsets.filter { abs(it - median) <= limit }
    }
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
    val state: LockedClockState?,
    val probeMs: Long = 0L,
    val quorumHosts: List<String> = emptyList(),
    val needsResample: Boolean = false,
    val reason: String = ""
) {
    fun toOneLineSummary(): String {
        val status = if (valid) "NTP valid" else if (needsResample) "NEEDS_RESAMPLE" else "NTP weak/fail"
        return String.format(
            Locale.US,
            "%s • Off:%+dms • RTT:%dms • Q:%d/%d • Sp:%dms • Probe:%dms",
            status, offsetMs, rttMs, quorumCount, quorumTarget, spreadMs, probeMs
        )
    }
}

class NtpLatencyOptimizer(
    private val servers: List<String> = listOf(
        "time.cloudflare.com",
        "id.pool.ntp.org",
        "asia.pool.ntp.org",
        "time.google.com",
        "time.nist.gov"
    ),
    private val samplesPerServer: Int = 3,
    private val timeoutMs: Int = 380
) {
    @Volatile
    private var lockedState: LockedClockState? = null

    @Volatile
    private var lastProbe: NtpProbeResult? = null

    fun currentLock(): LockedClockState? = if (lastProbe?.needsResample == true) null else lockedState

    fun currentProbe(): NtpProbeResult? = lastProbe

    /** Mark the current clock source as diagnostic-only until a fresh NTP probe succeeds. */
    @Synchronized
    fun flagNeedsResample(reason: String) {
        val probe = lastProbe ?: return
        lastProbe = probe.copy(needsResample = true, reason = reason)
    }

    fun clearLock() {
        lockedState = null
    }

    /**
     * Tahap 1 (Probe): mencari kandidat terbaik berdasarkan quorum, RTT terendah, dan spread ketat.
     */
    fun probeBestCandidate(rounds: Int = 1): NtpProbeResult {
        val started = SystemClock.elapsedRealtime()
        val executor = java.util.concurrent.Executors.newFixedThreadPool((servers.size * samplesPerServer).coerceAtLeast(1))
        val completion = java.util.concurrent.ExecutorCompletionService<Pair<String, Sample?>>(executor)
        val futures = mutableListOf<java.util.concurrent.Future<Pair<String, Sample?>>>()
        try {
            servers.distinct().forEach { host -> repeat(samplesPerServer.coerceIn(1, 5)) {
                futures += completion.submit(java.util.concurrent.Callable<Pair<String, Sample?>> {
                    Pair(host, queryOnce(host))
                })
            } }
            val deadline = started + 750L
            val collected = mutableMapOf<String, MutableList<Sample>>()
            var remaining = futures.size
            while (remaining > 0) {
                val wait = deadline - SystemClock.elapsedRealtime()
                if (wait <= 0L) break
                val future = completion.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                remaining--
                try {
                    val (host, sample) = future.get()
                    if (sample != null) collected.getOrPut(host) { mutableListOf() }.add(sample)
                } catch (_: Exception) { }
                val readyHosts = collected.keys.toSet()
                if (readyHosts.size >= 3) {
                    val offsets = collected.values.map { values -> values.map { it.offsetMs }.sorted()[values.size / 2] }.sorted()
                    val bestRtt = collected.values.flatten().minOfOrNull { it.rttMs } ?: Long.MAX_VALUE
                    if (offsets.last() - offsets.first() <= 250L && bestRtt <= 250L) break
                }
            }
            futures.forEach { if (!it.isDone) it.cancel(true) }
            val reports = collected.mapNotNull { (host, samples) ->
                if (samples.isEmpty()) return@mapNotNull null
                val rtts = samples.map { it.rttMs }.sorted()
                val medianRtt = rtts[rtts.size / 2]
                val clean = samples.filter { it.rttMs <= maxOf(180L, (medianRtt * 1.8).toLong()) }.ifEmpty { samples }
                val offsets = clean.map { it.offsetMs }.sorted()
                val medianOffset = offsets[offsets.size / 2]
                val spread = offsets.last() - offsets.first()
                val bestRtt = clean.minOf { it.rttMs }
                val jitter = jitterMs(clean.map { it.offsetMs.toDouble() })
                ServerReport(host, medianOffset, bestRtt, spread, jitter, bestRtt * 1.2 + spread * 0.9 + jitter * 1.5)
            }.sortedBy { it.score }
            val allOffsets = reports.map { it.medianOffsetMs }.sorted()
            val preliminaryMedian = allOffsets.getOrNull(allOffsets.size / 2) ?: 0L
            val acceptedOffsets = NtpQualityPolicy.filterOffsetOutliers(reports.map { it.medianOffsetMs }).toSet()
            val cleanReports = reports.filter { it.medianOffsetMs in acceptedOffsets }
            val quorumOffsets = cleanReports.map { it.medianOffsetMs }.sorted()
            val offset = quorumOffsets.getOrNull(quorumOffsets.size / 2) ?: preliminaryMedian
            val spread = if (quorumOffsets.size > 1) quorumOffsets.last() - quorumOffsets.first() else 0L
            val winner = cleanReports.firstOrNull() ?: reports.firstOrNull()
            val bestRtt = winner?.bestRttMs ?: -1L
            val combinedSpread = maxOf(spread, winner?.spreadMs ?: 0L)
            val previous = lockedState?.lockedOffsetMs
            val jump = NtpQualityPolicy.isOffsetJump(previous, offset)
            val target = 3
            val valid = cleanReports.size >= target && !jump && NtpQualityPolicy.isAcceptable(cleanReports.size, target, combinedSpread, bestRtt)
            val nowElapsed = SystemClock.elapsedRealtime()
            val duration = nowElapsed - started
            val state = if (valid) LockedClockState(winner!!.server, System.currentTimeMillis(), offset, nowElapsed, bestRtt, combinedSpread, winner.jitterMs, cleanReports.joinToString(",") { it.server }, duration) else null
            val result = NtpProbeResult(valid, cleanReports.size, target, offset, bestRtt, combinedSpread, winner?.jitterMs ?: 0.0, winner?.server ?: "NONE", nowElapsed, state, duration, cleanReports.map { it.server }, jump || (reports.size >= 3 && cleanReports.size < 3), if (jump) "offset_jump" else if (valid) "fast_quorum" else "quorum_or_quality_rejected")
            lastProbe = result
            return result
        } catch (_: Exception) {
            val now = SystemClock.elapsedRealtime()
            return NtpProbeResult(false, 0, 3, 0L, -1L, -1L, 0.0, "NONE", now, null, now - started, emptyList(), false, "probe_exception").also { lastProbe = it }
        } finally {
            futures.forEach { if (!it.isDone) it.cancel(true) }
            executor.shutdownNow()
        }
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
        if (existing != null && !existing.needsResample && freshState != null && (nowElapsed - existing.probedAtElapsedMs) <= maxAgeMs) {
            lockedState = freshState
            return existing
        }
        val fresh = probeBestCandidate(rounds = 1)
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
        val lock = lockedState ?: return if (lastProbe?.needsResample == true) "NEEDS_RESAMPLE" else "NO-LOCK"
        val p = lastProbe
        if (p == null || !p.valid) return if (p?.needsResample == true) "NEEDS_RESAMPLE" else "WEAK"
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
