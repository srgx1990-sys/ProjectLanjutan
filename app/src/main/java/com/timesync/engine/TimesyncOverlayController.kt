package com.timesync.engine

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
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
    private val btnMinimize: ImageButton = root.findViewById(R_id("btnMinimize"))
    private val btnClose: ImageButton = root.findViewById(R_id("btnClose"))
    private val tvFeedback: TextView = root.findViewById(R_id("tvFeedback"))

    @Volatile private var armedTargetEpochMs: Long? = null
    @Volatile private var latestTelemetry: SequenceTelemetry? = null

    private val countdownRunnable = object : Runnable {
        override fun run() {
            val tel = latestTelemetry
            if (tel?.phase == ChainPhase.ARMED) {
                setStatusText(formatStatusLabel(tel))
            } else if (tel == null && engine.currentMode() == SessionMode.NONE && armedTargetEpochMs == null) {
                val lock = optimizer.currentLock()
                setStatusText(if (lock == null) "NO-LOCK" else "±${lock.rttMs}ms")
            }
            mainHandler.postDelayed(this, 100L)
        }
    }

    private var lastStatusRenderElapsed = 0L
    private var pendingTelemetry: SequenceTelemetry? = null
    private val telemetryRenderRunnable = Runnable {
        val telemetry = pendingTelemetry ?: return@Runnable
        pendingTelemetry = null
        lastStatusRenderElapsed = SystemClock.elapsedRealtime()
        renderTelemetry(telemetry)
    }

    private fun setStatusText(label: String) {
        tvStatus.text = label
        tvMiniStatus.text = "Skipper • $label"
    }

    /** One formatter is the source of truth for both full and minimized capsules. */
    private fun formatStatusLabel(telemetry: SequenceTelemetry): String = when (telemetry.phase) {
        ChainPhase.ARMED -> {
            val target = armedTargetEpochMs
            val lock = optimizer.currentLock()
            if (target != null && lock != null) {
                val remainingMs = target - lock.syncedEpochNow(SystemClock.elapsedRealtime())
                if (remainingMs > 0L) String.format(Locale.US, "ARMED • -%ds.%03d", remainingMs / 1000L, remainingMs % 1000L)
                else "ARMED"
            } else "ARMED"
        }
        ChainPhase.T1_DISP -> "T1_DISP"
        ChainPhase.JEDA -> "JEDA"
        ChainPhase.T2_BURST -> if (telemetry.mode == SessionMode.SCHEDULED_WAR) {
            "Order #${(telemetry.t2Slot + 1).coerceIn(1, TimingBounds.MAX_ORDERS)}"
        } else "SPAM #${telemetry.t2Dispatched}"
        ChainPhase.TEMBUS -> "TEMBUS!"
        ChainPhase.STOP -> "STOP"
        ChainPhase.DONE -> "DONE"
        ChainPhase.IDLE -> telemetry.statusLabel
    }

    private fun renderTelemetry(telemetry: SequenceTelemetry) {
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
                val isScheduledWar = telemetry.mode == SessionMode.SCHEDULED_WAR
                renderWarToggle(isScheduledWar)
                renderSpamToggle(telemetry.mode == SessionMode.CONTINUOUS_SPAM)
                onActiveStateChanged(telemetry.isRunning)
            }
            ChainPhase.TEMBUS -> {
                armedTargetEpochMs = null
                renderWarToggle(true); renderSpamToggle(false)
                onActiveStateChanged(false)
            }
            ChainPhase.STOP, ChainPhase.DONE -> {
                armedTargetEpochMs = null
                renderWarToggle(false); renderSpamToggle(false)
                onActiveStateChanged(false)
            }
            ChainPhase.IDLE -> {
                renderWarToggle(false)
                renderSpamToggle(telemetry.mode == SessionMode.CONTINUOUS_SPAM)
                onActiveStateChanged(telemetry.isRunning)
            }
        }
        refreshIntervalBadge(telemetry.intervalMs)
        val feedback = telemetry.lastErrorFeedback
        if (feedback.isNullOrBlank()) tvFeedback.visibility = View.GONE
        else { tvFeedback.visibility = View.VISIBLE; tvFeedback.text = feedback }
    }

    init {
        refreshIntervalBadge(getIntervalMs())
        updateLockIdleLabel()
        renderWarToggle(isActive = false)
        renderSpamToggle(isActive = false)

        tvIntervalBadge.setOnClickListener {
            if (armedTargetEpochMs != null || engine.isAnyModeRunning()) return@setOnClickListener
            onRequestEditInterval(getIntervalMs())
        }

        btnToggle.setOnClickListener {
            val isWarActive = armedTargetEpochMs != null || engine.isSessionRunning() || latestTelemetry?.phase == ChainPhase.TEMBUS
            if (isWarActive) {
                armedTargetEpochMs = null
                engine.stop()
                renderWarToggle(isActive = false)
                onActiveStateChanged(false)
            } else {
                if (engine.isAnyModeRunning()) {
                    setBusyFeedback("Spam sedang berjalan. Hentikan sesi aktif sebelum MULAI.")
                    return@setOnClickListener
                }
                val lock = optimizer.currentLock()
                if (lock == null) {
                    tvStatus.text = "NO-LOCK"
                    tvFeedback.visibility = View.VISIBLE
                    tvFeedback.text = "Relaunch floating dari MainActivity untuk mengunci NTP."
                    return@setOnClickListener
                }
                val target = try {
                    getTargetEpochMs()
                } catch (e: IllegalArgumentException) {
                    tvStatus.text = "WAKTU INVALID"
                    tvFeedback.visibility = View.VISIBLE
                    tvFeedback.text = e.message
                        ?: "Format jadwal tidak valid. Gunakan HH:mm:ss atau HH:mm:ss.SSS."
                    return@setOnClickListener
                }
                val interval = getIntervalMs()
                armedTargetEpochMs = target
                refreshIntervalBadge(interval)
                renderSpamToggle(isActive = false)
                renderWarToggle(isActive = true)
                onActiveStateChanged(true)
                onStartScheduledWar(lock, target, interval)
            }
        }

        btnToggleSpam.setOnClickListener {
            if (engine.isSpamRunning()) {
                engine.stop()
                renderSpamToggle(isActive = false)
                onActiveStateChanged(false)
            } else {
                if (latestTelemetry?.phase == ChainPhase.TEMBUS) {
                    setBusyFeedback("TEMBUS aktif. Tekan STOP pada kapsul sebelum memulai sesi baru.")
                    return@setOnClickListener
                }
                if (engine.isAnyModeRunning() || armedTargetEpochMs != null) {
                    setBusyFeedback("Sesi lain sedang berjalan. Hentikan sesi aktif sebelum Spam.")
                    return@setOnClickListener
                }
                armedTargetEpochMs = null
                val interval = getIntervalMs()
                refreshIntervalBadge(interval)
                renderWarToggle(isActive = false)
                renderSpamToggle(isActive = true)
                onActiveStateChanged(true)
                onStartSpamT2(interval)
            }
        }

        btnMinimize.setOnClickListener {
            btnMinimize.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            setMinimized(true)
        }

        var miniDownX = 0f
        var miniDownY = 0f
        var miniLastX = 0f
        var miniLastY = 0f
        var miniMoved = false
        barMinimized.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    miniDownX = event.rawX
                    miniDownY = event.rawY
                    miniLastX = event.rawX
                    miniLastY = event.rawY
                    miniMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - miniLastX
                    val dy = event.rawY - miniLastY
                    if (abs(event.rawX - miniDownX) > 10f || abs(event.rawY - miniDownY) > 10f) {
                        miniMoved = true
                    }
                    miniLastX = event.rawX
                    miniLastY = event.rawY
                    onDragBar(dx, dy)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!miniMoved) setMinimized(false)
                    true
                }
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

        var lastRawX = 0f
        var lastRawY = 0f
        barCapsule.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    onDragBar(dx, dy)
                    return@setOnTouchListener true
                }
            }
            false
        }

        engine.setListener { telemetry ->
            latestTelemetry = telemetry
            if (telemetry.phase == ChainPhase.T2_BURST) {
                val now = SystemClock.elapsedRealtime()
                val delay = (120L - (now - lastStatusRenderElapsed)).coerceAtLeast(0L)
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

        mainHandler.post(countdownRunnable)
    }

    private fun setBusyFeedback(message: String) {
        tvFeedback.visibility = View.VISIBLE
        tvFeedback.text = message
    }

    fun updateLockIdleLabel() {
        val lock = optimizer.currentLock()
        val label = if (lock != null) "±${lock.rttMs}ms" else "NO-LOCK"
        if (engine.currentMode() == SessionMode.NONE && armedTargetEpochMs == null &&
            latestTelemetry?.phase != ChainPhase.TEMBUS) {
            setStatusText(label)
        }
    }

    fun refreshIntervalBadge(intervalMs: Long) {
        tvIntervalBadge.text = "${intervalMs}ms"
    }

    fun setFeedbackMessage(message: String) {
        if (message.isBlank()) {
            tvFeedback.visibility = View.GONE
        } else {
            tvFeedback.visibility = View.VISIBLE
            tvFeedback.text = message
        }
    }

    private fun setMinimized(minimize: Boolean) {
        if (minimize) {
            barCapsule.visibility = View.GONE
            barMinimized.visibility = View.VISIBLE
            val telemetry = latestTelemetry
            if (telemetry != null) setStatusText(formatStatusLabel(telemetry))
            else setStatusText(tvStatus.text.toString())
        } else {
            barMinimized.visibility = View.GONE
            barCapsule.visibility = View.VISIBLE
        }
    }

    fun release() {
        mainHandler.removeCallbacks(countdownRunnable)
        mainHandler.removeCallbacks(telemetryRenderRunnable)
        pendingTelemetry = null
    }

    private fun renderWarToggle(isActive: Boolean) {
        if (isActive) {
            btnToggle.text = "STOP"
            btnToggle.setBackgroundResource(R_drawable("bg_btn_stop"))
        } else {
            btnToggle.text = "MULAI"
            btnToggle.setBackgroundResource(R_drawable("bg_btn_mulai"))
        }
    }

    private fun renderSpamToggle(isActive: Boolean) {
        if (isActive) {
            btnToggleSpam.text = "Stop"
            btnToggleSpam.setBackgroundResource(R_drawable("bg_btn_stop"))
        } else {
            btnToggleSpam.text = "Spam"
            btnToggleSpam.setBackgroundResource(R_drawable("bg_btn_spam"))
        }
    }

    private fun R_id(name: String): Int =
        root.resources.getIdentifier(name, "id", root.context.packageName)

    private fun R_drawable(name: String): Int =
        root.resources.getIdentifier(name, "drawable", root.context.packageName)
}
