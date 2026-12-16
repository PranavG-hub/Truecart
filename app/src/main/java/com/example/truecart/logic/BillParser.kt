package com.example.truecart.logic

import com.example.truecart.FeeLabels

/**
 * Pure Kotlin bill-text parser (no Android dependencies) for unit testing and reuse.
 */
object BillParser {

    data class BillData(
        val subtotal: Double,
        val platformFee: Double,
        val deliveryFee: Double,
        val packagingFee: Double,
        val gst: Double,
        val surge: Double,
        val grandTotal: Double? = null,
        val feeItemCount: Int = 0,
        val smallCartFee: Double = 0.0,
        val otherFees: Double = 0.0
    ) {
        fun isComplete(): Boolean =
            platformFee > 0 || deliveryFee > 0 || packagingFee > 0 || smallCartFee > 0 || otherFees > 0

        fun getTotalFees(): Double =
            (platformFee + deliveryFee + packagingFee + gst + surge + smallCartFee + otherFees).coerceAtLeast(0.0)
    }

    fun isPlausible(subtotal: Double, fees: Double): Boolean =
        subtotal > 0.0 && fees > 0.0 && fees <= maxOf(150.0, subtotal * 0.5)

    fun isPotentialSummary(texts: List<String>): Boolean {
        val hasSubtotalLike = texts.any { s ->
            val l = s.lowercase()
            l.contains("item total") || l.contains("items total") || l.contains("subtotal") ||
                l.contains("cart total") || l.contains("cart value") || l.contains("mrp total") ||
                l.contains("ticket price") || l.contains("base price")
        }
        val hasTotalLike = texts.any { s ->
            val l = s.lowercase()
            !l.contains("sav") && (l.contains("grand total") || l.contains("to pay") ||
                l.contains("total payable") || l.contains("bill total") ||
                l.contains("amount payable") || l.contains("total amount") || l.trim() == "total")
        }
        return hasSubtotalLike && hasTotalLike
    }

    fun extractBillDataFromTexts(
        texts: List<String>,
        labels: FeeLabels,
        platformName: String = ""
    ): BillData? {
        // 1. Locate Subtotal anchor on screen
        val subtotalKeywords = labels.subtotal + listOf(
            "item total", "items total", "items", "subtotal", "mrp total",
            "cart total", "cart value", "ticket price", "base price"
        )
        val itIndex = texts.indexOfFirst { s ->
            val lower = s.lowercase().trim()
            subtotalKeywords.any { kw ->
                lower == kw || lower.startsWith("$kw ") || lower.startsWith("$kw:") ||
                    lower.startsWith("$kw ₹") || lower.contains(kw)
            }
        }
        if (itIndex == -1) return null

        // 2. Extract Subtotal price
        var subtotal = 0.0
        var subtotalPriceIndex = itIndex
        val inSameNode = extractPrice(texts[itIndex])
        if (inSameNode != null && inSameNode > 0.0) {
            subtotal = inSameNode
        } else {
            for (offset in 1..3) {
                if (itIndex + offset < texts.size) {
                    val p = extractPrice(texts[itIndex + offset])
                    if (p != null && p > 0.0) {
                        subtotal = p
                        subtotalPriceIndex = itIndex + offset
                        break
                    }
                }
            }
        }
        if (subtotal <= 0.0) return null

        // 3. Locate Grand Total anchor (must appear after Subtotal, exclude "sav*" labels)
        val grandTotalKeywords = labels.grandTotal + listOf(
            "grand total", "total payable", "total amount", "payable amount",
            "bill total", "amount to pay", "to pay", "total"
        )
        val gtCandidates = texts.mapIndexed { idx, s -> idx to s }
            .filter { it.first > itIndex }
            .filter { (_, s) ->
                val lower = s.lowercase().trim()
                !lower.contains("sav") && grandTotalKeywords.any { kw ->
                    lower == kw || lower.startsWith("$kw ") || lower.startsWith("$kw:") ||
                        lower.startsWith("$kw ₹") || lower.contains(kw)
                }
            }
        if (gtCandidates.isEmpty()) return null

        // Prefer in order: "grand total", "to pay", "total"
        val gtIndex = gtCandidates.firstOrNull { it.second.lowercase().contains("grand total") }?.first
            ?: gtCandidates.firstOrNull { it.second.lowercase().contains("to pay") }?.first
            ?: gtCandidates.first().first

        // Extract Grand Total price
        var grandTotal: Double? = extractPrice(texts[gtIndex])
        if (grandTotal == null || grandTotal <= 0.0) {
            for (offset in 1..3) {
                if (gtIndex + offset < texts.size) {
                    val p = extractPrice(texts[gtIndex + offset])
                    if (p != null && p > 0.0) {
                        grandTotal = p
                        break
                    }
                }
            }
        }
        if (grandTotal == null || grandTotal <= 0.0) return null

        val realDifference = (grandTotal - subtotal).coerceAtLeast(0.0)

        // 4. Scan fee lines between Subtotal and Grand Total
        var platformFee = 0.0
        var deliveryFee = 0.0
        var packagingFee = 0.0
        var gst = 0.0
        var surge = 0.0
        var smallCartFee = 0.0
        var otherFees = 0.0
        var feeItemCount = 0

        val skipWords = listOf(
            "coupon", "discount", "promo", "offer", "cashback",
            "you saved", "savings", "bill details"
        )
        var hasDiscountLine = false

        var i = subtotalPriceIndex + 1
        var lastLabel = ""
        while (i < gtIndex) {
            val raw = texts[i].trim()
            val lower = raw.lowercase()

            if (raw.isEmpty() || skipWords.any { lower.contains(it) } || raw.startsWith("-")) {
                if (lower.contains("coupon") || lower.contains("discount") || lower.contains("promo") || raw.startsWith("-")) {
                    hasDiscountLine = true
                }
                i++
                continue
            }

            var linePrice: Double? = null
            var label = ""

            val pInNode = extractPrice(raw)
            if (pInNode != null && (lower.contains("₹") || lower == "free" || lower == "free delivery" || raw.any { it.isDigit() })) {
                linePrice = pInNode
                label = if (lastLabel.isNotEmpty()) lastLabel else lower
                lastLabel = ""
            } else if (pInNode == null && !raw.any { it.isDigit() }) {
                lastLabel = lower
                if (i + 1 < gtIndex) {
                    val nextP = extractPrice(texts[i + 1])
                    if (nextP != null) {
                        linePrice = nextP
                        label = lastLabel
                        lastLabel = ""
                        i++ // advance past price node
                        // Handle Zomato strikethrough sequence: [label, ₹44, ₹0]
                        if (i + 1 < gtIndex) {
                            val nextRaw2 = texts[i + 1].trim()
                            val nextLower2 = nextRaw2.lowercase()
                            val isPurePriceNode = !nextRaw2.any { it.isLetter() } ||
                                nextLower2 == "free" || nextLower2 == "free delivery"
                            val struckReplacement = if (isPurePriceNode) extractPrice(nextRaw2) else null
                            if (struckReplacement != null) {
                                linePrice = struckReplacement
                                i++
                            }
                        }
                    }
                }
            }

            if (linePrice != null) {
                feeItemCount++
                when {
                    label.contains("deliver") -> deliveryFee = linePrice
                    label.contains("handl") || label.contains("platform") -> platformFee = linePrice
                    label.contains("pack") || label.contains("bag") -> packagingFee = linePrice
                    label.contains("gst") || label.contains("tax") -> gst = linePrice
                    label.contains("surge") || label.contains("night") || label.contains("convenience") ||
                        label.contains("rain") || label.contains("peak") || label.contains("demand") -> surge = linePrice
                    label.contains("small") -> smallCartFee = linePrice
                    else -> otherFees += linePrice
                }
            }
            i++
        }

        // Fallback: If individual lines weren't itemized AND no discount/coupon lines are present
        val sumCategorized = platformFee + deliveryFee + packagingFee + gst + surge + smallCartFee + otherFees
        if (!hasDiscountLine && sumCategorized == 0.0 && realDifference > 0.0) {
            platformFee = realDifference
            feeItemCount = 1
        }

        return BillData(
            subtotal = subtotal,
            platformFee = platformFee,
            deliveryFee = deliveryFee,
            packagingFee = packagingFee,
            gst = gst,
            surge = surge,
            grandTotal = grandTotal,
            feeItemCount = feeItemCount.coerceAtLeast(1),
            smallCartFee = smallCartFee,
            otherFees = otherFees
        )
    }

    fun findPriceFromTexts(texts: List<String>): Double? {
        val anchorKeywords = listOf("view cart", "item total", "cart")
        for (i in texts.indices) {
            val lower = texts[i].lowercase()
            if (anchorKeywords.any { lower.contains(it) }) {
                for (offset in 0..2) {
                    val candidate = texts.getOrNull(i + offset)?.let { extractPrice(it) }
                    if (candidate != null && candidate > 10.0 && candidate < 9999.0) {
                        return candidate
                    }
                }
            }
        }
        val candidates = mutableListOf<Double>()
        for (text in texts) {
            val price = extractPrice(text)
            if (price != null && price > 10.0 && price < 9999.0) {
                candidates.add(price)
            }
        }
        return candidates.maxOrNull()
    }

    fun extractPrice(text: String): Double? {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()

        // 1. Discount/savings badges are promotional annotations, NOT bill line prices
        if (lower.startsWith("saved") || lower.startsWith("save ") || lower.contains("you saved") ||
            lower.contains("savings") || lower.contains("% off") || lower.endsWith(" off")) {
            return null
        }

        // 2. Free delivery / zero fee indicators only when the whole token is a free-style token
        if (lower == "free" || lower == "free delivery" || lower == "free!" || lower == "₹0" || lower == "₹ 0") {
            return 0.0
        }

        if (!trimmed.contains("₹") && !trimmed.any { it.isDigit() }) return null

        // When multiple prices exist (e.g. struck-through MRP ₹499 and final price ₹254), the LAST price is effective
        val rupeeMatches = Regex("₹\\s*([\\d,]+(?:\\.\\d+)?)").findAll(trimmed)
        if (rupeeMatches.any()) {
            return rupeeMatches.last().groupValues[1].replace(",", "").toDoubleOrNull()
        }

        val matches = Regex("[0-9]+(?:\\.[0-9]+)?").findAll(trimmed)
        return matches.lastOrNull()?.value?.replace(",", "")?.toDoubleOrNull()
    }
}
