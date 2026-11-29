package com.truedmgdev.deckline.ui.devices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.ui.label
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class DeviceManagementViewModel @Inject constructor(private val registry: DeviceRegistry) :
    ViewModel() {
    private val mutable = MutableStateFlow<Int?>(null)
    val error = mutable.asStateFlow()
    private val working = MutableStateFlow(false)
    val busy = working.asStateFlow()
    fun verify(device: Device, host: String, port: String, label: String, done: () -> Unit) =
        operate(done) { registry.addEndpoint(device, host, port, label) }
    fun mode(device: Device, mode: ConnectionMode) = operate { registry.mode(device, mode) }
    fun removeRelay(device: Device, id: String) = operate { registry.removeRelay(device, id) }
    fun prefer(device: Device, id: String) = operate { registry.prefer(device, id) }
    fun remove(device: Device, id: String) = operate { registry.removeEndpoint(device, id) }
    private fun operate(done: () -> Unit = {}, action: suspend () -> Unit) {
        if (working.value) return
        viewModelScope.launch {
            working.value = true
            mutable.value = null
            try {
                action()
                done()
            } catch (
                e: CancellationException
            ) {
                throw e
            } catch (e: Exception) {
                mutable.value =
                    if (e is IllegalArgumentException) {
                        R.string.endpoint_reason
                    } else {
                        TrustedTransport.failure(
                            e
                        ).kind.label()
                    }
            } finally {
                working.value = false
            }
        }
    }
}
