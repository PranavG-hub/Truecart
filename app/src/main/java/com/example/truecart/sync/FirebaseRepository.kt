package com.example.truecart.sync

import android.util.Log
import com.example.truecart.data.ObservedBill
import com.example.truecart.logic.normalizeCity
import com.google.firebase.Timestamp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.tasks.await
import java.util.Date

enum class UploadOutcome {
    SUCCESS,
    RETRYABLE_FAILURE,
    PERMANENT_FAILURE
}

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
        const val PARSE_VERSION = 2          // bump when parser logic changes
        const val UPLOAD_RATE_LIMIT = 50     // max uploads per user per day (mirrors security rule)
    }

    private val db   = Firebase.firestore
    private val auth = Firebase.auth

    // ── Auth ──────────────────────────────────────────────────────────────────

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

    suspend fun uploadBill(bill: ObservedBill): UploadOutcome {
        val uid = currentUid ?: run {
            Log.w(TAG, "Upload skipped — not authenticated")
            return UploadOutcome.RETRYABLE_FAILURE
        }

        val normalizedCity = normalizeCity(bill.city) ?: ""
        val doc = hashMapOf(
            "uid"            to uid,
            "platform"       to bill.platform,
            "geohash"        to (bill.geohash ?: ""),
            "city"           to normalizedCity,
            "hour_bucket"    to bill.hourBucket,
            "day_of_week"    to bill.dayOfWeek,
            "is_weekend"     to bill.isWeekend,
            "is_raining"     to bill.isRainy,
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
            "timestamp_utc"  to Timestamp(Date(bill.timestampMillis))
        )

        val docId = "${uid}_${bill.id}_${bill.timestampMillis}"
        return try {
            db.collection(COLLECTION).document(docId).set(doc).await()
            Log.d(TAG, "Firestore upload OK: docId=$docId platform=${bill.platform} geohash=${bill.geohash} totalFees=${bill.totalFees}")
            UploadOutcome.SUCCESS
        } catch (e: FirebaseFirestoreException) {
            Log.e(TAG, "Firestore upload failed (${e.code}) for bill id=${bill.id}", e)
            when (e.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED,
                FirebaseFirestoreException.Code.INVALID_ARGUMENT,
                FirebaseFirestoreException.Code.FAILED_PRECONDITION -> UploadOutcome.PERMANENT_FAILURE
                else -> UploadOutcome.RETRYABLE_FAILURE
            }
        } catch (e: Exception) {
            Log.e(TAG, "Firestore upload failed for bill id=${bill.id}", e)
            UploadOutcome.RETRYABLE_FAILURE
        }
    }

    // ── Query (for CommunityFeeEstimator) ─────────────────────────────────────

    suspend fun queryBills(
        platform: String,
        geohashes: List<String>,
        sinceMillis: Long
    ): List<Map<String, Any>> {
        if (geohashes.isEmpty()) return emptyList()

        val sinceTimestamp = Timestamp(sinceMillis / 1000, 0)
        val results = mutableListOf<Map<String, Any>>()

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
        return results
    }

    suspend fun queryBillsByCity(
        platform: String,
        city: String,
        sinceMillis: Long
    ): List<Map<String, Any>> {
        val normalizedCity = normalizeCity(city) ?: return emptyList()
        val sinceTimestamp = Timestamp(sinceMillis / 1000, 0)
        val results = mutableListOf<Map<String, Any>>()

        val snapshot = db.collection(COLLECTION)
            .whereEqualTo("platform", platform)
            .whereEqualTo("city", normalizedCity)
            .whereGreaterThan("timestamp_utc", sinceTimestamp)
            .get()
            .await()

        for (doc in snapshot.documents) {
            doc.data?.let { results.add(it) }
        }
        Log.d(TAG, "Firestore city query: platform=$platform city=$normalizedCity → ${results.size} docs")
        return results
    }

    // ── Delete my data ────────────────────────────────────────────────────────

    /**
     * Deletes all Firestore documents uploaded by this anonymous user in batches of 400.
     * Returns [Result.success] with deleted count, or [Result.failure] on error.
     */
    suspend fun deleteMyData(): Result<Int> {
        val uid = currentUid ?: return Result.failure(IllegalStateException("Not signed in"))
        return try {
            val snapshot = db.collection(COLLECTION)
                .whereEqualTo("uid", uid)
                .get()
                .await()

            var deleted = 0
            for (chunk in snapshot.documents.chunked(400)) {
                val batch = db.batch()
                for (doc in chunk) {
                    batch.delete(doc.reference)
                }
                batch.commit().await()
                deleted += chunk.size
            }
            Log.d(TAG, "Deleted $deleted Firestore documents for uid=$uid")
            Result.success(deleted)
        } catch (e: Exception) {
            Log.e(TAG, "deleteMyData failed", e)
            Result.failure(e)
        }
    }
}
