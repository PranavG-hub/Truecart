package com.example.truecart

import com.example.truecart.data.ObservedBill
import com.example.truecart.data.ObservedBillDao
import com.example.truecart.logic.normalizeCity

class FakeObservedBillDao : ObservedBillDao {
    private val bills = mutableListOf<ObservedBill>()
    private var nextId = 1L

    override suspend fun insert(bill: ObservedBill): Long {
        val id = if (bill.id == 0L) nextId++ else bill.id
        bills.add(bill.copy(id = id))
        return id
    }

    override suspend fun update(bill: ObservedBill) {
        val idx = bills.indexOfFirst { it.id == bill.id }
        if (idx >= 0) bills[idx] = bill
    }

    override suspend fun getRecentByPlatformAndCity(
        platform: String,
        city: String,
        sinceMillis: Long
    ): List<ObservedBill> {
        val norm = normalizeCity(city)
        return bills.filter {
            it.platform == platform &&
                (normalizeCity(it.city) == norm || it.city == null) &&
                it.timestampMillis >= sinceMillis
        }
    }

    override suspend fun getRecentByPlatform(platform: String, sinceMillis: Long): List<ObservedBill> {
        return bills.filter { it.platform == platform && it.timestampMillis >= sinceMillis }
    }

    override suspend fun getAllBills(): List<ObservedBill> = bills.toList()

    override suspend fun getUnsynced(): List<ObservedBill> =
        bills.filter { !it.synced }.sortedBy { it.timestampMillis }

    override suspend fun markSynced(id: Long) {
        val idx = bills.indexOfFirst { it.id == id }
        if (idx >= 0) bills[idx] = bills[idx].copy(synced = true)
    }

    override suspend fun getBillsByRain(
        platform: String,
        rainy: Boolean,
        sinceMillis: Long
    ): List<ObservedBill> {
        return bills.filter {
            it.platform == platform && it.isRainy == rainy && it.timestampMillis >= sinceMillis
        }
    }

    override suspend fun purgeCorruptedBills(): Int {
        val before = bills.size
        bills.removeAll { it.totalFees <= 0.0 }
        return before - bills.size
    }

    override suspend fun clearAllBills() {
        bills.clear()
    }
}
