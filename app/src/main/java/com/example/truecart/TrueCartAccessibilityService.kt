package com.example.truecart

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.location.Location
import android.location.LocationManager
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
import androidx.core.content.ContextCompat
import com.example.truecart.data.ObservedBill
import com.example.truecart.data.TrueCartDatabase
import com.example.truecart.logic.BillParser
import com.example.truecart.logic.CommunityFeeEstimator
import com.example.truecart.logic.FeeEstimator
import com.example.truecart.logic.Geohash
import com.example.truecart.logic.RainSurgeCategory
import com.example.truecart.logic.WeatherData
import com.example.truecart.logic.WeatherService
import com.example.truecart.sync.BillUploadWorker
import com.example.truecart.sync.FirebaseRepository
import kotlinx.coroutines.*
import java.util.Calendar
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

class TrueCartAccessibilityService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var floatingView: View
    private lateinit var alertText: TextView
    private lateinit var params: WindowManager.LayoutParams

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var database: TrueCartDatabase
    private lateinit var estimator: FeeEstimator
    private lateinit var firebaseRepo: FirebaseRepository
    private lateinit var communityEstimator: CommunityFeeEstimator
    private val weatherService = WeatherService()

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    @Volatile private var ready = false
    private var scanJob: Job? = null
    @Volatile private var lastSavedSignature: String = ""
    @Volatile private var lastSavedTime: Long = 0L

    /** Cached device location — refreshed lazily when needed */
    @Volatile private var lastKnownLocation: Location? = null
    /** Cached weather — refreshed by WeatherService's own 30-min cache */
    @Volatile private var currentWeather: WeatherData? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onServiceConnected() {
        super.onServiceConnected()
        if (ready) return

        try {
            database = TrueCartDatabase.getDatabase(this)
            estimator = FeeEstimator(database.observedBillDao())
            firebaseRepo = FirebaseRepository()
            serviceScope.launch { firebaseRepo.ensureAnonymousAuth() }
            communityEstimator = CommunityFeeEstimator(this, firebaseRepo, estimator, database.observedBillDao())

            serviceScope.launch {
                val purgedCount = database.observedBillDao().purgeCorruptedBills()
                Log.d("TrueCart", "Database Purge: Removed $purgedCount corrupted rows.")
            }

            // Start background weather polling — refreshes every 30 mins via WeatherService cache
            serviceScope.launch { refreshWeatherLoop() }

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
                    MotionEvent.ACTION_UP -> {
                        val dx = kotlin.math.abs(event.rawX - initialTouchX)
                        val dy = kotlin.math.abs(event.rawY - initialTouchY)
                        if (dx < 12 && dy < 12) {
                            onBubbleClicked()
                        }
                        true
                    }
                    else -> false
                }
            }

            windowManager.addView(floatingView, params)
            ready = true
        } catch (e: Exception) {
            ready = false
            Log.e("TrueCart", "Service startup failed", e)
        }
    }

    private fun onBubbleClicked() {
        val rootNode = rootInActiveWindow ?: return
        val packageName = rootNode.packageName?.toString() ?: ""
        val platform = PlatformConfig.detect(packageName)
        if (platform != null) {
            Log.d("TrueCart", "Bubble tapped in ${platform.displayName} — triggering instant scan.")
            scheduleScan(platform, delayMs = 0L, forceEstimate = true)
        } else {
            showAlert("TrueCart is active!\nOpen Zomato, Swiggy, Zepto or Blinkit to view fee insights.")
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Weather loop
    // ─────────────────────────────────────────────────────────────────────────

    private suspend fun refreshWeatherLoop() {
        while (true) {
            try {
                val loc = getDeviceLocation()
                if (loc != null) {
                    lastKnownLocation = loc
                    val weather = weatherService.getWeather(loc.latitude, loc.longitude)
                    if (weather != null) {
                        currentWeather = weather
                    }
                    Log.d("TrueCart", "Weather updated: ${weather?.description} in ${weather?.cityName}, raining=${weather?.isRaining}")
                } else {
                    Log.d("TrueCart", "Location unavailable — skipping weather refresh")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TrueCart", "Weather refresh error", e)
            }
            delay(if (currentWeather == null) 60_000L else 30 * 60_000L)
        }
    }

    /** Gets the last known coarse location from network provider. No GPS spin-up needed. */
    private fun getDeviceLocation(): Location? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            Log.w("TrueCart", "Location permission not granted — cannot fetch weather")
            return null
        }
        return try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            // Prefer last known network location (no GPS drain)
            lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)
        } catch (e: SecurityException) {
            Log.w("TrueCart", "Location permission denied at runtime", e)
            null
        } catch (e: Exception) {
            Log.e("TrueCart", "Location fetch failed", e)
            null
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Accessibility events
    // ─────────────────────────────────────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!ready || event == null) return

        val packageName = event.packageName?.toString() ?: ""
        
        val platform = PlatformConfig.detect(packageName)
        if (platform == null) {
            if (packageName.isNotEmpty() && !packageName.contains("truecart") && !packageName.contains("android")) {
                Log.d("TrueCart", "Ignoring unrecognized package: $packageName")
            }
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                Log.d("TrueCart", "Window State Changed: $packageName. Scheduling scan.")
                scheduleScan(platform, delayMs = 350L, forceEstimate = false)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // Content updated (e.g. cart items rendered, bill summary scrolled into view)
                scheduleScan(platform, delayMs = 300L, forceEstimate = false)
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val source = event.source
                val addBtnLabel = getLabelIfAddButton(source)
                if (addBtnLabel != null) {
                    Log.d("TrueCart", "Add Button Clicked ($addBtnLabel). Scheduling Estimate.")
                    scheduleScan(platform, delayMs = 200L, forceEstimate = true)
                }
            }
        }
    }

    private fun scheduleScan(platform: PlatformInfo, delayMs: Long, forceEstimate: Boolean) {
        if (!forceEstimate && scanJob?.isActive == true) return
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            if (delayMs > 0) delay(delayMs)
            try {
                val rootNode = rootInActiveWindow ?: return@launch
                processScreenAsync(platform, rootNode, forceEstimate = forceEstimate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TrueCart", "Error during scheduled scan", e)
            }
        }
    }

    private fun getLabelIfAddButton(
        node: AccessibilityNodeInfo?,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0)
    ): String? {
        if (node == null || depth > 4 || visited[0] >= 30) return null
        visited[0]++
        val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim().uppercase()
        if (text.isNotEmpty() && (text == "ADD" || text == "+" || text == "ADD +" || text == "ADD ITEM" || text == "ADD TO CART" || text.startsWith("ADD "))) {
            return text
        }

        for (i in 0 until node.childCount) {
            if (visited[0] >= 30) break
            val child = node.getChild(i) ?: continue
            val childLabel = try {
                getLabelIfAddButton(child, depth + 1, visited)
            } finally {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
            if (childLabel != null) return childLabel
        }
        return null
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Screen processing
    // ─────────────────────────────────────────────────────────────────────────

    private suspend fun processScreenAsync(platform: PlatformInfo, rootNode: AccessibilityNodeInfo?, forceEstimate: Boolean) {
        val nodes = getAllNodesFromScreen(rootNode)
        val texts = nodes.map { it.text }

        val isPotentialSummary = BillParser.isPotentialSummary(texts)

        if (!isPotentialSummary) {
            if (forceEstimate) {
                Log.d("TrueCart", "Force estimate — no summary screen. Using raw price from screen.")
                val subtotal = BillParser.findPriceFromTexts(texts)
                if (subtotal != null) {
                    Log.d("TrueCart", "Real subtotal found from screen: ₹$subtotal")
                    estimateAndShowAlert(platform, subtotal)
                } else {
                    Log.d("TrueCart", "Could not find any price on screen — skipping estimate")
                }
            }
            return
        }

        if (BuildConfig.DEBUG) {
            val tag = if (platform.displayName == "Blinkit") "TrueCartBlinkit" else "TrueCartZomato"
            Log.d("TrueCart", "=== $tag SCREEN TEXT DUMP ===")
            texts.forEachIndexed { index, s -> Log.d("TrueCart", "  #$index: $s") }
            Log.d("TrueCart", "=================================")
        }

        val billData = BillParser.extractBillDataFromTexts(texts, platform.labels, platform.displayName)
        val isSummary = billData?.grandTotal != null
        Log.d("TrueCart", "isBillSummaryScreen check: result=$isSummary, grandTotal=${billData?.grandTotal}")

        val weather = currentWeather
        val isRainy: Boolean? = weather?.isRaining

        if (isSummary && billData != null) {
            if (BuildConfig.DEBUG) {
                Log.d("TrueCart", "SUMMARY DETECTED. Full Text Dump for Parser Debug:")
                texts.forEachIndexed { index, s -> Log.d("TrueCart", "  #$index: $s") }
            }
            Log.d("TrueCart", "Parsed BillData: subtotal=${billData.subtotal}, grandTotal=${billData.grandTotal}, feeItemCount=${billData.feeItemCount}, platformFee=${billData.platformFee}, delivery=${billData.deliveryFee}")

            val hiddenFees = billData.getTotalFees()
            if (!BillParser.isPlausible(billData.subtotal, hiddenFees)) {
                Log.d("TrueCart", "REJECTED INSERT (implausible): subtotal=${billData.subtotal}, fees=$hiddenFees")
                return
            }

            val feeBreakdown: String = if (billData.deliveryFee == 0.0 &&
                                           billData.gst == 0.0 &&
                                           billData.packagingFee == 0.0 &&
                                           billData.surge == 0.0 &&
                                           billData.smallCartFee == 0.0 &&
                                           billData.otherFees == 0.0) {
                val gt = billData.grandTotal
                if (gt != null)
                    "Cart ₹${String.format(Locale.US, "%.0f", billData.subtotal)} → Total ₹${String.format(Locale.US, "%.0f", gt)}"
                else
                    "Fees: ₹${String.format(Locale.US, "%.0f", billData.platformFee)} on ₹${String.format(Locale.US, "%.0f", billData.subtotal)} order"
            } else {
                buildString {
                    if (billData.platformFee  > 0) append("Handling:₹${String.format(Locale.US, "%.0f", billData.platformFee)} ")
                    if (billData.deliveryFee  > 0) append("D:₹${String.format(Locale.US, "%.0f", billData.deliveryFee)} ")
                    if (billData.packagingFee > 0) append("Pkg:₹${String.format(Locale.US, "%.0f", billData.packagingFee)} ")
                    if (billData.gst          > 0) append("GST:₹${String.format(Locale.US, "%.0f", billData.gst)} ")
                    if (billData.surge        > 0) append("Night/Surge:₹${String.format(Locale.US, "%.0f", billData.surge)} ")
                    if (billData.smallCartFee > 0) append("SmCart:₹${String.format(Locale.US, "%.0f", billData.smallCartFee)} ")
                    if (billData.otherFees    > 0) append("Other:₹${String.format(Locale.US, "%.0f", billData.otherFees)} ")
                }.trimEnd()
            }

            val diffLine = if (billData.grandTotal != null) {
                "Cart ₹${String.format(Locale.US, "%.0f", billData.subtotal)} → Total ₹${String.format(Locale.US, "%.0f", billData.grandTotal)}"
            } else ""

            var alertMsg = if (feeBreakdown.isNotEmpty() && !feeBreakdown.startsWith("Cart")) {
                "[${platform.displayName}] Fees: ₹${String.format(Locale.US, "%.0f", hiddenFees)}\n$diffLine\n$feeBreakdown"
            } else {
                "[${platform.displayName}] Fees: ₹${String.format(Locale.US, "%.0f", hiddenFees)}\n$diffLine"
            }
            if (isRainy == true && weather != null) {
                alertMsg += "\n${getRainLine(weather, platform.canonicalPackage)}"
            }
            showAlert(alertMsg)

            if (billData.feeItemCount >= 1 || billData.grandTotal != null) {
                Log.d("TrueCart", "PASSED VALIDATION, inserting bill to history. isRainy=$isRainy")
                saveBillToHistory(platform.canonicalPackage, billData, isRainy)
            } else {
                Log.d("TrueCart", "REJECTED INSERT: No fee items found")
            }
        }
        else if (billData != null && billData.isComplete()) {
            val hiddenFees = billData.getTotalFees()
            if (!BillParser.isPlausible(billData.subtotal, hiddenFees)) {
                Log.d("TrueCart", "REJECTED INSERT (Partial, implausible): subtotal=${billData.subtotal}, fees=$hiddenFees")
                return
            }
            Log.d("TrueCart", "Partial fees visible: ₹$hiddenFees. Parsed items: ${billData.feeItemCount}")

            var alertMsg = "[${platform.displayName}] Fees: ₹${String.format(Locale.US, "%.0f", hiddenFees)}\n" +
                           "P:₹${billData.platformFee} | D:₹${billData.deliveryFee}"
            if (isRainy == true && weather != null) {
                alertMsg += "\n${getRainLine(weather, platform.canonicalPackage)}"
            }
            showAlert(alertMsg)

            if (billData.feeItemCount >= 2) {
                Log.d("TrueCart", "PASSED VALIDATION (Partial), inserting bill to history. isRainy=$isRainy")
                saveBillToHistory(platform.canonicalPackage, billData, isRainy)
            } else {
                Log.d("TrueCart", "REJECTED INSERT (Partial): items=${billData.feeItemCount}, fees=$hiddenFees")
            }
        }
        else if (forceEstimate) {
            val subtotal = billData?.subtotal?.takeIf { it > 0 }
                ?: BillParser.findPriceFromTexts(texts)

            if (subtotal != null) {
                Log.d("TrueCart", "Force estimate with real screen subtotal: ₹$subtotal, isRainy=$isRainy")
                estimateAndShowAlert(platform, subtotal)
            } else {
                Log.d("TrueCart", "Force estimate: could not find any price on screen — skipping")
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rain helpers
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Builds a rain line for the bubble:
     * - If we have historical rain data → shows predicted surge from past bills
     * - Otherwise → shows live weather note based on intensity alone
     */
    private suspend fun getRainLine(weather: WeatherData, platform: String): String {
        val surge = estimator.getRainSurgeEstimate(platform)
        return if (surge != null) {
            // We have real historical comparison
            "${surge.label}: +₹${String.format(Locale.US, "%.0f", surge.surgeDelta)} vs clear day " +
            "(${surge.rainyBillCount} rainy vs ${surge.clearBillCount} clear bills)"
        } else {
            // No comparison data yet — just warn about current rain
            when (weather.surgeCategory) {
                RainSurgeCategory.LIGHT    -> "🌦️ Light rain detected — expect slight delivery surge"
                RainSurgeCategory.MODERATE -> "🌧️ Moderate rain — delivery surge likely"
                RainSurgeCategory.HEAVY    -> "⛈️ Heavy rain/storm — high surge fees expected!"
                RainSurgeCategory.NONE     -> ""
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Screen scraping helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun getAllNodesFromScreen(rootNode: AccessibilityNodeInfo?): List<NodeData> {
        val result = mutableListOf<NodeData>()
        if (rootNode == null) return result

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(rootNode)

        val bounds = android.graphics.Rect()
        var count = 0
        while (stack.isNotEmpty() && count < 1500) {
            val node = stack.removeLast()
            val text = node.text?.toString() ?: node.contentDescription?.toString()
            if (!text.isNullOrBlank()) {
                node.getBoundsInScreen(bounds)
                result.add(NodeData(text, bounds.toShortString()))
            }
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
            if (node !== rootNode && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                node.recycle()
            }
            count++
        }
        while (stack.isNotEmpty()) {
            val leftover = stack.removeLast()
            if (leftover !== rootNode && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                leftover.recycle()
            }
        }
        return result
    }

    private fun extractZomatoPositional(texts: List<String>, labels: FeeLabels): BillParser.BillData? {
        val itIndex = texts.indexOfFirst { s -> labels.subtotal.any { s.lowercase().contains(it) } }

        // "Grand Total" = pre-discount total → use as fee collection boundary
        // "To pay"      = post-coupon amount (labels.grandTotal) → only used as fallback
        val gtIndex = texts.indexOfFirst { it.lowercase().contains("grand total") }
        val tpIndex = texts.indexOfFirst { s -> labels.grandTotal.any { s.lowercase().contains(it) } }

        if (itIndex == -1) return null

        val feeEndIndex = when {
            gtIndex != -1 && gtIndex > itIndex -> gtIndex
            tpIndex != -1 && tpIndex > itIndex -> tpIndex
            else -> return null
        }

        val extractPrice = BillParser::extractPrice
        var subtotal = extractPrice(texts[itIndex]) ?: 0.0
        var subtotalPriceIndex = itIndex
        if (subtotal <= 0.0) {
            val p1 = extractPrice(texts.getOrNull(itIndex + 1) ?: "")
            if (p1 != null && p1 > 0.0) {
                subtotal = p1
                subtotalPriceIndex = itIndex + 1
            } else {
                val p2 = extractPrice(texts.getOrNull(itIndex + 2) ?: "")
                if (p2 != null && p2 > 0.0) {
                    subtotal = p2
                    subtotalPriceIndex = itIndex + 2
                }
            }
        }

        if (subtotal <= 0.0) {
            Log.d("TrueCart", "Zomato positional: subtotal=0 at index $subtotalPriceIndex, aborting")
            return null
        }

        // Grand Total = pre-discount total (from "Grand Total" line, or "To pay" as fallback)
        val grandTotal: Double? = if (gtIndex != -1) {
            val inNode = extractPrice(texts.getOrNull(gtIndex) ?: "")
            inNode ?: extractPrice(texts.getOrNull(gtIndex + 1) ?: "") ?: extractPrice(texts.getOrNull(gtIndex + 2) ?: "")
        } else {
            val inNode = extractPrice(texts.getOrNull(tpIndex) ?: "")
            inNode ?: extractPrice(texts.getOrNull(tpIndex + 1) ?: "") ?: extractPrice(texts.getOrNull(tpIndex + 2) ?: "")
        }

        Log.d("TrueCart", "Zomato positional: itIndex=$itIndex gtIndex=$gtIndex tpIndex=$tpIndex " +
              "feeEnd=$feeEndIndex subtotal=$subtotal grandTotal=$grandTotal")
        Log.d("TrueCart", "Zomato scanning range: nodes ${subtotalPriceIndex + 1} to ${feeEndIndex - 1}")

        // Keywords whose nodes — and their prices — should be skipped entirely
        val skipKeywords = labels.subtotal + labels.grandTotal +
            listOf("grand total", "coupon", "discount", "promo", "offer", "cashback",
                   "you saved", "savings", "free delivery", "gold benefit")

        val feesFound = mutableListOf<Double>()
        // Track whether the last meaningful node was a label (text) or a price.
        // This lets us detect the strikethrough pattern: label → struck price → effective price.
        var lastWasLabel = true

        for (i in (subtotalPriceIndex + 1) until feeEndIndex) {
            val rawText = texts[i].trim()
            val textLower = rawText.lowercase()

            if (rawText.isEmpty()) continue

            // Skip nodes containing known non-fee keywords
            if (skipKeywords.any { textLower.contains(it) }) {
                Log.d("TrueCart", "  Zomato #$i SKIP (keyword): \"$rawText\"")
                lastWasLabel = true
                continue
            }

            // Skip discount/coupon value lines (e.g. "- ₹75", "-75")
            if (rawText.trimStart().startsWith("-")) {
                Log.d("TrueCart", "  Zomato #$i SKIP (negative/coupon): \"$rawText\"")
                continue
            }

            val hasDigit = rawText.any { it.isDigit() }
            if (!hasDigit) {
                // Pure label text — marks that the NEXT price node is a new fee
                Log.d("TrueCart", "  Zomato #$i SKIP (label, no digits): \"$rawText\"")
                lastWasLabel = true
                continue
            }

            // Extract numeric price from the node
            val price = extractPrice(rawText) ?: run {
                Log.d("TrueCart", "  Zomato #$i SKIP (no parseable price): \"$rawText\"")
                lastWasLabel = false
                continue
            }

            // Sanity cap: a single Zomato fee component (delivery, platform, GST, packaging) is
            // never ≥ ₹500. Anything above is the Grand Total or subtotal leaking in.
            if (price >= 500.0) {
                Log.d("TrueCart", "  Zomato #$i SKIP (>= ₹500 sanity cap): \"$rawText\"")
                lastWasLabel = false
                continue
            }

            if (lastWasLabel) {
                // First price node after a label = effective fee for that fee line
                feesFound.add(price)
                Log.d("TrueCart", "  Zomato #$i COLLECTED ₹$price: \"$rawText\"")
            } else {
                // Consecutive price node with no label in between = STRIKETHROUGH PATTERN.
                // Zomato shows: [struck ₹44] [effective ₹0] for Gold-discounted delivery.
                // The SECOND (effective) price replaces the FIRST (struck-through) price.
                if (feesFound.isNotEmpty()) {
                    val prev = feesFound.last()
                    feesFound[feesFound.lastIndex] = price
                    Log.d("TrueCart", "  Zomato #$i REPLACED ₹$prev → ₹$price (strikethrough): \"$rawText\"")
                } else {
                    feesFound.add(price)
                    Log.d("TrueCart", "  Zomato #$i COLLECTED ₹$price (first entry): \"$rawText\"")
                }
            }
            lastWasLabel = false
        }

        Log.d("TrueCart", "Zomato fees collected: $feesFound  sum=₹${feesFound.sum()}  count=${feesFound.size}")

        val sumOfFees = feesFound.sum()

        // feeItemCount = number of distinct fee lines found
        return BillParser.BillData(
            subtotal     = subtotal,
            platformFee  = sumOfFees,   // all fees summed (Zomato positional gives no per-category breakdown)
            deliveryFee  = 0.0,
            packagingFee = 0.0,
            gst          = 0.0,
            surge        = 0.0,
            grandTotal   = grandTotal,  // pre-discount Grand Total for correct getTotalFees()
            feeItemCount = feesFound.size
        )
    }

    private fun isLabelMatch(text: String, keywords: List<String>): Boolean {
        val t = text.lowercase().trim()
        return keywords.any { kw -> 
            val k = kw.lowercase().trim()
            t == k || t.startsWith("$k ") || t.startsWith("$k:") || t.startsWith("$k ₹") || t.contains(k)
        }
    }

    /**
     * Scans screen texts for the most plausible cart subtotal.
     * Prefers prices in the ₹10–₹9999 range (avoids picking up item unit prices or grand totals).
     * Returns the LARGEST such price found — typically the cart total shown at the bottom.
     */
    // ─────────────────────────────────────────────────────────────────────────
    // Alert & save
    // ─────────────────────────────────────────────────────────────────────────

    private fun showAlert(message: String) {
        Handler(Looper.getMainLooper()).post {
            triggerBubbleAlert(message)
        }
    }

    private fun saveBillToHistory(packageName: String, bill: BillParser.BillData, isRainy: Boolean?) {
        val signature = "$packageName:${bill.subtotal}:${bill.grandTotal}:${bill.feeItemCount}:${bill.getTotalFees()}"
        val now = System.currentTimeMillis()
        if (signature == lastSavedSignature && (now - lastSavedTime) < 10 * 60_000L) {
            Log.d("TrueCart", "Bill already saved recently ($signature), skipping duplicate insert.")
            return
        }
        lastSavedSignature = signature
        lastSavedTime = now

        serviceScope.launch {
            try {
                val calendar = Calendar.getInstance()
                val hourBucket = calendar.get(Calendar.HOUR_OF_DAY)
                val dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK)
                val isWeekend = dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY
                val loc = lastKnownLocation
                val geohash = loc?.let { Geohash.encode(it.latitude, it.longitude, 5) }

                Log.d("TrueCart", "PRE-INSERT DATA: Platform=$packageName, Subtotal=${bill.subtotal}, P=${bill.platformFee}, D=${bill.deliveryFee}, G=${bill.gst}, S=${bill.surge}, SC=${bill.smallCartFee}, OTH=${bill.otherFees}, Total=${bill.getTotalFees()}, isRainy=$isRainy, geohash=$geohash")
                database.observedBillDao().insert(ObservedBill(
                    platform      = packageName,
                    city          = currentWeather?.cityName,   // real city from weather API
                    geohash       = geohash,
                    timestampMillis = System.currentTimeMillis(),
                    hourBucket    = hourBucket,
                    dayOfWeek     = dayOfWeek,
                    isWeekend     = isWeekend,
                    itemSubtotal  = bill.subtotal,
                    itemCount     = null,
                    distanceKm    = null,
                    platformFee   = bill.platformFee,
                    deliveryFee   = bill.deliveryFee,
                    packagingFee  = bill.packagingFee,
                    gst           = bill.gst,
                    surgeAmount   = bill.surge,
                    smallCartFee  = bill.smallCartFee,
                    otherFees     = bill.otherFees,
                    totalFees     = bill.getTotalFees(),
                    grandTotal    = bill.grandTotal,
                    isRainy       = isRainy,                     // real weather tag (nullable)
                    appVersion    = BuildConfig.VERSION_CODE,
                    parseVersion  = FirebaseRepository.PARSE_VERSION,
                    synced        = false
                ))
                Log.d("TrueCart", "Successfully saved bill to history for $packageName (rainy=$isRainy)")
                BillUploadWorker.enqueue(applicationContext)
            } catch (e: Exception) {
                Log.e("TrueCart", "Failed to save bill", e)
            }
        }
    }

    private suspend fun estimateAndShowAlert(platform: PlatformInfo, subtotal: Double) {
        val calendar = Calendar.getInstance()
        val hourOfDay = calendar.get(Calendar.HOUR_OF_DAY)
        val dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY
        val weather = currentWeather
        val isRainy = weather?.isRaining
        val loc = lastKnownLocation
        val geohash = loc?.let { Geohash.encode(it.latitude, it.longitude, 5) }

        val communityResult = communityEstimator.estimate(
            platform = platform.canonicalPackage,
            geohash = geohash,
            city = weather?.cityName,
            hourOfDay = hourOfDay,
            isWeekend = isWeekend,
            isRaining = isRainy,
            itemSubtotal = subtotal
        )

        val timeComparison = estimator.getTimeBasedComparison(
            platform.canonicalPackage, null, subtotal, System.currentTimeMillis()
        )
        val historicalInsight = if (timeComparison == null)
            estimator.getBestTimeInsight(platform.canonicalPackage, System.currentTimeMillis())
        else null

        val rainSurge = if (isRainy == true) estimator.getRainSurgeEstimate(platform.canonicalPackage) else null

        withContext(Dispatchers.Main) {
            var message = if (communityResult.noData) {
                "[${platform.displayName}] No history yet"
            } else {
                val low = communityResult.lowEstimate
                val high = communityResult.highEstimate
                val feeText = if (low == high) "₹${String.format(Locale.US, "%.0f", low)}"
                              else "₹${String.format(Locale.US, "%.0f", low)}–₹${String.format(Locale.US, "%.0f", high)}"
                val badge = if (communityResult.stage == 6) "Based on your own ${communityResult.sampleSize} orders"
                            else "Based on ${communityResult.sampleSize} orders · ${communityResult.scope}"
                "[${platform.displayName}] Est. fees: $feeText\n$badge"
            }

            message += "\n---\n"

            // Time-based advice
            when {
                timeComparison != null -> {
                    val currentTotal = subtotal + timeComparison.currentFee
                    val futureTotal  = subtotal + timeComparison.futureFee
                    if (timeComparison.shouldWait) {
                        message += "Now (${timeComparison.currentTimeStr}): ₹${String.format(Locale.US, "%.0f", currentTotal)}\n" +
                                   "At ${timeComparison.futureTimeStr}: ₹${String.format(Locale.US, "%.0f", futureTotal)}\n" +
                                   "⏳ Wait ${timeComparison.waitMins} mins → save ₹${String.format(Locale.US, "%.0f", timeComparison.savings)}"
                    } else {
                        message += "Order NOW (${timeComparison.currentTimeStr}): ₹${String.format(Locale.US, "%.0f", currentTotal)}\n" +
                                   "In ${timeComparison.waitMins} mins fees rise to ₹${String.format(Locale.US, "%.0f", futureTotal)}\n" +
                                   "✅ Save ₹${String.format(Locale.US, "%.0f", timeComparison.savings)} by ordering NOW"
                    }
                }
                historicalInsight != null && historicalInsight.potentialSavings >= 5.0 -> {
                    val save = historicalInsight.potentialSavings
                    message += "⏳ Fees usually drop around ${historicalInsight.cheapestHourLabel} " +
                               "(~${historicalInsight.minutesUntilCheapest} min) → save ≈₹${String.format(Locale.US, "%.0f", save)}"
                }
                else -> {
                    message += "No timing insight yet. More orders refine the curve!"
                }
            }

            // Rain block
            if (isRainy == true && weather != null) {
                message += "\n---\n"
                if (rainSurge != null) {
                    message += "${rainSurge.label}\n" +
                               "Clear avg: ₹${String.format(Locale.US, "%.0f", rainSurge.avgClearFee)} → " +
                               "Rain avg: ₹${String.format(Locale.US, "%.0f", rainSurge.avgRainyFee)}\n" +
                               "(${rainSurge.rainyBillCount} rainy vs ${rainSurge.clearBillCount} clear orders)"
                } else {
                    message += when (weather.surgeCategory) {
                        RainSurgeCategory.LIGHT    -> "🌦️ Light rain (${weather.description})\nExpect slight surge — order now if possible"
                        RainSurgeCategory.MODERATE -> "🌧️ Moderate rain (${weather.description})\nSurge fees likely — consider waiting if non-urgent"
                        RainSurgeCategory.HEAVY    -> "⛈️ Heavy rain/storm!\nHigh surge expected — place order only if urgent"
                        RainSurgeCategory.NONE     -> ""
                    }
                }
            }

            triggerBubbleAlert(message)
        }
    }

    private val hideHandler = Handler(Looper.getMainLooper())
    private var hideRunnable: Runnable? = null

    private fun triggerBubbleAlert(message: String) {
        alertText.text = message
        alertText.visibility = View.VISIBLE
        hideRunnable?.let { hideHandler.removeCallbacks(it) }
        hideRunnable = Runnable { alertText.visibility = View.GONE }
        hideHandler.postDelayed(hideRunnable!!, 15000)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        ready = false
        if (::floatingView.isInitialized && ::windowManager.isInitialized) {
            try {
                windowManager.removeView(floatingView)
            } catch (_: Exception) {}
        }
        serviceScope.cancel()
    }

    data class NodeData(val text: String, val bounds: String)
}
