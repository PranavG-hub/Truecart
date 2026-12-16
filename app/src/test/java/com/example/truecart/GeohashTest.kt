package com.example.truecart

import com.example.truecart.logic.Geohash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GeohashTest {

    @Test
    fun encode_knownReferencePoint() {
        assertEquals("u4pruydqqvj", Geohash.encode(57.64911, 10.40744, 11))
    }

    @Test
    fun neighbours_returnsEightDistinctCells() {
        val hash = "te7u4"
        val neighbours = Geohash.neighbours(hash)
        assertEquals(8, neighbours.size)
        assertEquals(8, neighbours.distinct().size)
        assertFalse(neighbours.contains(hash))
    }
}
