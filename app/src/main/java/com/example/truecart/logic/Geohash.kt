package com.example.truecart.logic

/**
 * Pure Kotlin geohash encoder.
 * Encodes a latitude/longitude pair to a Base32 geohash string.
 *
 * Precision 5 = ~5 km cell (~4.9 km × 4.9 km at the equator).
 * We never store or transmit the original coordinates — only the geohash.
 *
 * Usage:
 *   val hash = Geohash.encode(lat = 19.076, lon = 72.877, precision = 5)
 *   // → "te7ut"  (Mumbai approx.)
 *
 *   val centre = Geohash.decode("te7ut")
 *   // → Pair(lat, lon) of the cell centre — used for weather API calls
 *
 *   val neighbours = Geohash.neighbours("te7ut")
 *   // → List of 8 surrounding geohash cells at the same precision
 */
object Geohash {

    private const val BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz"
    private val BITS = intArrayOf(16, 8, 4, 2, 1)

    // ── Encode ────────────────────────────────────────────────────────────────

    fun encode(lat: Double, lon: Double, precision: Int = 5): String {
        var minLat = -90.0;  var maxLat = 90.0
        var minLon = -180.0; var maxLon = 180.0
        val geohash = StringBuilder()
        var isEven = true
        var bit = 0
        var ch = 0

        while (geohash.length < precision) {
            val mid: Double
            if (isEven) {
                mid = (minLon + maxLon) / 2
                if (lon > mid) { ch = ch or BITS[bit]; minLon = mid } else maxLon = mid
            } else {
                mid = (minLat + maxLat) / 2
                if (lat > mid) { ch = ch or BITS[bit]; minLat = mid } else maxLat = mid
            }
            isEven = !isEven
            if (bit < 4) {
                bit++
            } else {
                geohash.append(BASE32[ch])
                bit = 0; ch = 0
            }
        }
        return geohash.toString()
    }

    // ── Decode (returns cell centre) ──────────────────────────────────────────

    fun decode(geohash: String): Pair<Double, Double> {
        val (latRange, lonRange) = decodeRange(geohash)
        val lat = (latRange[0] + latRange[1]) / 2
        val lon = (lonRange[0] + lonRange[1]) / 2
        return Pair(lat, lon)
    }

    private fun decodeRange(geohash: String): Pair<DoubleArray, DoubleArray> {
        var minLat = -90.0;  var maxLat = 90.0
        var minLon = -180.0; var maxLon = 180.0
        var isEven = true

        for (char in geohash) {
            val cd = BASE32.indexOf(char)
            for (mask in BITS) {
                if (isEven) {
                    if (cd and mask != 0) minLon = (minLon + maxLon) / 2
                    else                  maxLon = (minLon + maxLon) / 2
                } else {
                    if (cd and mask != 0) minLat = (minLat + maxLat) / 2
                    else                  maxLat = (minLat + maxLat) / 2
                }
                isEven = !isEven
            }
        }
        return Pair(doubleArrayOf(minLat, maxLat), doubleArrayOf(minLon, maxLon))
    }

    // ── Neighbours ────────────────────────────────────────────────────────────

    /**
     * Returns the 8 neighbouring geohash cells (N, NE, E, SE, S, SW, W, NW).
     * Used by CommunityFeeEstimator to widen query to adjacent cells.
     */
    fun neighbours(geohash: String): List<String> {
        val (centre) = Pair(decode(geohash), geohash.length)
        val lat = centre.first
        val lon = centre.second
        val precision = geohash.length

        // Cell size at this precision
        val (latRange, lonRange) = decodeRange(geohash)
        val latH = (latRange[1] - latRange[0])
        val lonH = (lonRange[1] - lonRange[0])

        return listOf(
            encode(lat + latH, lon,        precision), // N
            encode(lat + latH, lon + lonH, precision), // NE
            encode(lat,        lon + lonH, precision), // E
            encode(lat - latH, lon + lonH, precision), // SE
            encode(lat - latH, lon,        precision), // S
            encode(lat - latH, lon - lonH, precision), // SW
            encode(lat,        lon - lonH, precision), // W
            encode(lat + latH, lon - lonH, precision)  // NW
        ).distinct().filter { it != geohash }
    }
}
