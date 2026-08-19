package se.petersson.hasper.esphome

import android.util.Log
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
        private const val TAG = "ESPAway-Dashboard"
    }

    data class DeviceInfo(
        val name: String,
        val friendlyName: String,
        val configuration: String, // filename, e.g. "esp-display.yaml"
        val version: String,
        val address: String,
        val integrations: Set<String>
    )

    sealed class ListResult {
        data class Success(val devices: List<DeviceInfo>) : ListResult()
        data object AuthRequired : ListResult()
        data class Error(val message: String) : ListResult()
    }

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
    fun listDevices(): ListResult {
        val request = buildRequest("/devices").build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.code == 401 || response.code == 403) {
                    Log.w(TAG, "Auth required: ${response.code}")
                    return ListResult.AuthRequired
                }
                if (!response.isSuccessful) {
                    Log.e(TAG, "List devices failed: ${response.code}")
                    return ListResult.Error("HTTP ${response.code}")
                }
                val body = response.body?.string()
                    ?: return ListResult.Error("Empty response")
                val json = JSONObject(body)
                val configured = json.optJSONArray("configured")
                    ?: return ListResult.Success(emptyList())
                val devices = mutableListOf<DeviceInfo>()
                for (i in 0 until configured.length()) {
                    val dev = configured.getJSONObject(i)
                    val integrations = dev.optJSONArray("loaded_integrations").toStringSet()
                    if ("lvgl" !in integrations && "display" !in integrations) continue
                    devices.add(DeviceInfo(
                        name = dev.optString("name", ""),
                        friendlyName = dev.optString("friendly_name", dev.optString("name", "")),
                        configuration = dev.optString("configuration", ""),
                        version = dev.optString("current_version", ""),
                        address = dev.optString("address", ""),
                        integrations = integrations
                    ))
                }
                Log.i(TAG, "Found ${devices.size} devices")
                ListResult.Success(devices)
            }
        } catch (e: Exception) {
            Log.e(TAG, "List devices error: ${e.message}")
            ListResult.Error(e.message ?: "Connection failed")
        }
    }

    /**
     * Fetch the raw YAML configuration for a device.
     * Must be called from a background thread.
     */
    fun fetchConfig(configurationFileName: String): String? {
        val result = AtomicReference<String?>()
        val error = AtomicReference<String?>()
        val finished = CountDownLatch(1)
        val wsUrl = normalizedBase
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/ws"
        val request = buildRequestForUrl(wsUrl).build()

        val socket = client.newWebSocket(request, object : WebSocketListener() {
            private var commandSent = false

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val message = JSONObject(text)
                    if (message.has("server_version")) {
                        if (message.optBoolean("requires_auth")) {
                            webSocket.send(command("auth/login", "auth", JSONObject().apply {
                                put("username", username.orEmpty())
                                put("password", password.orEmpty())
                            }))
                        } else {
                            sendGetConfig(webSocket, configurationFileName)
                        }
                        return
                    }

                    val messageId = message.optString("message_id")
                    if (message.has("error_code")) {
                        error.set(message.optString("details", message.optString("error_code")))
                        finished.countDown()
                    } else if (messageId == "auth" && message.has("result")) {
                        sendGetConfig(webSocket, configurationFileName)
                    } else if (messageId == "config" && message.has("result")) {
                        result.set(message.optString("result"))
                        finished.countDown()
                    }
                } catch (e: Exception) {
                    error.set(e.message ?: "Invalid dashboard response")
                    finished.countDown()
                }
            }

            private fun sendGetConfig(webSocket: WebSocket, configuration: String) {
                if (commandSent) return
                commandSent = true
                webSocket.send(command("devices/get_config", "config", JSONObject().apply {
                    put("configuration", configuration)
                }))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                error.set(t.message ?: "WebSocket connection failed")
                finished.countDown()
            }
        })

        return try {
            if (!finished.await(10, TimeUnit.SECONDS)) {
                Log.e(TAG, "Fetch config timed out: $configurationFileName")
                null
            } else {
                val content = result.get()
                if (content != null) {
                    Log.i(TAG, "Fetched $configurationFileName: ${content.length} chars")
                } else {
                    Log.e(TAG, "Fetch config failed: ${error.get() ?: "unknown error"}")
                }
                content
            }
        } finally {
            socket.close(1000, "Done")
        }
    }

    private fun buildRequestForUrl(url: String): Request.Builder {
        val builder = Request.Builder().url(url)
        if (!password.isNullOrBlank()) {
            builder.header("Authorization", Credentials.basic(username ?: "", password))
        }
        return builder
    }

    private fun command(name: String, messageId: String, args: JSONObject): String =
        JSONObject().apply {
            put("command", name)
            put("message_id", messageId)
            put("args", args)
        }.toString()

    private fun JSONArray?.toStringSet(): Set<String> {
        if (this == null) return emptySet()
        return buildSet {
            for (i in 0 until length()) add(optString(i))
        }
    }
}
