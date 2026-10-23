package com.example.truecart.ui

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.truecart.R
import com.example.truecart.data.TrueCartDatabase
import com.example.truecart.logic.CommunityFeeEstimator
import com.example.truecart.logic.FeeEstimator
import com.example.truecart.sync.BillUploadWorker
import com.example.truecart.sync.FirebaseRepository
import com.example.truecart.sync.SyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                    geohash = "te7u4", // example geohash for testing
                    city = "Bengaluru",
                    hourOfDay = 21,
                    isWeekend = false,
                    isRaining = false,
                    itemSubtotal = 250.0
                )

                val text = """
                    SIMULATION RESULT:
                    • Platform: Zomato
                    • Low Est: ₹${String.format("%.1f", res.lowEstimate)}
                    • Median: ₹${String.format("%.1f", res.medianEstimate)}
                    • High Est: ₹${String.format("%.1f", res.highEstimate)}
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
