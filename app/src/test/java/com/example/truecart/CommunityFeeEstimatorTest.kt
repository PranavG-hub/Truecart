package com.example.truecart

import com.example.truecart.logic.Geohash
import org.junit.Assert.*
import org.junit.Test

class CommunityFeeEstimatorTest {

    @Test
    fun testGeohashPrecision5() {
        // Bengaluru coordinates: ~12.9716, 77.5946
        val hash = Geohash.encode(12.9716, 77.5946, 5)
        assertEquals(5, hash.length)
        assertTrue(hash.startsWith("td") || hash.startsWith("te"))
    }

    @Test
    fun testGeohashNeighbours() {
        val hash = "te7u4"
        val neighbours = Geohash.neighbours(hash)
        
        // Geohash cell should have up to 8 surrounding neighbours
        assertTrue(neighbours.isNotEmpty())
        assertTrue(neighbours.size <= 8)
        assertFalse(neighbours.contains(hash))
    }

    @Test
    fun testGeohashDecodeRoundtrip() {
        val lat = 12.9716
        val lon = 77.5946
        val hash = Geohash.encode(lat, lon, 5)
        val (decodedLat, decodedLon) = Geohash.decode(hash)

        // Precision 5 error margin is ~0.02 degrees (~2-5 km)
        assertEquals(lat, decodedLat, 0.05)
        assertEquals(lon, decodedLon, 0.05)
    }

    @Test
    fun testPlatformConfigDetection() {
        val zomato = PlatformConfig.detect("com.zomato.android")
        assertNotNull(zomato)
        assertEquals("Zomato", zomato?.displayName)

        val swiggy = PlatformConfig.detect("in.swiggy.android")
        assertNotNull(swiggy)
        assertEquals("Swiggy", swiggy?.displayName)

        val blinkit = PlatformConfig.detect("com.grofers.customerapp")
        assertNotNull(blinkit)
        assertEquals("Blinkit", blinkit?.displayName)

        val unknown = PlatformConfig.detect("com.random.unrelated.app")
        assertNull(unknown)
    }
}
