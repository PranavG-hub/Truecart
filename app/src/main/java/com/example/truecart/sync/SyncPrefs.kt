package com.example.truecart.sync

import android.content.Context
import android.content.SharedPreferences

/**
 * Typed wrapper around SharedPreferences for TrueCart sync settings.
 *
 * All keys are private — only exposed through typed properties.
 */
class SyncPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("truecart_sync_prefs", Context.MODE_PRIVATE)

    /**
     * Whether the user has consented to upload anonymised fee data.
     * Default: true (opt-in by default, with consent screen shown on first launch).
     */
    var uploadEnabled: Boolean
        get()      = prefs.getBoolean(KEY_UPLOAD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_UPLOAD_ENABLED, value).apply()

    /**
     * True once the user has seen and dismissed the consent screen.
     * If false, SettingsActivity should show the consent dialog before enabling upload.
     */
    var consentShown: Boolean
        get()      = prefs.getBoolean(KEY_CONSENT_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_CONSENT_SHOWN, value).apply()

    companion object {
        private const val KEY_UPLOAD_ENABLED = "upload_enabled"
        private const val KEY_CONSENT_SHOWN  = "consent_shown"
    }
}
