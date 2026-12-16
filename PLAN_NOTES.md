# TrueCart — Phase 0 Plan Notes

## File Map & Class Summary

### Build & Config
- `build.gradle.kts` — Root Gradle config (AGP, Google Services plugins).
- `settings.gradle.kts` — Repositories and `:app` module include.
- `gradle/libs.versions.toml` — Version catalog (AGP 9.3.1, Kotlin 2.3.11, Room 2.8.4, Firebase BOM 33.7.0, WorkManager 2.10.1, Coroutines 1.11.0).
- `app/build.gradle.kts` — App module config (`compileSdk = 37`, `minSdk = 26`, `targetSdk = 34`, `versionCode = 5`, `versionName = "1.4"`, `buildConfig = true`).
- `app/src/main/AndroidManifest.xml` — Declares `INTERNET`, `ACCESS_COARSE_LOCATION`, `ACCESS_NETWORK_STATE`, activities (`MainActivity`, `SettingsActivity`, `DebugActivity`), and `TrueCartAccessibilityService`.
- `app/src/main/res/xml/accessibility_service_config.xml` — Accessibility service event types, package filter, and description.
- `app/src/main/res/values/strings.xml` — App name (`TrueCart`).
- `app/src/main/res/layout/activity_main.xml`, `activity_settings.xml`, `activity_debug.xml`, `layout_floating_bubble.xml` — XML layouts.

### Data Layer (`com.example.truecart.data`)
- `ObservedBill.kt` — Room `@Entity("observed_bills")` storing platform, city, geohash, timestamps, hourBucket (0–23), dayOfWeek, isWeekend, itemSubtotal, itemCount, distanceKm, individual fee columns, totalFees, grandTotal, isRainy, appVersion, parseVersion, synced.
- `ObservedBillDao.kt` — Room DAO for inserting, updating, querying recent bills by platform/city/rain, purging corrupted rows (`totalFees <= 0`), and clearing all bills.
- `TrueCartDatabase.kt` — Room database singleton (`version = 4`, `truecart_database`, `fallbackToDestructiveMigration(true)`).

### Logic Layer (`com.example.truecart.logic`)
- `FeeEstimator.kt` — On-device estimator using Room DAO: multi-stage fee estimation (`estimate`), 30-min bucket time comparison (`getTimeBasedComparison`), hourly insight (`getBestTimeInsight`), and rain surge comparison (`getRainSurgeEstimate`).
- `CommunityFeeEstimator.kt` — Cloud estimator querying Firestore via `FirebaseRepository`, applying 1.5×IQR outlier trimming, 14-day half-life time-decay weighting, weighted percentiles, 10-min `SharedPreferences` cache, and fallback to `FeeEstimator`.
- `Geohash.kt` — Pure Kotlin Base32 geohash encoder, decoder, and 8-neighbour calculator.
- `WeatherService.kt` — OpenWeatherMap current weather client with 30-min in-memory cache and rain intensity classification (`RainSurgeCategory`).

### Sync Layer (`com.example.truecart.sync`)
- `FirebaseRepository.kt` — Firebase anonymous auth, Firestore upload (`observed_bills`), geohash/city queries, and `deleteMyData()`.
- `BillUploadWorker.kt` — WorkManager `CoroutineWorker` uploading unsynced bills when connected and consented.
- `SyncPrefs.kt` — `SharedPreferences` wrapper for `uploadEnabled` and `consentShown`.

### UI & Service (`com.example.truecart` & `com.example.truecart.ui`)
- `PlatformConfig.kt` — Supported platforms (`Zomato`, `Swiggy`, `Zepto`, `Blinkit`, `BookMyShow`), package patterns, `canonicalPackage` keys, and `FeeLabels`.
- `TrueCartAccessibilityService.kt` — AccessibilityService + floating bubble overlay; scrapes screen nodes, parses bill breakdowns, saves to Room, enqueues upload, and displays fee/time/rain insights.
- `MainActivity.kt` — Home/debug screen showing Firestore/local bill dumps, location permission request, and navigation to Settings & Debug.
- `SettingsActivity.kt` — Privacy toggle (`switch_community_sharing`), anonymous UID display, and cloud data deletion.
- `DebugActivity.kt` — Sync status inspector, manual `BillUploadWorker` trigger, and community estimator simulation.

### Tests
- `app/src/test/java/com/example/truecart/ExampleUnitTest.kt` — Default sample unit test.
- `app/src/test/java/com/example/truecart/CommunityFeeEstimatorTest.kt` — Tests `Geohash` and `PlatformConfig.detect`.
- `app/src/androidTest/java/com/example/truecart/ExampleInstrumentedTest.kt` — Default instrumented test.

---

## Differences Between Prompt & Actual Code
1. **`accessibility_service_config.xml`**: Already includes `in.swiggy.android` and `com.grofers.customerapp`, though it has `com.zepto.app` and `in.bms.app` instead of `com.zeptoconsumerapp` and `com.bt.bms`, and lacks `android:accessibilityFlags`. Will update as specified in Phase 5.
2. **`AndroidManifest.xml` / `TrueCartAccessibilityService.kt`**: `SYSTEM_ALERT_WINDOW` and `canDrawOverlays` are already absent; only the dead `TYPE_PHONE` branch remains to be removed.
3. **`CommunityFeeEstimator.kt`**: Does not currently have a rain-comparison method (only `FeeEstimator.getRainSurgeEstimate` does); we will add a pure/testable rain-comparison helper in `CommunityFeeEstimator` (or align both) requiring `>= 3` samples per side in like-for-like time bands.
4. **`ObservedBill.kt`**: `appVersion` defaults to `2` and `parseVersion` defaults to `1`.
5. **`app/build.gradle.kts`**: `buildConfig = true` is already set. `ENABLE_MOCK_DATA` is only in `debug` (not referenced in Kotlin code).
6. **`TrueCartDatabase.kt`**: Uses `fallbackToDestructiveMigration(true)` (Room 2.8.4) and single-checked `INSTANCE ?: synchronized(this) { ... }`.
7. **Stray resource files**: `app/src/main/res/accessibility_service_config` and `app/src/main/res/accessibility_service_config.xml/` exist in the repo; left untouched to avoid unintended resource changes.
