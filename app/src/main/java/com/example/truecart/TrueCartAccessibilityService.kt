package com.example.truecart

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.util.Log
import com.example.truecart.data.ObservedBill
import com.example.truecart.data.TrueCartDatabase
import com.example.truecart.logic.FeeEstimator
import kotlinx.coroutines.*
import java.util.Calendar
import java.util.LinkedList
import java.util.Queue
import java.util.concurrent.atomic.AtomicBoolean

class TrueCartAccessibilityService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var floatingView: View
    private lateinit var alertText: TextView
    private lateinit var params: WindowManager.LayoutParams

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var database: TrueCartDatabase
    private lateinit var estimator: FeeEstimator

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    private val isProcessing = AtomicBoolean(false)

    @SuppressLint("ClickableViewAccessibility")
    override fun onServiceConnected() {
        super.onServiceConnected()

        try {
            database = TrueCartDatabase.getDatabase(this)
            estimator = FeeEstimator(database.observedBillDao())

            serviceScope.launch {
                val purgedCount = database.observedBillDao().purgeCorruptedBills()
                Log.d("TrueCart", "Database Purge: Removed $purgedCount corrupted rows.")
            }

            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            floatingView = LayoutInflater.from(this).inflate(R.layout.layout_floating_bubble, null)
            alertText = floatingView.findViewById(R.id.alert_text)

            val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutFlag,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 100
                y = 500
            }

            floatingView.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        try {
                            windowManager.updateViewLayout(floatingView, params)
                        } catch (e: Exception) {}
                        true
                    }
                    else -> false
                }
            }

            windowManager.addView(floatingView, params)
        } catch (e: Exception) {
            Log.e("TrueCart", "Service startup failed", e)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val packageName = event.packageName?.toString() ?: ""
        
        // Fix 1: Reject unrecognized packages explicitly
        val platform = PlatformConfig.detect(packageName)
        if (platform == null) {
            if (packageName.isNotEmpty() && !packageName.contains("truecart") && !packageName.contains("android")) {
                Log.d("TrueCart", "Ignoring unrecognized package: $packageName")
            }
            return
        }

        if (isProcessing.get()) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                Log.d("TrueCart", "Window State Changed: $packageName. Scanning for summary.")
                triggerProcessing(platform, forceEstimate = false)
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val source = event.source
                val addBtnLabel = getLabelIfAddButton(source)
                if (addBtnLabel != null) {
                    Log.d("TrueCart", "Add Button Clicked ($addBtnLabel). Triggering Estimate.")
                    triggerProcessing(platform, forceEstimate = true)
                } else {
                    // Even if not an add button, still scan for summary updates
                    triggerProcessing(platform, forceEstimate = false)
                }
            }
        }
    }

    private fun triggerProcessing(platform: PlatformInfo, forceEstimate: Boolean) {
        serviceScope.launch {
            if (isProcessing.compareAndSet(false, true)) {
                try {
                    val rootNode = rootInActiveWindow
                    processScreenAsync(platform, rootNode, forceEstimate)
                } finally {
                    isProcessing.set(false)
                }
            }
        }
    }

    private fun getLabelIfAddButton(node: AccessibilityNodeInfo?): String? {
        if (node == null) return null
        val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").uppercase()
        if (text == "ADD" || text == "+" || text.contains("ADD ITEM") || text == "") return text
        
        for (i in 0 until node.childCount) {
            val childLabel = getLabelIfAddButton(node.getChild(i))
            if (childLabel != null) return childLabel
        }
        return null
    }

    private suspend fun processScreenAsync(platform: PlatformInfo, rootNode: AccessibilityNodeInfo?, forceEstimate: Boolean) {
        val nodes = getAllNodesFromScreen(rootNode)
        val texts = nodes.map { it.text }
        
        // 1. Diagnostics
        val isPotentialSummary = texts.any { it.contains("Total", ignoreCase = true) || it.contains("Pay", ignoreCase = true) || it.contains("Bill", ignoreCase = true) }
        if (isPotentialSummary) {
            val tag = if (platform.displayName == "Blinkit") "TrueCartBlinkit" else "TrueCartZomato"
            Log.d("TrueCart", "=== $tag SCREEN TEXT DUMP ===")
            texts.forEachIndexed { index, s -> Log.d("TrueCart", "  #$index: $s") }
            Log.d("TrueCart", "=================================")
        }

        // 2. Authoritative detection
        val billData = extractBillDataFromTexts(texts, platform.labels, platform.displayName)
        val isSummary = billData?.grandTotal != null
        Log.d("TrueCart", "isBillSummaryScreen check: result=$isSummary, grandTotal=${billData?.grandTotal}")

        if (isSummary && billData != null) {
            Log.d("TrueCart", "SUMMARY DETECTED. Full Text Dump for Parser Debug:")
            texts.forEachIndexed { index, s -> Log.d("TrueCart", "  #$index: $s") }
            Log.d("TrueCart", "Parsed BillData: subtotal=${billData.subtotal}, grandTotal=${billData.grandTotal}, feeItemCount=${billData.feeItemCount}, platformFee=${billData.platformFee}, delivery=${billData.deliveryFee}")

            val hiddenFees = billData.getTotalFees()
            showAlert("[${platform.displayName}] Hidden Fees: ₹${String.format("%.0f", hiddenFees)}\n" +
                      "P:₹${billData.platformFee} | D:₹${billData.deliveryFee} | G:₹${billData.gst}")
            
            // Strict Validation before insert
            if (hiddenFees > 0 && billData.feeItemCount >= 2) {
                Log.d("TrueCart", "PASSED VALIDATION, inserting bill to history.")
                saveBillToHistory(platform.canonicalPackage, billData)
            } else {
                val reason = when {
                    hiddenFees <= 0 -> "Fees calculated as $hiddenFees (must be > 0)"
                    billData.feeItemCount < 2 -> "Only ${billData.feeItemCount} fee items found (need at least 2)"
                    else -> "Unknown rejection"
                }
                Log.d("TrueCart", "REJECTED INSERT: $reason")
            }
        } 
        else if (billData != null && billData.isComplete()) {
            val hiddenFees = billData.getTotalFees()
            Log.d("TrueCart", "Partial fees visible: ₹$hiddenFees. Parsed items: ${billData.feeItemCount}")
            showAlert("[${platform.displayName}] Fees: ₹${String.format("%.0f", hiddenFees)}\n" +
                      "P:₹${billData.platformFee} | D:₹${billData.deliveryFee}")
            
            if (hiddenFees > 0 && billData.feeItemCount >= 2) {
                Log.d("TrueCart", "PASSED VALIDATION (Partial), inserting bill to history.")
                saveBillToHistory(platform.canonicalPackage, billData)
            } else {
                Log.d("TrueCart", "REJECTED INSERT (Partial): items=${billData.feeItemCount}, fees=$hiddenFees")
            }
        }
        else if (forceEstimate) {
            Log.d("TrueCart", "Force estimate triggered (Add button). Searching for price...")
            val subtotal = billData?.subtotal ?: findPriceFromTexts(texts) ?: 150.0
            estimateAndShowAlert(platform, subtotal)
        }
    }

    private fun getAllNodesFromScreen(rootNode: AccessibilityNodeInfo?): List<NodeData> {
        val result = mutableListOf<NodeData>()
        if (rootNode == null) return result
        
        val queue: Queue<AccessibilityNodeInfo> = LinkedList()
        queue.add(rootNode)
        
        var count = 0
        while (queue.isNotEmpty() && count < 500) {
            val node = queue.poll() ?: continue
            val text = node.text?.toString() ?: node.contentDescription?.toString()
            if (!text.isNullOrBlank()) {
                val bounds = android.graphics.Rect()
                node.getBoundsInScreen(bounds)
                result.add(NodeData(text, bounds.toShortString()))
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            count++
        }
        return result
    }

    private fun extractBillDataFromTexts(texts: List<String>, labels: FeeLabels, platformName: String): BillData? {
        if (platformName == "Zomato") {
            return extractZomatoPositional(texts, labels)
        }

        var subtotal: Double? = null
        var platformFee = 0.0
        var deliveryFee = 0.0
        var packagingFee = 0.0
        var gst = 0.0
        var surge = 0.0
        var smallCartFee = 0.0
        var grandTotal: Double? = null
        var feeItemCount = 0
        
        val combinedRegex = Regex("""^(.*?)\s*([₹]?\s*(?:[\d,]+(?:\.\d+)?\s*[₹]?\s*)+)$""")
        val foundLabels = mutableSetOf<String>()

        for (i in 0 until texts.size) {
            val rawText = texts[i]
            val text = rawText.lowercase().trim()
            
            // Strategy 1: Combined format (Label + Amount in one node)
            val match = combinedRegex.find(rawText)
            if (match != null) {
                val labelPart = match.groups[1]?.value?.lowercase()?.trim() ?: ""
                val pricePart = match.groups[2]?.value ?: ""
                val price = extractPrice(pricePart)
                
                if (price != null) {
                    when {
                        isLabelMatch(labelPart, labels.subtotal) && !foundLabels.contains("subtotal") -> {
                            subtotal = price; foundLabels.add("subtotal")
                        }
                        isLabelMatch(labelPart, labels.platformFee) && !foundLabels.contains("platform") -> {
                            platformFee = price; feeItemCount++; foundLabels.add("platform")
                        }
                        isLabelMatch(labelPart, labels.delivery) && !foundLabels.contains("delivery") -> {
                            deliveryFee = price; feeItemCount++; foundLabels.add("delivery")
                        }
                        isLabelMatch(labelPart, labels.packaging) && !foundLabels.contains("packaging") -> {
                            packagingFee = price; feeItemCount++; foundLabels.add("packaging")
                        }
                        isLabelMatch(labelPart, labels.gst) && !foundLabels.contains("gst") -> {
                            gst = price; feeItemCount++; foundLabels.add("gst")
                        }
                        isLabelMatch(labelPart, labels.surge) && !foundLabels.contains("surge") -> {
                            surge = price; feeItemCount++; foundLabels.add("surge")
                        }
                        isLabelMatch(labelPart, labels.smallCart) && !foundLabels.contains("smallcart") -> {
                            smallCartFee = price; feeItemCount++; foundLabels.add("smallcart")
                        }
                        isLabelMatch(labelPart, labels.grandTotal) && !foundLabels.contains("grand") -> {
                            grandTotal = price; foundLabels.add("grand")
                        }
                    }
                }
            } else {
                // Strategy 2: Separate nodes
                val price = if (i + 1 < texts.size) extractPrice(texts[i+1]) else null
                if (price != null) {
                    when {
                        isLabelMatch(text, labels.subtotal) && !foundLabels.contains("subtotal") -> {
                            subtotal = price; foundLabels.add("subtotal")
                        }
                        isLabelMatch(text, labels.platformFee) && !foundLabels.contains("platform") -> {
                            platformFee = price; feeItemCount++; foundLabels.add("platform")
                        }
                        isLabelMatch(text, labels.delivery) && !foundLabels.contains("delivery") -> {
                            deliveryFee = price; feeItemCount++; foundLabels.add("delivery")
                        }
                        isLabelMatch(text, labels.packaging) && !foundLabels.contains("packaging") -> {
                            packagingFee = price; feeItemCount++; foundLabels.add("packaging")
                        }
                        isLabelMatch(text, labels.gst) && !foundLabels.contains("gst") -> {
                            gst = price; feeItemCount++; foundLabels.add("gst")
                        }
                        isLabelMatch(text, labels.surge) && !foundLabels.contains("surge") -> {
                            surge = price; feeItemCount++; foundLabels.add("surge")
                        }
                        isLabelMatch(text, labels.smallCart) && !foundLabels.contains("smallcart") -> {
                            smallCartFee = price; feeItemCount++; foundLabels.add("smallcart")
                        }
                        isLabelMatch(text, labels.grandTotal) && !foundLabels.contains("grand") -> {
                            grandTotal = price; foundLabels.add("grand")
                        }
                    }
                }
            }
        }
        return if (subtotal != null || grandTotal != null) {
            BillData(subtotal ?: 0.0, platformFee, deliveryFee, packagingFee, gst, surge, grandTotal, feeItemCount, smallCartFee)
        } else null
    }

    private fun extractZomatoPositional(texts: List<String>, labels: FeeLabels): BillData? {
        val itIndex = texts.indexOfFirst { s -> labels.subtotal.any { s.lowercase().contains(it) } }
        val tpIndex = texts.indexOfFirst { s -> labels.grandTotal.any { s.lowercase().contains(it) } }
        
        if (itIndex == -1 || tpIndex == -1 || tpIndex <= itIndex) return null

        val subtotal = extractPrice(texts.getOrNull(itIndex + 1) ?: "") ?: 0.0
        val grandTotal = extractPrice(texts.getOrNull(tpIndex + 1) ?: "")
        
        val feesFound = mutableListOf<Double>()
        // Scan between Subtotal price node and "To pay" label node
        for (i in (itIndex + 2) until tpIndex) {
            val text = texts[i].trim()
            // STANDALONE PRICE CHECK: Must contain ₹ and have no letters
            if (text.contains("₹") && !text.any { it.isLetter() }) {
                extractPrice(text)?.let { feesFound.add(it) }
            }
        }
        
        Log.d("TrueCart", "Zomato fee values collected between index $itIndex and $tpIndex: $feesFound")

        // Sum everything into platformFee for Zomato's unlabeled UI
        val sumOfFees = feesFound.sum()
        
        return BillData(
            subtotal = subtotal,
            platformFee = sumOfFees,
            deliveryFee = 0.0,
            packagingFee = 0.0,
            gst = 0.0,
            surge = 0.0,
            grandTotal = grandTotal,
            feeItemCount = feesFound.size
        )
    }

    private fun isLabelMatch(text: String, keywords: List<String>): Boolean {
        // Precise matching: must be equal or start with the keyword followed by space/symbol
        return keywords.any { kw -> 
            text == kw || text.startsWith("$kw ") || text.startsWith("$kw:") || text.startsWith("$kw ₹")
        }
    }

    private fun findPriceFromTexts(texts: List<String>): Double? {
        for (text in texts) {
            val price = extractPrice(text)
            if (price != null && price > 10.0 && price < 10000.0) return price
        }
        return null
    }

    private fun extractPrice(text: String): Double? {
        if (!text.contains("₹") && !text.any { it.isDigit() }) return null
        
        // Find all sequences that look like currency (₹ followed by numbers)
        val rupeeMatches = Regex("₹\\s*([\\d,]+(?:\\.\\d+)?)").findAll(text)
        if (rupeeMatches.any()) {
            // Always pick the LAST one found in the string (e.g. "₹144 ₹80" -> 80.0)
            return rupeeMatches.last().groupValues[1].replace(",", "").toDoubleOrNull()
        }
        
        // Fallback: extract last plain numeric sequence
        val matches = Regex("[0-9]+(?:\\.[0-9]+)?").findAll(text)
        return matches.lastOrNull()?.value?.replace(",", "")?.toDoubleOrNull()
    }

    private fun showAlert(message: String) {
        Handler(Looper.getMainLooper()).post {
            triggerBubbleAlert(message)
        }
    }

    private fun saveBillToHistory(packageName: String, bill: BillData) {
        serviceScope.launch {
            try {
                Log.d("TrueCart", "PRE-INSERT DATA: Platform=$packageName, Subtotal=${bill.subtotal}, P=${bill.platformFee}, D=${bill.deliveryFee}, G=${bill.gst}, S=${bill.surge}, SC=${bill.smallCartFee}, Total=${bill.getTotalFees()}")
                database.observedBillDao().insert(ObservedBill(
                    platform = packageName,
                    city = null,
                    timestampMillis = System.currentTimeMillis(),
                    itemSubtotal = bill.subtotal,
                    itemCount = null,
                    distanceKm = null,
                    platformFee = bill.platformFee,
                    deliveryFee = bill.deliveryFee,
                    packagingFee = bill.packagingFee,
                    gst = bill.gst,
                    surgeAmount = bill.surge,
                    smallCartFee = bill.smallCartFee,
                    totalFees = bill.getTotalFees()
                ))
                Log.d("TrueCart", "Successfully saved bill to history for $packageName")
            } catch (e: Exception) {
                Log.e("TrueCart", "Failed to save bill", e)
            }
        }
    }

    private fun estimateAndShowAlert(platform: PlatformInfo, subtotal: Double) {
        val calendar = Calendar.getInstance()
        serviceScope.launch {
            val estimate = estimator.estimate(platform.canonicalPackage, null, subtotal, null, calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.DAY_OF_WEEK))
            withContext(Dispatchers.Main) {
                val message = if (estimate.noDataAvailable) "[${platform.displayName}] No history yet"
                else "[${platform.displayName}] Est. Fees: ₹${String.format("%.0f", estimate.lowEstimate ?: 0.0)}–₹${String.format("%.0f", estimate.highEstimate ?: 0.0)}"
                triggerBubbleAlert(message)
            }
        }
    }

    private val hideHandler = Handler(Looper.getMainLooper())
    private var hideRunnable: Runnable? = null

    private fun triggerBubbleAlert(message: String) {
        alertText.text = message
        alertText.visibility = View.VISIBLE
        hideRunnable?.let { hideHandler.removeCallbacks(it) }
        hideRunnable = Runnable { alertText.visibility = View.GONE }
        hideHandler.postDelayed(hideRunnable!!, 6000)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (::floatingView.isInitialized) windowManager.removeView(floatingView)
        serviceScope.cancel()
    }

    data class NodeData(val text: String, val bounds: String)

    data class BillData(
        val subtotal: Double,
        val platformFee: Double,
        val deliveryFee: Double,
        val packagingFee: Double,
        val gst: Double,
        val surge: Double,
        val grandTotal: Double? = null,
        val feeItemCount: Int = 0,
        val smallCartFee: Double = 0.0
    ) {
        fun isComplete(): Boolean = platformFee > 0 || deliveryFee > 0 || packagingFee > 0 || smallCartFee > 0
        fun getTotalFees(): Double = if (grandTotal != null) grandTotal - subtotal else platformFee + deliveryFee + packagingFee + gst + surge + smallCartFee
    }
}
