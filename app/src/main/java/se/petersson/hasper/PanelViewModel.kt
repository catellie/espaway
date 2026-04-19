package se.petersson.hasper

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import se.petersson.hasper.esphome.ESPHomeApiClient

class PanelViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "Hasper-VM"
    }

    enum class ConnectionMode { HA_WEBSOCKET, ESPHOME_NATIVE }

    private val settings = HasperSettings(application)
    val wsClient = HAWebSocketClient(viewModelScope)
    val espClient = ESPHomeApiClient(viewModelScope)

    private val _connectionMode = MutableStateFlow(ConnectionMode.HA_WEBSOCKET)
    val connectionMode: StateFlow<ConnectionMode> = _connectionMode

    val connectionState: StateFlow<HAWebSocketClient.ConnectionState> = wsClient.connectionState
    val entityStates: StateFlow<Map<String, HAWebSocketClient.EntityState>> = wsClient.entityStates

    // True once the initial bulk get_states has arrived (HA WebSocket mode only).
    val statesLoaded: StateFlow<Boolean> = wsClient.statesLoaded

    // ESPHome connection state (observed separately when in native mode)
    val espConnectionState: StateFlow<HAWebSocketClient.ConnectionState> = espClient.connectionState
    val espEntityStates: StateFlow<Map<String, HAWebSocketClient.EntityState>> = espClient.entityStates

    /** The active connection state, depending on current mode */
    val activeConnectionState: StateFlow<HAWebSocketClient.ConnectionState>
        get() = if (_connectionMode.value == ConnectionMode.ESPHOME_NATIVE) espConnectionState else connectionState

    /** The active entity states, depending on current mode */
    val activeEntityStates: StateFlow<Map<String, HAWebSocketClient.EntityState>>
        get() = if (_connectionMode.value == ConnectionMode.ESPHOME_NATIVE) espEntityStates else entityStates

    val isConfigured: Boolean
        get() = settings.host.isNotBlank() && settings.token.isNotBlank()

    val isEspConfigured: Boolean
        get() = settings.espHost.isNotBlank() && settings.espEncryptionKey.isNotBlank()

    fun connectIfConfigured() {
        val host = settings.host
        val token = settings.token
        if (host.isNotBlank() && token.isNotBlank()) {
            Log.i(TAG, "Connecting to HA at $host")
            _connectionMode.value = ConnectionMode.HA_WEBSOCKET
            wsClient.connect(host, token)
        }
    }

    fun connectEsp() {
        val host = settings.espHost
        val key = settings.espEncryptionKey
        if (host.isNotBlank() && key.isNotBlank()) {
            Log.i(TAG, "Connecting to ESPHome at $host")
            wsClient.disconnect()
            _connectionMode.value = ConnectionMode.ESPHOME_NATIVE
            espClient.connect(host, key)
        }
    }

    fun connectHA() {
        val host = settings.host
        val token = settings.token
        if (host.isNotBlank() && token.isNotBlank()) {
            espClient.disconnect()
            _connectionMode.value = ConnectionMode.HA_WEBSOCKET
            wsClient.connect(host, token)
        }
    }

    fun saveSettingsAndConnect(host: String, token: String) {
        settings.host = host
        settings.token = token
        wsClient.disconnect()
        _connectionMode.value = ConnectionMode.HA_WEBSOCKET
        wsClient.connect(host, token)
    }

    fun saveEspSettings(espHost: String, espKey: String) {
        settings.espHost = espHost
        settings.espEncryptionKey = espKey
    }

    fun toggleEntity(entityId: String) {
        if (_connectionMode.value == ConnectionMode.ESPHOME_NATIVE) {
            espClient.toggleEntity(entityId)
        } else {
            wsClient.toggleEntity(entityId)
        }
    }

    fun callService(domain: String, service: String, entityId: String?, data: Map<String, Any> = emptyMap()) {
        if (_connectionMode.value == ConnectionMode.ESPHOME_NATIVE) {
            espClient.callService(domain, service, entityId)
        } else {
            wsClient.callService(domain, service, entityId, data)
        }
    }

    fun getEntityState(entityId: String): HAWebSocketClient.EntityState? {
        return activeEntityStates.value[entityId]
    }

    fun pushAllEntityStates() {
        for ((entityId, entity) in activeEntityStates.value) {
            NativeBridge.updateEntityState(entityId, entity.state)
        }
    }

    fun getSettings(): Pair<String, String> {
        return Pair(settings.host, settings.token)
    }

    fun getEspSettings(): Pair<String, String> {
        return Pair(settings.espHost, settings.espEncryptionKey)
    }

    override fun onCleared() {
        super.onCleared()
        wsClient.disconnect()
        espClient.disconnect()
    }
}
