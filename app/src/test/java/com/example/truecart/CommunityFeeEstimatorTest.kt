package com.example.truecart

import com.example.truecart.logic.CommunityFeeEstimator
import com.example.truecart.logic.CommunityFeeEstimator.WeightedRow
import com.example.truecart.logic.Geohash
import org.junit.Assert.*
import org.junit.Test

class CommunityFeeEstimatorTest {

    @Test
    fun testGeohashPrecision5() {
        val hash = Geohash.encode(12.9716, 77.5946, 5)
        assertEquals(5, hash.length)
        assertTrue(hash.startsWith("td") || hash.startsWith("te"))
    }

    @Test
    fun testGeohashDecodeRoundtrip() {
        val lat = 12.9716
        val lon = 77.5946
        val hash = Geohash.encode(lat, lon, 5)
        val (decodedLat, decodedLon) = Geohash.decode(hash)
        assertEquals(lat, decodedLat, 0.05)
        assertEquals(lon, decodedLon, 0.05)
    }

    @Test
    fun testPlatformConfigDetection() {
        assertEquals("Zomato", PlatformConfig.detect("com.zomato.android")?.displayName)
        assertEquals("Swiggy", PlatformConfig.detect("in.swiggy.android")?.displayName)
        assertEquals("Blinkit", PlatformConfig.detect("com.grofers.customerapp")?.displayName)
        assertNull(PlatformConfig.detect("com.random.unrelated.app"))
    }

    @Test
    fun matchesRow_hourBucketDividedBy3_andParseVersionGated() {
        val validRow = mapOf<String, Any>(
            "parse_version" to 2,
            "total_fees" to 45.0,
            "hour_bucket" to 21, // raw hour 21 -> 21/3 = 7
            "is_weekend" to false
        )
        assertTrue(CommunityFeeEstimator.matchesRow(validRow, hourBucket = 7, isWeekend = false, isRaining = null))
        assertFalse(CommunityFeeEstimator.matchesRow(validRow, hourBucket = 6, isWeekend = false, isRaining = null))

        val oldParserRow = validRow + ("parse_version" to 1)
        assertFalse(CommunityFeeEstimator.matchesRow(oldParserRow, hourBucket = 7, isWeekend = false, isRaining = null))
    }

    @Test
    fun trimOutliers_iqrFloorOf5PreservesTightSpread() {
        // Fees [40, 40, 40, 40, 46]: Q1=40, Q3=40 -> raw IQR=0, floor=5 -> hi=40+7.5=47.5 -> 46 kept!
        val rows = listOf(40.0, 40.0, 40.0, 40.0, 46.0).map {
            WeightedRow(mapOf("total_fees" to it), 1.0)
        }
        val trimmed = CommunityFeeEstimator.trimOutliers(rows)
        assertEquals(5, trimmed.size)
    }

    @Test
    fun format3HourBand_formatsCorrectly() {
        assertEquals("9 PM-12 AM", CommunityFeeEstimator.format3HourBand(21))
        assertEquals("12 AM-3 AM", CommunityFeeEstimator.format3HourBand(0))
        assertEquals("3 PM-6 PM", CommunityFeeEstimator.format3HourBand(16))
    }

    @Test
    fun computeRainComparison_requiresAtLeast3SamplesPerSideInSameBand() {
        val rows = mutableListOf<Map<String, Any>>()
        repeat(3) {
            rows.add(mapOf("parse_version" to 2, "total_fees" to 70.0, "hour_bucket" to 21, "is_raining" to true))
            rows.add(mapOf("parse_version" to 2, "total_fees" to 40.0, "hour_bucket" to 22, "is_raining" to false))
        }
        val cmp = CommunityFeeEstimator.computeRainComparison(rows, hourOfDay = 21)
        assertNotNull(cmp)
        assertEquals(30.0, cmp!!.surgeDelta, 0.001)

        // Different band (hour 10) has 0 samples -> null
        assertNull(CommunityFeeEstimator.computeRainComparison(rows, hourOfDay = 10))
    }
}
