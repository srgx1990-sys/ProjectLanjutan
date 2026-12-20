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
            val tenth = (cal.get(Calendar.MILLISECOND) / 100)
            clockView?.text = String.format(Locale.US, "%02d:%02d:%02d.%d", h, m, s, tenth)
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

        if (canShowOverlay()) {
            relaunchAndLockNtp()
        } else {
            Log.w("TimesyncService", "SYSTEM_ALERT_WINDOW belum diizinkan; overlay ditunda.")
        }
    }

    fun relaunchAndLockNtp() {
        if (!canShowOverlay()) return
        detachOverlays()
        markersHiddenForExecution = false
        attachOverlays()
        mainHandler.post(clockRunnable)
        optimizer.clearLock()
        barController?.updateLockIdleLabel()

        ntpExecutor.execute {
            val lock = optimizer.findBestAndLock()
            Log.i("TimesyncService", "NTP locked on launch/relaunch: ${lock?.bestServer} rtt=${lock?.rttMs}ms")
            engine.eventLog.record("NTP_LOCK", "${lock?.bestServer ?: "FAIL"} rtt=${lock?.rttMs ?: -1}ms")
            mainHandler.post { barController?.updateLockIdleLabel() }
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

    private fun attachOverlays() {
        val inflater = LayoutInflater.from(this)
        val viewport = DisplayMetricsResolver.resolve(this)

        if (barView == null) {
            val view = inflater.inflate(R.layout.overlay_timesync, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = 90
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
                        respectInsets = false
                    )
                },
                onStartSpamT2 = { intervalMs ->
                    engine.startContinuousSpamT2(
                        t2PointProvider = {
                            val vp = DisplayMetricsResolver.resolve(this)
                            t2Norm.toScreenPoint(vp.widthPx, vp.heightPx)
                        },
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
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 24
                y = 220
            }
            attachDraggable(tv, params)
            windowManager.addView(tv, params)
            clockView = tv
        }

        if (marker1View == null) {
            val m1 = inflater.inflate(R.layout.overlay_marker_1, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (t1Norm.xRatio * viewport.widthPx).toInt()
                y = (t1Norm.yRatio * viewport.heightPx).toInt()
            }
            attachDraggable(m1, params) { px, py ->
                val vp = DisplayMetricsResolver.resolve(this)
                t1Norm = NormalizedPoint.fromScreenPoint(px, py, vp.widthPx, vp.heightPx)
                store.saveT1Marker(t1Norm)
            }
            windowManager.addView(m1, params)
            marker1View = m1
        }

        if (marker2View == null) {
            val m2 = inflater.inflate(R.layout.overlay_marker_2, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (t2Norm.xRatio * viewport.widthPx).toInt()
                y = (t2Norm.yRatio * viewport.heightPx).toInt()
            }
            attachDraggable(m2, params) { px, py ->
                val vp = DisplayMetricsResolver.resolve(this)
                t2Norm = NormalizedPoint.fromScreenPoint(px, py, vp.widthPx, vp.heightPx)
                store.saveT2Marker(t2Norm)
            }
            windowManager.addView(m2, params)
            marker2View = m2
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
                    params.x = (params.x + (event.rawX - lastX).toInt()).coerceAtLeast(0)
                    params.y = (params.y + (event.rawY - lastY).toInt()).coerceAtLeast(0)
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
