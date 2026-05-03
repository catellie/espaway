package se.petersson.hasper

import android.content.Context
import android.util.Log
import androidx.core.content.edit

class HasperSettings(context: Context) {

    companion object {
        private const val TAG = "ESPAway-Settings"
        private const val PREFS_NAME = "hasper_settings"
        private const val MIGRATION_DONE_KEY = "migration_from_encrypted_done"
    }

    // All devices on minSdk 28+ use file-based encryption (FBE), so data at rest
    // is already encrypted by the OS. Plain SharedPreferences with MODE_PRIVATE
    // is sufficient — EncryptedSharedPreferences is deprecated in security-crypto 1.1.0.
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (!prefs.getBoolean(MIGRATION_DONE_KEY, false)) {
            migrateFromEncrypted(context)
        }
    }

    @Suppress("Deprecation")
    private fun migrateFromEncrypted(context: Context) {
        try {
            val masterKey = androidx.security.crypto.MasterKey.Builder(context)
                .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
                .build()
            val oldPrefs = androidx.security.crypto.EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            val oldHost = oldPrefs.getString("ha_host", null)
            val oldToken = oldPrefs.getString("ha_token", null)
            val oldEspHost = oldPrefs.getString("esp_host", null)
            val oldEspKey = oldPrefs.getString("esp_key", null)

            if (oldHost != null || oldToken != null || oldEspHost != null || oldEspKey != null) {
                Log.i(TAG, "Migrating settings from EncryptedSharedPreferences")
                prefs.edit {
                    putString("ha_host", oldHost ?: "")
                    putString("ha_token", oldToken ?: "")
                    putString("esp_host", oldEspHost ?: "")
                    putString("esp_key", oldEspKey ?: "")
                    putBoolean(MIGRATION_DONE_KEY, true)
                }
            } else {
                prefs.edit { putBoolean(MIGRATION_DONE_KEY, true) }
            }
        } catch (e: Exception) {
            // Old encrypted prefs may not exist or may be corrupt — that's fine
            Log.w(TAG, "Migration skipped: ${e.message}")
            prefs.edit { putBoolean(MIGRATION_DONE_KEY, true) }
        }
    }

    var host: String
        get() = prefs.getString("ha_host", "") ?: ""
        set(value) = prefs.edit { putString("ha_host", value) }

    var token: String
        get() = prefs.getString("ha_token", "") ?: ""
        set(value) = prefs.edit { putString("ha_token", value) }

    var espHost: String
        get() = prefs.getString("esp_host", "") ?: ""
        set(value) = prefs.edit { putString("esp_host", value) }

    var espEncryptionKey: String
        get() = prefs.getString("esp_key", "") ?: ""
        set(value) = prefs.edit { putString("esp_key", value) }

    var espDashboardUrl: String
        get() = prefs.getString("esp_dashboard_url", "") ?: ""
        set(value) = prefs.edit { putString("esp_dashboard_url", value) }

    var espDashboardUsername: String
        get() = prefs.getString("esp_dashboard_username", "") ?: ""
        set(value) = prefs.edit { putString("esp_dashboard_username", value) }

    var espDashboardPassword: String
        get() = prefs.getString("esp_dashboard_password", "") ?: ""
        set(value) = prefs.edit { putString("esp_dashboard_password", value) }

    var showDemoLayouts: Boolean
        get() = prefs.getBoolean("show_demo_layouts", true)
        set(value) = prefs.edit { putBoolean("show_demo_layouts", value) }

    var demoMode: Boolean
        get() = prefs.getBoolean("demo_mode", false)
        set(value) = prefs.edit { putBoolean("demo_mode", value) }
}
