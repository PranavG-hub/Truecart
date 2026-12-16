# TrueCart — Engineering & Verification Report

## 1. Changes by Phase

### Phase 0: Read and Plan
- `PLAN_NOTES.md`: Documented the full codebase file map, class responsibilities, and discrepancies between the prompt and the existing code.

### Phase 1: `TrueCartAccessibilityService.kt`
- `app/src/main/java/com/example/truecart/TrueCartAccessibilityService.kt`: Added `@Volatile private var ready` startup guard, safe `onDestroy`, non-cancelling passive `scheduleScan` + `CancellationException` rethrow, document-order DFS traversal capped at 1500 nodes with API-guarded `recycle()`, `getLabelIfAddButton` depth/count limits, `SecurityException` handling for `getLastKnownLocation`, 10-minute dedupe window, nullable `isRainy`, `weather` retry loop (60s on failure / 30m on success), `Locale.US` formatting, real `historicalInsight` text, and `"Based on your own N orders"` badge.
- `app/src/main/java/com/example/truecart/data/ObservedBill.kt`: Bumped default `parseVersion` to `2`.
- `app/src/main/java/com/example/truecart/sync/FirebaseRepository.kt`: Bumped `PARSE_VERSION` to `2`.

### Phase 2: `FeeEstimator.kt`
- `app/src/main/java/com/example/truecart/logic/FeeEstimator.kt`: Added `normalizeCity()`, ignored `totalFees <= 0` rows, added `nowProvider` clock parameter for deterministic testing, fixed `getBestTimeInsight` (30-day window, `>= 3` bills/hour, median comparison against next 3 hours), updated `getTimeBasedComparison` to 3-hour buckets with `>= 3` bills and no nearest-bucket guessing, and required `>= 3` rainy and `>= 3` clear bills over a 60-day window in `getRainSurgeEstimate`.
- `app/src/main/java/com/example/truecart/data/ObservedBillDao.kt`: Added `sinceMillis` date-window parameter to `getBillsByRain()`.

### Phase 3: `CommunityFeeEstimator.kt`
- `app/src/main/java/com/example/truecart/logic/CommunityFeeEstimator.kt`: Fixed `hour_bucket / 3` matching, enforced `parse_version >= 2`, required fresh cache (`<= CACHE_TTL_MS`), wrapped community queries in `withTimeoutOrNull(5000)` + `try/catch` with `CancellationException` rethrow, fetched near-cells pool once and filtered Stages 1–4 in memory, required `MIN_SAMPLES` (10) for Stage 5 city-wide, added `IQR` floor of `5.0`, fixed 3-hour band scope labels (`format3HourBand`), and added pure testable `computeRainComparison()` requiring `>= 3` samples per side in like-for-like time bands.

### Phase 4: `BillParser` Extraction & Unit Tests
- `app/src/main/java/com/example/truecart/logic/BillParser.kt`: Extracted pure Kotlin parsing (`extractPrice`, `extractBillDataFromTexts`, `findPriceFromTexts`, `isPotentialSummary`, `isPlausible`, `BillData`) with `"sav*"` exclusion, `"free"` token fix, `"Saved ₹..."` null handling, Zomato `[label, ₹44, ₹0]` strikethrough handling, discount-aware fee calculation, and non-negative `getTotalFees()`.
- `gradle/libs.versions.toml` & `app/build.gradle.kts`: Added `kotlinx-coroutines-test` and `testOptions { unitTests.isReturnDefaultValues = true }`.
- `app/src/test/java/com/example/truecart/FakeObservedBillDao.kt`: Added in-memory `ObservedBillDao` fake.
- `app/src/test/java/com/example/truecart/FeeEstimatorTest.kt`: Added 7 unit tests for `FeeEstimator` and `normalizeCity()`.
- `app/src/test/java/com/example/truecart/BillParserTest.kt`: Added 9 unit tests for `BillParser`.
- `app/src/test/java/com/example/truecart/GeohashTest.kt`: Added 2 unit tests for `Geohash`.
- `app/src/test/java/com/example/truecart/CommunityFeeEstimatorTest.kt`: Added pure-function tests for `hour/3` matching, `parse_version >= 2`, IQR floor `5.0`, `format3HourBand`, and `computeRainComparison`.

### Phase 5: Privacy, Config & Release Hygiene
- `app/src/main/res/xml/accessibility_service_config.xml` & `app/src/main/res/values/strings.xml`: Updated package names, added `accessibilityFlags`, and added `accessibility_description`.
- `app/src/main/java/com/example/truecart/TrueCartAccessibilityService.kt`: Removed dead `TYPE_PHONE` branch and normalized `city` on save.
- `app/src/main/java/com/example/truecart/sync/SyncPrefs.kt`: Changed `uploadEnabled` default to `false`.
- `app/src/main/java/com/example/truecart/MainActivity.kt` & `app/src/main/res/layout/activity_main.xml`: Added accessibility status + settings button, non-cancelable opt-in consent dialog (`showConsentIfNeeded()`), and gated all-device Firestore dump behind `BuildConfig.DEBUG`.
- `app/build.gradle.kts` & `app/src/main/java/com/example/truecart/logic/WeatherService.kt`: Loaded `OWM_API_KEY` from `local.properties` into `BuildConfig.OWM_API_KEY` (skipping fetch if blank) and defined `ENABLE_MOCK_DATA = false` for `release`.
- `app/src/main/java/com/example/truecart/sync/FirebaseRepository.kt`: Propagated query exceptions, used `Timestamp(Date(bill.timestampMillis))`, deterministic doc IDs with `.set()`, normalized city, `UploadOutcome`, and `deleteMyData(): Result<Int>` with 400-doc `WriteBatch` chunks.
- `app/src/main/java/com/example/truecart/sync/BillUploadWorker.kt`: Used `ExistingWorkPolicy.APPEND_OR_REPLACE` and mapped permanent Firestore rejections to `Result.failure()`.
- `app/src/main/java/com/example/truecart/data/TrueCartDatabase.kt`: Added double-checked locking inside `synchronized(this)`.
- `app/src/main/java/com/example/truecart/ui/SettingsActivity.kt`: Updated `deleteMyData()` handling to show error toast on failure.
- `app/src/main/java/com/example/truecart/ui/DebugActivity.kt` & `app/src/main/res/layout/activity_debug.xml`: Added debug-only (`BuildConfig.DEBUG`) ~60-bill demo seeder and clear button.
- `firestore.indexes.json`, `firestore.rules.suggested`, `README.md`: Added Firestore composite index definitions, recommended security rules, and project README with Android 13+ sideload instructions.

---

## 2. Build & Test Results

Command run after Phase 5:
```
.\gradlew.bat testDebugUnitTest assembleDebug
```
- **Build (`assembleDebug`)**: `BUILD SUCCESSFUL`
- **Unit Tests (`testDebugUnitTest`)**: **26 tests, 26 passed, 0 failed, 0 errors, 0 skipped**
  - `com.example.truecart.BillParserTest`: `tests=9 failures=0 errors=0 skipped=0`
  - `com.example.truecart.CommunityFeeEstimatorTest`: `tests=7 failures=0 errors=0 skipped=0`
  - `com.example.truecart.FeeEstimatorTest`: `tests=7 failures=0 errors=0 skipped=0`
  - `com.example.truecart.GeohashTest`: `tests=2 failures=0 errors=0 skipped=0`
  - `com.example.truecart.ExampleUnitTest`: `tests=1 failures=0 errors=0 skipped=0`

---

## 3. Differences Between Prompt & Real Code
1. `accessibility_service_config.xml` already included `in.swiggy.android` and `com.grofers.customerapp` (with `com.zepto.app` and `in.bms.app`), though `accessibilityFlags` was missing. Replaced with the exact config specified in Phase 5.
2. `SYSTEM_ALERT_WINDOW` and `canDrawOverlays` were already absent from `AndroidManifest.xml` and `TrueCartAccessibilityService.kt`; only the dead `TYPE_PHONE` branch remained.
3. `CommunityFeeEstimator.kt` did not have a rain-comparison method; added `CommunityFeeEstimator.computeRainComparison()` so both estimators enforce `>= 3` samples per side in like-for-like time bands.
4. `app/build.gradle.kts` already had `buildConfig = true`, and `ENABLE_MOCK_DATA` was not referenced in Kotlin code.

---

## 4. What Was Intentionally Not Done (and Why)
- **Room DB version bump / indices**: Not added per Ground Rule 7 (`fallbackToDestructiveMigration(true)` would wipe local unsynced bills). Recommended for a future versioned `Migration`.
- **Dead code removal (`extractZomatoPositional`, unused `FeeLabels` fields)**: Left intact per Phase 0 instructions.
- **Live Firestore rules, `google-services.json`, `local.properties`**: Untouched per Ground Rule 8.
- **Live app screen testing**: Cannot test on real Zomato, Swiggy, Zepto, Blinkit, or BookMyShow apps from this environment.

---

## 5. Manual Phone Verification Checklist
1. **Verify real package names** on a connected phone:
   ```powershell
   adb shell pm list packages | findstr /i "zomato swiggy zepto grofers bms"
   ```
   Confirm `accessibility_service_config.xml` matches your installed app package names.
2. **Add OpenWeatherMap API key** to `local.properties`:
   ```properties
   OWM_API_KEY=your_key_here
   ```
   *(New OpenWeatherMap keys can take up to ~2 hours to activate.)*
3. **Android 13+ sideloading**: Settings → Apps → TrueCart → **⋮** → **Allow restricted settings**.
4. **Enable Accessibility Service**: Tap **"Enable Accessibility Service"** in `MainActivity` and confirm the status updates to **Enabled** when returning to the app.
5. **Consent dialog**: On a fresh install, confirm `"Help improve fee estimates?"` appears once, cannot be dismissed by tapping outside, and updates `Settings & Privacy`.
6. **Checkout screens**: Open Zomato, Swiggy, Zepto, and Blinkit checkout screens; confirm the floating bubble appears and a bill is saved locally. *(Not tested on real devices.)*
7. **Location & weather**: Check logcat (`adb logcat -s TrueCartWeather TrueCart`) to confirm city name and weather status are logged.
8. **Community query & Firestore indexes**: In **Community Sync** (`DebugActivity`), tap **Simulate Community Query**. If Firestore throws `FAILED_PRECONDITION`, open the index-creation URL from the error message or deploy `firestore.indexes.json`.

---

## 6. Remaining Known Risks
- **Floating-point money (`Double`)**: All fee fields use `Double`; integer paise or `BigDecimal` is recommended for production accounting.
- **Room query scaling**: `observed_bills` has no indices on `(platform, timestampMillis)` or `(platform, isRainy, timestampMillis)`; add them in a proper Room `Migration` in a future release.
- **Live Firestore rules**: Currently unreviewed; apply `firestore.rules.suggested` (or stricter rules) in the Firebase Console before public distribution.
- **Google Play Store policy**: Not Play-Store-ready (`AccessibilityService` is restricted to accessibility tools, `com.example.*` IDs are rejected, and `targetSdk` is `34`).
