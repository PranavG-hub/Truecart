package com.example.truecart.logic

import com.example.truecart.data.ObservedBill
import com.example.truecart.data.ObservedBillDao
import android.util.Log
import java.util.*
import kotlin.math.ceil

data class FeeEstimateResult(
    val lowEstimate: Double?,
    val highEstimate: Double?,
    val medianEstimate: Double?,
    val sampleSize: Int,
    val confidenceLevel: String,
    val perCategoryBreakdown: Map<String, CategoryEstimate>,
    val noDataAvailable: Boolean = false
)

data class CategoryEstimate(
    val p25: Double,
    val median: Double,
    val p75: Double
)

class FeeEstimator(private val dao: ObservedBillDao) {

    suspend fun estimate(
        platform: String,
        city: String?,
        itemSubtotal: Double,
        itemCount: Int?,
        hourOfDay: Int,
        dayOfWeek: Int
    ): FeeEstimateResult {
        val thirtyDaysAgo = System.currentTimeMillis() - (30L * 24 * 60 * 60 * 1000)
        
        val allRecent = dao.getRecentByPlatform(platform, thirtyDaysAgo)
        
        if (allRecent.isEmpty()) {
            return FeeEstimateResult(
                lowEstimate = null,
                highEstimate = null,
                medianEstimate = null,
                sampleSize = 0,
                confidenceLevel = "None",
                perCategoryBreakdown = emptyMap(),
                noDataAvailable = true
            )
        }

        val isWeekend = dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY
        val hourBucket = hourOfDay / 3
        val subtotalBucket = getSubtotalBucket(itemSubtotal)

        Log.d("TrueCartDebug", "Estimating for $platform in $city at hour $hourOfDay (Bucket: $hourBucket), Subtotal: ₹$itemSubtotal (Bucket: $subtotalBucket)")

        // Stage 1: Platform + City + Hour + Subtotal Range (Strict)
        var filtered = filterBills(allRecent, city, hourBucket, isWeekend, subtotalBucket)
        var confidence = "High"

        // Stage 2: Drop Hour bucket
        if (filtered.size < 10) {
            filtered = filterBills(allRecent, city, null, isWeekend, subtotalBucket)
            confidence = "Medium"
        }
        
        // Stage 3: Drop City filter
        if (filtered.size < 10) {
            filtered = filterBills(allRecent, null, null, isWeekend, subtotalBucket)
            confidence = "Low"
        }
        
        // Stage 4: Drop Subtotal bucket (Final fallback to platform-wide)
        if (filtered.size < 5) {
            filtered = allRecent
            confidence = "Minimal"
        }

        if (filtered.isEmpty()) {
            return FeeEstimateResult(
                lowEstimate = null,
                highEstimate = null,
                medianEstimate = null,
                sampleSize = 0,
                confidenceLevel = "None",
                perCategoryBreakdown = emptyMap(),
                noDataAvailable = true
            )
        }

        return calculateResult(filtered, confidence)
    }

    private fun filterBills(
        bills: List<ObservedBill>, 
        city: String?, 
        hourBucket: Int?, 
        isWeekend: Boolean,
        subtotalBucket: String? = null
    ): List<ObservedBill> {
        val calendar = Calendar.getInstance()
        return bills.filter { bill ->
            calendar.timeInMillis = bill.timestampMillis
            val billHourBucket = calendar.get(Calendar.HOUR_OF_DAY) / 3
            val dow = calendar.get(Calendar.DAY_OF_WEEK)
            val billIsWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
            val billSubtotalBucket = getSubtotalBucket(bill.itemSubtotal)
            
            (city == null || bill.city == city) &&
            (hourBucket == null || billHourBucket == hourBucket) &&
            (billIsWeekend == isWeekend) &&
            (subtotalBucket == null || billSubtotalBucket == subtotalBucket)
        }
    }

    private fun getSubtotalBucket(subtotal: Double): String {
        return when {
            subtotal < 200.0 -> "SMALL"
            subtotal < 500.0 -> "MEDIUM"
            else -> "LARGE"
        }
    }

    private fun calculateResult(bills: List<ObservedBill>, confidence: String): FeeEstimateResult {
        Log.d("TrueCartDebug", "=== DUMPING CONTRIBUTING ROWS (Size: ${bills.size}, Confidence: $confidence) ===")
        val subtotals = bills.map { it.itemSubtotal }
        val minSubtotal = subtotals.minOrNull() ?: 0.0
        val maxSubtotal = subtotals.maxOrNull() ?: 0.0
        
        bills.forEachIndexed { index, bill ->
            val status = if (bill.totalFees < 10) "!!! SUSPICIOUS LOW !!!" else "OK"
            Log.d("TrueCartDebug", "Row #$index | Platform: ${bill.platform} | City: ${bill.city} | Subtotal: ₹${bill.itemSubtotal} | TotalFees: ₹${bill.totalFees} | Status: $status | TS: ${bill.timestampMillis}")
        }
        Log.d("TrueCartDebug", "Subtotal Range: ₹$minSubtotal to ₹$maxSubtotal (Ratio: ${if (minSubtotal > 0) maxSubtotal / minSubtotal else 0})")
        Log.d("TrueCartDebug", "============================================================================")

        val categories = listOf(
            "platformFee" to bills.map { it.platformFee },
            "deliveryFee" to bills.map { it.deliveryFee },
            "packagingFee" to bills.map { it.packagingFee },
            "gst" to bills.map { it.gst },
            "surgeAmount" to bills.map { it.surgeAmount }
        )

        val breakdown = mutableMapOf<String, CategoryEstimate>()
        var lowTotal = 0.0
        var highTotal = 0.0
        var medianTotal = 0.0

        for ((name, values) in categories) {
            val sorted = values.sorted()
            val p25 = getPercentile(sorted, 0.25)
            val median = getPercentile(sorted, 0.50)
            val p75 = getPercentile(sorted, 0.75)
            
            breakdown[name] = CategoryEstimate(p25, median, p75)
            lowTotal += p25
            highTotal += p75
            medianTotal += median
        }

        return FeeEstimateResult(
            lowEstimate = lowTotal,
            highEstimate = highTotal,
            medianEstimate = medianTotal,
            sampleSize = bills.size,
            confidenceLevel = confidence,
            perCategoryBreakdown = breakdown
        )
    }

    private fun getPercentile(sortedValues: List<Double>, percentile: Double): Double {
        if (sortedValues.isEmpty()) return 0.0
        val index = ceil(percentile * sortedValues.size).toInt() - 1
        return sortedValues[index.coerceIn(0, sortedValues.size - 1)]
    }
}
