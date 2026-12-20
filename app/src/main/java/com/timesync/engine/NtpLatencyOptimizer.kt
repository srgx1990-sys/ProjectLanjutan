package com.timesync.engine

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.abs
import kotlin.math.sqrt

class NtpLatencyOptimizer(
    private val servers: List<String> = listOf(
        "time.google.com",
        "time.cloudflare.com",
        "id.pool.ntp.org",
        "time.nist.gov"
    ),
    private val samplesPerServer: Int = 5,
    private val timeoutMs: Int = 900
) {
    @Volatile
    private var lockedState: LockedClockState? = null

    fun currentLock(): LockedClockState? = lockedState

    fun clearLock() {
        lockedState = null
    }

    /**
     * Audit Fix: Rumus NTP offset menggunakan (t2 - t1 + t3 - t4) / 2 yang benar-benar simetris,
     * bukan sekadar (serverMs + rtt/2) - (t1Wall + rtt/2) yang saling meniadakan.
     */
    fun findBestAndLock(): LockedClockState? {
        val reports = servers.mapNotNull { host ->
            val samples = (0 until samplesPerServer).mapNotNull { queryOnce(host) }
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

        if (reports.isEmpty()) return null

        val quorum = reports.take(3).map { it.medianOffsetMs }.sorted()
        val quorumOffset = quorum[quorum.size / 2]
        val winner = reports.first()
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()

        val state = LockedClockState(
            bestServer = winner.server,
            lockedWallEpochMs = nowWall,
            lockedOffsetMs = quorumOffset,
            lockedAtElapsedMs = nowElapsed,
            rttMs = winner.bestRttMs,
            spreadMs = winner.spreadMs,
            jitterMs = winner.jitterMs
        )
        lockedState = state
        return state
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

                // Standard NTP offset formula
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
