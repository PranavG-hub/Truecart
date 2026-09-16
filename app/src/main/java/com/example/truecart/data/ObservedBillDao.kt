package com.example.truecart.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface ObservedBillDao {
    @Insert
    suspend fun insert(bill: ObservedBill)

    @Query("SELECT * FROM observed_bills WHERE platform = :platform AND (city = :city OR city IS NULL) AND timestampMillis >= :sinceMillis")
    suspend fun getRecentByPlatformAndCity(platform: String, city: String, sinceMillis: Long): List<ObservedBill>

    @Query("SELECT * FROM observed_bills WHERE platform = :platform AND timestampMillis >= :sinceMillis")
    suspend fun getRecentByPlatform(platform: String, sinceMillis: Long): List<ObservedBill>

    @Query("SELECT * FROM observed_bills")
    suspend fun getAllBills(): List<ObservedBill>

    @Query("""
        DELETE FROM observed_bills 
        WHERE totalFees <= 0
    """)
    suspend fun purgeCorruptedBills(): Int
    @Query("DELETE FROM observed_bills")
    suspend fun clearAllBills()
}
