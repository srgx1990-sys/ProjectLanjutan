package com.timesync.engine

import android.graphics.PointF
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

/** Strict parser: accepts HH:mm:ss or HH:mm:ss.SSS and rejects invalid input. */
object ScheduleTimeParser {
    private val formatter: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .appendPattern("HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 3, 3, true)
            .optionalEnd()
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

    fun parse(value: String): LocalTime = LocalTime.parse(value.trim(), formatter)
}

enum class SessionMode {
    NONE,
    SCHEDULED_WAR,
    CONTINUOUS_SPAM
}

enum class ChainOutcome {
    IDLE,
    RUNNING,
    SPAMMING,
    TEMBUS,
    COMPLETED_MAX,
    STOPPED
}

enum class ChainPhase {
    IDLE, ARMED, T1_DISP, JEDA, T2_BURST, TEMBUS, STOP, DONE
}

object TimingBounds {
    const val MIN_DELAY_MS = 0L
    const val MAX_DELAY_MS = 7000L
    const val MIN_INTERVAL_MS = 10L
    const val MAX_INTERVAL_MS = 5000L
    const val DEFAULT_MAX_ORDERS = 30
    const val MAX_ORDERS = 70
    const val MIN_T1_CORRECTION_MS = -1000L
    const val MAX_T1_CORRECTION_MS = 1000L

    const val OS_SAFE_TAP_STEP_MS = 5L
    const val OS_MAX_TAP_DURATION_MS = 60L
    const val OS_SAFE_INTERVAL_STEP_MS = 10L
    const val OS_MAX_INTERVAL_MS = 250L
    fun clampCorrectionMs(value: Long): Long = value.coerceIn(MIN_T1_CORRECTION_MS, MAX_T1_CORRECTION_MS)

    fun clampDelayMs(value: Long): Long = value.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
    fun clampIntervalMs(value: Long): Long = value.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    fun clampOrders(value: Int): Int = value.coerceIn(1, MAX_ORDERS)

    fun extremeSlipLimitMs(intervalMs: Long): Long = maxOf(220L, clampIntervalMs(intervalMs) * 2L)
    fun shouldDispatchT2Slip(slipMs: Long, intervalMs: Long): Boolean = slipMs <= extremeSlipLimitMs(intervalMs)
}

data class ScreenCoordinates(val x: Float, val y: Float)

data class NormalizedPoint(
    val xRatio: Float,
    val yRatio: Float
) {
    /** Pure coordinate conversion used by tests and non-Android calculations. */
    fun toScreenCoordinates(
        widthPx: Int,
        heightPx: Int,
        offsetX: Float = 0f,
        offsetY: Float = 0f
    ): ScreenCoordinates {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        val x = (xRatio.coerceIn(0f, 1f) * safeW + offsetX).coerceIn(0f, (safeW - 1).toFloat())
        val y = (yRatio.coerceIn(0f, 1f) * safeH + offsetY).coerceIn(0f, (safeH - 1).toFloat())
        return ScreenCoordinates(x, y)
    }

    fun toScreenPoint(widthPx: Int, heightPx: Int, offsetX: Float = 0f, offsetY: Float = 0f): PointF {
        val point = toScreenCoordinates(widthPx, heightPx, offsetX, offsetY)
        return PointF(point.x, point.y)
    }

    fun toScreenCoordinatesExact(widthPx: Int, heightPx: Int): ScreenCoordinates {
        val safeW = widthPx.coerceAtLeast(1).toFloat()
        val safeH = heightPx.coerceAtLeast(1).toFloat()
        return ScreenCoordinates(
            (xRatio.coerceIn(0f, 1f) * safeW).coerceIn(0f, safeW - 1f),
            (yRatio.coerceIn(0f, 1f) * safeH).coerceIn(0f, safeH - 1f)
        )
    }

    fun toScreenPointExact(widthPx: Int, heightPx: Int): PointF {
        val point = toScreenCoordinatesExact(widthPx, heightPx)
        return PointF(point.x, point.y)
    }

    companion object {
        fun fromScreenPoint(px: Float, py: Float, widthPx: Int, heightPx: Int): NormalizedPoint {
            val safeW = widthPx.coerceAtLeast(1).toFloat()
            val safeH = heightPx.coerceAtLeast(1).toFloat()
            return NormalizedPoint(
                xRatio = (px / safeW).coerceIn(0f, 1f),
                yRatio = (py / safeH).coerceIn(0f, 1f)
            )
        }
    }
}

data class LockedClockState(
    val bestServer: String,
    val lockedWallEpochMs: Long,
    val lockedOffsetMs: Long,
    val lockedAtElapsedMs: Long,
    val rttMs: Long,
    val spreadMs: Long,
    val jitterMs: Double,
    val quorumHosts: String = bestServer,
    val probeDurationMs: Long = 0L
) {
    fun syncedEpochNow(nowElapsedMs: Long): Long =
        lockedWallEpochMs + lockedOffsetMs + (nowElapsedMs - lockedAtElapsedMs)

    /** Maps an NTP-locked wall-clock target onto the same elapsed-realtime axis. */
    fun elapsedDeadlineMs(targetEpochMs: Long, correctionMs: Long = 0L): Long {
        val correctedTarget = targetEpochMs + TimingBounds.clampCorrectionMs(correctionMs)
        val lockedEpoch = lockedWallEpochMs + lockedOffsetMs
        return lockedAtElapsedMs + (correctedTarget - lockedEpoch)
    }

    fun startDelayMs(
        targetEpochMs: Long,
        nowElapsedMs: Long,
        userCorrectionMs: Long = 0L,
    ): Long {
        val correction = TimingBounds.clampCorrectionMs(userCorrectionMs)
        val correctedTarget = targetEpochMs + correction
        return (correctedTarget - syncedEpochNow(nowElapsedMs)).coerceAtLeast(0L)
    }
}

data class ServerReport(
    val server: String,
    val medianOffsetMs: Long,
    val bestRttMs: Long,
    val spreadMs: Long,
    val jitterMs: Double,
    val score: Double
)

data class OrderSequenceConfig(
    val maxOrders: Int = TimingBounds.DEFAULT_MAX_ORDERS,
    val intervalMs: Long = 115L,
    val t1CorrectionMs: Long = 0L,
    val t1ToT2DelayMs: Long = 0L,
    val tapDurationMs: Long = 15L,
    val dropLateTickThresholdMs: Long = 35L,
    val stopWhenReachedMax: Boolean = true,
    val autoDetectOsLimits: Boolean = true
)

data class SequenceTelemetry(
    val statusLabel: String,
    val mode: SessionMode,
    val outcome: ChainOutcome,
    val t1Dispatched: Int,
    val t1Completed: Int,
    val t1Cancelled: Int,
    val t2Dispatched: Int,
    val t2Completed: Int,
    val t2Cancelled: Int,
    val droppedTicks: Int,
    val intervalMs: Long,
    val tapDurationMs: Long,
    val lastErrorFeedback: String? = null,
    val isRunning: Boolean,
    val phase: ChainPhase = ChainPhase.IDLE,
    val t2Slot: Int = -1
)
