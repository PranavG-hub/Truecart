package com.example.truecart.logic

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.truecart.data.ObservedBillDao
import com.example.truecart.sync.FirebaseRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln

// ── Result types ──────────────────────────────────────────────────────────────

data class CommunityEstimateResult(
    val lowEstimate: Double,
    val medianEstimate: Double,
    val highEstimate: Double,
    val sampleSize: Int,
    /** "low" (<10), "medium" (10–50), "high" (50+) */
    val confidence: String,
    /**
     * Human-readable scope label shown in the bubble.
     * e.g. "your area · 9 PM-12 AM · raining"
     */
    val scope: String,
    /** Which widening stage was used (1=strictest … 5=city-wide, 6=local fallback) */
    val stage: Int,
    /** True when no data at any stage — NEVER falls back to hardcoded values */
    val noData: Boolean = false,
    /** True when result came from local cache (<10 min old) */
    val fromCache: Boolean = false,
    /** True when cache is stale (unused; kept for binary compatibility) */
    val stale: Boolean = false,
    /** Per-category medians for detailed display */
    val categoryMedians: Map<String, Double> = emptyMap()
)

data class CommunityRainComparison(
    val avgClearFee: Double,
    val avgRainyFee: Double,
    val surgeDelta: Double,
    val rainyCount: Int,
    val clearCount: Int
)

// ── Estimator ─────────────────────────────────────────────────────────────────

/**
 * CommunityFeeEstimator — queries Firestore for crowd-sourced bill data,
 * applies outlier trimming, time-decay weighting, and computes P25/median/P75.
 *
 * Query widening stages (stops at first stage with sample_size >= 10):
 *   1. own geohash + hour_bucket + weekend + rain
 *   2. own + 8 neighbour cells + hour_bucket + weekend + rain
 *   3. neighbours + hour_bucket + weekend (drop rain filter)
 *   4. neighbours + weekend (drop hour filter)
 *   5. city-wide (all hours, all days, requires >= 10)
 *
 * Cache: results cached in SharedPreferences for 10 minutes (fresh only).
 * Falls back to [FeeEstimator] (on-device) when community data is unavailable or times out.
 */
class CommunityFeeEstimator(
    context: Context,
    private val repo: FirebaseRepository,
    private val localEstimator: FeeEstimator,
    private val dao: ObservedBillDao
) {
    companion object {
        private const val TAG = "TrueCart"
        const val CACHE_TTL_MS    = 10 * 60 * 1000L   // 10 minutes
        const val DECAY_HALF_LIFE = 14.0              // days
        const val MIN_SAMPLES     = 10
        const val LOOKBACK_DAYS   = 90L
        private const val PREFS_NAME = "community_cache"
        private const val QUERY_TIMEOUT_MS = 5_000L

        /** Groups hours into 3-hour buckets (0=0–3, 1=3–6 … 7=21–24) */
        fun hourOf3Bucket(hour: Int): Int = hour.coerceIn(0, 23) / 3

        fun subtotalBucket(subtotal: Double): String = when {
            subtotal < 200.0 -> "SMALL"
            subtotal < 500.0 -> "MEDIUM"
            else -> "LARGE"
        }

        fun format3HourBand(hour: Int): String {
            val startHour = hourOf3Bucket(hour) * 3
            val endHour = (startHour + 3) % 24
            fun fmt(h: Int): String = when (h) {
                0 -> "12 AM"
                12 -> "12 PM"
                in 1..11 -> "$h AM"
                else -> "${h - 12} PM"
            }
            return "${fmt(startHour)}-${fmt(endHour)}"
        }

        /**
         * Pure filter predicate for a Firestore row map.
         * Enforces parse_version >= 2, positive total_fees, and hour/3 matching.
         */
        fun matchesRow(
            row: Map<String, Any>,
            hourBucket: Int?,
            isWeekend: Boolean?,
            isRaining: Boolean?,
            geohashFilter: Set<String>? = null
        ): Boolean {
            val parseVersion = (row["parse_version"] as? Number)?.toInt() ?: 0
            if (parseVersion < 2) return false

            val fees = (row["total_fees"] as? Number)?.toDouble() ?: 0.0
            if (fees <= 0.0) return false

            if (geohashFilter != null) {
                val rowGeohash = row["geohash"] as? String ?: return false
                if (rowGeohash !in geohashFilter) return false
            }

            if (hourBucket != null) {
                val rawHour = (row["hour_bucket"] as? Number)?.toInt() ?: return false
                if (hourOf3Bucket(rawHour) != hourBucket) return false
            }

            if (isWeekend != null) {
                val rowWeekend = row["is_weekend"] as? Boolean
                if (rowWeekend != null && rowWeekend != isWeekend) return false
            }

            if (isRaining != null) {
                val rowRaining = row["is_raining"] as? Boolean
                if (rowRaining != null && rowRaining != isRaining) return false
            }

            return true
        }

        /** Nearest-rank percentile on a pre-sorted list. */
        fun percentile(sorted: List<Double>, p: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val idx = ceil(p * sorted.size).toInt() - 1
            return sorted[idx.coerceIn(0, sorted.size - 1)]
        }

        /**
         * 1.5 × IQR outlier trimming with a floor of 5.0 on IQR so tight spreads
         * do not discard legitimate surges.
         */
        fun trimOutliers(rows: List<WeightedRow>): List<WeightedRow> {
            if (rows.size < 4) return rows
            val fees = rows.map { (it.data["total_fees"] as? Number)?.toDouble() ?: 0.0 }.sorted()
            val q1 = percentile(fees, 0.25)
            val q3 = percentile(fees, 0.75)
            val iqr = maxOf(q3 - q1, 5.0)
            val lo = q1 - 1.5 * iqr
            val hi = q3 + 1.5 * iqr
            return rows.filter {
                val f = (it.data["total_fees"] as? Number)?.toDouble() ?: 0.0
                f in lo..hi
            }
        }

        fun weightedPercentile(rows: List<WeightedRow>, fees: List<Double>, p: Double): Double {
            if (rows.isEmpty()) return 0.0
            val sorted = rows.zip(fees).sortedBy { it.second }
            val totalW = sorted.sumOf { it.first.weight }
            if (totalW <= 0.0) return sorted[sorted.size / 2].second
            var cumW = 0.0
            for ((row, fee) in sorted) {
                cumW += row.weight
                if (cumW / totalW >= p) return fee
            }
            return sorted.last().second
        }

        /**
         * Compares rainy vs clear fees within the same 3-hour time band.
         * Requires at least 3 samples on each side and parse_version >= 2.
         */
        fun computeRainComparison(
            rows: List<Map<String, Any>>,
            hourOfDay: Int
        ): CommunityRainComparison? {
            val targetBand = hourOf3Bucket(hourOfDay)
            val validInBand = rows.filter { row ->
                val pv = (row["parse_version"] as? Number)?.toInt() ?: 0
                val fees = (row["total_fees"] as? Number)?.toDouble() ?: 0.0
                val rawHour = (row["hour_bucket"] as? Number)?.toInt()
                pv >= 2 && fees > 0.0 && rawHour != null && hourOf3Bucket(rawHour) == targetBand
            }
            val rainy = validInBand.filter { it["is_raining"] == true }
                .mapNotNull { (it["total_fees"] as? Number)?.toDouble() }
            val clear = validInBand.filter { it["is_raining"] == false }
                .mapNotNull { (it["total_fees"] as? Number)?.toDouble() }

            if (rainy.size < 3 || clear.size < 3) return null
            val avgRainy = rainy.average()
            val avgClear = clear.average()
            return CommunityRainComparison(
                avgClearFee = avgClear,
                avgRainyFee = avgRainy,
                surgeDelta = avgRainy - avgClear,
                rainyCount = rainy.size,
                clearCount = clear.size
            )
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ── Public API ────────────────────────────────────────────────────────────

    suspend fun estimate(
        platform: String,
        geohash: String?,
        city: String?,
        hourOfDay: Int,
        isWeekend: Boolean,
        isRaining: Boolean?,
        itemSubtotal: Double
    ): CommunityEstimateResult = withContext(Dispatchers.IO) {

        val cacheKey = cacheKey(platform, geohash, hourOfDay, isWeekend, isRaining)
        val cached = getCached(cacheKey)
        if (cached != null) {
            Log.d(TAG, "CommunityEstimator: returning fresh cached result (stage=${cached.stage})")
            return@withContext cached
        }

        val communityResult = estimateCommunityOrNull(
            platform = platform,
            geohash = geohash,
            city = city,
            hourOfDay = hourOfDay,
            isWeekend = isWeekend,
            isRaining = isRaining
        )
        if (communityResult != null) {
            putCache(cacheKey, communityResult)
            return@withContext communityResult
        }

        // ── Fallback to on-device personal history ────────────────────────────
        Log.d(TAG, "CommunityEstimator: no community data — falling back to on-device estimator")
        val calendar = Calendar.getInstance()
        val localResult = localEstimator.estimate(
            platform, city, itemSubtotal, null,
            hourOfDay, calendar.get(Calendar.DAY_OF_WEEK)
        )
        if (!localResult.noDataAvailable) {
            return@withContext CommunityEstimateResult(
                lowEstimate = localResult.lowEstimate ?: 0.0,
                medianEstimate = localResult.medianEstimate ?: 0.0,
                highEstimate = localResult.highEstimate ?: 0.0,
                sampleSize = localResult.sampleSize,
                confidence = "low",
                scope = "your device only",
                stage = 6,
                fromCache = false
            )
        }

        CommunityEstimateResult(
            lowEstimate = 0.0, medianEstimate = 0.0, highEstimate = 0.0,
            sampleSize = 0, confidence = "none", scope = "", stage = 0, noData = true
        )
    }

    /**
     * Runs the community query stages under a 5s timeout.
     * Returns null on timeout, error, or insufficient samples so caller falls back to local history.
     */
    suspend fun estimateCommunityOrNull(
        platform: String,
        geohash: String?,
        city: String?,
        hourOfDay: Int,
        isWeekend: Boolean,
        isRaining: Boolean?
    ): CommunityEstimateResult? {
        return try {
            withTimeoutOrNull(QUERY_TIMEOUT_MS) {
                val sinceMillis = System.currentTimeMillis() - LOOKBACK_DAYS * 24 * 60 * 60 * 1000L
                val hourBucket = hourOf3Bucket(hourOfDay)

                val ownCell = geohash ?: ""
                val neighbours = if (ownCell.isNotEmpty()) Geohash.neighbours(ownCell) else emptyList()
                val nearCells = (listOf(ownCell).filter { it.isNotEmpty() } + neighbours).distinct()

                // Fetch near-cells pool ONCE, then filter per stage in memory
                val nearPool = if (nearCells.isNotEmpty()) {
                    repo.queryBills(platform, nearCells, sinceMillis)
                } else {
                    emptyList()
                }

                // Stage 1: own cell + hour + weekend + rain
                if (ownCell.isNotEmpty()) {
                    val s1 = filterPool(nearPool, hourBucket, isWeekend, isRaining, setOf(ownCell))
                    if (s1.size >= MIN_SAMPLES) {
                        return@withTimeoutOrNull buildResult(s1, 1, scopeLabel(hourOfDay, isRaining, "your area"))
                    }
                }

                // Stage 2: near cells + hour + weekend + rain
                val s2 = filterPool(nearPool, hourBucket, isWeekend, isRaining)
                if (s2.size >= MIN_SAMPLES) {
                    return@withTimeoutOrNull buildResult(s2, 2, scopeLabel(hourOfDay, isRaining, "nearby"))
                }

                // Stage 3: near cells + hour + weekend (drop rain)
                val s3 = filterPool(nearPool, hourBucket, isWeekend, null)
                if (s3.size >= MIN_SAMPLES) {
                    return@withTimeoutOrNull buildResult(s3, 3, scopeLabel(hourOfDay, null, "nearby"))
                }

                // Stage 4: near cells + weekend (drop hour)
                val s4 = filterPool(nearPool, null, isWeekend, null)
                if (s4.size >= MIN_SAMPLES) {
                    return@withTimeoutOrNull buildResult(s4, 4, scopeLabel(null, null, "nearby"))
                }

                // Stage 5: city-wide (requires MIN_SAMPLES)
                val normalizedCity = normalizeCity(city)
                if (!normalizedCity.isNullOrBlank()) {
                    val cityPool = repo.queryBillsByCity(platform, normalizedCity, sinceMillis)
                    val s5 = filterPool(cityPool, null, null, null)
                    if (s5.size >= MIN_SAMPLES) {
                        return@withTimeoutOrNull buildResult(s5, 5, "city-wide · all times")
                    }
                }

                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "CommunityEstimator failed — falling back to local history", e)
            null
        }
    }

    private fun filterPool(
        pool: List<Map<String, Any>>,
        hourBucket: Int?,
        isWeekend: Boolean?,
        isRaining: Boolean?,
        geohashFilter: Set<String>? = null
    ): List<WeightedRow> {
        return pool
            .filter { matchesRow(it, hourBucket, isWeekend, isRaining, geohashFilter) }
            .map { WeightedRow(it, weightOf(it)) }
            .let { trimOutliers(it) }
    }

    // ── Time-decay weight (14-day half-life) ──────────────────────────────────

    private fun weightOf(row: Map<String, Any>): Double {
        val tsSeconds = when (val ts = row["timestamp_utc"]) {
            is com.google.firebase.Timestamp -> ts.seconds
            is Long -> ts / 1000
            else -> return 1.0
        }
        val ageMs = (System.currentTimeMillis() - tsSeconds * 1000L).coerceAtLeast(0L)
        val ageDays = ageMs / (24.0 * 60 * 60 * 1000.0)
        return exp(-ln(2.0) * ageDays / DECAY_HALF_LIFE)
    }

    // ── Weighted percentile calculation ───────────────────────────────────────

    private fun buildResult(rows: List<WeightedRow>, stage: Int, scope: String): CommunityEstimateResult {
        val fees = rows.map { (it.data["total_fees"] as? Number)?.toDouble() ?: 0.0 }

        val categories = listOf(
            "delivery_fee", "platform_fee", "packaging_fee",
            "surge_fee", "small_cart_fee", "gst", "other_fees"
        )
        val catMedians = categories.associateWith { cat ->
            val vals = rows.mapNotNull { (it.data[cat] as? Number)?.toDouble() }.sorted()
            if (vals.isEmpty()) 0.0 else percentile(vals, 0.50)
        }

        val low = weightedPercentile(rows, fees, 0.25)
        val median = weightedPercentile(rows, fees, 0.50)
        val high = weightedPercentile(rows, fees, 0.75)
        val n = rows.size
        val conf = when {
            n >= 50 -> "high"
            n >= 10 -> "medium"
            else -> "low"
        }

        Log.d(TAG, "CommunityEstimator: stage=$stage n=$n scope=\"$scope\" P25=₹$low P50=₹$median P75=₹$high")

        return CommunityEstimateResult(
            lowEstimate = low,
            medianEstimate = median,
            highEstimate = high,
            sampleSize = n,
            confidence = conf,
            scope = scope,
            stage = stage,
            categoryMedians = catMedians
        )
    }

    private fun scopeLabel(hour: Int?, isRaining: Boolean?, area: String): String {
        val parts = mutableListOf(area)
        if (hour != null) {
            parts.add(format3HourBand(hour))
        }
        if (isRaining == true) parts.add("raining")
        return parts.joinToString(" · ")
    }

    // ── Local cache (SharedPreferences JSON, fresh only) ──────────────────────

    private fun cacheKey(
        platform: String, geohash: String?, hour: Int, weekend: Boolean, rain: Boolean?
    ) = "est_${platform}_${geohash}_${hourOf3Bucket(hour)}_${weekend}_${rain}"

    private fun getCached(key: String): CommunityEstimateResult? {
        val json = prefs.getString(key, null) ?: return null
        return try {
            val obj = JSONObject(json)
            val age = System.currentTimeMillis() - obj.getLong("ts")
            if (age > CACHE_TTL_MS) return null
            CommunityEstimateResult(
                lowEstimate = obj.getDouble("low"),
                medianEstimate = obj.getDouble("med"),
                highEstimate = obj.getDouble("high"),
                sampleSize = obj.getInt("n"),
                confidence = obj.getString("conf"),
                scope = obj.getString("scope"),
                stage = obj.getInt("stage"),
                fromCache = true,
                stale = false
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun putCache(key: String, r: CommunityEstimateResult) {
        if (r.noData) return
        val obj = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("low", r.lowEstimate)
            put("med", r.medianEstimate)
            put("high", r.highEstimate)
            put("n", r.sampleSize)
            put("conf", r.confidence)
            put("scope", r.scope)
            put("stage", r.stage)
        }
        prefs.edit().putString(key, obj.toString()).apply()
    }

    data class WeightedRow(val data: Map<String, Any>, val weight: Double)
}
