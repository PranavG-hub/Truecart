package com.example.truecart.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

@Dao
interface ObservedBillDao {

    @Insert
    suspend fun insert(bill: ObservedBill): Long

    @Update
    suspend fun update(bill: ObservedBill)

    @Query("SELECT * FROM observed_bills WHERE platform = :platform AND (city = :city OR city IS NULL) AND timestampMillis >= :sinceMillis")
    suspend fun getRecentByPlatformAndCity(platform: String, city: String, sinceMillis: Long): List<ObservedBill>

    @Query("SELECT * FROM observed_bills WHERE platform = :platform AND timestampMillis >= :sinceMillis")
    suspend fun getRecentByPlatform(platform: String, sinceMillis: Long): List<ObservedBill>

    @Query("SELECT * FROM observed_bills")
    suspend fun getAllBills(): List<ObservedBill>

    /** Unsynced bills waiting to be uploaded to Firestore */
    @Query("SELECT * FROM observed_bills WHERE synced = 0 ORDER BY timestampMillis ASC")
    suspend fun getUnsynced(): List<ObservedBill>

    /** Mark a bill as successfully synced */
    @Query("UPDATE observed_bills SET synced = 1 WHERE id = :id")
    suspend fun markSynced(id: Long)

    /** Get bills tagged as rainy/clear for rain-surge comparison within a date window */
    @Query("SELECT * FROM observed_bills WHERE platform = :platform AND isRainy = :rainy AND timestampMillis >= :sinceMillis")
    suspend fun getBillsByRain(platform: String, rainy: Boolean, sinceMillis: Long): List<ObservedBill>

    @Query("""
        DELETE FROM observed_bills 
        WHERE totalFees <= 0
    """)
    suspend fun purgeCorruptedBills(): Int

    @Query("DELETE FROM observed_bills")
    suspend fun clearAllBills()
}
