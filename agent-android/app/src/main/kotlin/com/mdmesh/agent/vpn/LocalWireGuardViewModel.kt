package com.mdmesh.agent.vpn

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mdmesh.core.sync.CheckInWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class LocalWireGuardViewModel @Inject constructor(
    @ApplicationContext private val app: Context,
    private val controller: WireGuardController,
) : ViewModel() {
    private val operation = MutableStateFlow(Operation())
    val state = combine(controller.localProfiles, operation, ::UiState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), UiState(emptyList(), Operation()))

    fun change(id: String, action: LocalWireGuardAction) {
        if (operation.value.action != null) return
        operation.value = Operation(action = action)
        viewModelScope.launch {
            val error = runCatching { controller.setLocalState(id, action) }.exceptionOrNull()
            if (error is CancellationException) throw error
            operation.value = Operation(error = if (error == null) null else (error as? VpnFailure)?.code ?: "vpn_unavailable")
            if (error == null) CheckInWorker.scheduleAfterCurrent(app)
        }
    }

    data class UiState(val profiles: List<LocalWireGuardProfile>, val operation: Operation)

    data class Operation(val action: LocalWireGuardAction? = null, val error: String? = null)
}
