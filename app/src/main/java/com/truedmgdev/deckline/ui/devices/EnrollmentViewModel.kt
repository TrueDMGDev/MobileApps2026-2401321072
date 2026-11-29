package com.truedmgdev.deckline.ui.devices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.data.remote.EnrollmentFailure
import com.truedmgdev.deckline.data.remote.EnrollmentProblem
import com.truedmgdev.deckline.data.remote.EnrollmentRepository
import com.truedmgdev.deckline.data.remote.PairingCode
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.repository.DuplicateAgent
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.ui.label
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class EnrollmentState(
    val reviewing: Boolean = false,
    val duplicate: Device? = null,
    val busy: Boolean = false,
    val message: Int? = null,
    val recoveryClient: String? = null,
    val success: Device? = null
)

@HiltViewModel
class EnrollmentViewModel @Inject constructor(
    private val repository: EnrollmentRepository,
    private val registry: DeviceRegistry
) : ViewModel() {
    // Secret exists only in memory, never in SavedStateHandle, Bundle, logs or generated toString.
    var code: PairingCode? = null
        private set
    private val mutable = MutableStateFlow(EnrollmentState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var confirmed = false
    fun scan(text: String, targetProfile: Device? = null) {
        if (code != null || mutable.value.busy) return
        try {
            code = PairingCodec.parse(text)
            mutable.value = EnrollmentState(reviewing = true, busy = true)
            job = viewModelScope.launch {
                try {
                    val p = requireNotNull(code)
                    val matches = registry.matching(
                        p.agentId,
                        p.fingerprint,
                        includeChangedTrust = true
                    )
                    mutable.value =
                        EnrollmentState(
                            reviewing = true,
                            duplicate =
                                targetProfile ?: matches.firstOrNull()
                        )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    mutable.value =
                        EnrollmentState(
                            message = R.string.connection_credentials
                        )
                }
            }
        } catch (e: EnrollmentFailure) {
            error(e)
        }
    }
    fun enroll(clientName: String, reuseConfirmed: Boolean) {
        val p = code ?: return
        val s = mutable.value
        if (s.busy || confirmed || (s.duplicate != null && !reuseConfirmed)) return
        confirmed = true
        mutable.value = s.copy(busy = true, message = null)
        job = viewModelScope.launch {
            try {
                mutable.value =
                    EnrollmentState(success = repository.enroll(p, clientName, s.duplicate))
                code =
                    null
            } catch (
                e: CancellationException
            ) {
                throw e
            } catch (e: EnrollmentFailure) {
                error(e)
            } catch (e: Exception) {
                mutable.value =
                    EnrollmentState(
                        message = if (e is DuplicateAgent) {
                            R.string.duplicate_device
                        } else {
                            TrustedTransport.failure(
                                e
                            ).kind.label()
                        }
                    )
            }
        }
    }
    private fun error(e: EnrollmentFailure) {
        mutable.value = EnrollmentState(
            message = when (e.problem) {
                EnrollmentProblem.FORMAT -> R.string.enrollment_invalid
                EnrollmentProblem.VERSION -> R.string.enrollment_version
                EnrollmentProblem.EXPIRED -> R.string.enrollment_expired
                EnrollmentProblem.REJECTED -> R.string.enrollment_rejected
                EnrollmentProblem.BUSY -> R.string.enrollment_limited
                EnrollmentProblem.STORAGE -> R.string.enrollment_storage
            },
            recoveryClient = e.clientId
        )
        code = null
    }
    fun reset() {
        job?.cancel()
        code = null
        confirmed = false
        mutable.value = EnrollmentState()
    }
}
