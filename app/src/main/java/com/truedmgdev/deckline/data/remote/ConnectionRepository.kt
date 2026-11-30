package com.truedmgdev.deckline.data.remote

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.truedmgdev.deckline.data.relay.RelayValidation
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.DeviceCredentials
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Device
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ConnectionStatus {
    UNPAIRED,
    DISCONNECTED,
    CONNECTING,
    VERIFYING_TRUST,
    AUTHENTICATING,
    CONNECTED,
    RECONNECTING,
    PERMISSION_DENIED,
    AUTHENTICATION_FAILED,
    CERTIFICATE_MISMATCH,
    INCOMPATIBLE_API,
    UNREACHABLE,
    CREDENTIALS_UNAVAILABLE,
    INVALID_RESPONSE,
    RELAY_DENIED,
    AGENT_OFFLINE,
    RELAY_BUSY,
    RELAY_UNREACHABLE
}
data class ConnectionState(
    val deviceId: String? = null,
    val status: ConnectionStatus = ConnectionStatus.UNPAIRED,
    val info: AgentInfo? = null,
    val sample: Telemetry? = null,
    val history: List<Telemetry> = emptyList(),
    val stale: Boolean = true,
    val transport: String? = null,
    val activeEndpoint: String? = null,
    val connectionPath: String? = null
)
object ConnectionPolicy {
    fun retryDelay(attempt: Int, jitter: Double): Long = (
        (1000L shl attempt.coerceIn(0, 5)).coerceAtMost(30000) *
            jitter.coerceIn(0.8, 1.2)
        ).toLong().coerceAtMost(30000)
    fun terminal(kind: FailureKind): Boolean = kind !in
        setOf(
            FailureKind.UNREACHABLE,
            FailureKind.AGENT_OFFLINE,
            FailureKind.RELAY_BUSY,
            FailureKind.RELAY_UNREACHABLE
        )
    fun stale(receivedAt: Long, now: Long): Boolean = now - receivedAt >= 5000
    fun status(kind: FailureKind): ConnectionStatus = when (kind) {
        FailureKind.RELAY_DENIED -> ConnectionStatus.RELAY_DENIED
        FailureKind.AGENT_OFFLINE -> ConnectionStatus.AGENT_OFFLINE
        FailureKind.RELAY_BUSY -> ConnectionStatus.RELAY_BUSY
        FailureKind.RELAY_UNREACHABLE -> ConnectionStatus.RELAY_UNREACHABLE
        FailureKind.AUTHENTICATION -> ConnectionStatus.AUTHENTICATION_FAILED
        FailureKind.CERTIFICATE, FailureKind.IDENTITY -> ConnectionStatus.CERTIFICATE_MISMATCH
        FailureKind.INCOMPATIBLE_API -> ConnectionStatus.INCOMPATIBLE_API
        FailureKind.PERMISSION -> ConnectionStatus.PERMISSION_DENIED
        FailureKind.CREDENTIALS -> ConnectionStatus.CREDENTIALS_UNAVAILABLE
        FailureKind.MALFORMED -> ConnectionStatus.INVALID_RESPONSE
        else -> ConnectionStatus.UNREACHABLE
    }
}

/** Platform wrapper; the session itself has injected transports and clocks for deterministic tests. */
@Singleton
class ConnectionRepository @Inject constructor(
    @ApplicationContext context: Context,
    credentials: CredentialStore,
    registry: DeviceRegistry
) : ConnectionSession(
    credentials,
    {
        Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
    },
    { device, credential -> AgentTransport(device, credential) },
    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    { System.currentTimeMillis() },
    { SystemClock.elapsedRealtime() },
    Dispatchers.IO,
    { device, credential, info -> registry.remember(device, credential, info) },
    { device -> registry.clearPairing(device) }
)

open class ConnectionSession(
    private val credentials: DeviceCredentials,
    private val permission: () -> Boolean,
    private val transportFactory: (Device, Credentials) -> DeviceTransport,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val elapsed: () -> Long,
    private val worker: kotlinx.coroutines.CoroutineDispatcher,
    private val authenticated: suspend (Device, Credentials, AgentInfo) -> Unit = { _, _, _ -> },
    private val clearPairing: suspend (Device) -> Unit = { credentials.erase(it.id) }
) {
    private val mutable = MutableStateFlow(ConnectionState())
    val state = mutable.asStateFlow()
    private var selected: Device? = null
    private var actionTarget: Device? = null

    @Synchronized fun actionContext(): ActionContext? = actionTarget?.takeIf {
        foreground && desired &&
            mutable.value.status == ConnectionStatus.CONNECTED &&
            !mutable.value.stale
    }
        ?.let {
            ActionContext(
                it,
                generation,
                mutable.value.info?.capabilities.orEmpty().toSet(),
                requireNotNull(selected)
            )
        }
    private var desired = false
    private var foreground = false
    private var session: Job? = null
    private val disconnected = mutableSetOf<String>()
    private var lastNetworkChange = Long.MIN_VALUE
    private var pendingNetwork: Job? = null
    fun canUseRelay(device: Device): Boolean = device.connectionMode != ConnectionMode.DIRECT &&
        device.relays.any { it.verified }

    @Synchronized fun networkChanged() {
        val time = elapsed()
        if (!foreground || !desired) return
        val remaining = if (lastNetworkChange == Long.MIN_VALUE) {
            0
        } else {
            (10000 - (time - lastNetworkChange)).coerceAtLeast(0)
        }
        if (remaining > 0) {
            if (pendingNetwork?.isActive != true) {
                pendingNetwork = scope.launch {
                    delay(remaining)
                    synchronized(this@ConnectionSession) {
                        pendingNetwork = null
                        networkChanged()
                    }
                }
            }
            return
        }
        cancelNetworkReevaluation()
        lastNetworkChange = time
        stop()
        mutable.value =
            mutable.value.copy(
                stale = true,
                sample = null,
                history = emptyList(),
                transport = null,
                activeEndpoint = null,
                connectionPath = null
            )
        start()
    }

    @Volatile private var generation = 0L
    fun permitted(): Boolean = permission()

    @Synchronized fun select(device: Device?) {
        if (selected?.id == device?.id && selected?.host == device?.host &&
            selected?.port == device?.port &&
            selected?.endpoints == device?.endpoints && selected?.relays == device?.relays &&
            selected?.connectionMode == device?.connectionMode
        ) {
            selected = device
            return
        }
        cancelNetworkReevaluation()
        stop()
        selected = device
        desired = false
        mutable.value = ConnectionState(device?.id, ConnectionStatus.DISCONNECTED)
        val current = generation
        scope.launch {
            val paired =
                withContext(worker) {
                    runCatching { device?.let(credentials::load) != null }.getOrDefault(false)
                }
            if (current == generation &&
                !desired
            ) {
                mutable.value =
                    ConnectionState(
                        device?.id,
                        if (paired) ConnectionStatus.DISCONNECTED else ConnectionStatus.UNPAIRED
                    )
                if (paired && device != null && device.id !in disconnected &&
                    (permitted() || canUseRelay(device))
                ) {
                    desired = true
                    start()
                }
            }
        }
    }

    @Synchronized fun foreground(value: Boolean) {
        foreground = value
        if (!value) {
            cancelNetworkReevaluation()
            stop()
            mutable.value =
                mutable.value.copy(
                    status = if (desired) ConnectionStatus.DISCONNECTED else mutable.value.status,
                    stale = true
                )
        } else if (desired) {
            start()
        }
    }

    @Synchronized fun connect(device: Device) {
        disconnected.remove(device.id)
        if (selected != device) select(device)
        desired = true
        start()
    }

    @Synchronized fun disconnect() {
        cancelNetworkReevaluation()
        selected?.let { disconnected.add(it.id) }
        desired = false
        stop()
        mutable.value =
            mutable.value.copy(
                status = ConnectionStatus.DISCONNECTED,
                stale = true,
                transport = null,
                activeEndpoint = null,
                connectionPath = null
            )
    }

    @Synchronized fun permissionDenied() {
        desired = false
        stop()
        mutable.value =
            mutable.value.copy(status = ConnectionStatus.PERMISSION_DENIED, stale = true)
    }

    @Synchronized fun unpair(device: Device) {
        if (selected?.id == device.id) disconnect()
        scope.launch(worker) { clearPairing(device) }
        if (selected?.id == device.id) mutable.value = ConnectionState(device.id)
    }

    @Synchronized private fun haltRetries(current: Long) {
        if (current ==
            generation
        ) {
            desired = false
        }
    }
    private fun cancelNetworkReevaluation() {
        pendingNetwork?.cancel()
        pendingNetwork = null
    }
    private fun stop() {
        actionTarget = null
        generation++
        session?.cancel()
        session = null
    }
    private fun start() {
        if (!foreground || !desired || session?.isActive == true) return
        val device = selected ?: return
        if (!permitted() && !canUseRelay(device)) {
            permissionDenied()
            return
        }
        stop()
        val current = generation
        session = scope.launch(worker) {
            var attempt = 0
            while (true) {
                coroutineContext.ensureActive()
                try {
                    if (!permitted() &&
                        !canUseRelay(device)
                    ) {
                        throw RemoteFailure(FailureKind.PERMISSION)
                    }
                    val credential = credentials.load(device) ?: run {
                        if (current == generation) mutable.value = ConnectionState(device.id)
                        return@launch
                    }
                    update(current) {
                        it.copy(
                            status = if (attempt ==
                                0
                            ) {
                                ConnectionStatus.CONNECTING
                            } else {
                                ConnectionStatus.RECONNECTING
                            },
                            stale = true
                        )
                    }
                    val candidates = TransportPolicy.candidates(device, credential, permitted())
                    var candidateIndex = 0
                    var chosen: Device? = null
                    var opened: DeviceTransport? = null
                    var verifiedInfo: AgentInfo? = null
                    while (candidateIndex < candidates.size) {
                        val candidate = candidates[candidateIndex++]
                        val candidateTransport = transportFactory(candidate, credential)
                        try {
                            val info = candidateTransport.info()
                            if (info.id !=
                                credential.agentId
                            ) {
                                throw RemoteFailure(FailureKind.IDENTITY)
                            }
                            chosen = candidate
                            opened = candidateTransport
                            verifiedInfo = info
                            break
                        } catch (e: Exception) {
                            candidateTransport.close()
                            if (e is CancellationException) throw e
                            val failure = TrustedTransport.failure(e)
                            if (failure.kind !in
                                setOf(
                                    FailureKind.UNREACHABLE,
                                    FailureKind.AGENT_OFFLINE,
                                    FailureKind.RELAY_BUSY,
                                    FailureKind.RELAY_UNREACHABLE
                                ) ||
                                candidateIndex == candidates.size
                            ) {
                                throw failure
                            }
                        }
                    }
                    val active = chosen ?: throw RemoteFailure(FailureKind.CREDENTIALS)
                    (opened ?: throw RemoteFailure(FailureKind.UNREACHABLE)).use { transport ->
                        update(current) { it.copy(status = ConnectionStatus.AUTHENTICATING) }
                        val info = requireNotNull(verifiedInfo)
                        authenticated(active, credential, info)
                        synchronized(this@ConnectionSession) {
                            if (current ==
                                generation
                            ) {
                                actionTarget = active
                            }
                        }
                        update(current) {
                            it.copy(
                                status = ConnectionStatus.CONNECTED,
                                info = info,
                                transport = "WSS",
                                activeEndpoint =
                                    active.selectedRelay?.url ?: CredentialStore.endpoint(active),
                                connectionPath = if (active.selectedRelay ==
                                    null
                                ) {
                                    "LAN"
                                } else {
                                    "Relay"
                                }
                            )
                        }
                        val received = java.util.concurrent.atomic.AtomicLong(
                            elapsed()
                        )
                        val watch = launch {
                            while (true) {
                                delay(1000)
                                if (!permitted() && active.selectedRelay == null) {
                                    transport.close()
                                    update(current) {
                                        it.copy(
                                            status = ConnectionStatus.PERMISSION_DENIED,
                                            stale = true
                                        )
                                    }
                                }
                                if (ConnectionPolicy.stale(
                                        received.get(),
                                        elapsed()
                                    )
                                ) {
                                    update(current) {
                                        it.copy(stale = true)
                                    }
                                }
                            }
                        }
                        fun accept(sample: Telemetry) {
                            val now = now()
                            if (sample.timestamp > now + 30000 ||
                                now - sample.timestamp > 5000
                            ) {
                                update(current) { it.copy(stale = true) }
                                return
                            }
                            received.set(elapsed())
                            attempt = 0
                            update(current) { state ->
                                if (state.sample != null &&
                                    sample.timestamp <= state.sample.timestamp
                                ) {
                                    state
                                } else {
                                    state.copy(
                                        status = ConnectionStatus.CONNECTED,
                                        sample = sample,
                                        history = (
                                            state.history +
                                                sample
                                            ).takeLast(120),
                                        stale = false
                                    )
                                }
                            }
                        }
                        try {
                            if (!transport.stream(::accept)) {
                                update(current) { it.copy(transport = "HTTPS polling") }
                                while (true) {
                                    accept(transport.sample())
                                    delay(1000)
                                }
                            }
                        } finally {
                            watch.cancel()
                        }
                    }
                } catch (
                    cancelled: CancellationException
                ) {
                    throw cancelled
                } catch (error: Exception) {
                    val failure = if (!permitted() && !canUseRelay(device)) {
                        RemoteFailure(
                            FailureKind.PERMISSION
                        )
                    } else {
                        TrustedTransport.failure(error)
                    }
                    update(current) {
                        it.copy(
                            status = ConnectionPolicy.status(failure.kind),
                            stale = true,
                            transport = null,
                            activeEndpoint = null,
                            connectionPath = null
                        )
                    }
                    if (ConnectionPolicy.terminal(failure.kind)) {
                        haltRetries(current)
                        return@launch
                    }
                    delay(ConnectionPolicy.retryDelay(attempt++, Random.nextDouble(0.8, 1.2)))
                }
            }
        }
    }

    @Synchronized private fun update(current: Long, block: (ConnectionState) -> ConnectionState) {
        if (current == generation) mutable.value = block(mutable.value)
    }
    suspend fun inspect(device: Device): InspectedCertificate = withContext(worker) {
        if (!permitted()) throw RemoteFailure(FailureKind.PERMISSION)
        TrustedTransport.inspect(device)
    }
    suspend fun pair(
        device: Device,
        inspected: InspectedCertificate,
        fingerprintVerified: Boolean,
        token: String
    ): AgentInfo = withContext(worker) {
        require(fingerprintVerified)
        if (!permitted()) throw RemoteFailure(FailureKind.PERMISSION)
        if (!token.matches(
                Regex("[A-Za-z0-9_-]{43}")
            )
        ) {
            throw RemoteFailure(FailureKind.AUTHENTICATION)
        }
        val provisional = Credentials(CredentialStore.endpoint(device), "", inspected.der, token)
        transportFactory(device, provisional).use { transport ->
            val info = transport.info()
            val saved = Credentials(provisional.endpoint, info.id, inspected.der, token)
            val previous = runCatching { credentials.load(device) }.getOrNull()
            try {
                credentials.save(device, saved)
                authenticated(device, saved, info)
            } catch (e: Exception) {
                if (previous !=
                    null
                ) {
                    credentials.save(device, previous)
                } else {
                    credentials.erase(device.id)
                }
                throw e
            }
            info
        }
    }
}

/** Transport choice is independent of identity; only verified, encrypted allow-listed direct endpoints participate. */
object EndpointPolicy {
    fun candidates(device: Device, credential: Credentials): List<Device> {
        val configured = device.endpoints.filter {
            it.verified && it.transport == "direct"
        }.sortedBy { it.priority }
            .map { device.copy(host = it.host, port = it.port) }
        val choices = (configured + device).distinctBy { CredentialStore.endpoint(it) }
            .filter { CredentialStore.endpoint(it) in credential.allowedEndpoints }.take(8)
        if (choices.isEmpty()) throw RemoteFailure(FailureKind.CREDENTIALS)
        return choices
    }
}

/** Reachability failures may advance to another candidate; security failures never do. */
object TransportPolicy {
    fun candidates(device: Device, credential: Credentials, lanPermission: Boolean): List<Device> {
        val mode = device.connectionMode
        val relays = device.relays.filter {
            it.verified &&
                credential.relays.any { c ->
                    RelayValidation.same(it, c.endpoint)
                }
        }.sortedBy { it.priority }
        val direct = if (lanPermission &&
            mode != ConnectionMode.RELAY
        ) {
            val all = runCatching {
                EndpointPolicy.candidates(device, credential)
            }.getOrDefault(emptyList())
            if (relays.isEmpty()) {
                all
            } else {
                all.filter { d ->
                    device.endpoints.any {
                        it.verified &&
                            it.host == d.host &&
                            it.port == d.port
                    }
                }.take(2).map { it.copy(fastDirect = true) }
            }
        } else {
            emptyList()
        }
        val remote = if (mode ==
            ConnectionMode.DIRECT
        ) {
            emptyList()
        } else {
            relays.map { e ->
                val logical = okhttp3.HttpUrl.Companion.run { e.tlsEndpoint.toHttpUrl() }
                device.copy(host = logical.host, port = logical.port, selectedRelay = e)
            }
        }
        return (direct + remote).ifEmpty {
            throw RemoteFailure(
                if (!lanPermission &&
                    mode != ConnectionMode.RELAY &&
                    relays.isEmpty()
                ) {
                    FailureKind.PERMISSION
                } else {
                    FailureKind.CREDENTIALS
                }
            )
        }
    }
}
