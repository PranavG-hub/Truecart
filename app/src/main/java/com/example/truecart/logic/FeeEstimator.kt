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

data class TimeComparisonResult(
    val currentTimeStr: String,
    val currentFee: Double,
    val futureTimeStr: String,
    val futureFee: Double,
    val savings: Double,
    val shouldWait: Boolean,
    val waitMins: Int
)

/** Always-available insight derived from all stored bills, no current-time dependency. */
data class HistoricalInsight(
    val cheapestHourLabel: String,
    val cheapestAvgFee: Double,
    val priceyHourLabel: String,
    val priceyAvgFee: Double,
    val minutesUntilCheapest: Int,
    val potentialSavings: Double,
    val totalBills: Int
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

    suspend fun getTimeBasedComparison(
        platform: String,
        city: String?,
        itemSubtotal: Double,
        currentTimeMillis: Long
    ): TimeComparisonResult? {
        val thirtyDaysAgo = currentTimeMillis - (30L * 24 * 60 * 60 * 1000)
        // Exclude bills whose totalFees is ≤ 0 — these are artefacts of parsing failures
        // (e.g. grandTotal < subtotal because a coupon was mistakenly counted).
        val recentBills = dao.getRecentByPlatform(platform, thirtyDaysAgo)
            .filter { it.totalFees > 0 }

        if (recentBills.isEmpty()) return null
        // Need at least 5 clean bills to produce a meaningful time-based comparison.
        // With fewer bills there is too little data per 30-minute bucket to be reliable.
        if (recentBills.size < 5) {
            Log.d("TrueCartDebug", "TimeComparison skipped: only ${recentBills.size} valid bills (need ≥ 5)")
            return null
        }

        // Try with subtotal bucket filter first; fall back to all bills if too few
        val subtotalBucket = getSubtotalBucket(itemSubtotal)
        var relevantBills = recentBills.filter {
            (city == null || it.city == city) && getSubtotalBucket(it.itemSubtotal) == subtotalBucket
        }
        if (relevantBills.size < 5) {
            // Drop subtotal filter but keep city
            relevantBills = recentBills.filter { city == null || it.city == city }
        }
        if (relevantBills.size < 5) {
            // Drop city filter too
            relevantBills = recentBills
        }

        if (relevantBills.isEmpty()) return null

        val calendar = Calendar.getInstance()
        calendar.timeInMillis = currentTimeMillis

        val currentHour = calendar.get(Calendar.HOUR_OF_DAY)
        val currentMinute = calendar.get(Calendar.MINUTE)
        val currentMinuteOfDay = currentHour * 60 + currentMinute
        // Use 30-minute buckets (48 per day) instead of 15-min buckets so we have more bills per slot
        val bucketSizeMins = 30
        val bucketsPerDay = 24 * 60 / bucketSizeMins // 48
        val currentBucket = currentMinuteOfDay / bucketSizeMins

        val bucketMedians = mutableMapOf<Int, Double>()
        val groupedBills = relevantBills.groupBy {
            calendar.timeInMillis = it.timestampMillis
            val minOfDay = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
            minOfDay / bucketSizeMins
        }

        for ((bucket, billsInBucket) in groupedBills) {
            // Only 1 bill required per bucket — use its fee directly
            val sortedFees = billsInBucket.map { it.totalFees }.sorted()
            bucketMedians[bucket] = getPercentile(sortedFees, 0.50)
        }

        Log.d("TrueCartDebug", "Time comparison: currentBucket=$currentBucket, buckets with data=${bucketMedians.keys}")

        val currentMedian = bucketMedians[currentBucket]
            ?: bucketMedians.entries.minByOrNull { kotlin.math.abs(it.key - currentBucket) }?.value
            ?: return null

        val formatTime = { bucket: Int ->
            val totalMins = bucket * bucketSizeMins
            val h = totalMins / 60
            val m = totalMins % 60
            val isPm = h >= 12
            val h12 = if (h % 12 == 0) 12 else h % 12
            String.format(Locale.US, "%d:%02d %s", h12, m, if (isPm) "PM" else "AM")
        }

        val currentTimeStr = String.format(Locale.US, "%d:%02d %s",
            if (currentHour % 12 == 0) 12 else currentHour % 12,
            currentMinute,
            if (currentHour >= 12) "PM" else "AM"
        )

        // Look up to 3 future buckets (90 mins) for a cheaper slot
        var bestFutureBucket = -1
        var bestFutureMedian = currentMedian
        var waitBuckets = 0

        for (i in 1..3) {
            val futureBucket = (currentBucket + i) % bucketsPerDay
            val futureMedian = bucketMedians[futureBucket] ?: continue
            if (futureMedian < bestFutureMedian) {
                bestFutureMedian = futureMedian
                bestFutureBucket = futureBucket
                waitBuckets = i
            }
        }

        val minSavingsThreshold = 5.0 // lowered from 10 to show more useful comparisons

        if (bestFutureBucket != -1 && (currentMedian - bestFutureMedian) >= minSavingsThreshold) {
            return TimeComparisonResult(
                currentTimeStr = currentTimeStr,
                currentFee = currentMedian,
                futureTimeStr = formatTime(bestFutureBucket),
                futureFee = bestFutureMedian,
                savings = currentMedian - bestFutureMedian,
                shouldWait = true,
                waitMins = waitBuckets * bucketSizeMins
            )
        }

        // Check if ordering NOW is better than next bucket
        val nextBucket = (currentBucket + 1) % bucketsPerDay
        val nextMedian = bucketMedians[nextBucket]
        if (nextMedian != null && nextMedian >= currentMedian + minSavingsThreshold) {
            return TimeComparisonResult(
                currentTimeStr = currentTimeStr,
                currentFee = currentMedian,
                futureTimeStr = formatTime(nextBucket),
                futureFee = nextMedian,
                savings = nextMedian - currentMedian,
                shouldWait = false,
                waitMins = bucketSizeMins
            )
        }

        return null
    }

    /**
     * Looks at ALL stored bills grouped by hour-of-day.
     * Computes minutes until the cheapest hour from now and potential savings.
     * ALWAYS works as long as >= 1 bill is stored.
     */
    suspend fun getBestTimeInsight(platform: String, currentTimeMillis: Long): HistoricalInsight? {
        val allBills = dao.getAllBills().filter { it.platform == platform && it.totalFees > 0 }
        // Require at least 5 bills so that a single midnight order doesn't create phantom advice
        if (allBills.size < 5) {
            Log.d("TrueCartDebug", "HistoricalInsight skipped: only ${allBills.size} valid bills (need ≥ 5)")
            return null
        }

        val calendar = Calendar.getInstance()

        // Group bills by hour of day and compute average fee per hour
        val byHour = allBills.groupBy {
            calendar.timeInMillis = it.timestampMillis
            calendar.get(Calendar.HOUR_OF_DAY)
        }
        val hourAvgFee = byHour.mapValues { (_, bills) -> bills.map { it.totalFees }.average() }

        // Need data across at least 2 different hours — otherwise cheapest == priciest
        if (hourAvgFee.size < 2) return null

        val cheapestEntry = hourAvgFee.minByOrNull { it.value } ?: return null
        val currentEntry  = hourAvgFee.maxByOrNull { it.value } ?: return null // priciest hour

        val savings = currentEntry.value - cheapestEntry.value
        // Only worth showing if there's a meaningful savings difference
        if (savings < 5.0) return null

        // Calculate minutes from now until cheapest hour starts
        calendar.timeInMillis = currentTimeMillis
        val currentHour   = calendar.get(Calendar.HOUR_OF_DAY)
        val currentMinute = calendar.get(Calendar.MINUTE)
        val cheapestHour  = cheapestEntry.key

        val minutesUntilCheapest = if (cheapestHour > currentHour) {
            (cheapestHour - currentHour) * 60 - currentMinute
        } else if (cheapestHour == currentHour) {
            0
        } else {
            // cheapest hour is tomorrow
            (24 - currentHour + cheapestHour) * 60 - currentMinute
        }

        fun hourLabel(h: Int): String {
            val isPm = h >= 12
            val h12 = if (h % 12 == 0) 12 else h % 12
            return "$h12 ${if (isPm) "PM" else "AM"}"
        }

        Log.d("TrueCartDebug", "HistoricalInsight: cheapest=${hourLabel(cheapestHour)} ₹${cheapestEntry.value}, minsUntil=$minutesUntilCheapest, savings=₹$savings")

        return HistoricalInsight(
            cheapestHourLabel    = hourLabel(cheapestHour),
            cheapestAvgFee       = cheapestEntry.value,
            priceyHourLabel      = hourLabel(currentEntry.key),
            priceyAvgFee         = currentEntry.value,
            minutesUntilCheapest = minutesUntilCheapest,
            potentialSavings     = savings,
            totalBills           = allBills.size
        )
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

        // Use per-bill totalFees to compute percentiles — avoids inflating the range
        // by independently summing each category's P25 and P75.
        val sortedTotalFees = bills.map { it.totalFees }.sorted()
        val lowTotal    = getPercentile(sortedTotalFees, 0.25)
        val medianTotal = getPercentile(sortedTotalFees, 0.50)
        val highTotal   = getPercentile(sortedTotalFees, 0.75)

        // Per-category breakdown kept for detailed logging
        val categories = listOf(
            "platformFee" to bills.map { it.platformFee },
            "deliveryFee" to bills.map { it.deliveryFee },
            "packagingFee" to bills.map { it.packagingFee },
            "gst" to bills.map { it.gst },
            "surgeAmount" to bills.map { it.surgeAmount },
            "smallCartFee" to bills.map { it.smallCartFee }
        )
        val breakdown = mutableMapOf<String, CategoryEstimate>()
        for ((name, values) in categories) {
            val sorted = values.sorted()
            breakdown[name] = CategoryEstimate(
                getPercentile(sorted, 0.25),
                getPercentile(sorted, 0.50),
                getPercentile(sorted, 0.75)
            )
        }

        Log.d("TrueCartDebug", "Fee range: P25=₹$lowTotal Median=₹$medianTotal P75=₹$highTotal")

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

    /**
     * Compares rainy-day bills to clear-day bills for [platform].
     * Returns a [RainSurgeEstimate] describing how much extra users typically pay during rain,
     * or null if there aren't enough bills to make a meaningful comparison.
     */
    suspend fun getRainSurgeEstimate(platform: String): RainSurgeEstimate? {
        val rainyBills = dao.getBillsByRain(platform, rainy = true).filter { it.totalFees > 0 }
        val clearBills = dao.getBillsByRain(platform, rainy = false).filter { it.totalFees > 0 }

        Log.d("TrueCartDebug", "RainSurge: ${rainyBills.size} rainy bills, ${clearBills.size} clear bills for $platform")

        // Need at least 1 rainy bill and 1 clear bill to compare
        if (rainyBills.isEmpty() || clearBills.isEmpty()) return null

        val avgRainy = rainyBills.map { it.totalFees }.average()
        val avgClear = clearBills.map { it.totalFees }.average()
        val surgeDelta = avgRainy - avgClear

        // Only report if rain makes a noticeable difference (≥ ₹5)
        if (surgeDelta < 5.0) return null

        val label = when {
            surgeDelta >= 50 -> "🌧️ Heavy rain surge expected"
            surgeDelta >= 20 -> "🌧️ Rain surge likely"
            else             -> "🌦️ Slight rain fee increase"
        }

        Log.d("TrueCartDebug", "RainSurge: avgClear=₹$avgClear, avgRainy=₹$avgRainy, delta=₹$surgeDelta")

        return RainSurgeEstimate(
            surgeDelta    = surgeDelta,
            avgClearFee   = avgClear,
            avgRainyFee   = avgRainy,
            rainyBillCount = rainyBills.size,
            clearBillCount = clearBills.size,
            label         = label
        )
    }
}

/** Result of rain-surge analysis from historical data. */
data class RainSurgeEstimate(
    /** Average extra fee paid during rain vs clear weather */
    val surgeDelta: Double,
    val avgClearFee: Double,
    val avgRainyFee: Double,
    val rainyBillCount: Int,
    val clearBillCount: Int,
    /** Short human-readable label for the bubble */
    val label: String
)

