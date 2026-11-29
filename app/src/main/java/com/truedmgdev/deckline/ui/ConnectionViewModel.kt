package com.truedmgdev.deckline.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.truedmgdev.deckline.data.remote.ConnectionRepository
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.InspectedCertificate
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.domain.model.Device
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PairingState(
    val device: Device? = null,
    val inspecting: Boolean = false,
    val certificate: InspectedCertificate? = null,
    val verified: Boolean = false,
    val busy: Boolean = false,
    val error: FailureKind? = null,
    val success: Boolean = false
)

@HiltViewModel
class ConnectionViewModel @Inject constructor(val repository: ConnectionRepository) : ViewModel() {
    private val mutable = MutableStateFlow(PairingState())
    val pairing = mutable.asStateFlow()
    private var operation: Job? = null
    fun begin(device: Device) {
        operation?.cancel()
        mutable.value = PairingState(device, inspecting = true)
        operation = viewModelScope.launch {
            try {
                mutable.value = PairingState(device, certificate = repository.inspect(device))
            } catch (
                cancelled: CancellationException
            ) {
                throw cancelled
            } catch (error: Exception) {
                mutable.value =
                    PairingState(device, error = TrustedTransport.failure(error).kind)
            }
        }
    }
    fun verified() {
        mutable.value = mutable.value.copy(verified = true)
    }
    fun authenticate(token: String) {
        val state = mutable.value
        val device = state.device ?: return
        val cert = state.certificate ?: return
        if (!state.verified || state.busy) return
        mutable.value = state.copy(busy = true, error = null)
        operation = viewModelScope.launch {
            try {
                repository.pair(device, cert, state.verified, token)
                mutable.value = state.copy(success = true)
                repository.connect(device)
            } catch (
                cancelled: CancellationException
            ) {
                throw cancelled
            } catch (error: Exception) {
                mutable.value =
                    state.copy(error = TrustedTransport.failure(error).kind)
            }
        }
    }
    fun end() {
        operation?.cancel()
        operation = null
        mutable.value = PairingState()
    }
}
