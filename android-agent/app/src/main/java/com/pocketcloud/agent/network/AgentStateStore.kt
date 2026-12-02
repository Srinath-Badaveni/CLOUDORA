package com.pocketcloud.agent.network

import com.pocketcloud.agent.storage.VolumeStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AgentUiState(
    val isPaired: Boolean = false,
    val serverUrl: String = "",
    val deviceId: String = "",
    val deviceName: String = "Redmi 9 Power",
    val connectionState: String = "Disconnected",
    val isServiceRunning: Boolean = false,
    val reconnectAttempt: Int = 0,
    val lastHeartbeat: String = "Never",
    val batteryPercent: Int? = null,
    val batteryTempC: Float? = null,
    val volumes: List<VolumeStatus> = emptyList(),
    val lastError: String? = null,
)

object AgentStateStore {
    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    fun update(transform: (AgentUiState) -> AgentUiState) {
        _state.value = transform(_state.value)
    }
}
