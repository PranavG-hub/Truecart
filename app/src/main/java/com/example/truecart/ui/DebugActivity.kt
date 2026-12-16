package com.example.truecart.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.truecart.BuildConfig
import com.example.truecart.R
import com.example.truecart.data.ObservedBill
import com.example.truecart.data.TrueCartDatabase
import com.example.truecart.logic.CommunityFeeEstimator
import com.example.truecart.logic.FeeEstimator
import com.example.truecart.sync.BillUploadWorker
import com.example.truecart.sync.FirebaseRepository
import com.example.truecart.sync.SyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

class DebugActivity : AppCompatActivity() {

    private val repo = FirebaseRepository()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debug)

        val tvInfo = findViewById<TextView>(R.id.tv_debug_info)
        val btnSync = findViewById<Button>(R.id.btn_trigger_sync)
        val btnTest = findViewById<Button>(R.id.btn_test_estimate)
        val tvResult = findViewById<TextView>(R.id.tv_estimate_result)

        refreshInfo(tvInfo)

        btnSync.setOnClickListener {
            BillUploadWorker.enqueue(this)
            Toast.makeText(this, "Enqueued BillUploadWorker", Toast.LENGTH_SHORT).show()
            refreshInfo(tvInfo)
        }

        btnTest.setOnClickListener {
            lifecycleScope.launch {
                tvResult.text = "Querying community estimator..."
                val db = TrueCartDatabase.getDatabase(this@DebugActivity)
                val localEst = FeeEstimator(db.observedBillDao())
                val communityEst = CommunityFeeEstimator(this@DebugActivity, repo, localEst, db.observedBillDao())

                val res = communityEst.estimate(
                    platform = "com.zomato.android",
                    geohash = "te7u4",
                    city = "bengaluru",
                    hourOfDay = 21,
                    isWeekend = false,
                    isRaining = false,
                    itemSubtotal = 250.0
                )

                val text = """
                    SIMULATION RESULT:
                    • Platform: Zomato
                    • Low Est: ₹${String.format(Locale.US, "%.1f", res.lowEstimate)}
                    • Median: ₹${String.format(Locale.US, "%.1f", res.medianEstimate)}
                    • High Est: ₹${String.format(Locale.US, "%.1f", res.highEstimate)}
                    • Sample Size: ${res.sampleSize}
                    • Confidence: ${res.confidence}
                    • Stage: ${res.stage}
                    • Scope: ${res.scope}
                    • NoData: ${res.noData}
                    • From Cache: ${res.fromCache}
                """.trimIndent()
                tvResult.text = text
            }
        }

        if (BuildConfig.DEBUG) {
            val demoContainer = findViewById<LinearLayout>(R.id.layout_demo_seed)
            val btnSeedDemo = findViewById<Button>(R.id.btn_seed_demo)
            val btnClearDemo = findViewById<Button>(R.id.btn_clear_demo)
            demoContainer.visibility = View.VISIBLE

            btnSeedDemo.setOnClickListener {
                lifecycleScope.launch {
                    val inserted = withContext(Dispatchers.IO) { seedDemoBills() }
                    Toast.makeText(
                        this@DebugActivity,
                        "Seeded $inserted demo bills (local Room only, synced=true)",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshInfo(tvInfo)
                }
            }

            btnClearDemo.setOnClickListener {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        TrueCartDatabase.getDatabase(this@DebugActivity).observedBillDao().clearAllBills()
                    }
                    Toast.makeText(this@DebugActivity, "Cleared local bills.", Toast.LENGTH_SHORT).show()
                    refreshInfo(tvInfo)
                }
            }
        }
    }

    private suspend fun seedDemoBills(): Int {
        val dao = TrueCartDatabase.getDatabase(this).observedBillDao()
        val platforms = listOf(
            "com.zomato.android",
            "in.swiggy.android",
            "com.zepto.app",
            "com.grofers.customerapp"
        )
        val hours = listOf(13, 19, 20, 21, 22)
        val now = System.currentTimeMillis()
        var count = 0

        for (pIndex in platforms.indices) {
            val platform = platforms[pIndex]
            for (hIndex in hours.indices) {
                val hour = hours[hIndex]
                repeat(3) { rep ->
                    val isRainy = (rep % 2 == 0) && (hour >= 20)
                    val baseDelivery = if (hour in 19..21) 42.0 else 24.0
                    val surge = if (isRainy) 20.0 else if (hour == 21) 10.0 else 0.0
                    val platformFee = 6.0
                    val gst = 8.0
                    val subtotal = 220.0 + (rep * 60.0)
                    val totalFees = baseDelivery + surge + platformFee + gst

                    val cal = Calendar.getInstance().apply {
                        timeInMillis = now - ((rep + 1) * 24L * 3600_000L) - (pIndex * 3600_000L)
                        set(Calendar.HOUR_OF_DAY, hour)
                        set(Calendar.MINUTE, 15)
                    }
                    val dow = cal.get(Calendar.DAY_OF_WEEK)

                    dao.insert(
                        ObservedBill(
                            platform = platform,
                            city = "bengaluru",
                            geohash = "tdr1y",
                            timestampMillis = cal.timeInMillis,
                            hourBucket = hour,
                            dayOfWeek = dow,
                            isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY,
                            itemSubtotal = subtotal,
                            itemCount = 3,
                            distanceKm = 2.5,
                            platformFee = platformFee,
                            deliveryFee = baseDelivery,
                            packagingFee = 0.0,
                            gst = gst,
                            surgeAmount = surge,
                            smallCartFee = 0.0,
                            otherFees = 0.0,
                            totalFees = totalFees,
                            grandTotal = subtotal + totalFees,
                            isRainy = isRainy,
                            appVersion = BuildConfig.VERSION_CODE,
                            parseVersion = FirebaseRepository.PARSE_VERSION,
                            synced = true // Demo data stays local, never uploaded to Firestore
                        )
                    )
                    count++
                }
            }
        }
        return count
    }

    private fun refreshInfo(tv: TextView) {
        lifecycleScope.launch {
            val db = TrueCartDatabase.getDatabase(this@DebugActivity)
            val unsyncedCount = withContext(Dispatchers.IO) { db.observedBillDao().getUnsynced().size }
            val totalBills = withContext(Dispatchers.IO) { db.observedBillDao().getAllBills().size }
            val prefs = SyncPrefs(this@DebugActivity)

            repo.ensureAnonymousAuth()
            val uid = repo.currentUid ?: "None"

            val sb = StringBuilder()
            sb.append("📊 CLOUD SYNC & REPO STATUS\n")
            sb.append("-----------------------------\n")
            sb.append("• Anonymous UID: $uid\n")
            sb.append("• Community Upload: ${if (prefs.uploadEnabled) "ACTIVE" else "DISABLED"}\n")
            sb.append("• Local Bills Total: $totalBills\n")
            sb.append("• Unsynced Bills: $unsyncedCount\n")
            sb.append("• Collection: ${FirebaseRepository.COLLECTION}\n")
            tv.text = sb.toString()
        }
    }
}
