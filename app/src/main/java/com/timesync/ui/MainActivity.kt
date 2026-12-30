package com.timesync.ui

import android.content.ClipData
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.appcompat.app.AlertDialog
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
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
    private lateinit var spQuickProfile: Spinner
    private lateinit var btnDeleteProfile: Button
    private var isBindingProfileSpinner = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        setContentView(R.layout.activity_main)
        val root = findViewById<View>(R.id.mainScroll)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                baseLeft + safe.left,
                baseTop + safe.top,
                baseRight + safe.right,
                baseBottom + safe.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)

        store = TimesyncConfigStore(this)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvNtpTelemetry = findViewById(R.id.tvNtpTelemetry)
        etTargetTime = findViewById(R.id.etTargetTime)
        tvSchedulePreview = findViewById(R.id.tvSchedulePreview)
        etIntervalMs = findViewById(R.id.etIntervalMs)
        etT1ToT2DelayMs = findViewById(R.id.etT1ToT2DelayMs)
        etCorrectionMs = findViewById(R.id.etCorrectionMs)
        tvReadinessStatus = findViewById(R.id.tvReadinessStatus)
        spQuickProfile = findViewById(R.id.spQuickProfile)
        btnDeleteProfile = findViewById(R.id.btnDeleteProfile)

        etTargetTime.setText(store.targetTimeStr)
        etIntervalMs.setText(store.intervalMs.toString())
        etT1ToT2DelayMs.setText(store.t1ToT2DelayMs.toString())
        etCorrectionMs.setText(store.correctionMs.toString())
        tvNtpTelemetry.text = store.lastProbeSummary
        updateSchedulePreview()
        setupTimeShortcuts()
        setupQuickProfiles()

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

        findViewById<Button>(R.id.btnAddProfile).setOnClickListener {
            showCreateProfileDialog()
        }

        btnDeleteProfile.setOnClickListener {
            val name = spQuickProfile.selectedItem?.toString().orEmpty()
            if (store.isProtectedProfile(name)) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Hapus profil")
                .setMessage("Hapus profil custom '$name'?")
                .setNegativeButton("Batal", null)
                .setPositiveButton("Hapus") { _, _ ->
                    if (store.deleteCustomProfile(name)) {
                        val fallback = store.getProfiles().first { it.name == "Shopee" }
                        store.applyProfileToActiveConfig(fallback)
                        refreshQuickProfileSpinner(fallback.name)
                        loadProfileValues(fallback)
                        Toast.makeText(this, "Profil dihapus.", Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        }

        findViewById<Button>(R.id.btnSaveQuickProfile).setOnClickListener {
            val name = spQuickProfile.selectedItem?.toString().orEmpty()
            val profile = profileFromForm(name)
            if (profile == null) {
                Toast.makeText(this, "Periksa nilai interval, jeda, dan koreksi.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runCatching { store.saveProfile(profile) }
                .onSuccess {
                    store.applyProfileToActiveConfig(profile)
                    refreshQuickProfileSpinner(profile.name)
                    Toast.makeText(this, "Profil diperbarui.", Toast.LENGTH_SHORT).show()
                }
                .onFailure { error ->
                    Toast.makeText(this, error.message ?: "Gagal menyimpan profil.", Toast.LENGTH_SHORT).show()
                }
        }
        findViewById<Button>(R.id.btnLaunchOverlay).setOnClickListener {
            if (!savePrefs()) return@setOnClickListener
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

    private fun setupTimeShortcuts() {
        val shortcuts = listOf(
            R.id.btnTime00 to "00:00:00.000",
            R.id.btnTime12 to "12:00:00.000",
            R.id.btnTime18 to "18:00:00.000",
            R.id.btnTime20 to "20:00:00.000"
        )
        shortcuts.forEach { (buttonId, targetTime) ->
            findViewById<Button>(buttonId).setOnClickListener {
                etTargetTime.setText(targetTime)
                etTargetTime.setSelection(etTargetTime.text.length)
                saveTargetTime()
                updateSchedulePreview()
            }
        }
    }

    private fun setupQuickProfiles() {
        store.getProfiles()
        refreshQuickProfileSpinner(store.activeProfileName)
        spQuickProfile.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit

            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingProfileSpinner) return
                val name = parent?.getItemAtPosition(position)?.toString() ?: return
                val profile = store.getProfiles().firstOrNull { it.name == name } ?: return
                loadProfileValues(profile)
                store.applyProfileToActiveConfig(profile)
                updateDeleteButtonState(name)
            }
        }
        val active = store.getProfiles().firstOrNull { it.name == store.activeProfileName }
            ?: store.getProfiles().first { it.name == "Shopee" }
        loadProfileValues(active)
        store.applyProfileToActiveConfig(active)
        updateDeleteButtonState(active.name)
    }

    private fun refreshQuickProfileSpinner(selectedName: String) {
        val names = store.getProfiles().map { it.name }
        isBindingProfileSpinner = true
        spQuickProfile.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val index = names.indexOfFirst { it.equals(selectedName, ignoreCase = true) }.coerceAtLeast(0)
        spQuickProfile.setSelection(index, false)
        updateDeleteButtonState(names.getOrElse(index) { "Shopee" })
        spQuickProfile.post { isBindingProfileSpinner = false }
    }

    private fun updateDeleteButtonState(profileName: String) {
        btnDeleteProfile.isEnabled = !store.isProtectedProfile(profileName)
        btnDeleteProfile.alpha = if (btnDeleteProfile.isEnabled) 1f else 0.45f
    }

    private fun loadProfileValues(profile: com.timesync.engine.WarProfile) {
        etIntervalMs.setText(profile.intervalMs.toString())
        etT1ToT2DelayMs.setText(profile.t1ToT2DelayMs.toString())
        etCorrectionMs.setText(profile.correctionMs.toString())
    }

    private fun profileFromForm(name: String): com.timesync.engine.WarProfile? {
        val interval = etIntervalMs.text.toString().toLongOrNull() ?: return null
        val delay = etT1ToT2DelayMs.text.toString().toLongOrNull() ?: return null
        val correction = etCorrectionMs.text.toString().toLongOrNull() ?: return null
        if (interval !in 10L..5000L || delay !in 0L..7000L || correction !in -1000L..1000L) return null
        return com.timesync.engine.WarProfile(name, interval, delay, correction)
    }

    private fun showCreateProfileDialog() {
        val input = EditText(this).apply {
            hint = "Nama profil"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Profil custom baru")
            .setMessage("Simpan tiga parameter yang sedang tampil.")
            .setView(input)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan") { _, _ ->
                val profile = profileFromForm(input.text.toString().trim())
                if (profile == null) {
                    Toast.makeText(this, "Nama dan nilai parameter harus valid.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (!store.createOrUpdateCustomProfile(profile)) {
                    Toast.makeText(this, "Nama kosong atau nama profil bawaan tidak dapat digunakan.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                store.applyProfileToActiveConfig(profile)
                refreshQuickProfileSpinner(profile.name)
                Toast.makeText(this, "Profil custom dibuat.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
    private fun saveTargetTime(): Boolean {
        val targetTime = etTargetTime.text.toString().trim()
        val validTime = runCatching { com.timesync.engine.ScheduleTimeParser.parse(targetTime) }.isSuccess
        if (!validTime) {
            Toast.makeText(this, "Format Target Waktu tidak valid. Gunakan HH:mm:ss.SSS.", Toast.LENGTH_SHORT).show()
            return false
        }
        store.targetTimeStr = targetTime
        return true
    }

    private fun savePrefs(): Boolean {
        if (!saveTargetTime()) return false

        val correction = etCorrectionMs.text.toString().toLongOrNull()
        val delay = etT1ToT2DelayMs.text.toString().toLongOrNull()
        val interval = etIntervalMs.text.toString().toLongOrNull()
        if (correction == null || correction !in -1000L..1000L ||
            delay == null || delay !in 0L..7000L ||
            interval == null || interval !in 10L..5000L
        ) {
            Toast.makeText(this, "Periksa nilai Koreksi, Jeda, dan Interval T2.", Toast.LENGTH_SHORT).show()
            return false
        }

        val activeProfile = com.timesync.engine.WarProfile(store.activeProfileName, interval, delay, correction)
        runCatching {
            store.saveProfile(activeProfile)
            store.applyProfileToActiveConfig(activeProfile)
        }.onFailure {
            Toast.makeText(this, it.message ?: "Gagal menyimpan profil aktif.", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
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
            "OVERLAY ON"
        } else {
            "OVERLAY OFF"
        }
        updateSchedulePreview()
        val ready = TimesyncAccessibilityService.instance?.readinessSummary()
            ?: "Status: NO-LOCK (aktifkan Accessibility Service)"
        tvReadinessStatus.text = ready
        tvReadinessStatus.maxLines = 1
        tvReadinessStatus.ellipsize = android.text.TextUtils.TruncateAt.END
        tvPermissionStatus.maxLines = 1
        tvPermissionStatus.ellipsize = android.text.TextUtils.TruncateAt.END
        tvNtpTelemetry.maxLines = 1
        tvNtpTelemetry.ellipsize = android.text.TextUtils.TruncateAt.END
    }
}
