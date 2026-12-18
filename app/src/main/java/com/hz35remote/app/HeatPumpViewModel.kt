package com.hz35remote.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hz35remote.app.data.ComfortCloudClient
import com.hz35remote.app.data.ComfortCloudException
import com.hz35remote.app.data.ComfortCloudSnapshot
import com.hz35remote.app.security.SecureSessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class HeatPumpViewModel(
    private val client: ComfortCloudClient,
) : ViewModel() {
    private val initialSnapshot = client.cachedSnapshot
    private var refreshJob: Job? = null
    private var isProcessingCommands = false
    private var activeCommand: PendingHeatPumpCommand? = null
    private var lastSuccessfulNetworkSyncAt = 0L

    var uiState by mutableStateOf(
        initialSnapshot?.toUiState(
            previousNormalTargetTemperature = 22.0,
            message = "Updating status…",
            syncStatus = SyncStatus.CHECKING,
        ) ?: HeatPumpUiState(
                connectionStatus = if (client.hasStoredSession) {
                    ConnectionStatus.CONNECTING
                } else {
                    ConnectionStatus.SIGNED_OUT
                },
                statusMessage = if (client.hasStoredSession) {
                    "Restoring Comfort Cloud session…"
                } else {
                    "Not connected"
                },
            ),
    )
        private set

    init {
        if (client.hasStoredSession) {
            startRefresh(blockUntilConnected = initialSnapshot == null)
        }
    }

    fun beginAuthorization(): String? = runCatching {
        client.createAuthorizationUrl()
    }.onSuccess {
        uiState = uiState.copy(
            connectionStatus = ConnectionStatus.AUTHENTICATING,
            isBusy = false,
            statusMessage = "Complete sign-in in your browser",
            errorMessage = null,
        )
    }.onFailure(::showFatalError).getOrNull()

    fun completeAuthorization(
        code: String,
        returnedState: String,
    ) {
        uiState = uiState.copy(
            connectionStatus = ConnectionStatus.CONNECTING,
            isBusy = true,
            statusMessage = "Connecting to Comfort Cloud…",
            errorMessage = null,
        )
        viewModelScope.launch {
            runCatching { client.completeAuthorization(code, returnedState) }
                .onSuccess { snapshot -> showNetworkSnapshot(snapshot, "Connected") }
                .onFailure(::showFatalError)
        }
    }

    fun authorizationFailed(message: String) {
        uiState = uiState.copy(
            connectionStatus = ConnectionStatus.ERROR,
            isBusy = false,
            statusMessage = "Sign-in was not completed",
            errorMessage = message,
        )
    }

    fun refresh() {
        startRefresh(blockUntilConnected = !uiState.isConnected)
    }

    fun refreshIfStale(nowEpochMillis: Long = System.currentTimeMillis()) {
        if (!client.hasStoredSession || !shouldRefreshAfter(lastSuccessfulNetworkSyncAt, nowEpochMillis)) {
            return
        }
        startRefresh(blockUntilConnected = !uiState.isConnected)
    }

    private fun startRefresh(blockUntilConnected: Boolean) {
        if (refreshJob?.isActive == true || uiState.isBusy || uiState.pendingAction != null) return
        uiState = uiState.copy(
            isBusy = blockUntilConnected,
            isRefreshing = true,
            statusMessage = if (uiState.isConnected) "Updating status…" else "Restoring Comfort Cloud session…",
            errorMessage = null,
        )
        refreshJob = viewModelScope.launch {
            try {
                val snapshot = client.refreshSnapshot()
                showNetworkSnapshot(snapshot, "Status confirmed")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                showRefreshError(error)
            } finally {
                refreshJob = null
            }
        }
    }

    fun send(action: HeatPumpAction) {
        val current = uiState
        if (!current.isConnected || (current.isBusy && current.pendingCommands.isEmpty())) return
        val displayed = current.withPendingCommands()
        val command = PendingHeatPumpCommand(action, controlParameters(displayed, action))
        if (command.isTemperatureAdjustment &&
            command.parameters["temperatureSet"]?.toDouble() == displayed.targetTemperature
        ) return

        var commands = current.pendingCommands
        val last = commands.lastOrNull()
        if (command.isTemperatureAdjustment && last?.isTemperatureAdjustment == true && last !== activeCommand) {
            commands = commands.dropLast(1)
            val previousTarget = current.copy(pendingCommands = commands).withPendingCommands().targetTemperature
            if (command.parameters["temperatureSet"]?.toDouble() != previousTarget) {
                commands = commands + command
            }
        } else {
            commands = commands + command
        }
        refreshJob?.cancel()
        refreshJob = null
        uiState = current.copy(
            isBusy = commands.isNotEmpty(),
            pendingCommands = commands,
            statusMessage = if (commands.isEmpty()) "No pending commands" else pendingCommandMessage(commands),
            errorMessage = null,
        )
        if (isProcessingCommands) return
        isProcessingCommands = true
        viewModelScope.launch {
            try {
                while (uiState.pendingCommands.isNotEmpty()) {
                    if (uiState.pendingCommands.first().isTemperatureAdjustment) {
                        delay(TEMPERATURE_ADJUSTMENT_DELAY_MILLIS)
                    }
                    val next = uiState.pendingCommands.firstOrNull() ?: break
                    activeCommand = next
                    val snapshot = client.sendControl(next.parameters)
                    val remaining = uiState.pendingCommands.drop(1)
                    showNetworkSnapshot(snapshot, "Command confirmed")
                    uiState = uiState.copy(
                        isBusy = remaining.isNotEmpty(),
                        pendingCommands = remaining,
                        statusMessage = if (remaining.isEmpty()) "Command confirmed" else pendingCommandMessage(remaining),
                    )
                    activeCommand = null
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                uiState = uiState.copy(
                    syncStatus = SyncStatus.OFFLINE,
                    isBusy = false,
                    pendingCommands = emptyList(),
                    statusMessage = "Command not confirmed — remaining commands cleared",
                    errorMessage = error.userMessage(),
                )
            } finally {
                activeCommand = null
                isProcessingCommands = false
            }
        }
    }

    private fun pendingCommandMessage(commands: List<PendingHeatPumpCommand>): String =
        actionDescription(commands.first().action) + if (commands.size > 1) {
            " (${commands.size - 1} queued)"
        } else {
            ""
        }

    fun disconnect() {
        if (uiState.isBusy) return
        refreshJob?.cancel()
        refreshJob = null
        uiState = uiState.copy(isBusy = true, statusMessage = "Disconnecting…")
        viewModelScope.launch {
            client.disconnect()
            uiState = HeatPumpUiState()
        }
    }

    private fun showNetworkSnapshot(snapshot: ComfortCloudSnapshot, message: String) {
        lastSuccessfulNetworkSyncAt = System.currentTimeMillis()
        uiState = snapshot.toUiState(
            previousNormalTargetTemperature = uiState.normalTargetTemperature,
            message = message,
        )
    }

    private fun showFatalError(error: Throwable) {
        uiState = uiState.copy(
            connectionStatus = ConnectionStatus.ERROR,
            isBusy = false,
            isRefreshing = false,
            pendingCommands = emptyList(),
            statusMessage = "Comfort Cloud connection failed",
            errorMessage = error.userMessage(),
        )
    }

    private fun showRefreshError(error: Throwable) {
        if (uiState.connectionStatus != ConnectionStatus.CONNECTED) {
            showFatalError(error)
            return
        }
        uiState = uiState.copy(
            syncStatus = SyncStatus.OFFLINE,
            isBusy = false,
            isRefreshing = false,
            pendingCommands = emptyList(),
            statusMessage = "Offline — showing last confirmed status",
            errorMessage = error.userMessage(),
        )
    }

    private fun Throwable.userMessage(): String = when (this) {
        is ComfortCloudException -> message ?: "Comfort Cloud rejected the request."
        else -> message ?: "An unexpected error occurred."
    }

    companion object {
        private const val TEMPERATURE_ADJUSTMENT_DELAY_MILLIS = 300L

        fun factory(store: SecureSessionStore): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return HeatPumpViewModel(ComfortCloudClient(store)) as T
                }
            }
    }
}

internal fun shouldRefreshAfter(
    lastSuccessfulNetworkSyncAt: Long,
    nowEpochMillis: Long,
): Boolean = lastSuccessfulNetworkSyncAt == 0L ||
    nowEpochMillis - lastSuccessfulNetworkSyncAt >= 30_000L

private fun ComfortCloudSnapshot.toUiState(
    previousNormalTargetTemperature: Double,
    message: String,
    syncStatus: SyncStatus = SyncStatus.ONLINE,
): HeatPumpUiState {
    val normalTargetTemperature = if (targetTemperature >= 16.0) {
        targetTemperature
    } else {
        previousNormalTargetTemperature
    }
    return HeatPumpUiState(
        connectionStatus = ConnectionStatus.CONNECTED,
        syncStatus = syncStatus,
        deviceName = device.name,
        model = device.model,
        isPoweredOn = isPoweredOn,
        mode = mode,
        fanSpeed = fanSpeed,
        verticalAirflowMode = verticalAirflowMode,
        verticalAirflowPosition = verticalAirflowPosition,
        horizontalAirflowMode = horizontalAirflowMode,
        horizontalAirflowPosition = horizontalAirflowPosition,
        roomTemperature = roomTemperature,
        outsideTemperature = outsideTemperature,
        targetTemperature = targetTemperature,
        normalTargetTemperature = normalTargetTemperature,
        isQuietOperation = isQuietOperation,
        isPowerfulOperation = isPowerfulOperation,
        isNanoeXOn = isNanoeXOn,
        isNanoeStandalone = isNanoeStandalone,
        isInsideCleaningOn = isInsideCleaningOn,
        isFireplaceOn = isFireplaceOn,
        isMaintenanceHeating = isMaintenanceHeating,
        isBusy = false,
        statusMessage = message,
        errorMessage = null,
        lastUpdatedEpochMillis = timestampEpochMillis ?: System.currentTimeMillis(),
    )
}
