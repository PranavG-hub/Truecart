package com.example.truecart.logic

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.truecart.data.ObservedBillDao
import com.example.truecart.sync.FirebaseRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs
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
     * e.g. "your area · 10–11 PM · raining"
     */
    val scope: String,
    /** Which widening stage was used (1=strictest … 5=city-wide) */
    val stage: Int,
    /** True when no data at any stage — NEVER falls back to hardcoded values */
    val noData: Boolean = false,
    /** True when result came from local cache (offline or <10 min old) */
    val fromCache: Boolean = false,
    /** True when cache is stale (>10 min) and network was unavailable */
    val stale: Boolean = false,
    /** Per-category medians for detailed display */
    val categoryMedians: Map<String, Double> = emptyMap()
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
 *   5. city-wide (all hours, all days)
 *
 * Cache: results cached in SharedPreferences for 10 minutes, used offline.
 * Falls back to [FeeEstimator] (on-device) when noData = true.
 */
class CommunityFeeEstimator(
    context: Context,
    private val repo: FirebaseRepository,
    private val localEstimator: FeeEstimator,          // offline fallback
    private val dao: ObservedBillDao
) {
    companion object {
        private const val TAG = "TrueCart"
        private const val CACHE_TTL_MS   = 10 * 60 * 1000L   // 10 minutes
        private const val DECAY_HALF_LIFE = 14.0              // days
        private const val MIN_SAMPLES    = 10
        private const val LOOKBACK_DAYS  = 90L
        private const val PREFS_NAME     = "community_cache"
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
        val cached   = getCached(cacheKey)
        if (cached != null) {
            Log.d(TAG, "CommunityEstimator: returning cached result (stage=${cached.stage})")
            return@withContext cached
        }

        val sinceMillis = System.currentTimeMillis() - LOOKBACK_DAYS * 24 * 60 * 60 * 1000L
        val hourBucket  = hourOf3Bucket(hourOfDay)     // 0-7 (3-hour bands)

        // Compute geohash neighbourhood
        val ownCell       = geohash ?: ""
        val neighbours    = if (ownCell.isNotEmpty()) Geohash.neighbours(ownCell) else emptyList()
        val nearCells     = listOf(ownCell).filter { it.isNotEmpty() } + neighbours  // own + 8

        Log.d(TAG, "CommunityEstimator: platform=$platform geohash=$ownCell hour=$hourOfDay " +
              "weekend=$isWeekend raining=$isRaining")

        // ── Stage 1: own cell + hour + weekend + rain ─────────────────────────
        var rows = fetchAndFilter(
            platform, listOf(ownCell).filter { it.isNotEmpty() }, sinceMillis,
            hourBucket, isWeekend, isRaining
        )
        if (rows.size >= MIN_SAMPLES) {
            return@withContext buildResult(rows, 1, scopeLabel(1, hourOfDay, isRaining, "your area"))
                .also { putCache(cacheKey, it) }
        }

        // ── Stage 2: near cells + hour + weekend + rain ───────────────────────
        rows = fetchAndFilter(nearCells, platform, sinceMillis, hourBucket, isWeekend, isRaining)
        if (rows.size >= MIN_SAMPLES) {
            return@withContext buildResult(rows, 2, scopeLabel(2, hourOfDay, isRaining, "nearby"))
                .also { putCache(cacheKey, it) }
        }

        // ── Stage 3: near cells + hour + weekend (drop rain) ──────────────────
        rows = fetchAndFilter(nearCells, platform, sinceMillis, hourBucket, isWeekend, null)
        if (rows.size >= MIN_SAMPLES) {
            return@withContext buildResult(rows, 3, scopeLabel(3, hourOfDay, null, "nearby"))
                .also { putCache(cacheKey, it) }
        }

        // ── Stage 4: near cells + weekend (drop hour) ─────────────────────────
        rows = fetchAndFilter(nearCells, platform, sinceMillis, null, isWeekend, null)
        if (rows.size >= MIN_SAMPLES) {
            return@withContext buildResult(rows, 4, scopeLabel(4, null, null, "nearby"))
                .also { putCache(cacheKey, it) }
        }

        // ── Stage 5: city-wide ────────────────────────────────────────────────
        if (!city.isNullOrBlank()) {
            val cityRows = repo.queryBillsByCity(platform, city, sinceMillis)
                .map { WeightedRow(it, weightOf(it)) }
            if (cityRows.isNotEmpty()) {
                return@withContext buildResult(cityRows, 5, "city-wide · all times")
                    .also { putCache(cacheKey, it) }
            }
        }

        // ── No data at any stage ──────────────────────────────────────────────
        Log.d(TAG, "CommunityEstimator: no community data — falling back to on-device estimator")
        val calendar = java.util.Calendar.getInstance()
        val localResult = localEstimator.estimate(
            platform, city, itemSubtotal, null,
            hourOfDay, calendar.get(java.util.Calendar.DAY_OF_WEEK)
        )
        if (!localResult.noDataAvailable) {
            return@withContext CommunityEstimateResult(
                lowEstimate    = localResult.lowEstimate    ?: 0.0,
                medianEstimate = localResult.medianEstimate ?: 0.0,
                highEstimate   = localResult.highEstimate   ?: 0.0,
                sampleSize     = localResult.sampleSize,
                confidence     = "low",
                scope          = "your device only",
                stage          = 6,
                fromCache      = false
            )
        }

        CommunityEstimateResult(
            lowEstimate = 0.0, medianEstimate = 0.0, highEstimate = 0.0,
            sampleSize = 0, confidence = "none", scope = "", stage = 0, noData = true
        )
    }

    // ── Fetch helpers ─────────────────────────────────────────────────────────

    // Overload for stage 1 (own cell only)
    private suspend fun fetchAndFilter(
        platform: String, geohashes: List<String>, sinceMillis: Long,
        hourBucket: Int?, isWeekend: Boolean, isRaining: Boolean?
    ): List<WeightedRow> = fetchAndFilter(geohashes, platform, sinceMillis, hourBucket, isWeekend, isRaining)

    private suspend fun fetchAndFilter(
        geohashes: List<String>, platform: String, sinceMillis: Long,
        hourBucket: Int?, isWeekend: Boolean, isRaining: Boolean?
    ): List<WeightedRow> {
        if (geohashes.isEmpty()) return emptyList()
        val raw = repo.queryBills(platform, geohashes, sinceMillis)
        return raw
            .filter { row ->
                val rowHour    = (row["hour_bucket"] as? Long)?.toInt()
                val rowWeekend = row["is_weekend"] as? Boolean
                val rowRaining = row["is_raining"] as? Boolean
                val fees       = (row["total_fees"] as? Number)?.toDouble() ?: 0.0

                fees > 0 &&
                (hourBucket == null || rowHour == hourBucket) &&
                (rowWeekend == null || rowWeekend == isWeekend) &&
                (isRaining == null || rowRaining == null || rowRaining == isRaining)
            }
            .map { WeightedRow(it, weightOf(it)) }
            .let { trimOutliers(it) }
    }

    // ── Outlier trimming (1.5 × IQR on total_fees) ───────────────────────────

    private fun trimOutliers(rows: List<WeightedRow>): List<WeightedRow> {
        if (rows.size < 4) return rows
        val fees   = rows.map { (it.data["total_fees"] as? Number)?.toDouble() ?: 0.0 }.sorted()
        val q1     = percentile(fees, 0.25)
        val q3     = percentile(fees, 0.75)
        val iqr    = q3 - q1
        val lo     = q1 - 1.5 * iqr
        val hi     = q3 + 1.5 * iqr
        val before = rows.size
        val trimmed = rows.filter {
            val f = (it.data["total_fees"] as? Number)?.toDouble() ?: 0.0
            f in lo..hi
        }
        if (trimmed.size < before) {
            Log.d(TAG, "CommunityEstimator: trimmed ${before - trimmed.size} outlier(s) [₹$lo–₹$hi]")
        }
        return trimmed
    }

    // ── Time-decay weight (14-day half-life) ──────────────────────────────────

    private fun weightOf(row: Map<String, Any>): Double {
        val tsSeconds = when (val ts = row["timestamp_utc"]) {
            is com.google.firebase.Timestamp -> ts.seconds
            is Long                          -> ts / 1000
            else                             -> return 1.0
        }
        val ageMs   = System.currentTimeMillis() - tsSeconds * 1000L
        val ageDays = ageMs / (24.0 * 60 * 60 * 1000)
        return exp(-ln(2.0) * ageDays / DECAY_HALF_LIFE)   // = 2^(-ageDays/14)
    }

    // ── Weighted percentile calculation ───────────────────────────────────────

    private fun buildResult(rows: List<WeightedRow>, stage: Int, scope: String): CommunityEstimateResult {
        val fees = rows.map { (it.data["total_fees"] as? Number)?.toDouble() ?: 0.0 }

        // Category medians
        val categories = listOf("delivery_fee", "platform_fee", "packaging_fee",
                                "surge_fee", "small_cart_fee", "gst", "other_fees")
        val catMedians = categories.associateWith { cat ->
            val vals = rows.mapNotNull { (it.data[cat] as? Number)?.toDouble() }.sorted()
            if (vals.isEmpty()) 0.0 else percentile(vals, 0.50)
        }

        val low    = weightedPercentile(rows, fees, 0.25)
        val median = weightedPercentile(rows, fees, 0.50)
        val high   = weightedPercentile(rows, fees, 0.75)
        val n      = rows.size
        val conf   = when { n >= 50 -> "high"; n >= 10 -> "medium"; else -> "low" }

        Log.d(TAG, "CommunityEstimator: stage=$stage n=$n scope=\"$scope\" P25=₹$low P50=₹$median P75=₹$high")

        return CommunityEstimateResult(
            lowEstimate    = low,
            medianEstimate = median,
            highEstimate   = high,
            sampleSize     = n,
            confidence     = conf,
            scope          = scope,
            stage          = stage,
            categoryMedians = catMedians
        )
    }

    private fun weightedPercentile(rows: List<WeightedRow>, fees: List<Double>, p: Double): Double {
        if (rows.isEmpty()) return 0.0
        val sorted = rows.zip(fees).sortedBy { it.second }
        val totalW = sorted.sumOf { it.first.weight }
        var cumW   = 0.0
        for ((row, fee) in sorted) {
            cumW += row.weight
            if (cumW / totalW >= p) return fee
        }
        return sorted.last().second
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (p * sorted.size).toInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Groups hours into 3-hour buckets (0=midnight–3, 1=3–6 … 7=21–24) */
    private fun hourOf3Bucket(hour: Int) = hour / 3

    private fun scopeLabel(stage: Int, hour: Int?, isRaining: Boolean?, area: String): String {
        val parts = mutableListOf(area)
        if (hour != null) {
            val h = hour
            parts.add("${h}–${h + 1} PM".replace("24", "midnight"))
        }
        if (isRaining == true) parts.add("raining")
        return parts.joinToString(" · ")
    }

    // ── Local cache (SharedPreferences JSON) ──────────────────────────────────

    private fun cacheKey(
        platform: String, geohash: String?, hour: Int, weekend: Boolean, rain: Boolean?
    ) = "est_${platform}_${geohash}_${hour}_${weekend}_${rain}"

    private fun getCached(key: String): CommunityEstimateResult? {
        val json = prefs.getString(key, null) ?: return null
        return try {
            val obj = JSONObject(json)
            val age = System.currentTimeMillis() - obj.getLong("ts")
            val stale = age > CACHE_TTL_MS
            CommunityEstimateResult(
                lowEstimate    = obj.getDouble("low"),
                medianEstimate = obj.getDouble("med"),
                highEstimate   = obj.getDouble("high"),
                sampleSize     = obj.getInt("n"),
                confidence     = obj.getString("conf"),
                scope          = obj.getString("scope"),
                stage          = obj.getInt("stage"),
                fromCache      = true,
                stale          = stale
            )
        } catch (e: Exception) { null }
    }

    private fun putCache(key: String, r: CommunityEstimateResult) {
        if (r.noData) return
        val obj = JSONObject().apply {
            put("ts",    System.currentTimeMillis())
            put("low",   r.lowEstimate)
            put("med",   r.medianEstimate)
            put("high",  r.highEstimate)
            put("n",     r.sampleSize)
            put("conf",  r.confidence)
            put("scope", r.scope)
            put("stage", r.stage)
        }
        prefs.edit().putString(key, obj.toString()).apply()
    }

    private data class WeightedRow(val data: Map<String, Any>, val weight: Double)
}
