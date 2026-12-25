package com.timesync.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    companion object {
        private const val TEST_T1_T2_GAP_MS = 250L
        private const val TEST_GESTURE_TIMEOUT_MS = 2000L
    }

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
    @Volatile private var activeMaxOrders: Int = TimingBounds.MAX_ORDERS
    @Volatile private var activeIntervalMs: Long = 115L
    @Volatile private var activeTapDurationMs: Long = 15L
    @Volatile private var autoDetectOsLimits: Boolean = true
    @Volatile private var consecutiveOsRejects: Int = 0
    @Volatile private var lastErrorFeedback: String? = null
    @Volatile private var listener: ((SequenceTelemetry) -> Unit)? = null
    @Volatile private var onT1DeltaMeasured: ((Long) -> Unit)? = null
    @Volatile private var onT2BiasMeasured: ((Long) -> Unit)? = null

    fun setT1DeltaListener(cb: ((Long) -> Unit)?) {
        onT1DeltaMeasured = cb
    }

    fun setT2BiasListener(cb: ((Long) -> Unit)?) {
        onT2BiasMeasured = cb
    }

    fun setListener(cb: ((SequenceTelemetry) -> Unit)?) {
        listener = cb
    }

    fun currentMode(): SessionMode = activeMode
    fun isSessionRunning(): Boolean = running && activeMode == SessionMode.SCHEDULED_WAR
    fun isTestRunning(): Boolean = running && activeMode == SessionMode.DRY_RUN_TEST
    fun isSpamRunning(): Boolean = running && activeMode == SessionMode.CONTINUOUS_SPAM
    fun isAnyModeRunning(): Boolean = running && activeMode != SessionMode.NONE

    fun updateIntervalMs(intervalMs: Long) {
        activeIntervalMs = TimingBounds.clampIntervalMs(intervalMs)
        eventLog.record("INTERVAL", "set=${activeIntervalMs}ms")
    }

    private fun clearPendingRunnables() {
        synchronized(scheduledRunnables) {
            scheduledRunnables.forEach { handler.removeCallbacks(it) }
            scheduledRunnables.clear()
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
        handler.postDelayed(r, delayMs.coerceAtLeast(0L))
    }

    fun stop() {
        sessionToken++
        clearPendingRunnables()
        running = false
        if (outcome != ChainOutcome.TEMBUS) {
            outcome = ChainOutcome.STOPPED
        }
        activeMode = SessionMode.NONE
        t1InFlight.set(false)
        t2InFlight.set(false)
        eventLog.record("STOP", "manual/finish")
        listener?.invoke(snapshot(running = false))
    }

    fun markCheckoutSuccess() {
        if (outcome == ChainOutcome.TEMBUS) return
        sessionToken++
        clearPendingRunnables()
        outcome = ChainOutcome.TEMBUS
        activeMode = SessionMode.NONE
        running = false
        t1InFlight.set(false)
        t2InFlight.set(false)
        eventLog.record("TEMBUS", "checkout success")
        listener?.invoke(snapshot(running = false))
    }

    private fun resetCountersForNewSession(mode: SessionMode): Long {
        clearPendingRunnables()
        val token = ++sessionToken
        t1InFlight.set(false)
        t2InFlight.set(false)
        t1Dispatched.set(0); t1Completed.set(0); t1Cancelled.set(0)
        t2Dispatched.set(0); t2Completed.set(0); t2Cancelled.set(0)
        droppedTicks.set(0)
        consecutiveOsRejects = 0
        lastErrorFeedback = null
        activeMode = mode
        running = true
        return token
    }

    /**
     * Pre-war check: dispatch exactly one tap at T1, then one at T2.
     * The short gap starts only after Android reports T1 gesture completion.
     */
    fun startSinglePairTestNormalized(
        t1Norm: NormalizedPoint,
        t2Norm: NormalizedPoint,
        tapDurationMs: Long = 15L,
        autoDetectOsLimits: Boolean = true,
        t1ExactPoint: PointF? = null,
        t2ExactPoint: PointF? = null
    ) {
        if (isAnyModeRunning()) {
            eventLog.record("TEST_BLOCKED", "activeMode=$activeMode; existing session preserved")
            return
        }

        val viewport = DisplayMetricsResolver.resolve(service)
        val t1Point = t1ExactPoint ?: t1Norm.toScreenPointExact(viewport.widthPx, viewport.heightPx)
        val t2Point = t2ExactPoint ?: t2Norm.toScreenPointExact(viewport.widthPx, viewport.heightPx)

        val token = resetCountersForNewSession(SessionMode.DRY_RUN_TEST)
        activeMaxOrders = 1
        activeTapDurationMs = tapDurationMs.coerceAtLeast(1L)
        this.autoDetectOsLimits = autoDetectOsLimits
        outcome = ChainOutcome.RUNNING

        eventLog.record("TEST_START", "sequence=T1(1 tap)->T2(1 tap); gap=${TEST_T1_T2_GAP_MS}ms")
        listener?.invoke(snapshot(running = true))

        dispatchTap(
            point = t1Point,
            inFlight = t1InFlight,
            onAccepted = {
                if (!isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@dispatchTap
                t1Dispatched.set(1)
                eventLog.record("TEST_T1_DISPATCH", "acceptedByAccessibility=true")
                listener?.invoke(snapshot(running = true))
            },
            onFinished = { completed ->
                if (token != sessionToken || !isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@dispatchTap
                if (!completed) {
                    t1Cancelled.incrementAndGet()
                    eventLog.record("TEST_T1_RESULT", "result=FAIL reason=gesture_cancelled")
                    eventLog.record("TEST_T2_RESULT", "result=SKIPPED reason=T1_failed")
                    eventLog.record("TEST_RESULT", "result=FAIL T1=FAIL T2=SKIPPED")
                    handleOsLimitFeedback("TEST_T1", "onCancelled")
                    stop()
                    return@dispatchTap
                }

                t1Completed.incrementAndGet()
                eventLog.record("TEST_T1_RESULT", "result=SUCCESS reason=gesture_completed")
                listener?.invoke(snapshot(running = true))

                postTracked(TEST_T1_T2_GAP_MS) {
                    if (!isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@postTracked
                    dispatchTap(
                        point = t2Point,
                        inFlight = t2InFlight,
                        onAccepted = {
                            if (!isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@dispatchTap
                            t2Dispatched.set(1)
                            eventLog.record("TEST_T2_DISPATCH", "acceptedByAccessibility=true")
                            listener?.invoke(snapshot(running = true))
                        },
                        onFinished = { t2CompletedSuccessfully ->
                            if (token != sessionToken || !isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@dispatchTap
                            if (t2CompletedSuccessfully) {
                                t2Completed.incrementAndGet()
                                eventLog.record("TEST_T2_RESULT", "result=SUCCESS reason=gesture_completed")
                                eventLog.record("TEST_RESULT", "result=PASS T1=SUCCESS T2=SUCCESS")
                                outcome = ChainOutcome.COMPLETED_MAX
                                activeMode = SessionMode.NONE
                                running = false
                                listener?.invoke(snapshot(running = false))
                            } else {
                                t2Cancelled.incrementAndGet()
                                eventLog.record("TEST_T2_RESULT", "result=FAIL reason=gesture_cancelled")
                                eventLog.record("TEST_RESULT", "result=FAIL T1=SUCCESS T2=FAIL")
                                handleOsLimitFeedback("TEST_T2", "onCancelled")
                                stop()
                            }
                        },
                        onRejected = {
                            if (token != sessionToken || !isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@dispatchTap
                            t2Cancelled.incrementAndGet()
                            eventLog.record("TEST_T2_RESULT", "result=FAIL reason=dispatch_rejected")
                            eventLog.record("TEST_RESULT", "result=FAIL T1=SUCCESS T2=FAIL")
                            handleOsLimitFeedback("TEST_T2", "dispatchGesture ditolak OS")
                            stop()
                        }
                    )
                    postTracked(TEST_GESTURE_TIMEOUT_MS) {
                        if (isTokenActive(token, SessionMode.DRY_RUN_TEST) &&
                            t2Dispatched.get() > t2Completed.get() + t2Cancelled.get()
                        ) {
                            t2Cancelled.incrementAndGet()
                            eventLog.record("TEST_T2_RESULT", "result=FAIL reason=callback_timeout")
                            eventLog.record("TEST_RESULT", "result=FAIL T1=SUCCESS T2=FAIL")
                            stop()
                        }
                    }
                }
            },
            onRejected = {
                if (token != sessionToken || !isTokenActive(token, SessionMode.DRY_RUN_TEST)) return@dispatchTap
                t1Cancelled.incrementAndGet()
                eventLog.record("TEST_T1_RESULT", "result=FAIL reason=dispatch_rejected")
                eventLog.record("TEST_T2_RESULT", "result=SKIPPED reason=T1_dispatch_rejected")
                eventLog.record("TEST_RESULT", "result=FAIL T1=FAIL T2=SKIPPED")
                handleOsLimitFeedback("TEST_T1", "dispatchGesture ditolak OS")
                stop()
            }
        )
        postTracked(TEST_GESTURE_TIMEOUT_MS) {
            if (isTokenActive(token, SessionMode.DRY_RUN_TEST) &&
                t1Dispatched.get() > t1Completed.get() + t1Cancelled.get()
            ) {
                t1Cancelled.incrementAndGet()
                eventLog.record("TEST_T1_RESULT", "result=FAIL reason=callback_timeout")
                eventLog.record("TEST_T2_RESULT", "result=SKIPPED reason=T1_callback_timeout")
                eventLog.record("TEST_RESULT", "result=FAIL T1=FAIL T2=SKIPPED")
                stop()
            }
        }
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
        val token = resetCountersForNewSession(SessionMode.CONTINUOUS_SPAM)
        activeIntervalMs = TimingBounds.clampIntervalMs(intervalMs)
        activeTapDurationMs = tapDurationMs.coerceAtLeast(1L)
        this.autoDetectOsLimits = autoDetectOsLimits
        outcome = ChainOutcome.SPAMMING

        eventLog.record("SPAM_START", "interval=${activeIntervalMs}ms")
        listener?.invoke(snapshot(running = true))

        fun spamTick() {
            if (!isTokenActive(token, SessionMode.CONTINUOUS_SPAM)) return
            val targetPoint = t2PointProvider()
            dispatchTap(
                point = targetPoint,
                inFlight = t2InFlight,
                onAccepted = {
                    if (!isTokenActive(token, SessionMode.CONTINUOUS_SPAM)) return@dispatchTap
                    t2Dispatched.incrementAndGet()
                    listener?.invoke(snapshot(running = true))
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
                    listener?.invoke(snapshot(running = isTokenActive(token, SessionMode.CONTINUOUS_SPAM)))
                },
                onRejected = {
                    if (token != sessionToken) return@dispatchTap
                    t2Cancelled.incrementAndGet()
                    handleOsLimitFeedback("SPAM", "dispatchGesture ditolak OS")
                    listener?.invoke(snapshot(running = isTokenActive(token, SessionMode.CONTINUOUS_SPAM)))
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
        respectInsets: Boolean = false,
        t1ExactPoint: PointF? = null,
        t2ExactPoint: PointF? = null,
        learnedBiasMs: Long = 0L,
        learnedT2BiasMs: Long = 0L
    ) {
        val viewport = DisplayMetricsResolver.resolve(service)
        val t1Point = t1ExactPoint ?: t1Norm.toScreenPointExact(viewport.widthPx, viewport.heightPx)
        val t2Point = t2ExactPoint ?: t2Norm?.toScreenPointExact(viewport.widthPx, viewport.heightPx)
        startChain(
            clock = clock,
            targetEpochMs = targetEpochMs,
            t1Point = t1Point,
            t2Point = t2Point,
            config = config,
            learnedBiasMs = learnedBiasMs,
            learnedT2BiasMs = learnedT2BiasMs
        )
    }

    fun startChain(
        clock: LockedClockState,
        targetEpochMs: Long,
        t1Point: PointF,
        t2Point: PointF?,
        config: OrderSequenceConfig
    ) {
        startChain(
            clock = clock,
            targetEpochMs = targetEpochMs,
            t1Point = t1Point,
            t2Point = t2Point,
            config = config,
            learnedBiasMs = 0L,
            learnedT2BiasMs = 0L
        )
    }

    fun startChain(
        clock: LockedClockState,
        targetEpochMs: Long,
        t1Point: PointF,
        t2Point: PointF?,
        config: OrderSequenceConfig,
        learnedBiasMs: Long,
        learnedT2BiasMs: Long = 0L
    ) {
        val token = resetCountersForNewSession(SessionMode.SCHEDULED_WAR)
        activeMaxOrders = TimingBounds.clampOrders(config.maxOrders)
        activeIntervalMs = TimingBounds.clampIntervalMs(config.intervalMs)
        activeTapDurationMs = config.tapDurationMs.coerceAtLeast(1L)
        autoDetectOsLimits = config.autoDetectOsLimits
        outcome = ChainOutcome.RUNNING

        val nowElapsed = SystemClock.elapsedRealtime()
        val clampedBias = TimingBounds.clampLearnedBiasMs(learnedBiasMs)
        val clampedT2Bias = TimingBounds.clampLearnedBiasMs(learnedT2BiasMs)
        val startDelayMs = clock.startDelayMs(targetEpochMs, nowElapsed, config.t1CorrectionMs, clampedBias)
        val t1ToT2DelayMs = TimingBounds.clampDelayMs(config.t1ToT2DelayMs)

        eventLog.record(
            "WAR_ARM",
            "wait=${startDelayMs}ms bias=${clampedBias}ms int=${activeIntervalMs}ms jeda=${t1ToT2DelayMs}ms"
        )
        listener?.invoke(snapshot(running = true))

        postTracked(startDelayMs) {
            if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@postTracked

            dispatchTap(
                point = t1Point,
                inFlight = t1InFlight,
                onAccepted = { t1DispatchedElapsed ->
                    if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@dispatchTap
                    t1Dispatched.set(1)
                    val actualEpoch = clock.syncedEpochNow(t1DispatchedElapsed)
                    val deltaMs = actualEpoch - targetEpochMs
                    eventLog.record("T1_OK", "dispatched delta=${deltaMs}ms")
                    onT1DeltaMeasured?.invoke(deltaMs)
                    listener?.invoke(snapshot(running = true))

                    val compensatedStartElapsed = (t1DispatchedElapsed + t1ToT2DelayMs - clampedT2Bias)
                        .coerceAtLeast(t1DispatchedElapsed)
                    scheduleT2Chain(
                        token = token,
                        t2Point = t2Point ?: t1Point,
                        startElapsed = compensatedStartElapsed,
                        config = config
                    )
                },
                onFinished = { completed ->
                    if (token != sessionToken) return@dispatchTap
                    if (completed) {
                        t1Completed.incrementAndGet()
                        consecutiveOsRejects = 0
                    } else {
                        t1Cancelled.incrementAndGet()
                        handleOsLimitFeedback("T1", "onCancelled")
                    }
                    listener?.invoke(snapshot(running = isTokenActive(token, SessionMode.SCHEDULED_WAR)))
                },
                onRejected = {
                    if (token != sessionToken) return@dispatchTap
                    t1Cancelled.incrementAndGet()
                    handleOsLimitFeedback("T1", "dispatchGesture ditolak OS")
                    stop()
                }
            )
        }
    }

    private fun scheduleT2Chain(
        token: Long,
        t2Point: PointF,
        startElapsed: Long,
        config: OrderSequenceConfig
    ) {
        var slot = 0

        fun tick() {
            if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return
            if (t2Dispatched.get() >= activeMaxOrders) {
                outcome = ChainOutcome.COMPLETED_MAX
                activeMode = SessionMode.NONE
                running = false
                listener?.invoke(snapshot(running = false))
                return
            }

            val expected = startElapsed + (slot * activeIntervalMs)
            val slip = SystemClock.elapsedRealtime() - expected
            if (slot > 0 && slip > config.dropLateTickThresholdMs) {
                droppedTicks.incrementAndGet()
                slot++
                val nextWait = (startElapsed + (slot * activeIntervalMs) - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                postTracked(nextWait) { tick() }
                return
            }

            dispatchTap(
                point = t2Point,
                inFlight = t2InFlight,
                onAccepted = {
                    if (!isTokenActive(token, SessionMode.SCHEDULED_WAR)) return@dispatchTap
                    val acceptedElapsed = SystemClock.elapsedRealtime()
                    val t2DriftMs = acceptedElapsed - expected
                    if (slot == 0 && t2Cancelled.get() == 0 && kotlin.math.abs(t2DriftMs) in 15L..600L) {
                        val step = (t2DriftMs * 0.25).toLong().coerceIn(-80L, 80L)
                        onT2BiasMeasured?.invoke(step)
                    }
                    eventLog.record("T2_OK", "slot=$slot drift=${t2DriftMs}ms")
                    val orderNum = t2Dispatched.incrementAndGet()
                    val reachedMax = config.stopWhenReachedMax && orderNum >= activeMaxOrders
                    if (reachedMax && outcome != ChainOutcome.TEMBUS) {
                        outcome = ChainOutcome.COMPLETED_MAX
                        activeMode = SessionMode.NONE
                        running = false
                    }
                    listener?.invoke(snapshot(running = running))
                },
                onFinished = { completed ->
                    if (token != sessionToken) return@dispatchTap
                    if (completed) {
                        t2Completed.incrementAndGet()
                        consecutiveOsRejects = 0
                    } else {
                        t2Cancelled.incrementAndGet()
                        handleOsLimitFeedback("T2", "onCancelled")
                    }
                    listener?.invoke(snapshot(running = isTokenActive(token, SessionMode.SCHEDULED_WAR)))
                },
                onRejected = {
                    if (token != sessionToken) return@dispatchTap
                    t2Cancelled.incrementAndGet()
                    handleOsLimitFeedback("T2", "dispatchGesture ditolak OS")
                    listener?.invoke(snapshot(running = isTokenActive(token, SessionMode.SCHEDULED_WAR)))
                }
            )

            slot++
            if (isTokenActive(token, SessionMode.SCHEDULED_WAR) && t2Dispatched.get() < activeMaxOrders) {
                val nextWait = (startElapsed + (slot * activeIntervalMs) - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                postTracked(nextWait) { tick() }
            }
        }

        val initialWait = (startElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        postTracked(initialWait) { tick() }
    }

    private fun handleOsLimitFeedback(lane: String, reason: String) {
        if (!autoDetectOsLimits) {
            lastErrorFeedback = "[$lane] $reason (Auto-limit OFF)"
            eventLog.record(lane, reason)
            return
        }
        consecutiveOsRejects++
        val oldTap = activeTapDurationMs
        val oldInterval = activeIntervalMs

        if (activeTapDurationMs < TimingBounds.OS_MAX_TAP_DURATION_MS) {
            activeTapDurationMs = (activeTapDurationMs + TimingBounds.OS_SAFE_TAP_STEP_MS)
                .coerceAtMost(TimingBounds.OS_MAX_TAP_DURATION_MS)
        }
        if (consecutiveOsRejects >= 2 && activeIntervalMs < TimingBounds.OS_MAX_INTERVAL_MS) {
            activeIntervalMs = (activeIntervalMs + TimingBounds.OS_SAFE_INTERVAL_STEP_MS)
                .coerceAtMost(TimingBounds.OS_MAX_INTERVAL_MS)
        }
        val msg = "[$lane] $reason -> tap ${oldTap}->${activeTapDurationMs}ms, int ${oldInterval}->${activeIntervalMs}ms"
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
        onRejected: () -> Unit
    ) {
        if (!inFlight.compareAndSet(false, true)) {
            droppedTicks.incrementAndGet()
            return
        }

        val path = Path().apply { moveTo(point.x, point.y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, activeTapDurationMs.coerceAtLeast(1L))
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
            outcome == ChainOutcome.COMPLETED_MAX && activeMode == SessionMode.NONE && activeMaxOrders == 1 -> "TEST OK"
            outcome == ChainOutcome.COMPLETED_MAX -> "DONE #$activeMaxOrders"
            outcome == ChainOutcome.STOPPED -> "STOPPED"
            outcome == ChainOutcome.IDLE -> "SIAP"
            activeMode == SessionMode.CONTINUOUS_SPAM -> "SPAM #$t2Count"
            activeMode == SessionMode.DRY_RUN_TEST -> if (t1Dispatched.get() == 0) "TEST T1" else "TEST T2"
            activeMode == SessionMode.SCHEDULED_WAR -> if (t2Count == 0) "WAIT T1" else "ORDER #$t2Count"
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
            isRunning = running
        )
    }
}
