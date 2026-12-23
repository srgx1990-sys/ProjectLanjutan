package com.timesync.engine

import android.graphics.PointF
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

/**
 * Strict parser for schedule input. Rejects invalid values instead of silently
 * substituting a near-future execution time.
 */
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
    DRY_RUN_TEST,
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

object TimingBounds {
    const val MIN_DELAY_MS = 0L
    const val MAX_DELAY_MS = 2000L
    const val MIN_INTERVAL_MS = 10L
    const val MAX_INTERVAL_MS = 5000L
    const val MAX_ORDERS = 30

    const val OS_SAFE_TAP_STEP_MS = 5L
    const val OS_MAX_TAP_DURATION_MS = 60L
    const val OS_SAFE_INTERVAL_STEP_MS = 10L
    const val OS_MAX_INTERVAL_MS = 250L
    const val MIN_LEARNED_BIAS_MS = -500L
    const val MAX_LEARNED_BIAS_MS = 500L

    fun clampLearnedBiasMs(value: Long): Long = value.coerceIn(MIN_LEARNED_BIAS_MS, MAX_LEARNED_BIAS_MS)

    fun clampDelayMs(value: Long): Long = value.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
    fun clampIntervalMs(value: Long): Long = value.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    fun clampOrders(value: Int): Int = value.coerceIn(1, MAX_ORDERS)
}

data class ScreenCoordinates(val x: Float, val y: Float)

data class NormalizedPoint(
    val xRatio: Float,
    val yRatio: Float
) {
    fun toScreenCoordinates(widthPx: Int, heightPx: Int): ScreenCoordinates {
        val safeW = widthPx.coerceAtLeast(1).toFloat()
        val safeH = heightPx.coerceAtLeast(1).toFloat()
        return ScreenCoordinates(
            x = (xRatio.coerceIn(0f, 1f) * safeW).coerceIn(0f, safeW - 1f),
            y = (yRatio.coerceIn(0f, 1f) * safeH).coerceIn(0f, safeH - 1f)
        )
    }

    fun toScreenPoint(widthPx: Int, heightPx: Int, offsetX: Float = 0f, offsetY: Float = 0f): PointF {
        val base = toScreenCoordinates(widthPx, heightPx)
        return PointF(
            (base.x + offsetX).coerceIn(0f, (widthPx.coerceAtLeast(1) - 1).toFloat()),
            (base.y + offsetY).coerceIn(0f, (heightPx.coerceAtLeast(1) - 1).toFloat())
        )
    }

    fun toScreenPointExact(widthPx: Int, heightPx: Int): PointF {
        val point = toScreenCoordinates(widthPx, heightPx)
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
    val jitterMs: Double
) {
    fun syncedEpochNow(nowElapsedMs: Long): Long =
        lockedWallEpochMs + lockedOffsetMs + (nowElapsedMs - lockedAtElapsedMs)

    fun startDelayMs(
        targetEpochMs: Long,
        nowElapsedMs: Long,
        userCorrectionMs: Long = 0L,
        learnedBiasMs: Long = 0L
    ): Long {
        val corr = TimingBounds.clampDelayMs(userCorrectionMs)
        val bias = TimingBounds.clampLearnedBiasMs(learnedBiasMs)
        val effectiveTarget = targetEpochMs - corr - bias
        return (effectiveTarget - syncedEpochNow(nowElapsedMs)).coerceAtLeast(0L)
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
    val maxOrders: Int = TimingBounds.MAX_ORDERS,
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
    val isRunning: Boolean
)
