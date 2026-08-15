# Implementation Plan - Data-Driven Fee Estimation for TrueCart

Update TrueCart to use a Room-based historical data approach for fee estimation instead of hardcoded calculations. This involves setting up a Room database, implementing a statistical `FeeEstimator`, and wiring it into the existing `AccessibilityService`.

## User Review Required

> [!IMPORTANT]
> This plan adds Room dependencies and the `kapt` plugin to your project. It also introduces a new `FeeEstimator` class that replaces the hardcoded logic in `TrueCartAccessibilityService`.

> [!NOTE]
> To populate the database, the `AccessibilityService` will now attempt to "observe" and save real bill breakdowns when they are visible on screen. This is necessary for the `FeeEstimator` to have data to work with.

## Proposed Changes

### Build Configuration

#### [MODIFY] [libs.versions.toml](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/gradle/libs.versions.toml)
- Add Room version and library definitions.
- Add KSP or Kapt plugin definition (using Kapt for broad compatibility).

#### [MODIFY] [build.gradle.kts (app)](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/app/build.gradle.kts)
- Apply `kotlin-kapt` plugin.
- Add Room dependencies (`room-runtime`, `room-ktx`, `room-compiler`).

---

### Data Layer

#### [NEW] [ObservedBill.kt](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/app/src/main/java/com/example/truecart/data/ObservedBill.kt)
- Define `ObservedBill` entity with fields: `id`, `platform`, `city`, `timestampMillis`, `itemSubtotal`, `itemCount`, `distanceKm`, `platformFee`, `deliveryFee`, `packagingFee`, `gst`, `surgeAmount`, `totalFees`.

#### [NEW] [ObservedBillDao.kt](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/app/src/main/java/com/example/truecart/data/ObservedBillDao.kt)
- Define `getRecentByPlatformAndCity` and `getRecentByPlatform` methods.
- Add `insert` method.

#### [NEW] [TrueCartDatabase.kt](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/app/src/main/java/com/example/truecart/data/TrueCartDatabase.kt)
- Room database class to hold the `ObservedBill` table.

---

### Logic Layer

#### [NEW] [FeeEstimator.kt](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/app/src/main/java/com/example/truecart/logic/FeeEstimator.kt)
- Implement `estimate` method with:
    - Multi-stage fallback logic (Hour + City -> City -> Platform).
    - Percentile calculations (P25, Median, P75) per category.
    - Aggregation for low/high estimates.

---

### Service Integration

#### [MODIFY] [TrueCartAccessibilityService.kt](file:///C:/Users/hp/AndroidStudioProjects/TRUECART2/app/src/main/java/com/example/truecart/TrueCartAccessibilityService.kt)
- Initialize `TrueCartDatabase` and `FeeEstimator`.
- Update `onAccessibilityEvent` to:
    1. Scan for a full bill breakdown. If found, save to `ObservedBill`.
    2. If only a subtotal is found, use `FeeEstimator` to show an alert with the historical estimate.
- Update `calculateAndShowAlert` to use `FeeEstimator` results.

## Verification Plan

### Automated Tests
- Since this is a service-based app, we will verify via logcat and manual interaction.
- I will add a temporary "seed" function to populate the database with mock data to test the `FeeEstimator` logic immediately.

### Manual Verification
1. Deploy the app.
2. Enable Accessibility Service.
3. Open Zomato/Zepto/BookMyShow.
4. Verify that the overlay shows "Estimating..." or the estimated range based on (mock) data.
5. Navigate to a checkout screen with a real breakdown and verify (via logs) that it gets saved to the DB.
