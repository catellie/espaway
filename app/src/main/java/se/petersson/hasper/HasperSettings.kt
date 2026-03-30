package se.petersson.hasper

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class HasperSettings(context: Context) {

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "hasper_settings",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var host: String
        get() = prefs.getString("ha_host", "") ?: ""
        set(value) = prefs.edit().putString("ha_host", value).apply()

    var token: String
        get() = prefs.getString("ha_token", "") ?: ""
        set(value) = prefs.edit().putString("ha_token", value).apply()
}
