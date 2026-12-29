package com.timesync.engine

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

class TimesyncOverlayController(
    private val root: View,
    private val optimizer: NtpLatencyOptimizer,
    private val engine: OrderChainEngine,
    private val getTargetEpochMs: () -> Long,
    private val getIntervalMs: () -> Long,
    private val onRequestEditInterval: (Long) -> Unit,
    private val onStartScheduledWar: (LockedClockState, Long, Long) -> Unit,
    private val onStartSpamT2: (Long) -> Unit,
    private val onActiveStateChanged: (Boolean) -> Unit,
    private val onCloseOverlay: () -> Unit,
    private val onDragBar: (Float, Float) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val barCapsule: View = root.findViewById(R_id("barCapsule"))
    private val barMinimized: View = root.findViewById(R_id("barMinimized"))
    private val tvMiniStatus: TextView = root.findViewById(R_id("tvMiniStatus"))
    private val tvStatus: TextView = root.findViewById(R_id("tvStatus"))
    private val btnToggle: Button = root.findViewById(R_id("btnToggleStartStop"))
    private val btnToggleSpam: Button = root.findViewById(R_id("btnToggleSpam"))
    private val tvIntervalBadge: TextView = root.findViewById(R_id("tvIntervalBadge"))
    private val tvClockWhole: TextView = root.findViewById(R_id("tvClockWhole"))
    private val tvClockMillis: TextView = root.findViewById(R_id("tvClockMillis"))
    private val btnCurtain: ImageButton = root.findViewById(R_id("btnCurtain"))
    private val btnMinimize: ImageButton = root.findViewById(R_id("btnMinimize"))
    private val btnClose: ImageButton = root.findViewById(R_id("btnClose"))
    private val curtainHitZone: View = root.findViewById(R_id("curtainHitZone"))

    @Volatile private var armedTargetEpochMs: Long? = null
    @Volatile private var latestTelemetry: SequenceTelemetry? = null
    @Volatile private var curtainHidden = false
    @Volatile private var tembusLatched = false
    private var lastStatusRenderElapsed = 0L
    private var pendingTelemetry: SequenceTelemetry? = null

    private val telemetryRenderRunnable = Runnable {
        val telemetry = pendingTelemetry ?: return@Runnable
        pendingTelemetry = null
        lastStatusRenderElapsed = SystemClock.elapsedRealtime()
        renderTelemetry(telemetry)
    }

    // Clock and countdown ticker are independent of capsule/minimized/curtain visibility.
    // They keep updating the same attached view instances while those views are hidden.
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock(optimizer.currentLock()?.syncedEpochNow(SystemClock.elapsedRealtime())
                ?: System.currentTimeMillis())
            renderCountdownTick()
            mainHandler.postDelayed(this, 50L)
        }
    }

    private fun renderCountdownTick() {
        val telemetry = latestTelemetry ?: return
        if (telemetry.phase != ChainPhase.ARMED) return
        val target = armedTargetEpochMs ?: return
        val lock = optimizer.currentLock() ?: return
        val remainingMs = (target - lock.syncedEpochNow(SystemClock.elapsedRealtime())).coerceAtLeast(0L)
        val seconds = remainingMs / 1000L
        val millis = remainingMs % 1000L
        tvStatus.text = if (remainingMs > 0L) String.format(Locale.US, "-%d.%03ds", seconds, millis) else "ARMED"
        tvMiniStatus.text = if (remainingMs > 0L) {
            String.format(Locale.US, "Skipper • ARMED • -%02d:%02d.%03d", seconds / 60L, seconds % 60L, millis)
        } else "Skipper • ARMED"
    }

    private fun refreshVisibleTelemetry() {
        val telemetry = latestTelemetry ?: return
        setStatusText(formatStatusLabel(telemetry))
        if (telemetry.phase == ChainPhase.ARMED) renderCountdownTick()
        updateClock(optimizer.currentLock()?.syncedEpochNow(SystemClock.elapsedRealtime())
            ?: System.currentTimeMillis())
    }

    private fun setStatusText(label: String) {
        tvStatus.text = label
        tvMiniStatus.text = "Skipper • $label"
    }

    private fun formatStatusLabel(telemetry: SequenceTelemetry): String = when (telemetry.phase) {
        ChainPhase.ARMED -> "ARMED"
        ChainPhase.T1_DISP -> "T1_DISP"
        ChainPhase.JEDA -> "JEDA"
        ChainPhase.T2_BURST -> if (telemetry.mode == SessionMode.SCHEDULED_WAR) {
            "Order #${(telemetry.t2Slot + 1).coerceIn(1, TimingBounds.MAX_ORDERS)}"
        } else "SPAM #${telemetry.t2Dispatched}"
        ChainPhase.TEMBUS -> "TEMBUS!"
        ChainPhase.STOP -> "STOP"
        ChainPhase.DONE -> if (tembusLatched) "TEMBUS!" else "DONE"
        ChainPhase.IDLE -> telemetry.statusLabel
    }

    private fun renderTelemetry(telemetry: SequenceTelemetry) {
        if (telemetry.phase == ChainPhase.TEMBUS) tembusLatched = true
        if (telemetry.phase == ChainPhase.STOP) tembusLatched = false
        setStatusText(formatStatusLabel(telemetry))
        when (telemetry.phase) {
            ChainPhase.ARMED -> {
                renderWarToggle(true); renderSpamToggle(false)
                onActiveStateChanged(true)
            }
            ChainPhase.T1_DISP, ChainPhase.JEDA -> {
                renderWarToggle(telemetry.mode == SessionMode.SCHEDULED_WAR)
                renderSpamToggle(false)
                onActiveStateChanged(telemetry.isRunning)
            }
            ChainPhase.T2_BURST -> {
                renderWarToggle(telemetry.mode == SessionMode.SCHEDULED_WAR)
                renderSpamToggle(telemetry.mode == SessionMode.CONTINUOUS_SPAM)
                onActiveStateChanged(telemetry.isRunning)
            }
            ChainPhase.TEMBUS -> {
                armedTargetEpochMs = null
                renderWarToggle(true); renderSpamToggle(false)
                onActiveStateChanged(false)
                showCurtain("TEMBUS")
            }
            ChainPhase.STOP -> {
                armedTargetEpochMs = null
                renderWarToggle(false); renderSpamToggle(false)
                onActiveStateChanged(false)
                showCurtain("STOP")
            }
            ChainPhase.DONE -> {
                armedTargetEpochMs = null
                renderWarToggle(false); renderSpamToggle(false)
                onActiveStateChanged(false)
                showCurtain(if (tembusLatched) "T2_BURST_DONE_TEMBUS" else "T2_BURST_DONE")
            }
            ChainPhase.IDLE -> {
                renderWarToggle(false)
                renderSpamToggle(telemetry.mode == SessionMode.CONTINUOUS_SPAM)
                onActiveStateChanged(telemetry.isRunning)
            }
        }
        if (!telemetry.lastErrorFeedback.isNullOrBlank()) showCurtain("ERROR")
        refreshIntervalBadge(telemetry.intervalMs)
    }

    init {
        refreshIntervalBadge(getIntervalMs())
        updateLockIdleLabel()
        renderWarToggle(false)
        renderSpamToggle(false)
        curtainHitZone.alpha = 0f
        curtainHitZone.visibility = View.GONE
        curtainHitZone.isClickable = true
        curtainHitZone.setOnClickListener { showCurtain("tap_unroll") }

        tvIntervalBadge.setOnClickListener {
            if (armedTargetEpochMs != null || engine.isAnyModeRunning()) return@setOnClickListener
            onRequestEditInterval(getIntervalMs())
        }
        btnToggle.setOnClickListener {
            val active = armedTargetEpochMs != null || engine.isSessionRunning() ||
                latestTelemetry?.phase == ChainPhase.TEMBUS
            if (active) {
                armedTargetEpochMs = null
                engine.stop()
                renderWarToggle(false)
                onActiveStateChanged(false)
                showCurtain("STOP")
            } else {
                if (engine.isAnyModeRunning()) {
                    setStatusText("SESI AKTIF")
                    return@setOnClickListener
                }
                val lock = optimizer.currentLock()
                if (lock == null) {
                    setStatusText("NO-LOCK")
                    return@setOnClickListener
                }
                val target = try { getTargetEpochMs() } catch (_: IllegalArgumentException) {
                    setStatusText("WAKTU INVALID")
                    return@setOnClickListener
                }
                val interval = getIntervalMs()
                armedTargetEpochMs = target
                refreshIntervalBadge(interval)
                renderSpamToggle(false)
                renderWarToggle(true)
                onActiveStateChanged(true)
                onStartScheduledWar(lock, target, interval)
            }
        }
        btnToggleSpam.setOnClickListener {
            if (engine.isSpamRunning()) {
                engine.stop()
                renderSpamToggle(false)
                onActiveStateChanged(false)
                showCurtain("STOP")
            } else {
                if (tembusLatched || engine.isAnyModeRunning() || armedTargetEpochMs != null) {
                    setStatusText(if (tembusLatched) "TEMBUS! • STOP" else "SESI AKTIF")
                    return@setOnClickListener
                }
                val interval = getIntervalMs()
                refreshIntervalBadge(interval)
                renderWarToggle(false)
                renderSpamToggle(true)
                onActiveStateChanged(true)
                onStartSpamT2(interval)
            }
        }
        btnCurtain.setOnClickListener {
            btnCurtain.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            hideCurtain()
        }
        btnMinimize.setOnClickListener {
            btnMinimize.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            setMinimized(true)
        }
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var moved = false
        barMinimized.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    lastX = event.rawX; lastY = event.rawY; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - downX) > 10f || abs(event.rawY - downY) > 10f) moved = true
                    onDragBar(event.rawX - lastX, event.rawY - lastY)
                    lastX = event.rawX; lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_UP -> { if (!moved) setMinimized(false); true }
                else -> false
            }
        }
        btnClose.setOnClickListener {
            btnClose.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            armedTargetEpochMs = null
            engine.stop()
            onActiveStateChanged(false)
            onCloseOverlay()
        }
        var dragX = 0f
        var dragY = 0f
        barCapsule.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dragX = event.rawX; dragY = event.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragX; val dy = event.rawY - dragY
                    dragX = event.rawX; dragY = event.rawY
                    onDragBar(dx, dy); true
                }
                else -> false
            }
        }
        engine.setListener { telemetry ->
            latestTelemetry = telemetry
            if (telemetry.phase == ChainPhase.T2_BURST) {
                val delay = (80L - (SystemClock.elapsedRealtime() - lastStatusRenderElapsed)).coerceAtLeast(0L)
                pendingTelemetry = telemetry
                mainHandler.removeCallbacks(telemetryRenderRunnable)
                if (delay == 0L) telemetryRenderRunnable.run()
                else mainHandler.postDelayed(telemetryRenderRunnable, delay)
            } else {
                pendingTelemetry = null
                mainHandler.removeCallbacks(telemetryRenderRunnable)
                renderTelemetry(telemetry)
            }
        }
        mainHandler.post(clockRunnable)
    }

    fun updateClock(epochMs: Long) {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMs }
        tvClockWhole.text = String.format(Locale.US, "%02d:%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND))
        tvClockMillis.text = String.format(Locale.US, ".%02d", cal.get(Calendar.MILLISECOND) / 10)
    }

    private fun logCurtain(event: String, reason: String) {
        val location = IntArray(2)
        root.getLocationOnScreen(location)
        engine.eventLog.record(event,
            "x=${location[0]} y=${location[1]} width=${root.width} height=${root.height} reason=$reason")
    }

    private fun hideCurtain() {
        if (curtainHidden) return
        if (root.width <= 0 || root.height <= 0) return
        curtainHidden = true
        logCurtain("CURTAIN_HIDE", "user")
        barCapsule.visibility = View.GONE
        barMinimized.visibility = View.GONE
        curtainHitZone.visibility = View.VISIBLE
        curtainHitZone.alpha = 0f
        curtainHitZone.isClickable = true
        root.requestLayout()
    }

    private fun showCurtain(reason: String) {
        if (!curtainHidden) return
        curtainHidden = false
        logCurtain("CURTAIN_SHOW", reason)
        curtainHitZone.visibility = View.GONE
        barCapsule.visibility = View.VISIBLE
        barMinimized.visibility = View.GONE
        refreshVisibleTelemetry()
        root.requestLayout()
    }

    private fun setMinimized(minimize: Boolean) {
        if (curtainHidden) return
        barCapsule.visibility = if (minimize) View.GONE else View.VISIBLE
        barMinimized.visibility = if (minimize) View.VISIBLE else View.GONE
        if (!minimize) refreshVisibleTelemetry()
        else refreshVisibleTelemetry()
    }

    fun updateLockIdleLabel() {
        val lock = optimizer.currentLock()
        if (engine.currentMode() == SessionMode.NONE && armedTargetEpochMs == null &&
            latestTelemetry?.phase != ChainPhase.TEMBUS) {
            setStatusText(if (lock == null) "NO-LOCK" else "±${lock.rttMs}ms")
        }
    }

    fun refreshIntervalBadge(intervalMs: Long) { tvIntervalBadge.text = "${intervalMs}ms" }

    fun setFeedbackMessage(message: String) {
        if (message.isNotBlank() && engine.currentMode() == SessionMode.NONE && !tembusLatched) setStatusText(message)
    }

    private fun renderWarToggle(active: Boolean) {
        btnToggle.text = if (active) "STOP" else "MULAI"
        btnToggle.setBackgroundResource(R_drawable(if (active) "bg_btn_stop" else "bg_btn_mulai"))
        btnToggle.setTextColor(Color.WHITE)
    }

    private fun renderSpamToggle(active: Boolean) {
        btnToggleSpam.text = if (active) "Stop" else "Spam"
        btnToggleSpam.setBackgroundResource(R_drawable(if (active) "bg_btn_stop" else "bg_btn_spam"))
        btnToggleSpam.setTextColor(if (active) Color.WHITE else Color.rgb(17, 17, 17))
    }

    fun release() {
        mainHandler.removeCallbacks(clockRunnable)
        mainHandler.removeCallbacks(telemetryRenderRunnable)
        pendingTelemetry = null
    }

    private fun R_id(name: String): Int = root.resources.getIdentifier(name, "id", root.context.packageName)
    private fun R_drawable(name: String): Int = root.resources.getIdentifier(name, "drawable", root.context.packageName)
}
