package se.petersson.hasper.esphome

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import se.petersson.hasper.HAWebSocketClient.ConnectionState
import se.petersson.hasper.HAWebSocketClient.EntityState
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * ESPHome native API client using Noise encryption.
 * Provides the same entity state interface as HAWebSocketClient.
 *
 * Note: ESPHome entities use a uint32 `key` for identification instead of string entity_ids.
 * This client maps keys to synthetic entity_ids based on the object_id and domain
 * from ListEntities responses, matching the HA entity_id format the rest of the app expects.
 */
class ESPHomeApiClient(
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ESPAway-ESPHome"
        private const val DEFAULT_PORT = 6053
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val PING_INTERVAL_MS = 20_000L
        private const val API_VERSION_MAJOR = 1
        private const val API_VERSION_MINOR = 10

        // Message type IDs
        private const val MSG_HELLO_REQ = 1
        private const val MSG_HELLO_RESP = 2
        private const val MSG_DISCONNECT_REQ = 5
        private const val MSG_DISCONNECT_RESP = 6
        private const val MSG_PING_REQ = 7
        private const val MSG_PING_RESP = 8
        private const val MSG_DEVICE_INFO_REQ = 9
        private const val MSG_DEVICE_INFO_RESP = 10
        private const val MSG_LIST_ENTITIES_REQ = 11
        private const val MSG_LIST_ENTITIES_DONE = 19
        private const val MSG_SUBSCRIBE_STATES_REQ = 20

        // ListEntities response IDs
        private const val MSG_LIST_BINARY_SENSOR = 12
        private const val MSG_LIST_COVER = 13
        private const val MSG_LIST_FAN = 14
        private const val MSG_LIST_LIGHT = 15
        private const val MSG_LIST_SENSOR = 16
        private const val MSG_LIST_SWITCH = 17
        private const val MSG_LIST_TEXT_SENSOR = 18
        private const val MSG_LIST_CLIMATE = 46
        private const val MSG_LIST_NUMBER = 49
        private const val MSG_LIST_SELECT = 52
        private const val MSG_LIST_LOCK = 58
        private const val MSG_LIST_MEDIA_PLAYER = 63
        private const val MSG_LIST_ALARM = 94

        // State response IDs
        private const val MSG_BINARY_SENSOR_STATE = 21
        private const val MSG_COVER_STATE = 22
        private const val MSG_FAN_STATE = 23
        private const val MSG_LIGHT_STATE = 24
        private const val MSG_SENSOR_STATE = 25
        private const val MSG_SWITCH_STATE = 26
        private const val MSG_TEXT_SENSOR_STATE = 27
        private const val MSG_CLIMATE_STATE = 47
        private const val MSG_NUMBER_STATE = 50
        private const val MSG_SELECT_STATE = 53
        private const val MSG_LOCK_STATE = 59
        private const val MSG_MEDIA_PLAYER_STATE = 64
        private const val MSG_ALARM_STATE = 95

        // Command IDs
        private const val MSG_SWITCH_CMD = 33
        private const val MSG_LIGHT_CMD = 32
        private const val MSG_FAN_CMD = 31
        private const val MSG_CLIMATE_CMD = 48
        private const val MSG_COVER_CMD = 30
    }

    // Entity info from ListEntities: key → (domain, object_id, name, entity_id)
    data class EntityInfo(
        val key: Int,
        val domain: String,
        val objectId: String,
        val name: String
    ) {
        val entityId: String get() = "$domain.$objectId"
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _entityStates = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val entityStates: StateFlow<Map<String, EntityState>> = _entityStates

    private val _events = MutableSharedFlow<EntityState>(extraBufferCapacity = 64)
    val events: SharedFlow<EntityState> = _events

    // key → EntityInfo mapping built during ListEntities
    private val entityInfoMap = mutableMapOf<Int, EntityInfo>()

    private var socket: Socket? = null
    private var noiseHelper: NoiseFrameHelper? = null
    private var output: OutputStream? = null
    private var input: InputStream? = null
    private var readJob: Job? = null
    private var pingJob: Job? = null
    private var shouldReconnect = false
    private var host = ""
    private var port = DEFAULT_PORT
    private var encryptionKey = ByteArray(0)

    fun connect(host: String, encryptionKeyBase64: String) {
        this.host = host.substringBefore(":")
        this.port = if (host.contains(":")) {
            host.substringAfter(":").toIntOrNull() ?: DEFAULT_PORT
        } else DEFAULT_PORT
        this.encryptionKey = Base64.decode(encryptionKeyBase64, Base64.DEFAULT)
        shouldReconnect = true
        doConnect()
    }

    fun disconnect() {
        shouldReconnect = false
        readJob?.cancel()
        pingJob?.cancel()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        noiseHelper = null
        _connectionState.value = ConnectionState.Disconnected
    }

    fun toggleEntity(entityId: String) {
        val info = entityInfoMap.values.find { it.entityId == entityId } ?: return
        val currentState = _entityStates.value[entityId]?.state
        when (info.domain) {
            "switch" -> {
                val newState = currentState != "on"
                sendSwitchCommand(info.key, newState)
            }
            "light" -> {
                val newState = currentState != "on"
                sendLightCommand(info.key, newState)
            }
            "fan" -> {
                val newState = currentState != "on"
                sendFanCommand(info.key, newState)
            }
        }
    }

    fun callService(domain: String, service: String, entityId: String?) {
        if (entityId == null) return
        val info = entityInfoMap.values.find { it.entityId == entityId } ?: return
        when {
            domain == "light" && service == "toggle" -> {
                val isOn = _entityStates.value[entityId]?.state == "on"
                sendLightCommand(info.key, !isOn)
            }
            domain == "switch" && service == "toggle" -> {
                val isOn = _entityStates.value[entityId]?.state == "on"
                sendSwitchCommand(info.key, !isOn)
            }
            domain == "switch" && service == "turn_on" -> sendSwitchCommand(info.key, true)
            domain == "switch" && service == "turn_off" -> sendSwitchCommand(info.key, false)
            domain == "light" && service == "turn_on" -> sendLightCommand(info.key, true)
            domain == "light" && service == "turn_off" -> sendLightCommand(info.key, false)
            domain == "fan" && service == "turn_on" -> sendFanCommand(info.key, true)
            domain == "fan" && service == "turn_off" -> sendFanCommand(info.key, false)
            else -> Log.w(TAG, "Unsupported service: $domain.$service")
        }
    }

    // ── Connection lifecycle ──

    private fun doConnect() {
        scope.launch(Dispatchers.IO) {
            _connectionState.value = ConnectionState.Connecting
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = 0 // blocking reads
                socket = sock
                output = sock.getOutputStream()
                input = sock.getInputStream()

                _connectionState.value = ConnectionState.Authenticating

                // Noise handshake
                val noise = NoiseFrameHelper(encryptionKey)
                if (!noise.performHandshake(input!!, output!!)) {
                    _connectionState.value = ConnectionState.Error("Noise handshake failed")
                    sock.close()
                    scheduleReconnect()
                    return@launch
                }
                noiseHelper = noise

                // Hello
                Log.d(TAG, "Sending HelloRequest...")
                sendMessage(MSG_HELLO_REQ, ProtoCodec.MessageBuilder()
                    .writeString(1, "ESPAway Android")
                    .writeVarInt(2, API_VERSION_MAJOR.toLong())
                    .writeVarInt(3, API_VERSION_MINOR.toLong())
                    .build())

                Log.d(TAG, "Waiting for HelloResponse...")
                val helloResp = readMessage()
                // Read messages until we get HelloResponse (server may send other requests first)
                var helloPayload: ByteArray? = null
                var attempts = 0
                var resp = helloResp
                while (resp != null && attempts < 10) {
                    Log.d(TAG, "Got message: type=${resp.first}, size=${resp.second.size}")
                    if (resp.first == MSG_HELLO_RESP) {
                        helloPayload = resp.second
                        break
                    }
                    attempts++
                    resp = readMessage()
                }
                if (helloPayload == null) {
                    _connectionState.value = ConnectionState.Error("No HelloResponse after $attempts messages")
                    sock.close()
                    scheduleReconnect()
                    return@launch
                }
                val helloReader = ProtoCodec.MessageReader(helloPayload)
                Log.i(TAG, "Connected to ${helloReader.getString(4)} (${helloReader.getString(3)})")

                // Device info
                sendMessage(MSG_DEVICE_INFO_REQ, ByteArray(0))
                val devInfoResp = readMessage()
                if (devInfoResp != null && devInfoResp.first == MSG_DEVICE_INFO_RESP) {
                    val devReader = ProtoCodec.MessageReader(devInfoResp.second)
                    Log.i(TAG, "Device: ${devReader.getString(2)} (${devReader.getString(4)})")
                }

                // List entities
                entityInfoMap.clear()
                sendMessage(MSG_LIST_ENTITIES_REQ, ByteArray(0))
                while (true) {
                    val msg = readMessage() ?: break
                    if (msg.first == MSG_LIST_ENTITIES_DONE) break
                    handleListEntityResponse(msg.first, msg.second)
                }
                Log.i(TAG, "Listed ${entityInfoMap.size} entities")

                // Subscribe to state updates
                sendMessage(MSG_SUBSCRIBE_STATES_REQ, ByteArray(0))

                _connectionState.value = ConnectionState.Connected

                // Start ping keepalive
                pingJob = scope.launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(PING_INTERVAL_MS)
                        try { sendMessage(MSG_PING_REQ, ByteArray(0)) }
                        catch (_: Exception) { break }
                    }
                }

                // Read loop
                readJob = scope.launch(Dispatchers.IO) {
                    readLoop()
                }

            } catch (e: Exception) {
                Log.e(TAG, "Connect failed: ${e.message}")
                _connectionState.value = ConnectionState.Error(e.message ?: "Connection failed")
                scheduleReconnect()
            }
        }
    }

    private suspend fun readLoop() {
        try {
            while (true) {
                val msg = readMessage() ?: break
                handleMessage(msg.first, msg.second)
            }
        } catch (e: Exception) {
            if (shouldReconnect) {
                Log.e(TAG, "Read error: ${e.message}")
            }
        }
        if (shouldReconnect) {
            _connectionState.value = ConnectionState.Error("Disconnected")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        scope.launch {
            delay(5000)
            if (shouldReconnect) doConnect()
        }
    }

    // ── Message I/O ──

    @Synchronized
    private fun sendMessage(msgType: Int, payload: ByteArray) {
        val noise = noiseHelper ?: throw IllegalStateException("Not connected")
        val out = output ?: throw IllegalStateException("No output stream")
        val frame = ProtoCodec.encodeMessageForNoise(msgType, payload)
        noise.sendFrame(out, frame)
    }

    private fun readMessage(): Pair<Int, ByteArray>? {
        val noise = noiseHelper ?: return null
        val inp = input ?: return null
        val frame = noise.readFrame(inp) ?: return null
        return ProtoCodec.decodeMessageFromFrame(frame)
    }

    // ── Entity listing ──

    private fun handleListEntityResponse(msgType: Int, payload: ByteArray) {
        val reader = ProtoCodec.MessageReader(payload)
        val objectId = reader.getString(1)
        val key = reader.getFixed32(2)
        val name = reader.getString(3)

        val domain = when (msgType) {
            MSG_LIST_BINARY_SENSOR -> "binary_sensor"
            MSG_LIST_COVER -> "cover"
            MSG_LIST_FAN -> "fan"
            MSG_LIST_LIGHT -> "light"
            MSG_LIST_SENSOR -> "sensor"
            MSG_LIST_SWITCH -> "switch"
            MSG_LIST_TEXT_SENSOR -> "text_sensor" // not an HA domain, mapped later
            MSG_LIST_CLIMATE -> "climate"
            MSG_LIST_NUMBER -> "number"
            MSG_LIST_SELECT -> "select"
            MSG_LIST_LOCK -> "lock"
            MSG_LIST_MEDIA_PLAYER -> "media_player"
            MSG_LIST_ALARM -> "alarm_control_panel"
            else -> return // skip unknown entity types
        }

        val info = EntityInfo(key, domain, objectId, name)
        entityInfoMap[key] = info
        Log.d(TAG, "Entity: ${info.entityId} (key=$key, name=$name)")
    }

    // ── State handling ──

    private fun handleMessage(msgType: Int, payload: ByteArray) {
        when (msgType) {
            MSG_PING_REQ -> {
                try { sendMessage(MSG_PING_RESP, ByteArray(0)) } catch (_: Exception) {}
            }
            MSG_PING_RESP -> { /* keepalive ack */ }
            MSG_DISCONNECT_REQ -> {
                try { sendMessage(MSG_DISCONNECT_RESP, ByteArray(0)) } catch (_: Exception) {}
                shouldReconnect = false
                disconnect()
            }
            MSG_BINARY_SENSOR_STATE -> handleBinarySensorState(payload)
            MSG_COVER_STATE -> handleCoverState(payload)
            MSG_FAN_STATE -> handleFanState(payload)
            MSG_LIGHT_STATE -> handleLightState(payload)
            MSG_SENSOR_STATE -> handleSensorState(payload)
            MSG_SWITCH_STATE -> handleSwitchState(payload)
            MSG_TEXT_SENSOR_STATE -> handleTextSensorState(payload)
            MSG_CLIMATE_STATE -> handleClimateState(payload)
            MSG_NUMBER_STATE -> handleNumberState(payload)
            MSG_SELECT_STATE -> handleSelectState(payload)
            MSG_LOCK_STATE -> handleLockState(payload)
            MSG_MEDIA_PLAYER_STATE -> handleMediaPlayerState(payload)
            MSG_ALARM_STATE -> handleAlarmState(payload)
            else -> Log.v(TAG, "Unhandled message type: $msgType")
        }
    }

    private fun emitState(key: Int, state: String, attributes: Map<String, Any?> = emptyMap()) {
        val info = entityInfoMap[key] ?: return
        val entityState = EntityState(
            entityId = info.entityId,
            state = state,
            attributes = attributes
        )
        _entityStates.value = _entityStates.value.toMutableMap().apply {
            put(info.entityId, entityState)
        }
        _events.tryEmit(entityState)
    }

    private fun handleBinarySensorState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        if (r.getBool(3)) { emitState(key, "unavailable"); return }
        emitState(key, if (r.getBool(2)) "on" else "off")
    }

    private fun handleSwitchState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        emitState(r.getFixed32(1), if (r.getBool(2)) "on" else "off")
    }

    private fun handleLightState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        val attrs = mutableMapOf<String, Any?>()
        if (r.has(3)) attrs["brightness"] = (r.getFloat(3) * 255).toInt()
        emitState(key, if (r.getBool(2)) "on" else "off", attrs)
    }

    private fun handleSensorState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        if (r.getBool(3)) { emitState(key, "unavailable"); return }
        val value = r.getFloat(2)
        // Format as string, removing trailing zeros
        val formatted = if (value == value.toLong().toFloat()) {
            value.toLong().toString()
        } else {
            "%.2f".format(value).trimEnd('0').trimEnd('.')
        }
        emitState(key, formatted)
    }

    private fun handleTextSensorState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        if (r.getBool(3)) { emitState(key, "unavailable"); return }
        emitState(key, r.getString(2))
    }

    private fun handleFanState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        emitState(r.getFixed32(1), if (r.getBool(2)) "on" else "off")
    }

    private fun handleCoverState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val pos = r.getFloat(3)
        emitState(r.getFixed32(1), if (pos > 0f) "open" else "closed")
    }

    private fun handleClimateState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        val mode = r.getVarInt(2).toInt()
        val modeStr = when (mode) {
            0 -> "off"; 1 -> "heat_cool"; 2 -> "cool"; 3 -> "heat"
            4 -> "fan_only"; 5 -> "dry"; 6 -> "auto"; else -> "unknown"
        }
        val attrs = mutableMapOf<String, Any?>(
            "current_temperature" to r.getFloat(3),
            "temperature" to r.getFloat(4)
        )
        emitState(key, modeStr, attrs)
    }

    private fun handleNumberState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        if (r.getBool(3)) { emitState(key, "unavailable"); return }
        emitState(key, r.getFloat(2).toString())
    }

    private fun handleSelectState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val key = r.getFixed32(1)
        if (r.getBool(3)) { emitState(key, "unavailable"); return }
        emitState(key, r.getString(2))
    }

    private fun handleLockState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val state = when (r.getVarInt(2).toInt()) {
            0 -> "unknown"; 1 -> "locked"; 2 -> "unlocked"; 3 -> "jammed"
            4 -> "locking"; 5 -> "unlocking"; else -> "unknown"
        }
        emitState(r.getFixed32(1), state)
    }

    private fun handleMediaPlayerState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val state = when (r.getVarInt(2).toInt()) {
            0 -> "unknown"; 1 -> "idle"; 2 -> "playing"; 3 -> "paused"
            4 -> "announcing"; 5 -> "off"; 6 -> "on"; else -> "unknown"
        }
        emitState(r.getFixed32(1), state)
    }

    private fun handleAlarmState(payload: ByteArray) {
        val r = ProtoCodec.MessageReader(payload)
        val state = when (r.getVarInt(2).toInt()) {
            0 -> "disarmed"; 1 -> "armed_home"; 2 -> "armed_away"; 3 -> "armed_night"
            4 -> "armed_vacation"; 5 -> "armed_custom_bypass"; 6 -> "pending"
            7 -> "arming"; 8 -> "disarming"; 9 -> "triggered"; else -> "unknown"
        }
        emitState(r.getFixed32(1), state)
    }

    // ── Commands ──

    private fun sendSwitchCommand(key: Int, state: Boolean) {
        val payload = ProtoCodec.MessageBuilder()
            .writeFixed32(1, key)
            .writeBool(2, state)
            .build()
        try { sendMessage(MSG_SWITCH_CMD, payload) }
        catch (e: Exception) { Log.e(TAG, "Switch command failed: ${e.message}") }
    }

    private fun sendLightCommand(key: Int, state: Boolean) {
        val payload = ProtoCodec.MessageBuilder()
            .writeFixed32(1, key)
            .writeBool(2, true) // has_state
            .writeBool(3, state)
            .build()
        try { sendMessage(MSG_LIGHT_CMD, payload) }
        catch (e: Exception) { Log.e(TAG, "Light command failed: ${e.message}") }
    }

    private fun sendFanCommand(key: Int, state: Boolean) {
        val payload = ProtoCodec.MessageBuilder()
            .writeFixed32(1, key)
            .writeBool(2, true) // has_state
            .writeBool(3, state)
            .build()
        try { sendMessage(MSG_FAN_CMD, payload) }
        catch (e: Exception) { Log.e(TAG, "Fan command failed: ${e.message}") }
    }
}
