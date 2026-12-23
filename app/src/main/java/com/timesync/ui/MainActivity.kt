package com.timesync.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.timesync.R
import com.timesync.engine.TimesyncConfigStore
import com.timesync.service.TimesyncAccessibilityService
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: TimesyncConfigStore
    private lateinit var tvPermissionStatus: TextView
    private lateinit var tvNtpTelemetry: TextView
    private lateinit var etTargetTime: EditText
    private lateinit var tvSchedulePreview: TextView
    private lateinit var etIntervalMs: EditText
    private lateinit var etT1ToT2DelayMs: EditText
    private lateinit var etCorrectionMs: EditText
    private lateinit var tvReadinessStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = TimesyncConfigStore(this)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvNtpTelemetry = findViewById(R.id.tvNtpTelemetry)
        etTargetTime = findViewById(R.id.etTargetTime)
        tvSchedulePreview = findViewById(R.id.tvSchedulePreview)
        etIntervalMs = findViewById(R.id.etIntervalMs)
        etT1ToT2DelayMs = findViewById(R.id.etT1ToT2DelayMs)
        etCorrectionMs = findViewById(R.id.etCorrectionMs)
        tvReadinessStatus = findViewById(R.id.tvReadinessStatus)

        etTargetTime.setText(store.targetTimeStr)
        etIntervalMs.setText(store.intervalMs.toString())
        etT1ToT2DelayMs.setText(store.t1ToT2DelayMs.toString())
        etCorrectionMs.setText(store.correctionMs.toString())
        tvNtpTelemetry.text = store.lastProbeSummary
        updateSchedulePreview()

        findViewById<Button>(R.id.btnProbeNtp).setOnClickListener {
            val svc = TimesyncAccessibilityService.instance
            if (svc == null) {
                Toast.makeText(this, "Aktifkan Accessibility Service terlebih dahulu.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            tvNtpTelemetry.text = "Probe NTP berjalan (mencari best time)..."
            svc.probeBestNtp { summary ->
                store.lastProbeSummary = summary
                tvNtpTelemetry.text = summary
                Toast.makeText(this, summary, Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnSaveSchedule).setOnClickListener {
            savePrefs()
            updateSchedulePreview()
            Toast.makeText(this, "Jadwal & jeda T1→T2 tersimpan", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnLaunchOverlay).setOnClickListener {
            savePrefs()
            updateSchedulePreview()
            val svc = TimesyncAccessibilityService.instance
            if (svc != null) {
                svc.relaunchAndLockNtp { summary ->
                    store.lastProbeSummary = summary
                    tvNtpTelemetry.text = summary
                }
                Toast.makeText(this, "Floating & Marker di-relaunch, mengunci NTP terbaik...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Aktifkan Accessibility Service terlebih dahulu.", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnOverlayPermission).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }

        findViewById<Button>(R.id.btnAccessibilitySettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnBatterySettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }

        findViewById<Button>(R.id.btnCopyReport).setOnClickListener {
            val svc = TimesyncAccessibilityService.instance
            if (svc == null) {
                Toast.makeText(this, "Service belum aktif; belum ada log sesi.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val report = svc.buildDiagnosticReport()
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Timesync Report", report))
            Toast.makeText(this, "Laporan sesi disalin ke clipboard.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun savePrefs() {
        store.targetTimeStr = etTargetTime.text.toString()
        store.intervalMs = etIntervalMs.text.toString().toLongOrNull() ?: store.intervalMs
        store.t1ToT2DelayMs = etT1ToT2DelayMs.text.toString().toLongOrNull() ?: store.t1ToT2DelayMs
        store.correctionMs = etCorrectionMs.text.toString().toLongOrNull() ?: store.correctionMs
    }

    private fun updateSchedulePreview() {
        val now = System.currentTimeMillis()
        try {
            val (targetMs, nextDay) = store.resolveTargetEpochMs(now, etTargetTime.text.toString())
            val diff = (targetMs - now).coerceAtLeast(0L)
            val h = diff / 3_600_000L
            val m = (diff % 3_600_000L) / 60_000L
            val s = (diff % 60_000L) / 1000L
            val note = if (nextDay) " (besok)" else ""
            tvSchedulePreview.text = String.format(Locale.US, "Selisih: +%02d:%02d:%02d%s", h, m, s, note)
        } catch (_: Exception) {
            tvSchedulePreview.text = "Format waktu tidak valid (gunakan HH:mm:ss.SSS)"
        }
    }

    override fun onResume() {
        super.onResume()
        etIntervalMs.setText(store.intervalMs.toString())
        tvNtpTelemetry.text = store.lastProbeSummary
        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else true
        tvPermissionStatus.text = if (overlayOk) {
            "Overlay: AKTIF | Probe dulu (opsional), lalu Launch untuk lock NTP final."
        } else {
            "Overlay: BELUM AKTIF | Tekan tombol di bawah untuk memberi izin."
        }
        updateSchedulePreview()
        val biasMs = store.learnedBiasMs
        val ready = TimesyncAccessibilityService.instance?.readinessSummary()
            ?: "Status: NO-LOCK (aktifkan Accessibility Service)"
        tvReadinessStatus.text = "$ready | Bias:${biasMs}ms"
    }
}
