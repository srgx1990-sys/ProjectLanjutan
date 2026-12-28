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
import android.view.accessibility.AccessibilityNodeInfo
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
import com.timesync.engine.TimingBounds
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

class TimesyncAccessibilityService : AccessibilityService() {

    companion object {
        private const val TOKOPEDIA_PACKAGE = "com.tokopedia.tkpd"
        private const val SHOPEE_PACKAGE = "com.shopee.id"
        private const val SHOPEE_LITE_PACKAGE = "com.shopee.lite"
        private const val TOKOPEDIA_TEMBUS_GRACE_MS = 250L
        private const val SHOPEE_TEMBUS_GRACE_MS = 250L
        private const val SHOPEE_MAX_NODE_COUNT = 500
        private const val SHOPEE_MAX_NODE_DEPTH = 24

        @Volatile
        var instance: TimesyncAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ntpExecutor = Executors.newSingleThreadExecutor()
    private val sanityExecutor = Executors.newSingleThreadExecutor()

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

        if (canShowOverlay()) {
            relaunchAndLockNtp()
        } else {
            Log.w("TimesyncService", "SYSTEM_ALERT_WINDOW belum diizinkan; overlay ditunda.")
        }
    }

    fun buildDiagnosticReport(): String {
        val lock = optimizer.currentLock()
        val readiness = optimizer.readinessBadge()
        val header = buildString {
            append("Timesync Report | GeneratedEpochMs=${System.currentTimeMillis()} | Status=$readiness")
            if (lock != null) {
                append(" | srv=${lock.bestServer} off=${lock.lockedOffsetMs}ms rtt=${lock.rttMs}ms spread=${lock.spreadMs}ms")
            }
            append(" | cfgTarget=${store.targetTimeStr} jeda=${store.t1ToT2DelayMs}ms int=${store.intervalMs}ms corr=${store.correctionMs}ms")
        }
        return engine.eventLog.formatReport(header)
    }

    fun readinessSummary(): String {
        val lock = optimizer.currentLock() ?: return "Status: ${optimizer.readinessBadge()} (tekan Launch untuk lock NTP)"
        val badge = optimizer.readinessBadge()
        return "Status: $badge | ${lock.bestServer} off=${lock.lockedOffsetMs}ms rtt=${lock.rttMs}ms"
    }

    fun probeBestNtp(onComplete: ((String) -> Unit)? = null) {
        ntpExecutor.execute {
            val result = optimizer.probeBestCandidate(rounds = 1)
            val summary = result.toOneLineSummary()
            store.lastProbeSummary = summary
            engine.eventLog.record("NTP_PROBE", "$summary | probe_ms=${result.probeMs} quorum_hosts=${result.quorumHosts.joinToString(",")} reason=${result.reason}")
            if (result.valid) runTimeIsSanityCheck(result.offsetMs)
            mainHandler.post {
                barController?.setFeedbackMessage(summary)
                onComplete?.invoke(summary)
            }
        }
    }

    fun relaunchAndLockNtp(onLockComplete: ((String) -> Unit)? = null) {
        if (!canShowOverlay()) return
        if (::engine.isInitialized) engine.stop() // Relaunch clears a latched TEMBUS state.
        detachOverlays()
        markersHiddenForExecution = false
        attachOverlays()
        mainHandler.post(clockRunnable)
        barController?.updateLockIdleLabel()

        ntpExecutor.execute {
            val result = optimizer.lockFromProbeOrFresh(maxAgeMs = 0L)
            val baseSummary = result.toOneLineSummary()
            val summary = baseSummary
            store.lastProbeSummary = summary
            Log.i("TimesyncService", "NTP locked on launch: $summary")
            val st = result.state
            val detail = if (st != null) {
                "$summary | srv=${st.bestServer} at=${st.lockedAtElapsedMs} probe_ms=${result.probeMs} quorum_hosts=${result.quorumHosts.joinToString(",")} "
            } else summary
            Log.i("TimesyncService", "NTP_LOCK $detail")
            engine.eventLog.record("NTP_LOCK", detail)
            if (result.valid) runTimeIsSanityCheck(result.offsetMs)
            mainHandler.post {
                barController?.updateLockIdleLabel()
                barController?.setFeedbackMessage(summary)
                onLockComplete?.invoke(summary)
            }
        }
    }

    /** External wall-clock comparison is diagnostic only; it never changes the locked offset or an armed deadline. */
    private fun runTimeIsSanityCheck(ntpOffsetMs: Long) {
        sanityExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("https://time.is/id/Jakarta").openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 500
                    readTimeout = 500
                    instanceFollowRedirects = true
                }
                connection.responseCode
                val serverDateMs = connection.getHeaderFieldDate("Date", 0L)
                if (serverDateMs > 0L) {
                    val expectedEpoch = System.currentTimeMillis() + ntpOffsetMs
                    val discrepancy = serverDateMs - expectedEpoch
                    val note = "source=time.is/id/Jakarta delta_ms=$discrepancy precision=HTTP-Date(1s) action=monitor_only"
                    if (abs(discrepancy) > 1500L) {
                        // This only invalidates readiness/currentLock; it never adjusts correction or an armed deadline.
                        optimizer.flagNeedsResample("time_is_discrepancy_${discrepancy}ms")
                        Log.w("TimesyncService", "TIMEIS_SANITY $note; NEEDS_RESAMPLE")
                    } else Log.i("TimesyncService", "TIMEIS_SANITY $note")
                    if (::engine.isInitialized) engine.eventLog.record("TIMEIS_SANITY", note)
                }
            } catch (e: Exception) {
                Log.d("TimesyncService", "TIMEIS_SANITY unavailable: ${e.javaClass.simpleName}")
            } finally {
                connection?.disconnect()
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
                            maxOrders = TimingBounds.MAX_ORDERS,
                            intervalMs = intervalMs,
                            t1CorrectionMs = store.correctionMs,
                            t1ToT2DelayMs = store.t1ToT2DelayMs,
                            tapDurationMs = 15L,
                            autoDetectOsLimits = true
                        ),
                        t1ExactPoint = t1Exact,
                        t2ExactPoint = t2Exact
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
            attachDraggable(m1, params) { leftPx, topPx ->
                val vp = DisplayMetricsResolver.resolve(this)
                val size = markerSizePx(m1)
                val centerX = leftPx + size / 2f
                val centerY = topPx + size / 2f
                t1Norm = NormalizedPoint.fromScreenPoint(centerX, centerY, vp.widthPx, vp.heightPx)
                store.saveT1Marker(t1Norm)
            }
            windowManager.addView(m1, params)
            marker1View = m1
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
            attachDraggable(m2, params) { leftPx, topPx ->
                val vp = DisplayMetricsResolver.resolve(this)
                val size = markerSizePx(m2)
                val centerX = leftPx + size / 2f
                val centerY = topPx + size / 2f
                t2Norm = NormalizedPoint.fromScreenPoint(centerX, centerY, vp.widthPx, vp.heightPx)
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::engine.isInitialized || !engine.isT2BurstDetectionActive()) return

        // Event text alone is insufficient on Shopee legacy screens: many Compose/custom
        // containers expose the message only through descendants of the active window.
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return
        try {
            val eventPackage = event.packageName?.toString()
            val rootPackage = root.packageName?.toString()
            val targetPackage = when {
                isShopeePackage(rootPackage) -> rootPackage
                isShopeePackage(eventPackage) -> eventPackage
                else -> return
            }

            val textParts = ArrayList<String>(event.text.size + 16)
            event.text.forEach { value ->
                if (!value.isNullOrBlank()) textParts.add(value.toString())
            }
            event.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(textParts::add)
            collectAccessibilityText(root, textParts, intArrayOf(0), 0)

            val combined = textParts.joinToString(" ").lowercase(Locale.ROOT)
            val legacyError = combined.contains("terjadi kesalahan")
            val reloadAction = combined.contains("muat ulang")
            if (legacyError || reloadAction) {
                engine.reportTembusCandidate(
                    reason = "shopee_legacy_transition",
                    graceMs = SHOPEE_TEMBUS_GRACE_MS
                )
            }
        } catch (e: Exception) {
            Log.w("TimesyncService", "Shopee accessibility traversal failed", e)
        } finally {
            try { root.recycle() } catch (_: Exception) { }
        }
    }

    private fun isShopeePackage(packageName: String?): Boolean {
        val value = packageName?.lowercase(Locale.ROOT) ?: return false
        // Includes current ID/Lite packages and older regional/application package variants.
        return value == SHOPEE_PACKAGE ||
            value == SHOPEE_LITE_PACKAGE ||
            value == "com.shopee.app" ||
            value.startsWith("com.shopee.")
    }

    private fun collectAccessibilityText(
        node: AccessibilityNodeInfo,
        output: MutableList<String>,
        visited: IntArray,
        depth: Int
    ) {
        if (depth > SHOPEE_MAX_NODE_DEPTH || visited[0] >= SHOPEE_MAX_NODE_COUNT) return
        visited[0]++

        node.text?.toString()?.takeIf { it.isNotBlank() }?.let(output::add)
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(output::add)

        val childCount = try { node.childCount } catch (_: Exception) { 0 }
        for (index in 0 until childCount) {
            if (visited[0] >= SHOPEE_MAX_NODE_COUNT) break
            val child = try { node.getChild(index) } catch (_: Exception) { null } ?: continue
            try {
                collectAccessibilityText(child, output, visited, depth + 1)
            } finally {
                try { child.recycle() } catch (_: Exception) { }
            }
        }
    }

    override fun onInterrupt() {
        if (::engine.isInitialized) engine.stop()
    }

    override fun onDestroy() {
        instance = null
        if (::engine.isInitialized) engine.stop()
        detachOverlays()
        ntpExecutor.shutdownNow()
        sanityExecutor.shutdownNow()
        super.onDestroy()
    }
}
