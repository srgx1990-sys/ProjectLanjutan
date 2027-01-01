package com.timesync.engine

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalTime
import java.time.format.DateTimeParseException

class TimesyncEngineTest {

    @Test
    fun clockLock_sweep_0_to_2000ms_exact_delta() {
        val lock = LockedClockState(
            bestServer = "time.google.com",
            lockedWallEpochMs = 1_797_650_000_000L,
            lockedOffsetMs = -120L,
            lockedAtElapsedMs = 50_000_000L,
            rttMs = 18L,
            spreadMs = 4L,
            jitterMs = 1.1
        )
        val target = lock.syncedEpochNow(50_000_000L) + 2000L
        val sweep = listOf(0L, 100L, 250L, 500L, 750L, 1000L, 1500L, 2000L)

        for (delay in sweep) {
            val t1Delay = lock.startDelayMs(target, 50_000_000L, userCorrectionMs = 0L)
            val clampedDelay = TimingBounds.clampDelayMs(delay)
            assertEquals(2000L, t1Delay)
            assertEquals(delay, clampedDelay)
        }
    }

    @Test
    fun correction_shifts_ntp_locked_target_in_requested_direction() {
        val lock = LockedClockState(
            bestServer = "time.google.com",
            lockedWallEpochMs = 1_797_650_000_000L,
            lockedOffsetMs = 120L,
            lockedAtElapsedMs = 50_000_000L,
            rttMs = 18L,
            spreadMs = 4L,
            jitterMs = 1.1
        )
        val nowElapsed = 50_000_000L
        val target = lock.syncedEpochNow(nowElapsed) + 5000L

        assertEquals(5000L, lock.startDelayMs(target, nowElapsed, 0L))
        assertEquals(5250L, lock.startDelayMs(target, nowElapsed, 250L))
        assertEquals(4750L, lock.startDelayMs(target, nowElapsed, -250L))
    }

    @Test
    fun t1_and_t2_deadlines_share_one_ntp_locked_elapsed_clock() {
        val lock = LockedClockState(
            bestServer = "time.google.com",
            lockedWallEpochMs = 1_800_000_000_000L,
            lockedOffsetMs = 125L,
            lockedAtElapsedMs = 900_000L,
            rttMs = 12L,
            spreadMs = 2L,
            jitterMs = 0.5
        )
        val ntpTarget = lock.lockedWallEpochMs + lock.lockedOffsetMs + 10_000L
        val t1 = lock.elapsedDeadlineMs(ntpTarget, 250L)
        val t2Start = t1 + 400L
        val interval = 115L

        assertEquals(910_250L, t1)
        assertEquals(910_650L, t2Start)
        assertEquals(910_650L, t2Start + 0L * interval)
        assertEquals(910_765L, t2Start + 1L * interval)
        assertEquals(918_585L, t2Start + 69L * interval)
    }

    @Test
    fun bounds_clamp_out_of_range_values() {
        assertEquals(0L, TimingBounds.clampDelayMs(-500L))
        assertEquals(5000L, TimingBounds.clampDelayMs(5000L))
        assertEquals(10L, TimingBounds.clampIntervalMs(1L))
        assertEquals(5000L, TimingBounds.clampIntervalMs(99999L))
        assertEquals(70, TimingBounds.clampOrders(99))
        assertEquals(30, TimingBounds.DEFAULT_MAX_ORDERS)
        assertEquals(-1000L, TimingBounds.clampCorrectionMs(-5000L))
        assertEquals(1000L, TimingBounds.clampCorrectionMs(5000L))
        assertEquals(-250L, TimingBounds.clampCorrectionMs(-250L))
    }

    @Test
    fun normalizedPoint_converts_across_resolutions() {
        val norm = NormalizedPoint.fromScreenPoint(540f, 1200f, 1080, 2400)
        val p1 = norm.toScreenCoordinates(1080, 2400)
        val p2 = norm.toScreenCoordinates(1440, 3200)
        assertEquals(540f, p1.x, 0.5f)
        assertEquals(1200f, p1.y, 0.5f)
        assertEquals(720f, p2.x, 0.5f)
        assertEquals(1600f, p2.y, 0.5f)
    }

    @Test
    fun exactCenter_conversion_matches_marker_center_without_drift() {
        val width = 1220
        val height = 2712
        val markerSize = 216 // 72dp at 3.0x density
        val left = 496f
        val top = 1900f
        val centerX = left + markerSize / 2f
        val centerY = top + markerSize / 2f

        val norm = NormalizedPoint.fromScreenPoint(centerX, centerY, width, height)
        val exact = norm.toScreenCoordinatesExact(width, height)

        assertEquals(centerX, exact.x, 1.0f)
        assertEquals(centerY, exact.y, 1.0f)
    }
    @Test
    fun scheduleTimeParser_acceptsSupportedFormats() {
        assertEquals(LocalTime.of(18, 0, 5), ScheduleTimeParser.parse("18:00:05"))
        assertEquals(
            LocalTime.of(18, 0, 5, 123_000_000),
            ScheduleTimeParser.parse("18:00:05.123")
        )
    }

    @Test
    fun scheduleTimeParser_rejectsMalformedOrOutOfRangeValues() {
        val invalid = listOf("25:00:00", "18:61:00", "18:00", "18:00:05.12", "18:00:05abc")
        invalid.forEach { value ->
            try {
                ScheduleTimeParser.parse(value)
                throw AssertionError("Expected invalid schedule time: $value")
            } catch (_: DateTimeParseException) {
                // Invalid schedule values must never become an implicit near-future target.
            }
        }
    }

    @Test
    fun ntpQualityPolicy_rejectsWeakOrIncompleteQuorum() {
        assertEquals(true, NtpQualityPolicy.isAcceptable(3, 3, 250L, 250L))
        assertEquals(false, NtpQualityPolicy.isAcceptable(2, 3, 10L, 20L))
        assertEquals(false, NtpQualityPolicy.isAcceptable(3, 3, 251L, 20L))
        assertEquals(false, NtpQualityPolicy.isAcceptable(3, 3, 20L, 251L))
        assertEquals(false, NtpQualityPolicy.isAcceptable(0, 0, 0L, 0L))
    }

    @Test
    fun negative_correction_minus_150ms_moves_t1_earlier_once() {
        val lock = LockedClockState("time.cloudflare.com", 1_800_000_000_000L, 0L, 900_000L, 12L, 2L, 0.5)
        val target = lock.lockedWallEpochMs + 10_000L
        assertEquals(909_850L, lock.elapsedDeadlineMs(target, -150L))
        assertEquals(910_000L, lock.elapsedDeadlineMs(target, 0L))
    }

    @Test
    fun t2_slip_tolerance_dispatches_light_and_moderate_slips() {
        val interval = 100L
        listOf(30L, 55L, 110L, 220L).forEach { slip ->
            assertEquals(true, TimingBounds.shouldDispatchT2Slip(slip, interval))
        }
        assertEquals(false, TimingBounds.shouldDispatchT2Slip(221L, interval))
    }

    @Test
    fun ntp_offset_spike_requires_resample_and_outlier_is_rejected() {
        assertEquals(true, NtpQualityPolicy.isOffsetJump(40L, 700L))
        assertEquals(false, NtpQualityPolicy.isOffsetJump(40L, 500L))
        assertEquals(listOf(100L, 101L, 99L), NtpQualityPolicy.filterOffsetOutliers(listOf(100L, 101L, 99L, 900L)))
    }

    @Test
    fun partial_ntp_host_timeout_cannot_form_three_host_quorum() {
        assertEquals(false, NtpQualityPolicy.isAcceptable(2, 3, 12L, 25L))
    }

}
