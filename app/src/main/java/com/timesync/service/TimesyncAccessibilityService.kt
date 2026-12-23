package com.timesync.service

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.timesync.R
import com.timesync.engine.DisplayMetricsResolver
import com.timesync.engine.NormalizedPoint
import com.timesync.engine.NtpLatencyOptimizer
import com.timesync.engine.OrderChainEngine
import com.timesync.engine.OrderSequenceConfig
import com.timesync.engine.TimesyncConfigStore
import com.timesync.engine.TimesyncOverlayController
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

class TimesyncAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TimesyncAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ntpExecutor = Executors.newSingleThreadExecutor()

    private lateinit var windowManager: WindowManager
    private lateinit var store: TimesyncConfigStore
    private lateinit var optimizer: NtpLatencyOptimizer
    private lateinit var engine: OrderChainEngine

    private var barView: View? = null
    private var barParams: WindowManager.LayoutParams? = null
    private var barController: TimesyncOverlayController? = null

    private var intervalInputView: View? = null
    private var clockView: TextView? = null
    private var marker1View: View? = null
    private var marker2View: View? = null
    private var marker1Params: WindowManager.LayoutParams? = null
    private var marker2Params: WindowManager.LayoutParams? = null
    private var activeMarkerId: Int = 1

    @Volatile private var t1Norm = NormalizedPoint(0.5f, 0.85f)
    @Volatile private var t2Norm = NormalizedPoint(0.5f, 0.90f)
    @Volatile private var markersHiddenForExecution: Boolean = false

    private val clockRunnable = object : Runnable {
        override fun run() {
            val lock = optimizer.currentLock()
            val epochNow = lock?.syncedEpochNow(SystemClock.elapsedRealtime()) ?: System.currentTimeMillis()
            val cal = Calendar.getInstance().apply { timeInMillis = epochNow }
            val h = cal.get(Calendar.HOUR_OF_DAY)
            val m = cal.get(Calendar.MINUTE)
            val s = cal.get(Calendar.SECOND)
            val centi = (cal.get(Calendar.MILLISECOND) / 10)
            clockView?.text = String.format(Locale.US, "%02d:%02d:%02d.%02d", h, m, s, centi)
            mainHandler.postDelayed(this, 100L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = TimesyncConfigStore(this)
        optimizer = NtpLatencyOptimizer()
        engine = OrderChainEngine(this, mainHandler)

        t1Norm = store.loadT1Marker()
        t2Norm = store.loadT2Marker()

        wireAutoCalibration()
        if (canShowOverlay()) {
            relaunchAndLockNtp()
        } else {
            Log.w("TimesyncService", "SYSTEM_ALERT_WINDOW belum diizinkan; overlay ditunda.")
        }
    }

    fun resetLearnedBias() {
        store.resetLearnedBias()
        engine.eventLog.record("BIAS_RESET", "learnedBiasMs=0")
    }

    private fun wireAutoCalibration() {
        engine.setT1DeltaListener { deltaMs ->
            val lock = optimizer.currentLock()
            val lockFreshAndHealthy = lock != null &&
                lock.rttMs <= 250L &&
                lock.spreadMs <= 120L &&
                (SystemClock.elapsedRealtime() - lock.lockedAtElapsedMs) <= 180_000L

            val snap = engine.snapshot()
            val noOsRejectOrCancel = snap.t1Cancelled == 0 && snap.t2Cancelled == 0 && snap.lastErrorFeedback == null

            if (!lockFreshAndHealthy || !noOsRejectOrCancel) {
                engine.eventLog.record(
                    "AUTO_BIAS_SKIP",
                    "delta=${deltaMs}ms healthy=$lockFreshAndHealthy clean=$noOsRejectOrCancel"
                )
                return@setT1DeltaListener
            }

            val absDelta = kotlin.math.abs(deltaMs)
            if (absDelta in 40L..1200L) {
                val prev = store.learnedBiasMs
                val step = (deltaMs * 0.25).toLong().coerceIn(-120L, 120L)
                val updated = com.timesync.engine.TimingBounds.clampLearnedBiasMs(prev + step)
                store.learnedBiasMs = updated
                engine.eventLog.record("AUTO_BIAS", "delta=${deltaMs}ms step=${step}ms bias ${prev}->${updated}ms")
            }
        }
        engine.setT2BiasListener { stepMs ->
            val lock = optimizer.currentLock()
            val lockHealthy = lock != null &&
                lock.rttMs <= 250L &&
                lock.spreadMs <= 120L &&
                (SystemClock.elapsedRealtime() - lock.lockedAtElapsedMs) <= 180_000L
            val snap = engine.snapshot()
            if (!lockHealthy || snap.t2Cancelled != 0 || snap.lastErrorFeedback != null) {
                engine.eventLog.record("AUTO_T2_SKIP", "step=${stepMs}ms")
                return@setT2BiasListener
            }
            val prev = store.learnedT2BiasMs
            val updated = com.timesync.engine.TimingBounds.clampLearnedBiasMs(prev + stepMs)
            store.learnedT2BiasMs = updated
            engine.eventLog.record("AUTO_T2_BIAS", "step=${stepMs}ms bias ${prev}->${updated}ms")
        }
    }

    fun buildDiagnosticReport(): String {
        val lock = optimizer.currentLock()
        val readiness = optimizer.readinessBadge()
        val header = buildString {
            append("Timesync Report | Status=$readiness")
            if (lock != null) {
                append(" | srv=${lock.bestServer} off=${lock.lockedOffsetMs}ms rtt=${lock.rttMs}ms spread=${lock.spreadMs}ms")
            }
            append(" | cfgTarget=${store.targetTimeStr} jeda=${store.t1ToT2DelayMs}ms int=${store.intervalMs}ms corr=${store.correctionMs}ms")
        }
        return engine.eventLog.formatReport(header)
    }

    fun readinessSummary(): String {
        val lock = optimizer.currentLock() ?: return "Status: NO-LOCK (tekan Launch untuk lock NTP)"
        val badge = optimizer.readinessBadge()
        return "Status: $badge | ${lock.bestServer} off=${lock.lockedOffsetMs}ms rtt=${lock.rttMs}ms"
    }

    fun probeBestNtp(onComplete: ((String) -> Unit)? = null) {
        ntpExecutor.execute {
            val result = optimizer.probeBestCandidate(rounds = 2)
            val summary = result.toOneLineSummary()
            store.lastProbeSummary = summary
            engine.eventLog.record("NTP_PROBE", summary)
            mainHandler.post {
                barController?.setFeedbackMessage(summary)
                onComplete?.invoke(summary)
            }
        }
    }

    fun relaunchAndLockNtp(onLockComplete: ((String) -> Unit)? = null) {
        if (!canShowOverlay()) return
        detachOverlays()
        markersHiddenForExecution = false
        attachOverlays()
        mainHandler.post(clockRunnable)
        barController?.updateLockIdleLabel()

        ntpExecutor.execute {
            val result = optimizer.lockFromProbeOrFresh(maxAgeMs = 0L)
            val baseSummary = result.toOneLineSummary()
            val biasMs = store.learnedBiasMs
            val summary = if (biasMs != 0L) "$baseSummary • Bias:%+dms".format(Locale.US, biasMs) else baseSummary
            store.lastProbeSummary = summary
            Log.i("TimesyncService", "NTP locked on launch: $summary")
            val st = result.state
            val detail = if (st != null) {
                "$summary | srv=${st.bestServer} at=${st.lockedAtElapsedMs}"
            } else summary
            Log.i("TimesyncService", "NTP_LOCK $detail")
            engine.eventLog.record("NTP_LOCK", detail)
            mainHandler.post {
                barController?.updateLockIdleLabel()
                barController?.setFeedbackMessage(summary)
                onLockComplete?.invoke(summary)
            }
        }
    }

    private fun canShowOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun overlayFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun markerSizePx(view: View): Int {
        val fallback = (72f * resources.displayMetrics.density).toInt()
        return when {
            view.width > 0 -> view.width
            view.measuredWidth > 0 -> view.measuredWidth
            else -> fallback
        }
    }

    private fun exactCenterPoint(view: View?, fallbackNorm: NormalizedPoint): android.graphics.PointF {
        val vp = DisplayMetricsResolver.resolve(this)
        if (view != null && view.isAttachedToWindow && view.width > 0 && view.height > 0) {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val cx = (loc[0] + view.width / 2f).coerceIn(0f, (vp.widthPx - 1).toFloat())
            val cy = (loc[1] + view.height / 2f).coerceIn(0f, (vp.heightPx - 1).toFloat())
            return android.graphics.PointF(cx, cy)
        }
        return fallbackNorm.toScreenPointExact(vp.widthPx, vp.heightPx)
    }

    private fun attachOverlays() {
        val inflater = LayoutInflater.from(this)
        val viewport = DisplayMetricsResolver.resolve(this)

        if (barView == null) {
            val view = inflater.inflate(R.layout.overlay_timesync, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                overlayFlags(),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                val dm = resources.displayMetrics
                y = (44f * dm.density).toInt().coerceAtMost((dm.heightPixels / 4).coerceAtLeast(44))
            }

            barController = TimesyncOverlayController(
                root = view,
                optimizer = optimizer,
                engine = engine,
                getTargetEpochMs = {
                    val now = optimizer.currentLock()?.syncedEpochNow(SystemClock.elapsedRealtime())
                        ?: System.currentTimeMillis()
                    store.resolveTargetEpochMs(now).first
                },
                getIntervalMs = { store.intervalMs },
                onRequestEditInterval = { currentMs -> showIntervalInputOverlay(currentMs) },
                onStartScheduledWar = { lock, targetEpoch, intervalMs ->
                    val t1Exact = exactCenterPoint(marker1View, t1Norm)
                    val t2Exact = exactCenterPoint(marker2View, t2Norm)
                    engine.startChainNormalized(
                        clock = lock,
                        targetEpochMs = targetEpoch,
                        t1Norm = t1Norm,
                        t2Norm = t2Norm,
                        config = OrderSequenceConfig(
                            maxOrders = 30,
                            intervalMs = intervalMs,
                            t1CorrectionMs = store.correctionMs,
                            t1ToT2DelayMs = store.t1ToT2DelayMs,
                            tapDurationMs = 15L,
                            autoDetectOsLimits = true
                        ),
                        respectInsets = false,
                        t1ExactPoint = t1Exact,
                        t2ExactPoint = t2Exact,
                        learnedBiasMs = store.learnedBiasMs,
                        learnedT2BiasMs = store.learnedT2BiasMs
                    )
                },
                onStartSpamT2 = { intervalMs ->
                    engine.startContinuousSpamT2(
                        t2PointProvider = { exactCenterPoint(marker2View, t2Norm) },
                        intervalMs = intervalMs,
                        tapDurationMs = 15L,
                        autoDetectOsLimits = true
                    )
                },
                onRunSinglePairTest = {
                    engine.startSinglePairTestNormalized(
                        t1Norm = t1Norm,
                        t2Norm = t2Norm,
                        t1ToT2DelayMs = store.t1ToT2DelayMs,
                        tapDurationMs = 15L,
                        autoDetectOsLimits = true
                    )
                },
                onActiveStateChanged = { active -> setMarkersVisibilityForExecution(active) },
                onCloseOverlay = { detachOverlays() },
                onDragBar = { dx, dy ->
                    params.x += dx.toInt()
                    params.y = (params.y + dy.toInt()).coerceAtLeast(0)
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                }
            )

            windowManager.addView(view, params)
            barView = view
            barParams = params
        }

        if (clockView == null) {
            val tv = inflater.inflate(R.layout.overlay_clock_badge, null) as TextView
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                overlayFlags(),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                val dm = resources.displayMetrics
                val safeMarginX = (16f * dm.density).toInt()
                val safeTopY = (68f * dm.density).toInt()
                x = safeMarginX.coerceAtMost((dm.widthPixels / 4).coerceAtLeast(16))
                y = safeTopY.coerceAtMost((dm.heightPixels / 3).coerceAtLeast(64))
            }
            attachDraggable(tv, params)
            windowManager.addView(tv, params)
            clockView = tv
        }

        if (marker1View == null) {
            val m1 = inflater.inflate(R.layout.overlay_marker_1, null)
            val fallbackSize = (72f * resources.displayMetrics.density).toInt()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                overlayFlags(),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = ((t1Norm.xRatio * viewport.widthPx) - fallbackSize / 2f).toInt().coerceAtLeast(0)
                y = ((t1Norm.yRatio * viewport.heightPx) - fallbackSize / 2f).toInt().coerceAtLeast(0)
            }
            attachMarkerDraggable(m1, params, markerId = 1)
            windowManager.addView(m1, params)
            marker1View = m1
            marker1Params = params
        }

        if (marker2View == null) {
            val m2 = inflater.inflate(R.layout.overlay_marker_2, null)
            val fallbackSize = (72f * resources.displayMetrics.density).toInt()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                overlayFlags(),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = ((t2Norm.xRatio * viewport.widthPx) - fallbackSize / 2f).toInt().coerceAtLeast(0)
                y = ((t2Norm.yRatio * viewport.heightPx) - fallbackSize / 2f).toInt().coerceAtLeast(0)
            }
            attachMarkerDraggable(m2, params, markerId = 2)
            windowManager.addView(m2, params)
            marker2View = m2
            marker2Params = params
        }

        setMarkersVisibilityForExecution(false)
    }

    private fun setMarkersVisibilityForExecution(hideMarkers: Boolean) {
        markersHiddenForExecution = hideMarkers
        val vis = if (hideMarkers) View.GONE else View.VISIBLE
        marker1View?.visibility = vis
        marker2View?.visibility = vis
    }

    private fun showIntervalInputOverlay(currentMs: Long) {
        if (intervalInputView != null) return
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_interval_input, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (barParams?.y ?: 90) + 120
        }

        val et = view.findViewById<EditText>(R.id.etOverlayInterval)
        et.setText(currentMs.toString())
        et.requestFocus()
        et.selectAll()

        fun commitValue() {
            val parsed = et.text.toString().trim().toLongOrNull() ?: currentMs
            store.intervalMs = parsed
            val saved = store.intervalMs
            engine.updateIntervalMs(saved)
            barController?.refreshIntervalBadge(saved)
            dismissIntervalInputOverlay()
        }

        view.findViewById<Button>(R.id.btnSaveOverlayInterval).setOnClickListener { commitValue() }
        view.findViewById<Button>(R.id.btnCancelOverlayInterval).setOnClickListener { dismissIntervalInputOverlay() }
        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitValue()
                true
            } else false
        }

        windowManager.addView(view, params)
        intervalInputView = view
    }

    private fun dismissIntervalInputOverlay() {
        val v = intervalInputView ?: return
        try {
            windowManager.removeView(v)
        } catch (_: Exception) {
        }
        intervalInputView = null
    }

    private fun attachDraggable(
        view: View,
        params: WindowManager.LayoutParams,
        onMoved: ((Float, Float) -> Unit)? = null
    ) {
        var lastX = 0f
        var lastY = 0f
        view.setOnTouchListener { _, event ->
            if (markersHiddenForExecution) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val vp = DisplayMetricsResolver.resolve(this)
                    val vw = if (view.width > 0) view.width else (72f * resources.displayMetrics.density).toInt()
                    val vh = if (view.height > 0) view.height else (72f * resources.displayMetrics.density).toInt()
                    val maxX = (vp.widthPx - vw).coerceAtLeast(0)
                    val maxY = (vp.heightPx - vh).coerceAtLeast(0)
                    params.x = (params.x + (event.rawX - lastX).toInt()).coerceIn(0, maxX)
                    params.y = (params.y + (event.rawY - lastY).toInt()).coerceIn(0, maxY)
                    lastX = event.rawX
                    lastY = event.rawY
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                    onMoved?.invoke(params.x.toFloat(), params.y.toFloat())
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Marker overlap handling:
     * - A marker touched alone becomes the active marker.
     * - When T1/T2 overlap, a tap cycles the active marker; the next drag moves
     *   that selected marker even though only the top overlay receives touch.
     * - The marker's own 72dp window center remains the execution coordinate.
     */
    private fun attachMarkerDraggable(
        view: View,
        params: WindowManager.LayoutParams,
        markerId: Int
    ) {
        var lastX = 0f
        var lastY = 0f
        var downOnOverlap = false
        var moved = false

        view.setOnTouchListener { _, event ->
            if (markersHiddenForExecution) return@setOnTouchListener false

            fun rectanglesOverlap(
                a: WindowManager.LayoutParams,
                b: WindowManager.LayoutParams,
                size: Int
            ): Boolean =
                a.x < b.x + size && a.x + size > b.x &&
                    a.y < b.y + size && a.y + size > b.y

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val size = markerSizePx(view)
                    val p1 = marker1Params
                    val p2 = marker2Params
                    downOnOverlap = p1 != null && p2 != null &&
                        rectanglesOverlap(p1, p2, size)
                    if (!downOnOverlap) activeMarkerId = markerId
                    lastX = event.rawX
                    lastY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val targetId = if (downOnOverlap) activeMarkerId else markerId
                    val targetView = if (targetId == 1) marker1View else marker2View
                    val targetParams = if (targetId == 1) marker1Params else marker2Params
                    if (targetView != null && targetParams != null) {
                        val vp = DisplayMetricsResolver.resolve(this)
                        val size = markerSizePx(targetView)
                        val dx = (event.rawX - lastX).toInt()
                        val dy = (event.rawY - lastY).toInt()
                        if (dx != 0 || dy != 0) moved = true
                        val maxX = (vp.widthPx - size).coerceAtLeast(0)
                        val maxY = (vp.heightPx - size).coerceAtLeast(0)
                        targetParams.x = (targetParams.x + dx).coerceIn(0, maxX)
                        targetParams.y = (targetParams.y + dy).coerceIn(0, maxY)
                        lastX = event.rawX
                        lastY = event.rawY
                        try {
                            windowManager.updateViewLayout(targetView, targetParams)
                        } catch (_: Exception) {
                        }
                        onMovedForMarker(targetId, targetParams.x.toFloat(), targetParams.y.toFloat())
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (downOnOverlap && !moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        activeMarkerId = if (activeMarkerId == 1) 2 else 1
                        marker1View?.alpha = if (activeMarkerId == 1) 1f else 0.72f
                        marker2View?.alpha = if (activeMarkerId == 2) 1f else 0.72f
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun onMovedForMarker(markerId: Int, leftPx: Float, topPx: Float) {
        val vp = DisplayMetricsResolver.resolve(this)
        val targetView = if (markerId == 1) marker1View else marker2View
        val size = targetView?.let { markerSizePx(it) }
            ?: (72f * resources.displayMetrics.density).toInt()
        val point = NormalizedPoint.fromScreenPoint(
            leftPx + size / 2f, topPx + size / 2f, vp.widthPx, vp.heightPx
        )
        if (markerId == 1) {
            t1Norm = point
            store.saveT1Marker(point)
        } else {
            t2Norm = point
            store.saveT2Marker(point)
        }
    }

    private fun detachOverlays() {
        dismissIntervalInputOverlay()
        mainHandler.removeCallbacks(clockRunnable)
        barController?.release()
        barController = null
        listOfNotNull(barView, intervalInputView, clockView, marker1View, marker2View).forEach { v ->
            try {
                windowManager.removeView(v)
            } catch (_: Exception) {
            }
        }
        barView = null
        intervalInputView = null
        clockView = null
        marker1View = null
        marker2View = null
        marker1Params = null
        marker2Params = null
    }

    fun notifySuccess() {
        engine.markCheckoutSuccess()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        if (::engine.isInitialized) engine.stop()
    }

    override fun onDestroy() {
        instance = null
        if (::engine.isInitialized) engine.stop()
        detachOverlays()
        ntpExecutor.shutdownNow()
        super.onDestroy()
    }
}
