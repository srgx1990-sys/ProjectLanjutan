package com.timesync.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

data class WarProfile(
    val name: String,
    val intervalMs: Long,
    val t1ToT2DelayMs: Long,
    val correctionMs: Long
)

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

    private val defaultProfiles = listOf(
        WarProfile("Shopee", 80L, 50L, 0L),
        WarProfile("Tokopedia", 80L, 2000L, 0L)
    )

    init {
        getProfiles()
        if (prefs.getString("active_profile_name", null).isNullOrBlank()) {
            prefs.edit().putString("active_profile_name", "Shopee").apply()
        }
    }

    fun isProtectedProfile(name: String): Boolean =
        defaultProfiles.any { it.name.equals(name.trim(), ignoreCase = true) }

    fun getProfiles(): List<WarProfile> {
        val stored = runCatching {
            val raw = prefs.getString("war_profiles_json", null) ?: return@runCatching emptyList()
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val name = item.optString("name").trim()
                    if (name.isNotEmpty()) add(
                        WarProfile(
                            name,
                            TimingBounds.clampIntervalMs(item.optLong("intervalMs", 80L)),
                            TimingBounds.clampDelayMs(item.optLong("t1ToT2DelayMs", 0L)),
                            TimingBounds.clampDelayMs(item.optLong("correctionMs", 0L))
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
        val merged = defaultProfiles.map { preset ->
            stored.firstOrNull { it.name.equals(preset.name, ignoreCase = true) } ?: preset
        } + stored.filterNot { isProtectedProfile(it.name) }
            .distinctBy { it.name.lowercase() }
        if (merged != stored) persistProfiles(merged)
        return merged
    }

    fun saveProfile(profile: WarProfile) {
        val name = profile.name.trim()
        require(name.isNotEmpty()) { "Nama profil tidak boleh kosong." }
        val clean = profile.copy(
            name = name,
            intervalMs = TimingBounds.clampIntervalMs(profile.intervalMs),
            t1ToT2DelayMs = TimingBounds.clampDelayMs(profile.t1ToT2DelayMs),
            correctionMs = TimingBounds.clampDelayMs(profile.correctionMs)
        )
        val profiles = getProfiles().toMutableList()
        val index = profiles.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        if (index >= 0) profiles[index] = clean else profiles.add(clean)
        persistProfiles(profiles)
    }

    fun createOrUpdateCustomProfile(profile: WarProfile): Boolean {
        val name = profile.name.trim()
        if (name.isEmpty() || isProtectedProfile(name)) return false
        saveProfile(profile.copy(name = name))
        return true
    }

    fun deleteCustomProfile(name: String): Boolean {
        val cleanName = name.trim()
        if (cleanName.isEmpty() || isProtectedProfile(cleanName)) return false
        val profiles = getProfiles()
        if (profiles.none { it.name.equals(cleanName, ignoreCase = true) }) return false
        persistProfiles(profiles.filterNot { it.name.equals(cleanName, ignoreCase = true) })
        if (activeProfileName.equals(cleanName, ignoreCase = true)) {
            applyProfileToActiveConfig(defaultProfiles.first())
        }
        return true
    }

    fun applyProfileToActiveConfig(profile: WarProfile) {
        intervalMs = profile.intervalMs
        t1ToT2DelayMs = profile.t1ToT2DelayMs
        correctionMs = profile.correctionMs
        prefs.edit().putString("active_profile_name", profile.name).apply()
    }

    val activeProfileName: String
        get() = prefs.getString("active_profile_name", "Shopee") ?: "Shopee"

    private fun persistProfiles(profiles: List<WarProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject()
                .put("name", profile.name)
                .put("intervalMs", TimingBounds.clampIntervalMs(profile.intervalMs))
                .put("t1ToT2DelayMs", TimingBounds.clampDelayMs(profile.t1ToT2DelayMs))
                .put("correctionMs", TimingBounds.clampDelayMs(profile.correctionMs)))
        }
        prefs.edit().putString("war_profiles_json", array.toString()).apply()
    }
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
