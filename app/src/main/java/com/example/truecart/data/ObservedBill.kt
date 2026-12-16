package com.example.truecart.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "observed_bills")
data class ObservedBill(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val platform: String,
    val city: String?,
    /** Precision-5 geohash (~5 km cell). Never exact coordinates. */
    val geohash: String? = null,
    val timestampMillis: Long,
    val hourBucket: Int = 0,         // 0–23
    val dayOfWeek: Int = 0,          // Calendar.SUNDAY=1 … Calendar.SATURDAY=7
    val isWeekend: Boolean = false,
    val itemSubtotal: Double,
    val itemCount: Int?,
    val distanceKm: Double?,
    val platformFee: Double,
    val deliveryFee: Double,
    val packagingFee: Double,
    val gst: Double,
    val surgeAmount: Double,
    val smallCartFee: Double = 0.0,
    /** Sum of any fee lines whose label was not in the keyword table */
    val otherFees: Double = 0.0,
    val totalFees: Double,
    val grandTotal: Double? = null,
    /** True if it was raining when captured; null = weather unavailable */
    val isRainy: Boolean? = null,
    val appVersion: Int = 2,
    val parseVersion: Int = 2,
    /** False until this bill has been successfully uploaded to Firestore */
    val synced: Boolean = false
)
