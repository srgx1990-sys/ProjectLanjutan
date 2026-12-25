package com.timesync.engine

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    private val onRunSinglePairTest: () -> Unit,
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
    private val btnTest: Button = root.findViewById(R_id("btnTest"))
    private val btnMinimize: TextView = root.findViewById(R_id("btnMinimize"))
    private val btnClose: ImageButton = root.findViewById(R_id("btnClose"))
    private val tvFeedback: TextView = root.findViewById(R_id("tvFeedback"))

    @Volatile private var armedTargetEpochMs: Long? = null
    @Volatile private var latestTelemetry: SequenceTelemetry? = null

    private val countdownRunnable = object : Runnable {
        override fun run() {
            val target = armedTargetEpochMs
            val lock = optimizer.currentLock()
            val tel = latestTelemetry

            if (target != null && lock != null && engine.currentMode() == SessionMode.SCHEDULED_WAR) {
                val nowEpoch = lock.syncedEpochNow(SystemClock.elapsedRealtime())
                val remainingMs = target - nowEpoch
                if (remainingMs > 0L) {
                    val sec = remainingMs / 1000L
                    val ms = remainingMs % 1000L
                    val label = String.format(Locale.US, "-%ds.%03d", sec, ms)
                    tvStatus.text = label
                    tvMiniStatus.text = "Skipper • $label"
                } else if (tel?.outcome == ChainOutcome.TEMBUS) {
                    tvStatus.text = "TEMBUS!"
                    tvMiniStatus.text = "Skipper • TEMBUS!"
                    armedTargetEpochMs = null
                    onActiveStateChanged(false)
                } else if (tel != null && tel.t2Dispatched > 0) {
                    val label = "ORDER #${tel.t2Dispatched}"
                    tvStatus.text = label
                    tvMiniStatus.text = "Skipper • $label"
                } else {
                    tvStatus.text = "WAIT T1"
                    tvMiniStatus.text = "Skipper • WAIT T1"
                }
            } else if (lock == null && engine.currentMode() == SessionMode.NONE && armedTargetEpochMs == null) {
                tvStatus.text = "NO-LOCK"
                tvMiniStatus.text = "Skipper • NO-LOCK"
            }
            mainHandler.postDelayed(this, 33L)
        }
    }

    init {
        refreshIntervalBadge(getIntervalMs())
        btnTest.text = "Test"
        updateLockIdleLabel()
        renderWarToggle(isActive = false)
        renderSpamToggle(isActive = false)

        tvIntervalBadge.setOnClickListener {
            if (armedTargetEpochMs != null || engine.isAnyModeRunning()) return@setOnClickListener
            onRequestEditInterval(getIntervalMs())
        }

        btnToggle.setOnClickListener {
            val isWarActive = armedTargetEpochMs != null || engine.isSessionRunning()
            if (isWarActive) {
                armedTargetEpochMs = null
                engine.stop()
                renderWarToggle(isActive = false)
                onActiveStateChanged(false)
            } else {
                if (engine.isAnyModeRunning()) {
                    setBusyFeedback("Test/Spam sedang berjalan. Hentikan sesi aktif sebelum MULAI.")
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

        btnTest.setOnClickListener {
            if (armedTargetEpochMs != null || engine.isAnyModeRunning()) {
                setBusyFeedback("Test hanya bisa dijalankan saat MULAI dan Spam tidak aktif.")
                return@setOnClickListener
            }
            renderSpamToggle(isActive = false)
            renderWarToggle(isActive = false)
            onActiveStateChanged(true)
            onRunSinglePairTest()
        }

        btnMinimize.setOnClickListener { setMinimized(true) }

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
            refreshIntervalBadge(telemetry.intervalMs)
            when (telemetry.outcome) {
                ChainOutcome.TEMBUS -> {
                    armedTargetEpochMs = null
                    tvStatus.text = "TEMBUS!"
                    tvMiniStatus.text = "Skipper • TEMBUS!"
                    renderWarToggle(isActive = false)
                    renderSpamToggle(isActive = false)
                    onActiveStateChanged(false)
                }
                ChainOutcome.COMPLETED_MAX, ChainOutcome.STOPPED, ChainOutcome.IDLE -> {
                    armedTargetEpochMs = null
                    tvStatus.text = telemetry.statusLabel
                    tvMiniStatus.text = "Skipper • ${telemetry.statusLabel}"
                    renderWarToggle(isActive = false)
                    renderSpamToggle(isActive = false)
                    onActiveStateChanged(false)
                }
                ChainOutcome.SPAMMING -> {
                    tvStatus.text = telemetry.statusLabel
                    tvMiniStatus.text = "Skipper • ${telemetry.statusLabel}"
                    renderWarToggle(isActive = false)
                    renderSpamToggle(isActive = true)
                    onActiveStateChanged(true)
                }
                ChainOutcome.RUNNING -> {
                    if (telemetry.mode == SessionMode.DRY_RUN_TEST) {
                        tvStatus.text = telemetry.statusLabel
                        tvMiniStatus.text = "Skipper • ${telemetry.statusLabel}"
                    } else if (armedTargetEpochMs == null || telemetry.t2Dispatched > 0) {
                        tvStatus.text = telemetry.statusLabel
                        tvMiniStatus.text = "Skipper • ${telemetry.statusLabel}"
                    }
                    renderSpamToggle(isActive = false)
                    renderWarToggle(isActive = telemetry.mode == SessionMode.SCHEDULED_WAR)
                    onActiveStateChanged(true)
                }
            }
            val fb = telemetry.lastErrorFeedback
            if (fb.isNullOrBlank()) {
                tvFeedback.visibility = View.GONE
            } else {
                tvFeedback.visibility = View.VISIBLE
                tvFeedback.text = fb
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
        if (engine.currentMode() == SessionMode.NONE && armedTargetEpochMs == null) {
            tvStatus.text = label
            tvMiniStatus.text = "Skipper • $label"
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
            tvMiniStatus.text = "Skipper • ${tvStatus.text}"
        } else {
            barMinimized.visibility = View.GONE
            barCapsule.visibility = View.VISIBLE
        }
    }

    fun release() {
        mainHandler.removeCallbacks(countdownRunnable)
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
