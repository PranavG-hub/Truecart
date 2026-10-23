package com.example.truecart.sync

import android.util.Log
import com.example.truecart.data.ObservedBill
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.tasks.await

/**
 * Single source of truth for all Firestore reads and writes.
 *
 * Privacy guarantees:
 *  - Anonymous UID only — no name, email, phone number ever stored.
 *  - Only geohash (precision 5, ~5 km), never raw coordinates.
 *  - Only aggregated fee numbers — no item names, restaurant names, addresses.
 *  - Users can request deletion of their rows via [deleteMyData].
 */
class FirebaseRepository {

    companion object {
        private const val TAG = "TrueCart"
        const val COLLECTION = "observed_bills"
        const val PARSE_VERSION = 1          // bump when parser logic changes
        const val UPLOAD_RATE_LIMIT = 50     // max uploads per user per day (mirrors security rule)
    }

    private val db   = Firebase.firestore
    private val auth = Firebase.auth

    // ── Auth ──────────────────────────────────────────────────────────────────

    /**
     * Ensures an anonymous Firebase user exists.
     * Called once on service start; safe to call multiple times.
     */
    suspend fun ensureAnonymousAuth(): Boolean {
        if (auth.currentUser != null) return true
        return try {
            auth.signInAnonymously().await()
            Log.d(TAG, "Firebase: anonymous sign-in OK. UID=${auth.currentUser?.uid}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Firebase: anonymous sign-in failed", e)
            false
        }
    }

    val currentUid: String? get() = auth.currentUser?.uid

    // ── Upload ────────────────────────────────────────────────────────────────

    /**
     * Uploads a single [ObservedBill] to Firestore.
     *
     * Returns true on success, false on any error.
     * The caller (WorkManager) handles retry logic.
     *
     * What is uploaded vs what stays on device:
     *   ✅ Uploaded: geohash, platform, fees, timestamps, rain flag, app/parse version
     *   ❌ Never uploaded: item names, restaurant names, addresses, raw screen text,
     *                       exact GPS coordinates, phone/account numbers
     */
    suspend fun uploadBill(bill: ObservedBill): Boolean {
        val uid = currentUid ?: run {
            Log.w(TAG, "Upload skipped — not authenticated")
            return false
        }

        val doc = hashMapOf(
            "uid"            to uid,
            "platform"       to bill.platform,
            "geohash"        to (bill.geohash ?: ""),
            "city"           to (bill.city ?: ""),
            "hour_bucket"    to bill.hourBucket,
            "day_of_week"    to bill.dayOfWeek,
            "is_weekend"     to bill.isWeekend,
            "is_raining"     to bill.isRainy,     // null preserved — Firestore stores null
            "item_subtotal"  to bill.itemSubtotal,
            "delivery_fee"   to bill.deliveryFee,
            "platform_fee"   to bill.platformFee,
            "packaging_fee"  to bill.packagingFee,
            "surge_fee"      to bill.surgeAmount,
            "small_cart_fee" to bill.smallCartFee,
            "gst"            to bill.gst,
            "other_fees"     to bill.otherFees,
            "total_fees"     to bill.totalFees,
            "grand_total"    to (bill.grandTotal ?: (bill.itemSubtotal + bill.totalFees)),
            "app_version"    to bill.appVersion,
            "parse_version"  to bill.parseVersion,
            "timestamp_utc"  to com.google.firebase.Timestamp.now()
        )

        return try {
            db.collection(COLLECTION).add(doc).await()
            Log.d(TAG, "Firestore upload OK: platform=${bill.platform} geohash=${bill.geohash} totalFees=${bill.totalFees} isRainy=${bill.isRainy}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Firestore upload failed for bill id=${bill.id}", e)
            false
        }
    }

    // ── Query (for CommunityFeeEstimator) ─────────────────────────────────────

    /**
     * Fetches community bills matching [platform] within [geohashes] cells.
     * Returns raw Firestore documents as maps; CommunityFeeEstimator handles statistics.
     *
     * Filters applied server-side where possible (Firestore limits compound queries).
     * Additional filters (rain, hour_bucket, weekend) are applied client-side.
     */
    suspend fun queryBills(
        platform: String,
        geohashes: List<String>,
        sinceMillis: Long
    ): List<Map<String, Any>> {
        if (geohashes.isEmpty()) return emptyList()

        val sinceTimestamp = com.google.firebase.Timestamp(sinceMillis / 1000, 0)
        val results = mutableListOf<Map<String, Any>>()

        try {
            // Firestore `whereIn` supports up to 30 values; we have at most 9 (own + 8 neighbours)
            val snapshot = db.collection(COLLECTION)
                .whereEqualTo("platform", platform)
                .whereIn("geohash", geohashes.take(30))
                .whereGreaterThan("timestamp_utc", sinceTimestamp)
                .get()
                .await()

            for (doc in snapshot.documents) {
                doc.data?.let { results.add(it) }
            }
            Log.d(TAG, "Firestore query: platform=$platform geohashes=${geohashes.size} → ${results.size} docs")
        } catch (e: Exception) {
            Log.e(TAG, "Firestore query failed", e)
        }
        return results
    }

    /**
     * City-wide fallback query — drops geohash filter.
     */
    suspend fun queryBillsByCity(
        platform: String,
        city: String,
        sinceMillis: Long
    ): List<Map<String, Any>> {
        val sinceTimestamp = com.google.firebase.Timestamp(sinceMillis / 1000, 0)
        val results = mutableListOf<Map<String, Any>>()
        try {
            val snapshot = db.collection(COLLECTION)
                .whereEqualTo("platform", platform)
                .whereEqualTo("city", city)
                .whereGreaterThan("timestamp_utc", sinceTimestamp)
                .get()
                .await()
            for (doc in snapshot.documents) { doc.data?.let { results.add(it) } }
            Log.d(TAG, "Firestore city query: platform=$platform city=$city → ${results.size} docs")
        } catch (e: Exception) {
            Log.e(TAG, "Firestore city query failed", e)
        }
        return results
    }

    // ── Delete my data ────────────────────────────────────────────────────────

    /**
     * Deletes all Firestore documents uploaded by this anonymous user.
     * Called from the Settings screen when user taps "Delete my data".
     * Note: anonymous UID changes on reinstall — old data becomes orphaned (no UID to delete by).
     */
    suspend fun deleteMyData(): Int {
        val uid = currentUid ?: return 0
        var deleted = 0
        try {
            val snapshot = db.collection(COLLECTION)
                .whereEqualTo("uid", uid)
                .get()
                .await()
            for (doc in snapshot.documents) {
                doc.reference.delete().await()
                deleted++
            }
            Log.d(TAG, "Deleted $deleted Firestore documents for uid=$uid")
        } catch (e: Exception) {
            Log.e(TAG, "deleteMyData failed", e)
        }
        return deleted
    }
}
