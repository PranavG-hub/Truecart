package com.example.truecart.ui

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.example.truecart.R
import com.example.truecart.sync.FirebaseRepository
import com.example.truecart.sync.SyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var syncPrefs: SyncPrefs
    private val repo = FirebaseRepository()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        syncPrefs = SyncPrefs(this)

        val switchSharing = findViewById<SwitchCompat>(R.id.switch_community_sharing)
        val tvUid = findViewById<TextView>(R.id.tv_auth_uid)
        val btnDelete = findViewById<Button>(R.id.btn_delete_community_data)

        switchSharing.isChecked = syncPrefs.uploadEnabled
        switchSharing.setOnCheckedChangeListener { _, isChecked ->
            syncPrefs.uploadEnabled = isChecked
            val status = if (isChecked) "enabled" else "disabled"
            Toast.makeText(this, "Community contribution $status", Toast.LENGTH_SHORT).show()
        }

        lifecycleScope.launch {
            repo.ensureAnonymousAuth()
            val uid = repo.currentUid ?: "Not signed in"
            tvUid.text = "Anonymous UID: $uid"
        }

        btnDelete.setOnClickListener {
            lifecycleScope.launch {
                btnDelete.isEnabled = false
                val result = withContext(Dispatchers.IO) {
                    repo.deleteMyData()
                }
                result.onSuccess { deletedCount ->
                    Toast.makeText(
                        this@SettingsActivity,
                        "Deleted $deletedCount community bill(s) associated with your device.",
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        this@SettingsActivity,
                        "Failed to delete community data: ${err.message ?: "Network error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                btnDelete.isEnabled = true
            }
        }
    }
}
