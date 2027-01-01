package com.timesync.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.HandlerThread
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Engine eksekusi terisolasi dengan `sessionToken` + `removeCallbacks` untuk setiap token.
 * Audit Fixes:
 * 1. Semua callback Handler yang terjadwal dibersihkan lewat `clearPendingRunnables()` saat stop/ganti mode.
 * 2. Tidak ada lagi `postDelayed` yatim yang membocorkan CPU atau mengganggu sesi berikutnya.
 * 3. `onFinished` memeriksa `token == sessionToken` agar hasil tap dari sesi lama tidak menimpa UI sesi baru.
 */
class OrderChainEngine(
    private val service: AccessibilityService,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    val eventLog: TimesyncEventLog = TimesyncEventLog()
) {
    private val schedulerThread = HandlerThread("Timesync-T2-Scheduler").apply { start() }
    private val schedulerHandler = Handler(schedulerThread.looper)
    private val t1InFlight = AtomicBoolean(false)
    private val t2InFlight = AtomicBoolean(false)

    private val t1Dispatched = AtomicInteger(0)
    private val t1Completed = AtomicInteger(0)
    private val t1Cancelled = AtomicInteger(0)
    private val t2Dispatched = AtomicInteger(0)
    private val t2Completed = AtomicInteger(0)
    private val t2Cancelled = AtomicInteger(0)
    private val droppedTicks = AtomicInteger(0)

    private val scheduledRunnables = mutableListOf<Runnable>()

    @Volatile private var sessionToken: Long = 0L
    @Volatile private var running: Boolean = false
    @Volatile private var activeMode: SessionMode = SessionMode.NONE
    @Volatile private var outcome: ChainOutcome = ChainOutcome.IDLE
    @Volatile private var phase: ChainPhase = ChainPhase.IDLE
    @Volatile private var currentT2Slot: Int = -1
    @Volatile private var t2BurstActive: Boolean = false
    @Volatile private var tembusCandidatePending: Boolean = false
    @Volatile private var tembusGeneration: Long = 0L
    @Volatile private var activeMaxOrders: Int = TimingBounds.MAX_ORDERS
    @Volatile private var activeIntervalMs: Long = 115L
    @Volatile private var activeTapDurationMs: Long = 15L
    @Volatile private var autoDetectOsLimits: Boolean = true
    @Volatile private var consecutiveOsRejects: Int = 0
    @Volatile private var lastErrorFeedback: String? = null
    private var t1TargetEpochMs: Long = 0L
    private var t1ScheduledElapsedMs: Long = 0L
    private var t1DispatchedElapsedMs: Long = 0L
    private var t1DoneElapsedMs: Long = 0L
    private var sessionCorrectionMs: Long = 0L
    private var sessionNtpOffsetMs: Long = 0L
    private var sessionQuorumHosts: String = ""
    private var sessionProbeMs: Long = 0L
    private var t2AnchorGapMs: Long? = null
    private var t2DriftSamples = mutableListOf<Long>()
    private var t2FirstAcceptedElapsedMs: Long? = null
    private var t2LastAcceptedElapsedMs: Long? = null
    private var skippedLate = 0
    private var skippedInFlight = 0
    private var previousT2DispatchElapsedMs: Long? = null
    private var osLimitFeedbackReceivedCount = 0
    private var osLimitFeedbackIgnoredCount = 0
    @Volatile private var listener: ((SequenceTelemetry) -> Unit)? = null
    fun setListener(cb: ((SequenceTelemetry) -> Unit)?) {
        listener = cb
    }

    fun currentMode(): SessionMode = activeMode
    fun isSessionRunning(): Boolean = running && activeMode == SessionMode.SCHEDULED_WAR
    fun isSpamRunning(): Boolean = running && activeMode == SessionMode.CONTINUOUS_SPAM
    fun isAnyModeRunning(): Boolean = running && activeMode != SessionMode.NONE

    fun updateIntervalMs(intervalMs: Long) {
        if (running) {
            eventLog.record("INTERVAL_IGNORED", "session interval locked; requested=${TimingBounds.clampIntervalMs(intervalMs)}ms effective=${activeIntervalMs}ms")
            return
        }
        activeIntervalMs = TimingBounds.clampIntervalMs(intervalMs)
        eventLog.record("INTERVAL", "set=${activeIntervalMs}ms")
    }

    private fun publishTelemetry(runningState: Boolean = running) {
        val callback = listener ?: return
        val value = snapshot(runningState)
        handler.post {
            if (listener === callback) callback(value)
        }
    }

    /** Call only when the owning AccessibilityService is being destroyed. */
    fun shutdown() {
        stop("SERVICE_DESTROYED")
        schedulerHandler.removeCallbacksAndMessages(null)
        schedulerThread.quitSafely()
    }

    private fun clearPendingRunnables(): Int {
        synchronized(scheduledRunnables) {
            val count = scheduledRunnables.size
            scheduledRunnables.forEach { schedulerHandler.removeCallbacks(it) }
            scheduledRunnables.clear()
            return count
        }
    }

    private fun postTracked(delayMs: Long, block: () -> Unit) {
        val r = object : Runnable {
            override fun run() {
                synchronized(scheduledRunnables) { scheduledRunnables.remove(this) }
                block()
            }
        }
        synchronized(scheduledRunnables) { scheduledRunnables.add(r) }
        schedulerHandler.postDelayed(r, delayMs.coerceAtLeast(0L))
    }

    /** Shared cancellation path for manual STOP and automatic terminal outcomes. */
    private fun cancelExecutionQueue() {
        sessionToken++
        tembusGeneration++
        tembusCandidatePending = false
        t2BurstActive = false
        val cancelled = clearPendingRunnables()
        eventLog.finalizePendingSlots("SESSION_TERMINATED_BEFORE_CALLBACK")
        eventLog.recordIntegrity(stop = if (outcome == ChainOutcome.TEMBUS) "TEMBUS" else "CANCELLED", cancelled = cancelled)
        running = false
        activeMode = SessionMode.NONE
    }

    fun stop(reason: String = "MANUAL_STOP") {
        if (!running && activeMode == SessionMode.NONE && outcome == ChainOutcome.STOPPED) return
        cancelExecutionQueue()
        outcome = ChainOutcome.STOPPED
        phase = ChainPhase.STOP
        eventLog.recordIntegrity(stop = reason)
        eventLog.record("STOP", "manual/finish; pending queue cancelled")
        publishTelemetry(runningState = false)
    }

    /** Explicit/manual success hook; automatic detection is gated by the active T2 burst. */
    fun markCheckoutSuccess() {
        if (outcome == ChainOutcome.TEMBUS) {
            eventLog.recordIntegrity(tembusOverwriteBlocked = true)
            return
        }
        if (!isT2BurstDetectionActive()) return
        completeTembus("manual_checkout_success", currentT2Slot)
    }

    fun isT2BurstDetectionActive(): Boolean =
        running && activeMode == SessionMode.SCHEDULED_WAR && t1Dispatched.get() > 0 &&
            t2BurstActive && currentT2Slot in 0 until TimingBounds.MAX_ORDERS && outcome != ChainOutcome.TEMBUS

    fun reportTembusCandidate(reason: String, graceMs: Long) {
        if (!isT2BurstDetectionActive() || tembusCandidatePending) return
        tembusCandidatePending = true
        val token = sessionToken
        val generation = ++tembusGeneration
        val slotAtDetection = currentT2Slot
        eventLog.record("T2_TEMBUS_CANDIDATE", "slot=$slotAtDetection reason=$reason grace=${graceMs.coerceAtLeast(0L)}ms")
        postTracked(graceMs.coerceAtLeast(0L)) {
            if (generation != tembusGeneration || token != sessionToken || !isT2BurstDetectionActive()) {
                tembusCandidatePending = false
                return@postTracked
            }
            completeTembus(reason, slotAtDetection)
        }
    }

    private fun completeTembus(reason: String, slot: Int) {
        if (outcome == ChainOutcome.TEMBUS) {
            eventLog.recordIntegrity(tembusOverwriteBlocked = true)
            return
        }
        // Flight Recorder must capture the detection before the terminal state is published.
        eventLog.record("T2_TEMBUS", "slot=$slot order=${(slot + 1).coerceIn(1, TimingBounds.MAX_ORDERS)} reason=$reason")
        eventLog.updateMetadata("tembus_preserved", "true")
        cancelExecutionQueue()
        outcome = ChainOutcome.TEMBUS
        phase = ChainPhase.TEMBUS
        eventLog.recordIntegrity(stop = "TEMBUS")
        publishTelemetry(runningState = false)
    }

    private fun resetCountersForNewSession(mode: SessionMode): Long {
        clearPendingRunnables()
        val token = ++sessionToken
        t1Dispatched.set(0); t1Completed.set(0); t1Cancelled.set(0)
        t2Dispatched.set(0); t2Completed.set(0); t2Cancelled.set(0)
        droppedTicks.set(0)
        t2DriftSamples.clear(); t2FirstAcceptedElapsedMs = null; t2LastAcceptedElapsedMs = null
        skippedLate = 0; skippedInFlight = 0
        previousT2DispatchElapsedMs = null
        osLimitFeedbackReceivedCount = 0; osLimitFeedbackIgnoredCount = 0
        t1TargetEpochMs = 0L; t1ScheduledElapsedMs = 0L; t1DispatchedElapsedMs = 0L; t1DoneElapsedMs = 0L
        t2AnchorGapMs = null
        consecutiveOsRejects = 0
        lastErrorFeedback = null
        currentT2Slot = -1
        t2BurstActive = false
        tembusCandidatePending = false
        tembusGeneration++
        phase = if (mode == SessionMode.SCHEDULED_WAR) ChainPhase.ARMED else ChainPhase.T2_BURST
        activeMode = mode
        running = true
        return token
    }

    /**
     * Mode Spam T2 tanpa batas sampai tombol Stop ditekan.
     */
    fun startContinuousSpamT2(
        t2PointProvider: () -> PointF,
        intervalMs: Long,
        tapDurationMs: Long = 15L,
        autoDetectOsLimits: Boolean = true
    ) {
        if (isAnyModeRunning() || t1InFlight.get() || t2InFlight.get()) {
            lastErrorFeedback = "Gesture sebelumnya masih diselesaikan; Spam baru ditolak."
            eventLog.record("SPAM_BLOCKED", "activeMode=$activeMode t1InFlight=${t1InFlight.get()} t2InFlight=${t2InFlight.get()}")
            publishTelemetry(runningState = false)
            return
        }
        val token = resetCountersForNewSession(SessionMode.CONTINUOUS_SPAM)
        activeIntervalMs = TimingBounds.clampIntervalMs(intervalMs)
        activeTapDurationMs = tapDurationMs.coerceAtLeast(1L)
        this.autoDetectOsLimits = autoDetectOsLimits
        outcome = ChainOutcome.SPAMMING

        eventLog.record("SPAM_START", "interval=${activeIntervalMs}ms")
        publishTelemetry(runningState = true)

        fun spamTick() {
            if (!isTokenActive(token, SessionMode.CONTINUOUS_SPAM)) return
            val targetPoint = t2PointProvider()
            dispatchTap(
                point = targetPoint,
                inFlight = t2InFlight,
                onAccepted = {
                    if (!isTokenActive(token, SessionMode.CONTINUOUS_SPAM)) return@dispatchTap
                    t2Dispatched.incrementAndGet()
                    publishTelemetry(runningState = true)
                },
                onFinished = { completed ->
                    if (token != sessionToken) return@dispatchTap
                    if (completed) {
                        t2Completed.incrementAndGet()
                        consecutiveOsRejects = 0
                    } else {
                        t2Cancelled.incrementAndGet()
                        handleOsLimitFeedback("SPAM", "onCancelled")
                    }
                    publishTelemetry(runningState = isTokenActive(token, SessionMode.CONTINUOUS_SPAM))
                },
                onRejected = {
                    if (token != sessionToken) return@dispatchTap
                    t2Cancelled.incrementAndGet()
                    handleOsLimitFeedback("SPAM", "dispatchGesture ditolak OS")
                    publishTelemetry(runningState = isTokenActive(token, SessionMode.CONTINUOUS_SPAM))
                }
            )
            if (isTokenActive(token, SessionMode.CONTINUOUS_SPAM)) {
                postTracked(activeIntervalMs) { spamTick() }
            }
        }

        postTracked(0L) { spamTick() }
    }

    fun startChainNormalized(
        clock: LockedClockState,
        targetEpochMs: Long,
        t1Norm: NormalizedPoint,
        t2Norm: NormalizedPoint?,
        config: OrderSequenceConfig,
        t1ExactPoint: PointF? = null,
        t2ExactPoint: PointF? = null
    ) {
        val viewport = DisplayMetricsResolver.resolve(service)
        val t1Point = t1ExactPoint ?: t1Norm.toScreenPointExact(viewport.widthPx, viewport.heightPx)
        val t2Point = t2ExactPoint ?: t2Norm?.toScreenPointExact(viewport.widthPx, viewport.heightPx)
        startChain(clock, targetEpochMs, t1Point, t2Point, config)
    }

    fun startChain(
        clock: LockedClockState,
        targetEpochMs: Long,
        t1Point: PointF,
        t2Point: PointF?,
        config: OrderSequenceConfig
    ) {
        if (isAnyModeRunning() || t1InFlight.get() || t2InFlight.get()) {
            lastErrorFeedback = "Gesture sebelumnya masih diselesaikan; WAR_ARM baru ditolak."
            eventLog.record("WAR_ARM_BLOCKED", "activeMode=$activeMode t1InFlight=${t1InFlight.get()} t2InFlight=${t2InFlight.get()}")
            publishTelemetry(runningState = false)
            return
        }

        val token = resetCountersForNewSession(SessionMode.SCHEDULED_WAR)
        activeMaxOrders = TimingBounds.clampOrders(config.maxOrders)
        activeIntervalMs = TimingBounds.clampIntervalMs(config.intervalMs)
        activeTapDurationMs = config.tapDurationMs.coerceAtLeast(1L)
        autoDetectOsLimits = config.autoDetectOsLimits
        outcome = ChainOutcome.RUNNING

        val nowElapsed = SystemClock.elapsedRealtime()
        val correctionMs = TimingBounds.clampCorrectionMs(config.t1CorrectionMs)
        val t1ScheduledElapsed = clock.elapsedDeadlineMs(targetEpochMs, correctionMs)
        t1TargetEpochMs = targetEpochMs
        t1ScheduledElapsedMs = t1ScheduledElapsed
        sessionCorrectionMs = correctionMs
        sessionNtpOffsetMs = clock.lockedOffsetMs
        sessionQuorumHosts = clock.quorumHosts
        sessionProbeMs = clock.probeDurationMs
        eventLog.beginForensicSession(
            linkedMapOf(
                "configured_interval_ms" to config.intervalMs.toString(),
                "effective_interval_ms" to activeIntervalMs.toString(),
                "interval_mutated_during_session" to "false",
                "t2_stroke_duration_ms" to activeTapDurationMs.coerceIn(1L, TimingBounds.OS_MAX_TAP_DURATION_MS).toString(),
                "interval_target_ms" to activeIntervalMs.toString(),
                "lease_timeout_ms" to "UNAVAILABLE",
                "jeda_ms" to TimingBounds.clampDelayMs(config.t1ToT2DelayMs).toString(),
                "corr_ms" to correctionMs.toString(),
                "os_limit_feedback_received_count" to "0",
                "os_limit_feedback_ignored_count" to "0",
                "ntp_lock_epoch_ms" to (clock.lockedWallEpochMs + clock.lockedOffsetMs).toString(),
                "ntp_lock_age_at_arm_ms" to (nowElapsed - clock.lockedAtElapsedMs).coerceAtLeast(0L).toString(),
                "ntp_offset_frozen_ms" to clock.lockedOffsetMs.toString(),
                "status_stale_flag" to "UNAVAILABLE",
                "sanity_check_suppressed_during_burst" to "UNAVAILABLE",
                "power_save_mode" to "UNAVAILABLE",
                "refresh_rate_hz" to "UNAVAILABLE",
                "thermal_status" to "UNAVAILABLE",
                "network_transport" to "UNAVAILABLE",
                "curtain_touch_passthrough_verified" to "UNAVAILABLE",
                "tembus_preserved" to "false"
            ),
            TimingBounds.MAX_ORDERS
        )
        val t2StartScheduledElapsed = t1ScheduledElapsed + TimingBounds.clampDelayMs(config.t1ToT2DelayMs)
        eventLog.initializeT2Slots(t2StartScheduledElapsed, activeIntervalMs)
        val startDelayMs = (t1ScheduledElapsed - nowElapsed).coerceAtLeast(0L)

        eventLog.record(
            "WAR_ARM",
            "wait=${startDelayMs}ms target=${targetEpochMs} correction=${correctionMs}ms t1Elapsed=${t1ScheduledElapsed} t2AnchorElapsed=${t2StartScheduledElapsed} int=${activeIntervalMs}ms jeda=${config.t1ToT2DelayMs}ms max=${activeMaxOrders} clock=elapsedRealtime quorum_hosts=$sessionQuorumHosts probe_ms=$sessionProbeMs ntpOffMs=$sessionNtpOffsetMs"
        )
        publishTelemetry(runningState = true)

        postTracked(startDelayMs) {
            if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@postTracked

            dispatchTap(
                point = t1Point,
                inFlight = t1InFlight,
                onAccepted = { t1DispatchedElapsed ->
                    if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@dispatchTap
                    this.t1DispatchedElapsedMs = t1DispatchedElapsed
                    t1Dispatched.set(1)
                    phase = ChainPhase.T1_DISP
                    publishTelemetry(runningState = true)
                    postTracked(100L) {
                        if (isTokenActive(token, SessionMode.SCHEDULED_WAR) && phase == ChainPhase.T1_DISP) {
                            phase = ChainPhase.JEDA
                            publishTelemetry(runningState = true)
                        }
                    }
                    val actualEpoch = clock.syncedEpochNow(t1DispatchedElapsed)
                    val deltaMs = actualEpoch - (targetEpochMs + sessionCorrectionMs)
                    eventLog.record("T1_OK", "targetEpoch=$t1TargetEpochMs schedElapsed=$t1ScheduledElapsedMs dispElapsed=$t1DispatchedElapsedMs doneElapsed=$t1DoneElapsedMs corrMs=$sessionCorrectionMs ntpOffMs=$sessionNtpOffsetMs quorum_hosts=$sessionQuorumHosts probe_ms=$sessionProbeMs delta=${deltaMs}ms")
                    publishTelemetry(runningState = true)
                },
                onFinished = { completed ->
                    if (token != sessionToken || !isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@dispatchTap
                    if (!completed) {
                        t1Cancelled.incrementAndGet()
                        handleOsLimitFeedback("T1", "onCancelled")
                        stop("T1_GESTURE_CANCELLED")
                        return@dispatchTap
                    }

                    t1Completed.incrementAndGet()
                    t1DoneElapsedMs = SystemClock.elapsedRealtime()
                    eventLog.record("T1_DONE", "doneElapsed=$t1DoneElapsedMs targetEpoch=$t1TargetEpochMs schedElapsed=$t1ScheduledElapsedMs dispElapsed=$t1DispatchedElapsedMs corrMs=$sessionCorrectionMs ntpOffMs=$sessionNtpOffsetMs quorum_hosts=$sessionQuorumHosts probe_ms=$sessionProbeMs")
                    val correctedTarget = t1TargetEpochMs + sessionCorrectionMs
                    val actualEpochAtDispatch = clock.syncedEpochNow(t1DispatchedElapsedMs)
                    eventLog.recordT1Event(
                        T1ForensicEvent(
                            targetEpoch = t1TargetEpochMs,
                            correctionMs = sessionCorrectionMs,
                            scheduledElapsed = t1ScheduledElapsedMs,
                            dispatchElapsed = t1DispatchedElapsedMs,
                            doneElapsed = t1DoneElapsedMs,
                            deltaMs = actualEpochAtDispatch - correctedTarget
                        )
                    )
                    consecutiveOsRejects = 0
                    eventLog.record("T1_GESTURE", "completed; T2 remains on absolute scheduled anchor")
                    publishTelemetry(runningState = true)
                },
                onRejected = {
                    if (token != sessionToken || !isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@dispatchTap
                    t1Cancelled.incrementAndGet()
                    handleOsLimitFeedback("T1", "dispatchGesture ditolak OS")
                    stop("T1_DISPATCH_REJECTED")
                }
            )
        }

        // T2 uses the same NTP-derived elapsed clock and does not wait for T1 callback.
        // T1 is posted first so a zero-gap / already-due schedule dispatches T1 first.
        scheduleT2Chain(
            token = token,
            t2Point = t2Point ?: t1Point,
            startElapsed = t2StartScheduledElapsed,
            config = config
        )
    }

    private fun scheduleT2Chain(
        token: Long,
        t2Point: PointF,
        startElapsed: Long,
        config: OrderSequenceConfig
    ) {
        var slot = 0
        val slotLimit = activeMaxOrders.coerceIn(1, TimingBounds.MAX_ORDERS)
        // Freeze interval for this burst; OS feedback cannot move any slot deadline.
        val burstIntervalMs = activeIntervalMs

        fun finishBurst() {
            // A TEMBUS result is latched until an explicit user STOP/LAUNCH/RELAUNCH.
            if (outcome == ChainOutcome.TEMBUS || phase == ChainPhase.TEMBUS) {
                eventLog.recordIntegrity(tembusOverwriteBlocked = true)
                return
            }
            if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return
            // Let the candidate grace-period revalidation finish before publishing DONE.
            if (tembusCandidatePending) {
                postTracked(50L) { finishBurst() }
                return
            }
            outcome = ChainOutcome.COMPLETED_MAX
            phase = ChainPhase.DONE
            eventLog.recordIntegrity(stop = "MAX_ORDERS_REACHED", cancelled = 0)
            t2BurstActive = false
            activeMode = SessionMode.NONE
            running = false
            val drifts = t2DriftSamples.toList()
            val driftMin = drifts.minOrNull() ?: 0L
            val driftAvg = if (drifts.isEmpty()) 0L else drifts.average().toLong()
            val driftMax = drifts.maxOrNull() ?: 0L
            val span = if (drifts.size < 2) 0L else ((t2LastAcceptedElapsedMs ?: 0L) - (t2FirstAcceptedElapsedMs ?: 0L)).coerceAtLeast(0L)
            eventLog.record("T2_BURST_DONE", "slots=$slotLimit dispatched=${t2Dispatched.get()} skipped_late=$skippedLate skipped_inflight=$skippedInFlight drift_min=$driftMin drift_avg=$driftAvg drift_max=$driftMax span_ms=$span")
            publishTelemetry(runningState = false)
        }

        fun tick() {
            if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return
            if (slot >= slotLimit) {
                finishBurst()
                return
            }

            val currentSlot = slot
            currentT2Slot = currentSlot
            t2BurstActive = t1Dispatched.get() > 0 && currentSlot < TimingBounds.MAX_ORDERS
            if (t2BurstActive) phase = ChainPhase.T2_BURST
            publishTelemetry(runningState = true)
            val expected = startElapsed + (currentSlot.toLong() * burstIntervalMs)
            eventLog.recordT2Slot(
                T2SlotForensicRecord(
                    slot = currentSlot,
                    anchorElapsed = startElapsed,
                    expectedElapsed = expected,
                    reason = "NOT_REACHED"
                )
            )
            val slip = SystemClock.elapsedRealtime() - expected
            val extremeSlipMs = TimingBounds.extremeSlipLimitMs(burstIntervalMs)
            if (currentSlot == 0 && t1InFlight.get()) {
                eventLog.record("T2_ANOMALY", "slot=0 reason=t1_gesture_in_flight action=dispatch_independent_anchor")
            }
            if (!TimingBounds.shouldDispatchT2Slip(slip, burstIntervalMs)) {
                droppedTicks.incrementAndGet(); skippedLate++
                eventLog.updateT2Slot(currentSlot) { it.copy(leaseState = "NOT_DISPATCHED", reason = "SKIP", exceptionOrBinderCode = "UNAVAILABLE") }
                eventLog.record("T2_SKIP", "slot=${currentSlot} reason=extreme_late slip=${slip}ms limit=${extremeSlipMs}ms anchor=${expected}")
            } else {
                dispatchTap(
                    point = t2Point,
                    inFlight = t2InFlight,
                    onAccepted = { dispatchElapsed ->
                        if (!isTokenActive(token, SessionMode.SCHEDULED_WAR) || outcome == ChainOutcome.TEMBUS) return@dispatchTap
                        val acceptedElapsed = dispatchElapsed
                        val t2DriftMs = acceptedElapsed - expected
                        val gap = previousT2DispatchElapsedMs?.let { acceptedElapsed - it }
                        previousT2DispatchElapsedMs = acceptedElapsed
                        eventLog.updateT2Slot(currentSlot) { it.copy(
                            dispatchElapsed = acceptedElapsed,
                            gapFromPrevDispatchMs = gap,
                            driftMs = t2DriftMs,
                            leaseState = "DISPATCH_ACCEPTED",
                            reason = "PENDING"
                        ) }
                        t2DriftSamples.add(t2DriftMs)
                        if (t2FirstAcceptedElapsedMs == null) t2FirstAcceptedElapsedMs = acceptedElapsed
                        t2LastAcceptedElapsedMs = acceptedElapsed
                        if (currentSlot == 0) {
                            t2AnchorGapMs = acceptedElapsed - t1DispatchedElapsedMs
                            val expectedDelay = startElapsed - t1ScheduledElapsedMs
                            val dev = (t2AnchorGapMs ?: 0L) - expectedDelay
                            eventLog.record("T2_ANCHOR", "anchor_gap_ms=${t2AnchorGapMs} dev_ms=${dev} expected_delay_ms=${expectedDelay}")
                        }
                        val orderNum = t2Dispatched.incrementAndGet()
                        eventLog.record("T2_OK", "order=${orderNum} slot=${currentSlot} drift=${t2DriftMs}ms anchor_gap_ms=${t2AnchorGapMs ?: -1L}")
                        publishTelemetry(runningState = true)
                    },
                    onFinished = { completed ->
                        if (token != sessionToken) return@dispatchTap
                        val completedAt = SystemClock.elapsedRealtime()
                        eventLog.updateT2Slot(currentSlot) { it.copy(
                            completeElapsed = completedAt,
                            dispatchToCompleteMs = it.dispatchElapsed?.let { d -> completedAt - d },
                            leaseState = "NOT_EXPOSED",
                            reason = if (completed) "OK" else "FAIL",
                            exceptionOrBinderCode = "UNAVAILABLE"
                        ) }
                        if (completed) {
                            t2Completed.incrementAndGet()
                            consecutiveOsRejects = 0
                        } else {
                            t2Cancelled.incrementAndGet()
                            handleOsLimitFeedback("T2", "onCancelled")
                        }
                        publishTelemetry(runningState = isTokenActive(token, SessionMode.SCHEDULED_WAR))
                    },
                    onRejected = {
                        if (token != sessionToken) return@dispatchTap
                        t2Cancelled.incrementAndGet()
                        eventLog.updateT2Slot(currentSlot) { it.copy(
                            leaseState = "NOT_EXPOSED",
                            reason = "FAIL",
                            exceptionOrBinderCode = "UNAVAILABLE"
                        ) }
                        handleOsLimitFeedback("T2", "dispatchGesture ditolak OS")
                        publishTelemetry(runningState = isTokenActive(token, SessionMode.SCHEDULED_WAR))
                    },
                    onBusy = {
                        skippedInFlight++
                        eventLog.updateT2Slot(currentSlot) { it.copy(leaseState = "NOT_EXPOSED", reason = "SKIP", exceptionOrBinderCode = "UNAVAILABLE") }
                        eventLog.record("T2_SKIP", "slot=${currentSlot} reason=t2_gesture_in_flight anchor=${expected}")
                    }
                )
            }

            slot = currentSlot + 1
            if (slot < slotLimit && isTokenActive(token, SessionMode.SCHEDULED_WAR)) {
                val nextDeadline = startElapsed + (slot.toLong() * burstIntervalMs)
                postTracked((nextDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) { tick() }
            } else if (slot >= slotLimit && isTokenActive(token, SessionMode.SCHEDULED_WAR)) {
                finishBurst()
            }
        }

        val initialWait = (startElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        postTracked(initialWait) { tick() }
    }

    private fun handleOsLimitFeedback(lane: String, reason: String) {
        osLimitFeedbackReceivedCount++
        if (!autoDetectOsLimits) {
            osLimitFeedbackIgnoredCount++
            eventLog.updateMetadata("os_limit_feedback_received_count", osLimitFeedbackReceivedCount.toString())
            eventLog.updateMetadata("os_limit_feedback_ignored_count", osLimitFeedbackIgnoredCount.toString())
            lastErrorFeedback = "[$lane] $reason (Auto-limit OFF)"
            eventLog.record(lane, reason)
            return
        }
        consecutiveOsRejects++
        val oldTap = activeTapDurationMs
        if (activeTapDurationMs < TimingBounds.OS_MAX_TAP_DURATION_MS) {
            activeTapDurationMs = (activeTapDurationMs + TimingBounds.OS_SAFE_TAP_STEP_MS)
                .coerceAtMost(TimingBounds.OS_MAX_TAP_DURATION_MS)
        }
        eventLog.updateMetadata("os_limit_feedback_received_count", osLimitFeedbackReceivedCount.toString())
        eventLog.updateMetadata("os_limit_feedback_ignored_count", osLimitFeedbackIgnoredCount.toString())
        eventLog.updateMetadata("t2_stroke_duration_ms", activeTapDurationMs.coerceIn(1L, TimingBounds.OS_MAX_TAP_DURATION_MS).toString())
        val msg = "[$lane] $reason -> stroke ${oldTap}->${activeTapDurationMs}ms; interval locked=${activeIntervalMs}ms"
        lastErrorFeedback = msg
        eventLog.record("AUTO_STEP", msg)
    }

    private fun isTokenActive(token: Long, expectedMode: SessionMode): Boolean =
        token == sessionToken && running && activeMode == expectedMode

    private fun dispatchTap(
        point: PointF,
        inFlight: AtomicBoolean,
        onAccepted: (Long) -> Unit,
        onFinished: (Boolean) -> Unit,
        onRejected: () -> Unit,
        onBusy: () -> Unit = {}
    ) {
        if (!inFlight.compareAndSet(false, true)) {
            droppedTicks.incrementAndGet()
            onBusy()
            return
        }

        val path = Path().apply { moveTo(point.x, point.y) }
        val safeDuration = activeTapDurationMs.coerceIn(1L, TimingBounds.OS_MAX_TAP_DURATION_MS)
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatchedElapsed = SystemClock.elapsedRealtime()

        val accepted = try {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        inFlight.set(false)
                        onFinished(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        inFlight.set(false)
                        onFinished(false)
                    }
                },
                handler
            )
        } catch (_: Exception) {
            false
        }

        if (accepted) {
            onAccepted(dispatchedElapsed)
        } else {
            inFlight.set(false)
            onRejected()
        }
    }

    fun snapshot(running: Boolean = this.running): SequenceTelemetry {
        val t2Count = t2Dispatched.get()
        val label = when {
            outcome == ChainOutcome.TEMBUS -> "TEMBUS!"
            outcome == ChainOutcome.COMPLETED_MAX -> "DONE #$activeMaxOrders"
            outcome == ChainOutcome.STOPPED -> "STOPPED"
            outcome == ChainOutcome.IDLE -> "SIAP"
            activeMode == SessionMode.CONTINUOUS_SPAM -> "SPAM #$t2Count"
            activeMode == SessionMode.SCHEDULED_WAR -> if (t2Count == 0) "WAIT T1" else "Order #${(currentT2Slot + 1).coerceIn(1, TimingBounds.MAX_ORDERS)}"
            else -> "SIAP"
        }
        return SequenceTelemetry(
            statusLabel = label,
            mode = activeMode,
            outcome = outcome,
            t1Dispatched = t1Dispatched.get(),
            t1Completed = t1Completed.get(),
            t1Cancelled = t1Cancelled.get(),
            t2Dispatched = t2Count,
            t2Completed = t2Completed.get(),
            t2Cancelled = t2Cancelled.get(),
            droppedTicks = droppedTicks.get(),
            intervalMs = activeIntervalMs,
            tapDurationMs = activeTapDurationMs,
            lastErrorFeedback = lastErrorFeedback,
            isRunning = running,
            phase = phase,
            t2Slot = currentT2Slot
        )
    }
}
