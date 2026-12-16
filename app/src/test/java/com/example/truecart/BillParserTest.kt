package com.example.truecart

import com.example.truecart.logic.BillParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BillParserTest {

    private val zomatoLabels = PlatformConfig.ALL_PLATFORMS.first { it.displayName == "Zomato" }.labels

    @Test
    fun extractPrice_formattedRupeeAmount() {
        assertEquals(1299.5, BillParser.extractPrice("₹1,299.50")!!, 0.001)
    }

    @Test
    fun extractPrice_savedTextReturnsNull() {
        assertNull(BillParser.extractPrice("Saved ₹245"))
    }

    @Test
    fun extractPrice_freeTokenReturnsZero() {
        assertEquals(0.0, BillParser.extractPrice("FREE")!!, 0.001)
    }

    @Test
    fun extractPrice_sugarFreeBiscuitsReturns120() {
        assertEquals(120.0, BillParser.extractPrice("Sugar free biscuits ₹120")!!, 0.001)
    }

    @Test
    fun extractPrice_strikethroughPairReturnsLastPrice() {
        assertEquals(254.0, BillParser.extractPrice("₹499 ₹254")!!, 0.001)
    }

    @Test
    fun extractBillData_itemisedBillCalculates47Fees() {
        val texts = listOf(
            "Item total", "₹300",
            "Delivery fee", "₹30",
            "Platform fee", "₹5",
            "GST", "₹12",
            "Grand Total", "₹347"
        )
        val bill = BillParser.extractBillDataFromTexts(texts, zomatoLabels, "Zomato")
        assertNotNull(bill)
        assertEquals(300.0, bill!!.subtotal, 0.001)
        assertEquals(47.0, bill.getTotalFees(), 0.001)
        assertTrue(BillParser.isPlausible(bill.subtotal, bill.getTotalFees()))
    }

    @Test
    fun isPlausible_rejectsCouponHeavyOrExtremeFeeBill() {
        assertFalse(BillParser.isPlausible(subtotal = 100.0, fees = 200.0))
        assertFalse(BillParser.isPlausible(subtotal = 300.0, fees = 0.0))
    }

    @Test
    fun extractBillData_zomatoStrikethroughSequenceHandled() {
        val texts = listOf(
            "Item total", "₹300",
            "Delivery fee", "₹44", "₹0",
            "Platform fee", "₹5",
            "Grand Total", "₹305"
        )
        val bill = BillParser.extractBillDataFromTexts(texts, zomatoLabels, "Zomato")
        assertNotNull(bill)
        assertEquals(0.0, bill!!.deliveryFee, 0.001)
        assertEquals(5.0, bill.platformFee, 0.001)
        assertEquals(5.0, bill.getTotalFees(), 0.001)
    }

    @Test
    fun getTotalFees_isNeverNegative() {
        val bill = BillParser.BillData(
            subtotal = 300.0,
            platformFee = -10.0,
            deliveryFee = 0.0,
            packagingFee = 0.0,
            gst = 0.0,
            surge = 0.0,
            grandTotal = 250.0
        )
        assertEquals(0.0, bill.getTotalFees(), 0.001)
    }
}
