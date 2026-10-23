package com.example.truecart

/**
 * Fee label keyword sets for a specific platform.
 * The service uses these to match text on screen to fee categories.
 */
data class FeeLabels(
    val subtotal: List<String>,
    val platformFee: List<String>,
    val delivery: List<String>,
    val packaging: List<String>,
    val gst: List<String>,
    val surge: List<String>,
    val smallCart: List<String> = emptyList(),
    val grandTotal: List<String>
)

/**
 * Metadata for a supported platform/app.
 */
data class PlatformInfo(
    val displayName: String,
    /** One or more substrings (pipe-separated) that identify this app's package name */
    val packagePatterns: List<String>,
    val labels: FeeLabels,
    /** Canonical package name used when seeding/querying historical data */
    val canonicalPackage: String
)

object PlatformConfig {

    val ALL_PLATFORMS: List<PlatformInfo> = listOf(

        // ── Zomato ──────────────────────────────────────────────────────────
        PlatformInfo(
            displayName = "Zomato",
            packagePatterns = listOf("zomato"),
            canonicalPackage = "com.zomato.android",
            labels = FeeLabels(
                subtotal    = listOf("item total", "items total", "subtotal", "cart total"),
                platformFee = listOf("platform fee", "platform charges"),
                delivery    = listOf("delivery partner fee", "delivery fee", "delivery charge", "delivery charges"),
                packaging   = listOf("restaurant packaging charges", "packaging charges", "packaging fee", "packaging"),
                gst         = listOf("gst (govt. taxes)", "gst", "taxes", "govt taxes"),
                surge       = listOf("late night convenience charge", "late night charge", "convenience fee", "convenience charge", "surge", "rain surge", "night surge"),
                grandTotal  = listOf("to pay", "grand total", "total")
            )
        ),

        // ── Swiggy ──────────────────────────────────────────────────────────
        PlatformInfo(
            displayName = "Swiggy",
            packagePatterns = listOf("swiggy"),
            canonicalPackage = "in.swiggy.android",
            labels = FeeLabels(
                subtotal    = listOf("item total", "items total", "subtotal", "cart total"),
                platformFee = listOf("platform fee", "platform charges"),
                delivery    = listOf("delivery fee", "delivery charges", "delivery partner fee"),
                packaging   = listOf("packing charges", "packaging charges", "packaging fee"),
                gst         = listOf("gst", "taxes"),
                surge       = listOf("late night convenience charge", "late night charge", "convenience fee", "convenience charge", "night surge", "surge", "peak hour charge", "bad weather fee", "rain fee"),
                grandTotal  = listOf("to pay", "total payable", "grand total", "bill total", "total")
            )
        ),

        // ── Zepto ────────────────────────────────────────────────────────────
        PlatformInfo(
            displayName = "Zepto",
            packagePatterns = listOf("zepto"),
            canonicalPackage = "com.zepto.app",
            labels = FeeLabels(
                subtotal    = listOf("item total", "items total", "subtotal", "mrp total", "cart value"),
                platformFee = listOf("handling fee", "handling charge", "handling charges", "platform fee"),
                delivery    = listOf("delivery fee", "delivery charges"),
                packaging   = listOf("packaging fee", "packaging charges", "packaging"),
                gst         = listOf("gst", "taxes", "tax"),
                surge       = listOf("late night convenience charge", "late night charge", "convenience fee", "convenience charge", "night charge", "surge", "peak hour", "rain fee"),
                grandTotal  = listOf("amount to pay", "to pay", "total amount", "total", "grand total")
            )
        ),

        PlatformInfo(
            displayName = "Blinkit",
            packagePatterns = listOf("grofers", "blinkit"),
            canonicalPackage = "com.grofers.customerapp",
            labels = FeeLabels(
                subtotal    = listOf("items total", "item total", "mrp total", "subtotal"),
                platformFee = listOf("handling charge", "handling charges", "handling fee", "handling fees", "platform fee"),
                delivery    = listOf("delivery charge", "delivery charges", "delivery fee", "delivery fees", "delivery partner fee"),
                packaging   = listOf("packaging fee", "packing fee", "packaging charges"),
                gst         = listOf("gst", "taxes"),
                surge       = listOf("late night convenience charge", "late night charge", "night convenience charge", "night charge", "convenience charge", "convenience fee", "surge", "peak", "rain surge", "high demand fee"),
                smallCart   = listOf("small cart charge", "small cart fee"),
                grandTotal  = listOf("grand total", "to pay", "bill total", "total amount", "payable amount", "total")
            )
        ),

        // ── BookMyShow ───────────────────────────────────────────────────────
        PlatformInfo(
            displayName = "BookMyShow",
            packagePatterns = listOf("bms", "bookmyshow"),
            canonicalPackage = "in.bms.app",
            labels = FeeLabels(
                subtotal    = listOf("ticket price", "base price", "subtotal", "ticket total"),
                platformFee = listOf("convenience fee", "booking fee", "internet handling fee"),
                delivery    = listOf("delivery charges", "postage & handling", "home delivery"),
                packaging   = emptyList(),
                gst         = listOf("gst", "taxes", "service tax", "govt. taxes"),
                surge       = emptyList(),
                grandTotal  = listOf("amount payable", "total amount", "amount to pay", "to pay", "total")
            )
        ),

        // ── Instamart / Swiggy Grocery (same package, different section) ─────
        // Covered by the "swiggy" pattern above — no separate entry needed.

    )

    /**
     * Finds the first platform whose package patterns match [packageName].
     * Returns null if the package is not from any supported app.
     */
    fun detect(packageName: String): PlatformInfo? =
        ALL_PLATFORMS.firstOrNull { info ->
            info.packagePatterns.any { pattern ->
                packageName.contains(pattern, ignoreCase = true)
            }
        }

    fun isSupported(packageName: String): Boolean = detect(packageName) != null
}
