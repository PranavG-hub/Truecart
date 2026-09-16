package com.example.truecart

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.truecart.data.TrueCartDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val btnRefresh = findViewById<Button>(R.id.btn_refresh_data)
        val btnClear = findViewById<Button>(R.id.btn_clear_data)
        val tvData = findViewById<TextView>(R.id.tv_raw_data)

        btnRefresh.setOnClickListener {
            refreshData(tvData, showToast = true)
        }

        btnClear.setOnClickListener {
            clearData(tvData)
        }

        // Initial check for permissions only if not granted
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(this, "Please allow 'Display Over Other Apps' for TrueCart", Toast.LENGTH_LONG).show()
        }
        
        // Load data on start
        refreshData(tvData)
    }

    private fun clearData(tv: TextView) {
        lifecycleScope.launch {
            val db = TrueCartDatabase.getDatabase(this@MainActivity)
            withContext(Dispatchers.IO) {
                db.observedBillDao().clearAllBills()
            }
            Toast.makeText(this@MainActivity, "All history wiped.", Toast.LENGTH_SHORT).show()
            refreshData(tv)
        }
    }

    private fun refreshData(tv: TextView, showToast: Boolean = false) {
        lifecycleScope.launch {
            val db = TrueCartDatabase.getDatabase(this@MainActivity)
            val bills = withContext(Dispatchers.IO) {
                db.observedBillDao().getAllBills()
            }

            val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            val sb = StringBuilder()
            sb.append("⏱ Last refreshed: $timestamp | ${bills.size} record(s)\n\n")
            if (bills.isEmpty()) {
                sb.append("No data in ObservedBill table.")
            } else {
                bills.forEach { b ->
                    sb.append("ID:${b.id} | PL:${b.platform} | CT:${b.city ?: "N/A"} | TS:${b.timestampMillis} | SUB:₹${b.itemSubtotal} | PF:₹${b.platformFee} | DF:₹${b.deliveryFee} | PK:₹${b.packagingFee} | GST:₹${b.gst} | S:₹${b.surgeAmount} | SC:₹${b.smallCartFee} | TOT:₹${b.totalFees}\n\n")
                }
            }
            tv.text = sb.toString()
            if (showToast) {
                Toast.makeText(this@MainActivity, "✅ Refreshed! ${bills.size} records found.", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
