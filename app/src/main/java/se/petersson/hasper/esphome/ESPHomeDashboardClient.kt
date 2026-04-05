package se.petersson.hasper.esphome

import android.util.Log
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Client for the ESPHome Dashboard REST API.
 * Used to list devices and fetch their YAML configuration files.
 */
class ESPHomeDashboardClient(
    private val baseUrl: String,
    private val username: String? = null,
    private val password: String? = null
) {
    companion object {
        private const val TAG = "Hasper-Dashboard"
    }

    data class DeviceInfo(
        val name: String,
        val friendlyName: String,
        val configuration: String, // filename, e.g. "esp-display.yaml"
        val version: String,
        val address: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val normalizedBase: String
        get() = baseUrl.trimEnd('/')

    private fun buildRequest(path: String): Request.Builder {
        val builder = Request.Builder().url("$normalizedBase$path")
        if (!password.isNullOrBlank()) {
            builder.header("Authorization", Credentials.basic(username ?: "", password))
        }
        return builder
    }

    /**
     * List all configured devices on the dashboard.
     * Must be called from a background thread.
     */
    fun listDevices(): List<DeviceInfo> {
        val request = buildRequest("/devices").build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "List devices failed: ${response.code}")
                    return emptyList()
                }
                val body = response.body?.string() ?: return emptyList()
                val json = JSONObject(body)
                val configured = json.optJSONArray("configured") ?: return emptyList()
                val devices = mutableListOf<DeviceInfo>()
                for (i in 0 until configured.length()) {
                    val dev = configured.getJSONObject(i)
                    devices.add(DeviceInfo(
                        name = dev.optString("name", ""),
                        friendlyName = dev.optString("friendly_name", dev.optString("name", "")),
                        configuration = dev.optString("configuration", ""),
                        version = dev.optString("current_version", ""),
                        address = dev.optString("address", "")
                    ))
                }
                Log.i(TAG, "Found ${devices.size} devices")
                devices
            }
        } catch (e: Exception) {
            Log.e(TAG, "List devices error: ${e.message}")
            emptyList()
        }
    }

    /**
     * Fetch the raw YAML configuration for a device.
     * Must be called from a background thread.
     */
    fun fetchConfig(configurationFileName: String): String? {
        val request = buildRequest("/edit?configuration=$configurationFileName").build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Fetch config failed: ${response.code}")
                    return null
                }
                val content = response.body?.string()
                if (content != null) {
                    Log.i(TAG, "Fetched ${configurationFileName}: ${content.length} chars")
                }
                content
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fetch config error: ${e.message}")
            null
        }
    }
}
