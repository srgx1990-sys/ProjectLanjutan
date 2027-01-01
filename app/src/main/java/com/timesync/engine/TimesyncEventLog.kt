package com.timesync.engine

import android.os.SystemClock
import java.util.ArrayDeque
import kotlin.math.ceil
import kotlin.math.abs

data class T1ForensicEvent(
    val targetEpoch: Long,
    val correctionMs: Long,
    val scheduledElapsed: Long,
    val dispatchElapsed: Long,
    val doneElapsed: Long,
    val deltaMs: Long
)

data class T2SlotForensicRecord(
    val slot: Int,
    val order: Int = slot + 1,
    val anchorElapsed: Long,
    val expectedElapsed: Long,
    val dispatchElapsed: Long? = null,
    val completeElapsed: Long? = null,
    val dispatchToCompleteMs: Long? = null,
    val gapFromPrevDispatchMs: Long? = null,
    val driftMs: Long? = null,
    val leaseState: String = "UNAVAILABLE",
    val reason: String = "NOT_REACHED",
    val exceptionOrBinderCode: String = "UNAVAILABLE"
)

/**
 * Bounded event log plus structured, per-session forensic records.
 * Capacity is deliberately large enough for the complete 70-slot report and lifecycle events.
 */
class TimesyncEventLog(private val capacity: Int = 4096) {
    private val entries = ArrayDeque<String>(capacity.coerceAtLeast(256))
    private val metadata = linkedMapOf<String, String>()
    private val t1Events = mutableListOf<T1ForensicEvent>()
    private val t2Slots = linkedMapOf<Int, T2SlotForensicRecord>()
    private var expectedSlotCount = TimingBounds.MAX_ORDERS
    private var overflowCount = 0
    private var tembusOverwriteBlockedCount = 0
    private var stopReason = "UNAVAILABLE"
    private var pendingQueueCancelledCount = 0
    private var uiCoalescedCount = 0

    @Synchronized
    fun record(tag: String, message: String) {
        if (entries.size >= capacity.coerceAtLeast(256)) {
            entries.removeFirst()
            overflowCount++
        }
        entries.addLast("${SystemClock.elapsedRealtime()} [$tag] $message")
    }

    @Synchronized
    fun beginForensicSession(values: Map<String, String>, slotCount: Int = TimingBounds.MAX_ORDERS) {
        metadata.clear()
        metadata.putAll(values)
        t1Events.clear()
        t2Slots.clear()
        expectedSlotCount = slotCount.coerceIn(1, TimingBounds.MAX_ORDERS)
        overflowCount = 0
        tembusOverwriteBlockedCount = 0
        stopReason = "UNAVAILABLE"
        pendingQueueCancelledCount = 0
        uiCoalescedCount = 0
        repeat(expectedSlotCount) { slot ->
            t2Slots[slot] = T2SlotForensicRecord(
                slot = slot,
                anchorElapsed = 0L,
                expectedElapsed = 0L
            )
        }
        record("FORENSIC_BEGIN", "slots=$expectedSlotCount metadata=${metadata.size}")
    }

    @Synchronized
    fun updateMetadata(key: String, value: String) {
        metadata[key] = value
    }

    @Synchronized
    fun initializeT2Slots(anchorElapsed: Long, intervalMs: Long) {
        repeat(expectedSlotCount) { slot ->
            t2Slots[slot] = T2SlotForensicRecord(
                slot = slot,
                anchorElapsed = anchorElapsed,
                expectedElapsed = anchorElapsed + slot.toLong() * intervalMs,
                reason = "NOT_REACHED"
            )
        }
    }

    @Synchronized
    fun recordT1Event(event: T1ForensicEvent) {
        t1Events.add(event)
    }

    @Synchronized
    fun recordT2Slot(record: T2SlotForensicRecord) {
        if (record.slot in 0 until expectedSlotCount) t2Slots[record.slot] = record
    }

    @Synchronized
    fun updateT2Slot(slot: Int, transform: (T2SlotForensicRecord) -> T2SlotForensicRecord) {
        val current = t2Slots[slot] ?: return
        t2Slots[slot] = transform(current)
    }

    @Synchronized
    fun finalizePendingSlots(reason: String) {
        t2Slots.keys.toList().forEach { slot ->
            val current = t2Slots[slot] ?: return@forEach
            if (current.reason == "PENDING") {
                t2Slots[slot] = current.copy(
                    leaseState = "NOT_EXPOSED",
                    reason = "FAIL",
                    exceptionOrBinderCode = reason
                )
            }
        }
    }

    @Synchronized
    fun recordIntegrity(tembusOverwriteBlocked: Boolean = false, stop: String? = null, cancelled: Int? = null) {
        if (tembusOverwriteBlocked) tembusOverwriteBlockedCount++
        if (stop != null) stopReason = stop
        if (cancelled != null) pendingQueueCancelledCount = cancelled
    }

    @Synchronized
    fun recordUiCoalesced(count: Int = 1) {
        uiCoalescedCount += count.coerceAtLeast(0)
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun formatReport(header: String = "Timesync Flight Recorder"): String {
        val slots = (0 until expectedSlotCount).mapNotNull { t2Slots[it] }
        val drifts = slots.mapNotNull { it.driftMs }.map(::abs).sorted()
        val gaps = slots.mapNotNull { it.gapFromPrevDispatchMs }
        val ok = slots.count { it.reason == "OK" }
        val skip = slots.count { it.reason == "SKIP" }
        val fail = slots.count { it.reason == "FAIL" }
        val pending = slots.count { it.reason == "PENDING" }
        val mismatch = slots.count { it.dispatchElapsed != null && it.completeElapsed == null && it.reason != "FAIL" }
        val notReached = slots.count { it.reason == "NOT_REACHED" }
        val skipStreak = longestSkipStreak(slots)
        val verdict = when {
            fail > 0 -> "FAIL_PRESENT"
            skip > 0 -> "DEGRADED"
            notReached > 0 -> "INCOMPLETE_OR_EARLY_TERMINAL"
            else -> "COMPLETE"
        }
        return buildString {
            appendLine(header)
            appendLine("FORMAT=TIMESYNC_FORENSIC_V1")
            appendLine("[METADATA]")
            metadata.forEach { (key, value) -> appendLine("$key=$value") }
            appendLine("[T1_EVENTS]")
            appendLine("target_epoch,corr_ms,sched_elapsed,disp_elapsed,done_elapsed,delta_ms")
            if (t1Events.isEmpty()) appendLine("NONE")
            t1Events.forEach {
                appendLine("${it.targetEpoch},${it.correctionMs},${it.scheduledElapsed},${it.dispatchElapsed},${it.doneElapsed},${it.deltaMs}")
            }
            appendLine("[T2_SLOTS]")
            appendLine("slot,order,anchor_elapsed,expected_elapsed,dispatch_elapsed,complete_elapsed,dispatch_to_complete_ms,gap_from_prev_dispatch_ms,drift_ms,lease_state,reason,exception_or_binder_code")
            slots.forEach { r ->
                appendLine(listOf(
                    r.slot, r.order, r.anchorElapsed, r.expectedElapsed,
                    r.dispatchElapsed?.toString() ?: "UNAVAILABLE",
                    r.completeElapsed?.toString() ?: "UNAVAILABLE",
                    r.dispatchToCompleteMs?.toString() ?: "UNAVAILABLE",
                    r.gapFromPrevDispatchMs?.toString() ?: "UNAVAILABLE",
                    r.driftMs?.toString() ?: "UNAVAILABLE",
                    r.leaseState, r.reason, r.exceptionOrBinderCode
                ).joinToString(","))
            }
            appendLine("[STATS]")
            appendLine("ok_count=$ok")
            appendLine("skip_count=$skip")
            appendLine("fail_count=$fail")
            appendLine("pending_count=$pending")
            appendLine("mismatch_count=$mismatch")
            appendLine("not_reached_count=$notReached")
            appendLine("ui_coalesced_count=$uiCoalescedCount")
            appendLine("p95_abs_drift_ms=${percentile(drifts, 0.95)}")
            appendLine("p99_abs_drift_ms=${percentile(drifts, 0.99)}")
            appendLine("max_abs_drift_ms=${drifts.maxOrNull() ?: "UNAVAILABLE"}")
            appendLine("max_gap_ms=${gaps.maxOrNull() ?: "UNAVAILABLE"}")
            appendLine("min_gap_ms=${gaps.minOrNull() ?: "UNAVAILABLE"}")
            appendLine("longest_skip_streak=$skipStreak")
            appendLine("verdict=$verdict")
            appendLine("tuning_suggestion=${if (skip + fail > 0) "Review dispatch/OS limits; interval is immutable within session." else "No slot-level adjustment indicated."}")
            appendLine("[INTEGRITY]")
            appendLine("tembus_preserved=${metadata["tembus_preserved"] ?: "UNAVAILABLE"}")
            appendLine("tembus_overwrite_blocked_count=$tembusOverwriteBlockedCount")
            appendLine("stop_reason=$stopReason")
            appendLine("pending_queue_cancelled_count=$pendingQueueCancelledCount")
            appendLine("buffer_capacity=${capacity.coerceAtLeast(256)}")
            appendLine("buffer_overflow_count=$overflowCount")
            appendLine("[EVENTS]")
            entries.forEach { appendLine(it) }
        }.trimEnd()
    }

    private fun percentile(sorted: List<Long>, p: Double): String {
        if (sorted.isEmpty()) return "UNAVAILABLE"
        val index = (ceil(sorted.size * p).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index].toString()
    }

    private fun longestSkipStreak(slots: List<T2SlotForensicRecord>): Int {
        var best = 0
        var current = 0
        slots.forEach {
            if (it.reason == "SKIP") {
                current++
                best = maxOf(best, current)
            } else current = 0
        }
        return best
    }
}
