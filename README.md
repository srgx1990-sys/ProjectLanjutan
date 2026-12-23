# ProjectLanjutan

Repository Android standalone (**Timesync War Console v7**) yang sudah dirapikan di root agar langsung siap dikompilasi melalui **GitHub Actions** maupun **Android Studio**.

## Struktur Utama
- `.github/workflows/android-build.yml` — Workflow CI otomatis (`testDebugUnitTest` + `assembleDebug`) dengan JDK 17 & Gradle 8.9.
- `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties` — Konfigurasi root Gradle.
- `app/build.gradle.kts` — Konfigurasi modul Android (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, Kotlin `2.0.21`, JVM `17`).
- `app/src/main/java/com/timesync/engine/` — Modul terisolasi (`TimesyncConfigStore`, `DisplayMetricsResolver`, `NtpLatencyOptimizer`, `OrderChainEngine`, `TimesyncOverlayController`, `TimesyncEventLog`).
- `app/src/main/java/com/timesync/service/` — `TimesyncAccessibilityService` dengan marker otomatis `GONE` saat eksekusi & input interval manual di overlay.
- `app/src/main/java/com/timesync/ui/` — `MainActivity` (konsol jadwal & izin).
- `app/src/test/java/com/timesync/engine/` — Unit test (`TimesyncEngineTest.kt`).

## Cara Push ke GitHub (`ProjectLanjutan`)
1. Buat repository baru bernama **`ProjectLanjutan`** di https://github.com/new (kosongkan centang *Add a README file*).
2. Ekstrak `ProjectLanjutan.zip` — pastikan file `settings.gradle.kts`, `build.gradle.kts`, `.github/`, dan folder `app/` berada langsung di **root** folder repo.
3. Jalankan perintah berikut di terminal (dari dalam folder hasil ekstrak):
   ```bash
   git init
   git add .
   git commit -m "Initial commit: ProjectLanjutan (Timesync v7)"
   git branch -M main
   git remote add origin https://github.com/srgx1990-sys/ProjectLanjutan.git
   git push -u origin main
   ```
4. Buka tab **Actions** di GitHub → tunggu build selesai → unduh artifact **`ProjectLanjutan-debug`** (`app-debug.apk`).

## Final Build Audit
- `MAX_DELAY_MS`: `5000L`
- NTP auto-calibration freshness window: `<= 300_000L` (300s)
- T1 & T2 learned bias wiring: active via `startChainNormalized` & `TimesyncConfigStore`
- NTP probe: parallelized across servers with `timeoutMs = 650` and a strict quorum/spread/RTT quality gate
- Schedule parser: strict `HH:mm:ss` / `HH:mm:ss.SSS`; invalid input is rejected, never converted to a 5-second fallback
- Markers: 72dp independent touch targets with centered 48dp T1/T2 visuals
