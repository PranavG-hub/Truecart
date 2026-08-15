package com.example.truecart.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "observed_bills")
data class ObservedBill(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val platform: String,
    val city: String?,
    val timestampMillis: Long,
    val itemSubtotal: Double,
    val itemCount: Int?,
    val distanceKm: Double?,
    val platformFee: Double,
    val deliveryFee: Double,
    val packagingFee: Double,
    val gst: Double,
    val surgeAmount: Double,
    val smallCartFee: Double = 0.0,
    val totalFees: Double
)
