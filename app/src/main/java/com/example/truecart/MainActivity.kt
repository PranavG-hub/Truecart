package com.example.truecart

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.truecart.data.TrueCartDatabase
import com.example.truecart.sync.FirebaseRepository
import com.example.truecart.sync.SyncPrefs
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnEnableAccessibility: Button

    private val requestLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, "✅ Location granted — rain detection enabled!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "⚠️ Location denied — rain detection won't work", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvAccessibilityStatus = findViewById(R.id.tv_accessibility_status)
        btnEnableAccessibility = findViewById(R.id.btn_enable_accessibility)
        val btnRefresh  = findViewById<Button>(R.id.btn_refresh_data)
        val btnClear    = findViewById<Button>(R.id.btn_clear_data)
        val btnSettings = findViewById<Button>(R.id.btn_open_settings)
        val btnDebug    = findViewById<Button>(R.id.btn_open_debug)
        val tvData      = findViewById<TextView>(R.id.tv_raw_data)

        btnEnableAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btnRefresh.setOnClickListener  { refreshData(tvData, showToast = true) }
        btnClear.setOnClickListener    { clearData(tvData) }
        btnSettings.setOnClickListener {
            startActivity(Intent(this, com.example.truecart.ui.SettingsActivity::class.java))
        }
        btnDebug.setOnClickListener {
            startActivity(Intent(this, com.example.truecart.ui.DebugActivity::class.java))
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            requestLocationPermission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        updateAccessibilityStatus()
        refreshData(tvData)
        showConsentIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
    }

    private fun updateAccessibilityStatus() {
        val enabled = isAccessibilityServiceEnabled()
        tvAccessibilityStatus.text = if (enabled) {
            "Accessibility Service: ✅ Enabled"
        } else {
            "Accessibility Service: ❌ Disabled (required to read checkout fees)"
        }
        btnEnableAccessibility.text = if (enabled) {
            "Accessibility Settings (Enabled)"
        } else {
            "Enable Accessibility Service"
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedComponent = ComponentName(this, TrueCartAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val component = ComponentName.unflattenFromString(splitter.next())
            if (component == expectedComponent) return true
        }
        return false
    }

    private fun showConsentIfNeeded() {
        val prefs = SyncPrefs(this)
        if (prefs.consentShown) return

        AlertDialog.Builder(this)
            .setTitle("Help improve fee estimates?")
            .setMessage(
                "TrueCart can anonymously share fee breakdowns (delivery, platform fee, GST, and rain surge) " +
                    "to improve estimates for everyone.\n\n" +
                    "• No names, addresses, or restaurant/item names are ever shared.\n" +
                    "• Only an approximate ~5 km geohash is used — never exact GPS."
            )
            .setCancelable(false)
            .setPositiveButton("Share anonymously") { _, _ ->
                prefs.uploadEnabled = true
                prefs.consentShown = true
            }
            .setNegativeButton("No thanks") { _, _ ->
                prefs.uploadEnabled = false
                prefs.consentShown = true
            }
            .show()
    }

    private fun clearData(tv: TextView) {
        lifecycleScope.launch {
            val db = TrueCartDatabase.getDatabase(this@MainActivity)
            withContext(Dispatchers.IO) { db.observedBillDao().clearAllBills() }
            Toast.makeText(this@MainActivity, "Local history cleared.", Toast.LENGTH_SHORT).show()
            refreshData(tv)
        }
    }

    private fun refreshData(tv: TextView, showToast: Boolean = false) {
        lifecycleScope.launch {
            val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val sb = StringBuilder()

            if (BuildConfig.DEBUG) {
                try {
                    val snapshot = withContext(Dispatchers.IO) {
                        Firebase.firestore
                            .collection(FirebaseRepository.COLLECTION)
                            .orderBy("timestamp_utc", Query.Direction.DESCENDING)
                            .limit(200)
                            .get()
                            .await()
                    }

                    val docs = snapshot.documents
                    sb.append("⏱ Last refreshed: $timestamp | ${docs.size} record(s) [debug: all devices]\n\n")

                    if (docs.isEmpty()) {
                        sb.append("No data in Firebase yet.\nCapture a bill using the accessibility service first.")
                    } else {
                        docs.forEach { doc ->
                            val platform    = doc.getString("platform") ?: "?"
                            val city        = doc.getString("city")?.takeIf { it.isNotBlank() } ?: "N/A"
                            val subtotal    = doc.getDouble("item_subtotal") ?: 0.0
                            val platformFee = doc.getDouble("platform_fee") ?: 0.0
                            val deliveryFee = doc.getDouble("delivery_fee") ?: 0.0
                            val packFee     = doc.getDouble("packaging_fee") ?: 0.0
                            val gst         = doc.getDouble("gst") ?: 0.0
                            val surge       = doc.getDouble("surge_fee") ?: 0.0
                            val smallCart   = doc.getDouble("small_cart_fee") ?: 0.0
                            val totalFees   = doc.getDouble("total_fees") ?: 0.0
                            val isRainy     = doc.getBoolean("is_raining")
                            val uid         = doc.getString("uid")?.takeLast(6) ?: "??????"

                            val rainTag = when (isRainy) {
                                true  -> "🌧️"
                                false -> "☀️"
                                null  -> "☁️"
                            }
                            sb.append("$rainTag PL:$platform | CT:$city | UID:…$uid\n" +
                                      "SUB:₹$subtotal | PF:₹$platformFee | DF:₹$deliveryFee | " +
                                      "PK:₹$packFee | GST:₹$gst | S:₹$surge | " +
                                      "SC:₹$smallCart | TOT:₹$totalFees\n\n")
                        }
                    }
                } catch (e: Exception) {
                    appendLocalHistory(sb, timestamp, prefix = "⚠️ Firebase unavailable — showing local data only\n")
                }
            } else {
                appendLocalHistory(sb, timestamp, prefix = "")
            }

            tv.text = sb.toString()
            if (showToast) {
                Toast.makeText(this@MainActivity, "✅ Refreshed!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun appendLocalHistory(sb: StringBuilder, timestamp: String, prefix: String) {
        val db = TrueCartDatabase.getDatabase(this@MainActivity)
        val bills = withContext(Dispatchers.IO) { db.observedBillDao().getAllBills() }
        if (prefix.isNotEmpty()) sb.append(prefix)
        sb.append("⏱ Last refreshed: $timestamp | ${bills.size} local record(s)\n\n")
        if (bills.isEmpty()) {
            sb.append("No bills recorded yet.\nEnable the Accessibility Service and open a supported checkout screen.")
        } else {
            bills.forEach { b ->
                val rainTag = when (b.isRainy) {
                    true  -> "🌧️"
                    false -> "☀️"
                    null  -> "☁️"
                }
                sb.append("ID:${b.id} $rainTag | PL:${b.platform} | CT:${b.city ?: "N/A"} | " +
                          "SUB:₹${b.itemSubtotal} | PF:₹${b.platformFee} | DF:₹${b.deliveryFee} | " +
                          "PK:₹${b.packagingFee} | GST:₹${b.gst} | S:₹${b.surgeAmount} | " +
                          "SC:₹${b.smallCartFee} | TOT:₹${b.totalFees}\n\n")
            }
        }
    }
}
