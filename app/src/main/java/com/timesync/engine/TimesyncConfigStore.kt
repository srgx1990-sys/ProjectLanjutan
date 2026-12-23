package com.timesync.engine

import android.content.Context
import java.util.Calendar

/**
 * Single source of truth untuk semua konfigurasi tersimpan (SharedPreferences).
 * Mencegah duplikasi kode dan ketidaksinkronan nilai antar MainActivity & Service.
 */
class TimesyncConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("timesync_prefs", Context.MODE_PRIVATE)

    var targetTimeStr: String
        get() = prefs.getString("target_time", "08:00:00.000")?.trim().takeUnless { it.isNullOrEmpty() } ?: "08:00:00.000"
        set(value) { prefs.edit().putString("target_time", value.trim().ifEmpty { "08:00:00.000" }).apply() }

    var intervalMs: Long
        get() = TimingBounds.clampIntervalMs(prefs.getLong("interval_ms", 115L))
        set(value) { prefs.edit().putLong("interval_ms", TimingBounds.clampIntervalMs(value)).apply() }

    var t1ToT2DelayMs: Long
        get() = TimingBounds.clampDelayMs(prefs.getLong("t1_to_t2_delay_ms", 0L))
        set(value) { prefs.edit().putLong("t1_to_t2_delay_ms", TimingBounds.clampDelayMs(value)).apply() }

    var correctionMs: Long
        get() = TimingBounds.clampDelayMs(prefs.getLong("correction_ms", 0L))
        set(value) { prefs.edit().putLong("correction_ms", TimingBounds.clampDelayMs(value)).apply() }

    var lastProbeSummary: String
        get() = prefs.getString("last_probe_summary", "NTP belum di-probe • Tekan Sync / Probe NTP")
            ?: "NTP belum di-probe • Tekan Sync / Probe NTP"
        set(value) { prefs.edit().putString("last_probe_summary", value).apply() }

    var learnedBiasMs: Long
        get() = TimingBounds.clampLearnedBiasMs(prefs.getLong("learned_bias_ms", 0L))
        set(value) { prefs.edit().putLong("learned_bias_ms", TimingBounds.clampLearnedBiasMs(value)).apply() }

    var learnedT2BiasMs: Long
        get() = TimingBounds.clampLearnedBiasMs(prefs.getLong("learned_t2_bias_ms", 0L))
        set(value) { prefs.edit().putLong("learned_t2_bias_ms", TimingBounds.clampLearnedBiasMs(value)).apply() }

    fun resetLearnedBias() {
        prefs.edit().putLong("learned_bias_ms", 0L).putLong("learned_t2_bias_ms", 0L).apply()
    }

    fun loadT1Marker(): NormalizedPoint =
        NormalizedPoint(prefs.getFloat("t1_x", 0.5f), prefs.getFloat("t1_y", 0.85f))

    fun saveT1Marker(p: NormalizedPoint) {
        prefs.edit().putFloat("t1_x", p.xRatio).putFloat("t1_y", p.yRatio).apply()
    }

    fun loadT2Marker(): NormalizedPoint =
        NormalizedPoint(prefs.getFloat("t2_x", 0.5f), prefs.getFloat("t2_y", 0.90f))

    fun saveT2Marker(p: NormalizedPoint) {
        prefs.edit().putFloat("t2_x", p.xRatio).putFloat("t2_y", p.yRatio).apply()
    }

    fun resolveTargetEpochMs(nowEpochMs: Long, rawTime: String = targetTimeStr): Pair<Long, Boolean> {
        val parsed = try {
            ScheduleTimeParser.parse(rawTime)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "Format waktu tidak valid. Gunakan HH:mm:ss atau HH:mm:ss.SSS.",
                e
            )
        }

        var nextDay = false
        val targetCal = Calendar.getInstance().apply {
            timeInMillis = nowEpochMs
            set(Calendar.HOUR_OF_DAY, parsed.hour)
            set(Calendar.MINUTE, parsed.minute)
            set(Calendar.SECOND, parsed.second)
            set(Calendar.MILLISECOND, parsed.nano / 1_000_000)
            if (timeInMillis <= nowEpochMs) {
                add(Calendar.DAY_OF_YEAR, 1)
                nextDay = true
            }
        }
        return Pair(targetCal.timeInMillis, nextDay)
    }
}
