# AGENTS.md — Salat Time

> **Repository:** `https://github.com/sayedmdsafwan/SalatTime`  
> **Live PWA:** `https://sayedmdsafwan.github.io/SalatTime/` (GitHub Pages from `main` branch `/docs`)  
> **Safwan Apps Hub:** `https://sayedmdsafwan.github.io/`  
> **Owner:** Md. Safwan (`@sayedmdsafwan`)

---

## 1. Architecture & Locked-In Domain Invariants

Salat Time is an **offline-first** prayer times, live countdown, and Qibla compass app delivered as a dual-engine Android APK + installable Cross-Platform PWA (Android Chrome & iOS Safari).

- **Android Shell:** Kotlin 2.2+, `minSdk 21`, `compileSdk 37`, `targetSdk 37`.
- **Dual-Engine Prayer Math:**
  - `app/src/main/assets/index.html` owns the UI, ~1,800-city offline database, EN/বাংলা i18n, and JS `Astro` engine.
  - `app/src/main/java/com/safwan/prayertime/Astro.kt` is a **line-for-line Kotlin port** of JS `Astro` so the 5-row Home-Screen Widget (`WidgetUpdater.kt` + `AlarmScheduler.kt`) recomputes accurate daily times natively without ever waking the WebView.
- **Locked-In Fiqh / UX Rules (DO NOT REGRESS):**
  1. **Buffer Time Safety Policy:**
     - **Fajr has NO buffer** (protects Sehri end / Subh Sadiq accuracy).
     - **Ending buffers are disabled** for all prayers (`end = 0.0`).
     - **Start-time safety buffer (`+0` to `+3 min` only, never negative)** is allowed ONLY for **Dhuhr, Asr, Maghrib/Iftar, and Isha** — enforced in both JS UI and Kotlin `AlarmScheduler.sanitizeOffsets()`.
  2. **Live Countdown & Prohibited Waqt:**
     - The home page sunrise–sunset section displays a live remaining countdown for the current waqt or active prohibited time (keeping the home screen compact).
     - Prohibited times follow accurate modern solar-altitude / scholar-verified durations (never arbitrarily inflated).
  3. **Native Qibla Overlay:**
     - Uses `QiblaSensorController` (~120 Hz zero-batching 3D ENU tilt-compensated fusion + declination) + `QiblaCompassView` (zero-allocation Canvas, auto-sleeping single `Choreographer` loop, ±3°/6° alignment glow + haptic lock). On browsers / iOS Safari, falls back to matching 3D tilt-compensated DeviceOrientation / static bearing.
  4. **PWA Install Pill Invariant:**
     - Shown **only on mobile** (Android Chrome 1-tap `beforeinstallprompt` / iOS Safari *Share → Add to Home Screen*), never on desktop, never in standalone/installed mode, dismissible per session via `×`.

---

## 2. File Map & Mirroring Contract

| Path | Role |
| :--- | :--- |
| `app/src/main/assets/index.html` | Authoritative single-file web UI, ~1,800 cities, EN/BN i18n, JS `Astro` |
| `docs/index.html` | **Mirrored GitHub Pages PWA** (adds manifest, SW registration, mobile install pill) |
| `docs/sw.js` | Offline Service Worker (Network-First navigate, Cache-First static) |
| `app/src/main/java/com/safwan/prayertime/MainActivity.kt` | Edge-to-Edge WebView host, GPS permission bridge, Qibla overlay |
| `app/src/main/java/com/safwan/prayertime/Astro.kt` | Native JVM solar position & prayer-time engine (line-for-line mirror of JS `Astro`) |
| `app/src/main/java/com/safwan/prayertime/NativeBridge.kt` | `window.NativeBridge` recipe sync, Qibla visibility/rect, dark mode, predictive-back & background GPS |
| `app/src/main/java/com/safwan/prayertime/AlarmScheduler.kt` | `sanitizeOffsets()`, daily + per-waqt exact `AlarmManager` scheduling |
| `app/src/main/java/com/safwan/prayertime/WidgetUpdater.kt` | 5-row `RemoteViews` renderer with target-timezone Friday/active-waqt logic |
| `app/src/main/java/com/safwan/prayertime/QiblaCompassView.kt` | Native hardware-smoothed Canvas compass dial & Kaaba needle |
| `app/src/test/java/com/safwan/prayertime/AstroTest.kt` | JVM JUnit 4 regression tests for `Astro.kt` |
| `tools/verify_prayer_times.js` | Node.js regression tests for JS `Astro` |

**Mandatory Mirroring & Math Parity Rules:**
1. **Surgical edits only** on `assets/index.html` and `docs/index.html` — never rewrite the full file.
2. **Keep `assets/index.html` and `docs/index.html` strictly in sync** on every UI/logic change (preserving PWA tags/install pill in `docs/index.html`) and **bump `CACHE_NAME` in `docs/sw.js`**.
3. **Any prayer-math change** must update `assets/index.html`, `docs/index.html`, `Astro.kt`, and `tools/astro_engine.js` together, and pass **both** `node tools/verify_prayer_times.js` and `.\gradlew.bat test`.

---

## 3. Universal Release Signing (`SafwanApps`)

**NEVER generate a new keystore.** All Safwan Android apps share the single `SafwanApps` release keystore:

- **Alias:** `safwanapps`
- **Owner DN:** `CN=Md. Safwan, OU=Mobile, O=SafwanApps, L=Dhaka, ST=Dhaka, C=BD`
- **SHA-256 (Colon):** `48:D4:5C:C0:30:BC:54:83:F2:E1:08:C6:C1:C6:42:8D:2B:CE:56:AF:E3:63:4A:86:3D:6C:C1:92:3E:7F:64:E2`
- **SHA-256 (Hex):** `48d45cc030bc5483f2e108c6c1c6428d2bce56afe3634a863d6cc1923e7f64e2`
- **Local Path:** `..\release.keystore` (referenced by git-ignored `keystore.properties`).
- **Recovery:** If missing on a new machine, download from Google Drive (`sayedmdsafwan@gmail.com`) folder `SafwanApps-Keystore-Backup` (`release.keystore` + `KEYSTORE_BACKUP_INFO.txt`) and verify SHA-256 before building.
- **Security:** NEVER commit `release.keystore`, `*.jks`, `keystore.properties`, or `local.properties`.

---

## 4. Build, Test & Release Checklist

> **JDK Note:** Use Android Studio's embedded JBR (JDK 17/21) as `JAVA_HOME` if system Java is JDK 25+.

```powershell
# 1. JS & Service Worker verification
node --check docs/sw.js
node tools/verify_prayer_times.js

# 2. JVM Unit Tests (AstroTest — must pass 100%)
.\gradlew.bat test

# 3. Clean release build
.\gradlew.bat clean assembleRelease

# 4. Verify APK signature (must match SafwanApps SHA-256 above)
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk

# 5. Verify GitHub Pages deployment after pushing `main`
gh api repos/sayedmdsafwan/SalatTime/pages --jq "{status, html_url}"
```

**Release & Hub Sync Rules:**
1. Bump `versionCode` (+1) and `versionName` incrementally in `app/build.gradle` only when shipping an APK release.
2. Upload signed APK to GitHub Releases as `SalatTime-release.apk`.
3. Update `sayedmdsafwan.github.io` (`app.js` fallback version/URL if changed) and visually verify the live PWA & Hub after push.
