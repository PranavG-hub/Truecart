package com.example.truecart

import com.example.truecart.data.ObservedBill
import com.example.truecart.logic.FeeEstimator
import com.example.truecart.logic.normalizeCity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class FeeEstimatorTest {

    private val platform = "com.zomato.android"
    private val fixedNow = 1_750_000_000_000L // deterministic reference timestamp

    private fun makeBill(
        totalFees: Double,
        city: String? = "Bengaluru",
        subtotal: Double = 300.0,
        timestampMillis: Long = fixedNow - 60_000L,
        isRainy: Boolean? = null
    ): ObservedBill {
        val cal = Calendar.getInstance().apply { timeInMillis = timestampMillis }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        return ObservedBill(
            platform = platform,
            city = city,
            timestampMillis = timestampMillis,
            hourBucket = cal.get(Calendar.HOUR_OF_DAY),
            dayOfWeek = dow,
            isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY,
            itemSubtotal = subtotal,
            itemCount = null,
            distanceKm = null,
            platformFee = totalFees,
            deliveryFee = 0.0,
            packagingFee = 0.0,
            gst = 0.0,
            surgeAmount = 0.0,
            totalFees = totalFees,
            isRainy = isRainy
        )
    }

    @Test
    fun emptyDb_returnsNoDataAvailable() = runTest {
        val dao = FakeObservedBillDao()
        val estimator = FeeEstimator(dao) { fixedNow }

        val res = estimator.estimate(platform, "Bengaluru", 300.0, null, 20, Calendar.WEDNESDAY)
        assertTrue(res.noDataAvailable)
        assertEquals(0, res.sampleSize)
        assertEquals("None", res.confidenceLevel)
    }

    @Test
    fun percentile_nearestRank_onThreeValues() {
        val dao = FakeObservedBillDao()
        val estimator = FeeEstimator(dao) { fixedNow }
        val sorted = listOf(10.0, 20.0, 30.0)

        assertEquals(10.0, estimator.getPercentile(sorted, 0.25), 0.001)
        assertEquals(20.0, estimator.getPercentile(sorted, 0.50), 0.001)
        assertEquals(30.0, estimator.getPercentile(sorted, 0.75), 0.001)
    }

    @Test
    fun fallbackOrder_betweenEstimationStages() = runTest {
        val dao = FakeObservedBillDao()
        val estimator = FeeEstimator(dao) { fixedNow }

        // Insert 6 bills in a different city and different hour bucket, same subtotal range
        val otherTime = fixedNow - 10 * 60 * 60 * 1000L
        repeat(6) {
            dao.insert(makeBill(totalFees = 40.0 + it, city = "Mumbai", subtotal = 300.0, timestampMillis = otherTime))
        }

        val cal = Calendar.getInstance().apply { timeInMillis = fixedNow }
        val res = estimator.estimate(
            platform = platform,
            city = "Bengaluru",
            itemSubtotal = 300.0,
            itemCount = null,
            hourOfDay = cal.get(Calendar.HOUR_OF_DAY),
            dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
        )
        // Falls back to Stage 3 (Low) because Stage 1/2 (< 10 in Bengaluru) and Stage 3 has 6 (>= 5)
        assertEquals("Low", res.confidenceLevel)
        assertEquals(6, res.sampleSize)
    }

    @Test
    fun cityNormalisation_aliasesEqual() {
        assertEquals("bengaluru", normalizeCity("Bangalore"))
        assertEquals("bengaluru", normalizeCity("  BENGALURU "))
        assertEquals("bengaluru", normalizeCity("blr"))
        assertEquals("mumbai", normalizeCity(" Mumbai "))
        assertNull(normalizeCity("   "))
    }

    @Test
    fun rowsWithNonPositiveTotalFees_areIgnored() = runTest {
        val dao = FakeObservedBillDao()
        val estimator = FeeEstimator(dao) { fixedNow }

        dao.insert(makeBill(totalFees = 0.0))
        dao.insert(makeBill(totalFees = -15.0))

        val res = estimator.estimate(platform, "Bengaluru", 300.0, null, 20, Calendar.WEDNESDAY)
        assertTrue(res.noDataAvailable)
        assertEquals(0, res.sampleSize)
    }

    @Test
    fun getBestTimeInsight_nullWithFewerThan3BillsPerHour_nonNullWhenPricierNow() = runTest {
        val dao = FakeObservedBillDao()
        val estimator = FeeEstimator(dao) { fixedNow }

        val cal = Calendar.getInstance().apply {
            timeInMillis = fixedNow
            set(Calendar.HOUR_OF_DAY, 20)
            set(Calendar.MINUTE, 15)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val now2015 = cal.timeInMillis

        // Only 2 bills at hour 20 and 2 at hour 22 -> should be null
        repeat(2) {
            dao.insert(makeBill(totalFees = 60.0, timestampMillis = now2015 - 24 * 3600_000L * (it + 1)))
            dao.insert(makeBill(totalFees = 30.0, timestampMillis = now2015 + 2 * 3600_000L - 24 * 3600_000L * (it + 1)))
        }
        assertNull(estimator.getBestTimeInsight(platform, now2015))

        // Add 3rd bill to both hours -> should now return insight
        dao.insert(makeBill(totalFees = 60.0, timestampMillis = now2015 - 24 * 3600_000L * 3))
        dao.insert(makeBill(totalFees = 30.0, timestampMillis = now2015 + 2 * 3600_000L - 24 * 3600_000L * 3))

        val insight = estimator.getBestTimeInsight(platform, now2015)
        assertNotNull(insight)
        assertEquals(30.0, insight!!.potentialSavings, 0.001)
        assertEquals(105, insight.minutesUntilCheapest) // 2 hours (120) - 15 mins = 105
    }

    @Test
    fun getRainSurgeEstimate_requiresAtLeast3RainyAnd3ClearBills() = runTest {
        val dao = FakeObservedBillDao()
        val estimator = FeeEstimator(dao) { fixedNow }

        repeat(2) {
            dao.insert(makeBill(totalFees = 70.0, isRainy = true))
            dao.insert(makeBill(totalFees = 35.0, isRainy = false))
        }
        assertNull(estimator.getRainSurgeEstimate(platform))

        dao.insert(makeBill(totalFees = 70.0, isRainy = true))
        assertNull(estimator.getRainSurgeEstimate(platform)) // still only 2 clear

        dao.insert(makeBill(totalFees = 35.0, isRainy = false))
        val surge = estimator.getRainSurgeEstimate(platform)
        assertNotNull(surge)
        assertEquals(35.0, surge!!.surgeDelta, 0.001)
    }
}
