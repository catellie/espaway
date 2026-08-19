package se.petersson.hasper

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HAWebSocketClient(
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ESPAway-WS"
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 30000L
        private const val FOREGROUND_HEALTH_TIMEOUT_MS = 5000L
    }

    data class EntityState(
        val entityId: String,
        val state: String,
        val attributes: Map<String, Any?> = emptyMap(),
        val lastChanged: String = ""
    )

    sealed class ConnectionState {
        data object Disconnected : ConnectionState()
        data object Connecting : ConnectionState()
        data object Authenticating : ConnectionState()
        data object Connected : ConnectionState()
        data class Error(val message: String) : ConnectionState()
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _entityStates = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val entityStates: StateFlow<Map<String, EntityState>> = _entityStates

    // True once the initial get_states response has been processed after auth.
    // Resets on every (re)connect attempt and on disconnect/failure.
    private val _statesLoaded = MutableStateFlow(false)
    val statesLoaded: StateFlow<Boolean> = _statesLoaded

    private val _events = MutableSharedFlow<EntityState>(extraBufferCapacity = 64)
    val events: SharedFlow<EntityState> = _events

    private val msgId = AtomicInteger(1)
    private val connectionGeneration = AtomicInteger(0)
    private val statesRevision = AtomicInteger(0)
    private var webSocket: WebSocket? = null
    private var host: String = ""
    private var token: String = ""
    private var reconnectJob: Job? = null
    private var foregroundHealthJob: Job? = null
    private var shouldReconnect = true
    // Persists across reconnect attempts so backoff actually compounds when
    // failures keep happening (e.g. phone offline). Reset to INITIAL_BACKOFF_MS
    // on successful auth.
    private var reconnectBackoff = INITIAL_BACKOFF_MS

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    fun connect(host: String, token: String) {
        this.host = host
        this.token = token
        shouldReconnect = true
        doConnect()
    }

    fun disconnect() {
        shouldReconnect = false
        reconnectJob?.cancel()
        foregroundHealthJob?.cancel()
        connectionGeneration.incrementAndGet()
        val socket = webSocket
        webSocket = null
        socket?.close(1000, "App closing")
        _connectionState.value = ConnectionState.Disconnected
        _statesLoaded.value = false
    }

    fun callService(domain: String, service: String, entityId: String? = null, data: Map<String, Any> = emptyMap()) {
        val ws = webSocket ?: return
        val id = msgId.getAndIncrement()
        val msg = JSONObject().apply {
            put("id", id)
            put("type", "call_service")
            put("domain", domain)
            put("service", service)
            val serviceData = JSONObject()
            for ((k, v) in data) {
                when (v) {
                    is List<*> -> serviceData.put(k, org.json.JSONArray(v))
                    else -> serviceData.put(k, v)
                }
            }
            if (entityId != null) serviceData.put("entity_id", entityId)
            put("service_data", serviceData)
        }
        Log.i(TAG, "call_service: $msg")
        ws.send(msg.toString())
    }

    /**
     * Called by the ViewModel when ConnectivityManager reports that a default
     * network has become available. Cancels any pending backoff delay and
     * triggers an immediate reconnect — so the user doesn't have to wait up to
     * MAX_BACKOFF_MS for the next scheduled retry after WiFi comes back.
     *
     * No-ops if we've never been configured (host blank), if we're already
     * Connected, or if someone explicitly called disconnect() (shouldReconnect
     * is false).
     */
    fun onNetworkAvailable() {
        if (!shouldReconnect || host.isBlank() || token.isBlank()) return
        if (_connectionState.value is ConnectionState.Connected ||
            _connectionState.value is ConnectionState.Connecting ||
            _connectionState.value is ConnectionState.Authenticating
        ) return
        Log.i(TAG, "Network available — cancelling backoff and reconnecting now")
        reconnectJob?.cancel()
        reconnectBackoff = INITIAL_BACKOFF_MS
        doConnect()
    }

    fun onAppForegrounded() {
        if (!shouldReconnect || host.isBlank() || token.isBlank()) return
        reconnectBackoff = INITIAL_BACKOFF_MS
        reconnectJob?.cancel()
        foregroundHealthJob?.cancel()

        when (_connectionState.value) {
            is ConnectionState.Connected -> {
                val revision = statesRevision.get()
                _statesLoaded.value = false
                if (!fetchAllStates()) {
                    Log.i(TAG, "Foreground state refresh could not be sent — reconnecting")
                    doConnect()
                    return
                }
                Log.i(TAG, "Foreground state refresh requested")
                scheduleForegroundHealthCheck(revision)
            }
            is ConnectionState.Connecting,
            is ConnectionState.Authenticating -> scheduleForegroundHealthCheck(statesRevision.get())
            is ConnectionState.Disconnected,
            is ConnectionState.Error -> {
                Log.i(TAG, "Foregrounded while offline — reconnecting now")
                doConnect()
            }
        }
    }

    /**
     * Called by the ViewModel when ConnectivityManager reports the default
     * network was lost. Halts the reconnect loop (no point hammering DNS /
     * TCP against a dead network) and surfaces a clean "No network" state.
     * onNetworkAvailable will pick up again when the network returns.
     */
    fun onNetworkLost() {
        Log.i(TAG, "Network lost — halting reconnect loop")
        reconnectJob?.cancel()
        foregroundHealthJob?.cancel()
        connectionGeneration.incrementAndGet()
        val socket = webSocket
        webSocket = null
        socket?.cancel()
        _connectionState.value = ConnectionState.Error("No network")
        _statesLoaded.value = false
    }

    fun toggleEntity(entityId: String) {
        val domain = entityId.substringBefore(".")
        val state = _entityStates.value[entityId]?.state
        // 433 devices in unknown/unavailable state are typically on — send turn_on
        if (state == "unknown" || state == "unavailable") {
            callService(domain, "turn_on", entityId)
        } else {
            callService(domain, "toggle", entityId)
        }
    }

    private fun doConnect() {
        reconnectJob?.cancel()
        foregroundHealthJob?.cancel()
        _connectionState.value = ConnectionState.Connecting
        _statesLoaded.value = false

        val generation = connectionGeneration.incrementAndGet()
        webSocket?.cancel()
        webSocket = null

        val scheme = if (host.startsWith("https")) "wss" else "ws"
        val cleanHost = host.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val url = "$scheme://$cleanHost/api/websocket"

        Log.i(TAG, "Connecting to $url")

        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, Listener(generation))
    }

    private fun scheduleForegroundHealthCheck(revision: Int) {
        foregroundHealthJob = scope.launch {
            delay(FOREGROUND_HEALTH_TIMEOUT_MS)
            if (shouldReconnect && statesRevision.get() == revision) {
                Log.w(TAG, "No fresh HA state response after foregrounding — reconnecting")
                foregroundHealthJob = null
                doConnect()
            }
        }
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            _connectionState.value =
                ConnectionState.Error("Reconnecting in ${reconnectBackoff / 1000}s...")
            Log.i(TAG, "Reconnecting in ${reconnectBackoff}ms")
            delay(reconnectBackoff)
            // Advance backoff for the *next* failure. A successful auth_ok will
            // reset this back to INITIAL_BACKOFF_MS in handleMessage.
            reconnectBackoff = (reconnectBackoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            if (shouldReconnect && isActive) {
                reconnectJob = null
                doConnect()
            }
        }
    }

    private fun handleMessage(text: String) {
        val json = JSONObject(text)
        when (json.optString("type")) {
            "auth_required" -> {
                _connectionState.value = ConnectionState.Authenticating
                val auth = JSONObject().apply {
                    put("type", "auth")
                    put("access_token", token)
                }
                webSocket?.send(auth.toString())
            }
            "auth_ok" -> {
                Log.i(TAG, "Authenticated successfully")
                _connectionState.value = ConnectionState.Connected
                reconnectBackoff = INITIAL_BACKOFF_MS
                subscribeToStateChanges()
                fetchAllStates()
            }
            "auth_invalid" -> {
                Log.e(TAG, "Authentication failed: ${json.optString("message")}")
                _connectionState.value = ConnectionState.Error("Auth failed: ${json.optString("message")}")
                shouldReconnect = false
            }
            "event" -> handleEvent(json)
            "result" -> handleResult(json)
        }
    }

    private fun subscribeToStateChanges() {
        val id = msgId.getAndIncrement()
        val msg = JSONObject().apply {
            put("id", id)
            put("type", "subscribe_events")
            put("event_type", "state_changed")
        }
        webSocket?.send(msg.toString())
    }

    private fun fetchAllStates(): Boolean {
        val id = msgId.getAndIncrement()
        val msg = JSONObject().apply {
            put("id", id)
            put("type", "get_states")
        }
        return webSocket?.send(msg.toString()) == true
    }

    private fun handleResult(json: JSONObject) {
        if (!json.optBoolean("success", false)) return
        val result = json.opt("result") ?: return

        if (result is JSONArray) {
            // Likely a get_states response
            val states = mutableMapOf<String, EntityState>()
            for (i in 0 until result.length()) {
                val entity = result.getJSONObject(i)
                val entityId = entity.getString("entity_id")
                states[entityId] = EntityState(
                    entityId = entityId,
                    state = entity.getString("state"),
                    attributes = jsonObjectToMap(entity.optJSONObject("attributes")),
                    lastChanged = entity.optString("last_changed", "")
                )
            }
            _entityStates.value = states
            statesRevision.incrementAndGet()
            foregroundHealthJob?.cancel()
            _statesLoaded.value = true
            Log.i(TAG, "Loaded ${states.size} entity states")
        }
    }

    private fun handleEvent(json: JSONObject) {
        val event = json.optJSONObject("event") ?: return
        val data = event.optJSONObject("data") ?: return
        val newState = data.optJSONObject("new_state") ?: return

        val entityId = newState.getString("entity_id")
        val state = EntityState(
            entityId = entityId,
            state = newState.getString("state"),
            attributes = jsonObjectToMap(newState.optJSONObject("attributes")),
            lastChanged = newState.optString("last_changed", "")
        )

        // Update map
        _entityStates.value = _entityStates.value.toMutableMap().apply {
            put(entityId, state)
        }

        // Emit event
        _events.tryEmit(state)
    }

    private fun jsonObjectToMap(obj: JSONObject?): Map<String, Any?> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, Any?>()
        for (key in obj.keys()) {
            map[key] = when (val v = obj.get(key)) {
                JSONObject.NULL -> null
                is JSONObject -> jsonObjectToMap(v)
                is JSONArray -> (0 until v.length()).map { v.get(it) }
                else -> v
            }
        }
        return map
    }

    private inner class Listener(private val generation: Int) : WebSocketListener() {
        private fun isCurrent() = generation == connectionGeneration.get()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent()) return
            Log.i(TAG, "WebSocket opened")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent()) return
            handleMessage(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!isCurrent()) return
            Log.i(TAG, "WebSocket closing: $code $reason")
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isCurrent()) return
            Log.i(TAG, "WebSocket closed: $code $reason")
            this@HAWebSocketClient.webSocket = null
            _connectionState.value = ConnectionState.Disconnected
            _statesLoaded.value = false
            scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isCurrent()) return
            Log.e(TAG, "WebSocket failure: ${t.message}")
            this@HAWebSocketClient.webSocket = null
            _connectionState.value = ConnectionState.Error(t.message ?: "Connection failed")
            _statesLoaded.value = false
            scheduleReconnect()
        }
    }
}
