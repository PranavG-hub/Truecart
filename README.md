# TrueCart

**TrueCart** is an Android app (Kotlin) that uses an `AccessibilityService` to read checkout fee breakdowns on quick-commerce and food-delivery apps (Zomato, Swiggy, Zepto, Blinkit, and BookMyShow), stores observed bills locally in Room, optionally syncs anonymised fee aggregates to Firebase Firestore, and displays a floating overlay with:

- Estimated hidden fees (P25–P75 range) from community & personal history
- Time-of-day **"wait and save"** advice
- Live **rain-surge** warnings using OpenWeatherMap

---

## Architecture

- **Accessibility & Overlay (`TrueCartAccessibilityService`)**: Traverses the active window in document order, extracts itemised fees via `BillParser`, and displays a floating bubble (`TYPE_ACCESSIBILITY_OVERLAY`).
- **Local Storage (`Room`)**: `ObservedBill`, `ObservedBillDao`, `TrueCartDatabase`.
- **Estimators (`logic/`)**:
  - `BillParser`: Pure Kotlin checkout screen parser.
  - `FeeEstimator`: On-device 4-stage fallback estimator, 3-hour time-bucket comparison, hourly insight, and 60-day rain-surge comparison.
  - `CommunityFeeEstimator`: Time-decay weighted (14-day half-life), 1.5× IQR outlier-trimmed estimator with 10-minute fresh cache and 5s timeout fallback.
  - `Geohash`: Precision-5 (~5 km) geohash encoder/neighbour finder.
  - `WeatherService`: OpenWeatherMap client with 30-minute cache.
- **Cloud Sync (`sync/`)**: `FirebaseRepository` (anonymous auth, deterministic document IDs, batch deletion), `BillUploadWorker` (WorkManager with exponential backoff), and `SyncPrefs` (opt-in consent).

---

## Privacy Guarantees

- **Opt-in by default**: Community sharing is **disabled** until you explicitly accept in the consent dialog (or toggle it in **Settings & Privacy**).
- **No PII uploaded**: Only anonymous Firebase UID, precision-5 geohash (~5 km cell), normalized city, platform key, hour bucket, and numeric fee totals are uploaded. Restaurant names, item names, addresses, and raw screen text never leave your device.
- **Delete anytime**: You can delete all community bills tied to your anonymous UID from **Settings & Privacy**.

---

## Setup & Building

1. Clone the repository and open it in Android Studio.
2. **Firebase**: Add your own `app/google-services.json` from the Firebase Console (enable Anonymous Authentication and Cloud Firestore). Deploy `firestore.indexes.json` and review `firestore.rules.suggested`.
3. **OpenWeatherMap (optional, for rain surge)**: Add your free API key to `local.properties`:
   ```properties
   OWM_API_KEY=your_api_key_here
   ```
4. Build & run unit tests:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug
   ```

---

## Installing on Android 13+

Sideloaded APKs on Android 13 and newer restrict Accessibility Services by default. To enable TrueCart:

1. Install the APK.
2. Open **Settings → Apps → TrueCart**.
3. Tap the **⋮** menu (top right) → **Allow restricted settings**.
4. Open **Settings → Accessibility → TrueCart** and turn it on.

> **Note:** TrueCart is a **hackathon proof of concept** and is **not Play-Store-ready**: Google Play restricts `AccessibilityService` usage to accessibility-focused tools, rejects `com.example.*` application IDs, and requires `targetSdk` compliance with current Play policies (`targetSdk` is currently `34`).
