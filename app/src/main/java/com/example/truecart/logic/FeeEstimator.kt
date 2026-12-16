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

fun normalizeCity(city: String?): String? {
    val trimmed = city?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
    return when (trimmed) {
        "bangalore", "bengaluru", "blr" -> "bengaluru"
        else -> trimmed
    }
}

class FeeEstimator(
    private val dao: ObservedBillDao,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {

    suspend fun estimate(
        platform: String,
        city: String?,
        itemSubtotal: Double,
        itemCount: Int?,
        hourOfDay: Int,
        dayOfWeek: Int
    ): FeeEstimateResult {
        val thirtyDaysAgo = nowProvider() - (30L * 24 * 60 * 60 * 1000L)
        val normalizedCity = normalizeCity(city)

        val allRecent = dao.getRecentByPlatform(platform, thirtyDaysAgo)
            .filter { it.totalFees > 0 }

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

        Log.d("TrueCartDebug", "Estimating for $platform in $normalizedCity at hour $hourOfDay (Bucket: $hourBucket), Subtotal: ₹$itemSubtotal (Bucket: $subtotalBucket)")

        // Stage 1: Platform + City + Hour + Subtotal Range (Strict)
        var filtered = filterBills(allRecent, normalizedCity, hourBucket, isWeekend, subtotalBucket)
        var confidence = "High"

        // Stage 2: Drop Hour bucket
        if (filtered.size < 10) {
            filtered = filterBills(allRecent, normalizedCity, null, isWeekend, subtotalBucket)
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
        currentTimeMillis: Long = nowProvider()
    ): TimeComparisonResult? {
        val thirtyDaysAgo = currentTimeMillis - (30L * 24 * 60 * 60 * 1000L)
        val normalizedCity = normalizeCity(city)
        val recentBills = dao.getRecentByPlatform(platform, thirtyDaysAgo)
            .filter { it.totalFees > 0 }

        if (recentBills.size < 3) return null

        val subtotalBucket = getSubtotalBucket(itemSubtotal)
        var relevantBills = recentBills.filter {
            (normalizedCity == null || normalizeCity(it.city) == normalizedCity) &&
                getSubtotalBucket(it.itemSubtotal) == subtotalBucket
        }
        if (relevantBills.size < 3) {
            relevantBills = recentBills.filter {
                normalizedCity == null || normalizeCity(it.city) == normalizedCity
            }
        }
        if (relevantBills.size < 3) {
            relevantBills = recentBills
        }

        if (relevantBills.isEmpty()) return null

        val calendar = Calendar.getInstance()
        calendar.timeInMillis = currentTimeMillis

        val currentHour = calendar.get(Calendar.HOUR_OF_DAY)
        val currentMinute = calendar.get(Calendar.MINUTE)
        // 3-hour buckets (8 per day: 0=0-3, 1=3-6, ..., 7=21-24)
        val bucketSizeMins = 180
        val bucketsPerDay = 8
        val currentBucket = currentHour / 3

        val bucketMedians = mutableMapOf<Int, Double>()
        val groupedBills = relevantBills.groupBy {
            calendar.timeInMillis = it.timestampMillis
            calendar.get(Calendar.HOUR_OF_DAY) / 3
        }

        for ((bucket, billsInBucket) in groupedBills) {
            if (billsInBucket.size < 3) continue
            val sortedFees = billsInBucket.map { it.totalFees }.sorted()
            bucketMedians[bucket] = getPercentile(sortedFees, 0.50)
        }

        val currentMedian = bucketMedians[currentBucket] ?: return null

        val formatBucketTime = { bucket: Int ->
            val h = bucket * 3
            val isPm = h >= 12
            val h12 = if (h % 12 == 0) 12 else h % 12
            String.format(Locale.US, "%d:00 %s", h12, if (isPm) "PM" else "AM")
        }

        val currentTimeStr = String.format(
            Locale.US, "%d:%02d %s",
            if (currentHour % 12 == 0) 12 else currentHour % 12,
            currentMinute,
            if (currentHour >= 12) "PM" else "AM"
        )

        var bestFutureBucket = -1
        var bestFutureMedian = currentMedian
        var waitBuckets = 0

        for (i in 1..2) {
            val futureBucket = (currentBucket + i) % bucketsPerDay
            val futureMedian = bucketMedians[futureBucket] ?: continue
            if (futureMedian < bestFutureMedian) {
                bestFutureMedian = futureMedian
                bestFutureBucket = futureBucket
                waitBuckets = i
            }
        }

        val minSavingsThreshold = 5.0

        if (bestFutureBucket != -1 && (currentMedian - bestFutureMedian) >= minSavingsThreshold) {
            val waitMins = waitBuckets * bucketSizeMins - (currentHour % 3) * 60 - currentMinute
            return TimeComparisonResult(
                currentTimeStr = currentTimeStr,
                currentFee = currentMedian,
                futureTimeStr = formatBucketTime(bestFutureBucket),
                futureFee = bestFutureMedian,
                savings = currentMedian - bestFutureMedian,
                shouldWait = true,
                waitMins = waitMins.coerceAtLeast(1)
            )
        }

        val nextBucket = (currentBucket + 1) % bucketsPerDay
        val nextMedian = bucketMedians[nextBucket]
        if (nextMedian != null && nextMedian >= currentMedian + minSavingsThreshold) {
            val waitMins = bucketSizeMins - (currentHour % 3) * 60 - currentMinute
            return TimeComparisonResult(
                currentTimeStr = currentTimeStr,
                currentFee = currentMedian,
                futureTimeStr = formatBucketTime(nextBucket),
                futureFee = nextMedian,
                savings = nextMedian - currentMedian,
                shouldWait = false,
                waitMins = waitMins.coerceAtLeast(1)
            )
        }

        return null
    }

    /**
     * Compares the current hour's median fee against the next 3 hours using a 30-day window.
     * Requires at least 3 bills per hour and >= ₹5 savings.
     */
    suspend fun getBestTimeInsight(
        platform: String,
        currentTimeMillis: Long = nowProvider()
    ): HistoricalInsight? {
        val thirtyDaysAgo = currentTimeMillis - (30L * 24 * 60 * 60 * 1000L)
        val allBills = dao.getRecentByPlatform(platform, thirtyDaysAgo)
            .filter { it.totalFees > 0 }
        if (allBills.isEmpty()) return null

        val calendar = Calendar.getInstance()
        val byHour = allBills.groupBy {
            calendar.timeInMillis = it.timestampMillis
            calendar.get(Calendar.HOUR_OF_DAY)
        }

        val hourMedianFee = byHour
            .filterValues { it.size >= 3 }
            .mapValues { (_, bills) -> getPercentile(bills.map { it.totalFees }.sorted(), 0.50) }

        calendar.timeInMillis = currentTimeMillis
        val nowHour = calendar.get(Calendar.HOUR_OF_DAY)
        val nowMin = calendar.get(Calendar.MINUTE)

        val currentFee = hourMedianFee[nowHour] ?: return null

        var bestHour: Int? = null
        var bestFee = currentFee
        for (offset in 1..3) {
            val candidateHour = (nowHour + offset) % 24
            val candidateFee = hourMedianFee[candidateHour] ?: continue
            if (candidateFee < bestFee) {
                bestFee = candidateFee
                bestHour = candidateHour
            }
        }

        val cheapHour = bestHour ?: return null
        val savings = currentFee - bestFee
        if (savings < 5.0) return null

        val minutesUntilCheapest = ((cheapHour - nowHour + 24) % 24) * 60 - nowMin

        fun hourLabel(h: Int): String {
            val isPm = h >= 12
            val h12 = if (h % 12 == 0) 12 else h % 12
            return "$h12 ${if (isPm) "PM" else "AM"}"
        }

        return HistoricalInsight(
            cheapestHourLabel = hourLabel(cheapHour),
            cheapestAvgFee = bestFee,
            priceyHourLabel = hourLabel(nowHour),
            priceyAvgFee = currentFee,
            minutesUntilCheapest = minutesUntilCheapest,
            potentialSavings = savings,
            totalBills = allBills.size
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
        val normalizedCity = normalizeCity(city)
        return bills.filter { bill ->
            calendar.timeInMillis = bill.timestampMillis
            val billHourBucket = calendar.get(Calendar.HOUR_OF_DAY) / 3
            val dow = calendar.get(Calendar.DAY_OF_WEEK)
            val billIsWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
            val billSubtotalBucket = getSubtotalBucket(bill.itemSubtotal)

            (normalizedCity == null || normalizeCity(bill.city) == normalizedCity) &&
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

    fun getPercentile(sortedValues: List<Double>, percentile: Double): Double {
        if (sortedValues.isEmpty()) return 0.0
        val index = ceil(percentile * sortedValues.size).toInt() - 1
        return sortedValues[index.coerceIn(0, sortedValues.size - 1)]
    }

    /**
     * Compares rainy-day bills to clear-day bills for [platform] over a 60-day window.
     * Requires at least 3 rainy and 3 clear bills.
     */
    suspend fun getRainSurgeEstimate(platform: String): RainSurgeEstimate? {
        val sixtyDaysAgo = nowProvider() - (60L * 24 * 60 * 60 * 1000L)
        val rainyBills = dao.getBillsByRain(platform, rainy = true, sinceMillis = sixtyDaysAgo)
            .filter { it.totalFees > 0 }
        val clearBills = dao.getBillsByRain(platform, rainy = false, sinceMillis = sixtyDaysAgo)
            .filter { it.totalFees > 0 }

        Log.d("TrueCartDebug", "RainSurge: ${rainyBills.size} rainy bills, ${clearBills.size} clear bills for $platform")

        if (rainyBills.size < 3 || clearBills.size < 3) return null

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

