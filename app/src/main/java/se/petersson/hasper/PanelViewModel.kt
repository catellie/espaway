package se.petersson.hasper

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch

class PanelViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "Hasper-VM"
    }

    private val settings = HasperSettings(application)
    val wsClient = HAWebSocketClient(viewModelScope)

    val connectionState: StateFlow<HAWebSocketClient.ConnectionState> = wsClient.connectionState
    val entityStates: StateFlow<Map<String, HAWebSocketClient.EntityState>> = wsClient.entityStates

    val isConfigured: Boolean
        get() = settings.host.isNotBlank() && settings.token.isNotBlank()

    fun connectIfConfigured() {
        val host = settings.host
        val token = settings.token
        if (host.isNotBlank() && token.isNotBlank()) {
            Log.i(TAG, "Connecting to HA at $host")
            wsClient.connect(host, token)
        }
    }

    fun saveSettingsAndConnect(host: String, token: String) {
        settings.host = host
        settings.token = token
        wsClient.disconnect()
        wsClient.connect(host, token)
    }

    fun toggleEntity(entityId: String) {
        wsClient.toggleEntity(entityId)
    }

    fun callService(domain: String, service: String, entityId: String?, data: Map<String, Any> = emptyMap()) {
        wsClient.callService(domain, service, entityId, data)
    }

    fun getEntityState(entityId: String): HAWebSocketClient.EntityState? {
        return entityStates.value[entityId]
    }

    fun pushAllEntityStates() {
        for ((entityId, entity) in entityStates.value) {
            NativeBridge.updateEntityState(entityId, entity.state)
        }
    }

    fun getSettings(): Pair<String, String> {
        return Pair(settings.host, settings.token)
    }

    override fun onCleared() {
        super.onCleared()
        wsClient.disconnect()
    }
}
