package com.truedmgdev.deckline.data.repository

import androidx.room.withTransaction
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.local.DeviceEntity
import com.truedmgdev.deckline.data.local.EndpointEntity
import com.truedmgdev.deckline.data.local.RelayEntity
import com.truedmgdev.deckline.data.relay.RelayValidation
import com.truedmgdev.deckline.data.remote.AgentInfo
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.Validation
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Device
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DuplicateAgent(val localId: String) : Exception()

/** Nonsecret device metadata is separate from the encrypted per-client credential. */
@Singleton
class DeviceRegistry @Inject constructor(
    private val db: DecklineDatabase,
    private val secrets: CredentialStore
) {
    private val dao = db.workspaceDao()
    suspend fun matching(
        agentId: String,
        fingerprint: String,
        includeChangedTrust: Boolean = false
    ): List<Device> = withContext(Dispatchers.IO) {
        // Includes valid legacy records whose metadata has not yet been
        // refreshed after upgrade.
        dao.devices().mapNotNull { row ->
            val d = Device(row.id, row.name, row.host, row.port)
            val c = runCatching { secrets.load(d) }.getOrNull()
            if ((
                    row.agentId == agentId &&
                        (includeChangedTrust || row.fingerprint == fingerprint)
                    ) ||
                (
                    c?.agentId == agentId &&
                        (
                            includeChangedTrust || TrustedTransport.fingerprint(
                                c.certificate
                            ) == fingerprint
                            )
                    )
            ) {
                d
            } else {
                null
            }
        }
    }
    suspend fun remember(device: Device, credential: Credentials, info: AgentInfo) =
        withContext(Dispatchers.IO) {
            require(info.id == credential.agentId)
            val fingerprint = TrustedTransport.fingerprint(credential.certificate)
            db.withTransaction {
                val duplicate = dao.matchingAgents(info.id, fingerprint).firstOrNull {
                    it.id !=
                        device.id
                }
                if (duplicate != null) throw DuplicateAgent(duplicate.id)
                val now = System.currentTimeMillis()
                val old = dao.device(device.id)
                val item = (
                    old
                        ?: DeviceEntity(device.id, device.name, device.host, device.port, now, now)
                    )
                    .copy(
                        agentId = info.id,
                        fingerprint = fingerprint,
                        agentName = info.name,
                        hardware = listOf(
                            info.cpuModel,
                            info.gpus.joinToString {
                                it.name
                            }
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        credentialKind = if (credential.clientId ==
                            null
                        ) {
                            "legacy"
                        } else {
                            "individual"
                        },
                        lastConnected = now
                    )
                if (old == null) dao.insertDevice(item) else dao.updateDevice(item)
                if (device.selectedRelay != null) {
                    val relay = device.selectedRelay
                    require(
                        credential.relays.any {
                            RelayValidation.same(
                                relay,
                                it.endpoint
                            )
                        }
                    )
                    dao.saveRelay(
                        RelayEntity(
                            relay.id,
                            device.id,
                            relay.url,
                            relay.route,
                            relay.tlsEndpoint,
                            true,
                            relay.priority
                        )
                    )
                    return@withTransaction
                }
                val all = dao.endpoints(device.id)
                val match = all.find { it.host == device.host && it.port == device.port }
                if (match != null) {
                    dao.saveEndpoint(match.copy(verified = true))
                } else {
                    require(all.size < 8)
                    val endpointId = if (all.isEmpty()) {
                        "${device.id}-primary"
                    } else {
                        UUID.randomUUID().toString()
                    }
                    dao.saveEndpoint(
                        EndpointEntity(
                            endpointId,
                            device.id,
                            device.host,
                            device.port,
                            "Direct",
                            all.size,
                            "direct",
                            true
                        )
                    )
                }
            }
        }
    suspend fun clearPairing(device: Device) = withContext(Dispatchers.IO) {
        secrets.erase(device.id)
        db.withTransaction {
            dao.device(device.id)?.let {
                dao.updateDevice(
                    it.copy(
                        agentId = null,
                        fingerprint = null,
                        agentName = null,
                        hardware = null,
                        credentialKind = null,
                        lastConnected = null
                    )
                )
            }
            dao.endpoints(device.id).forEach { dao.saveEndpoint(it.copy(verified = false)) }
            dao.relays(device.id).forEach { dao.saveRelay(it.copy(verified = false)) }
        }
    }
    suspend fun addEndpoint(device: Device, host: String, port: String, label: String) =
        withContext(Dispatchers.IO) {
            val credential = secrets.load(device) ?: throw RemoteFailure(FailureKind.CREDENTIALS)
            val endpoints = dao.endpoints(device.id)
            require(endpoints.size < 8)
            val candidate = device.copy(host = Validation.host(host), port = Validation.port(port))
            val name = Validation.name(label)
            val url = CredentialStore.endpoint(candidate)
            val cert = TrustedTransport.inspect(candidate)
            if (!java.security.MessageDigest.isEqual(
                    cert.der,
                    credential.certificate
                )
            ) {
                throw RemoteFailure(FailureKind.CERTIFICATE)
            }
            AgentTransport(candidate, credential).use {
                if (it.info().id != credential.agentId) throw RemoteFailure(FailureKind.IDENTITY)
            }
            // The encrypted allow-list is the authority; Room alone cannot
            // authorize credential forwarding.
            secrets.save(
                device,
                Credentials(
                    credential.endpoint,
                    credential.agentId,
                    credential.certificate,
                    credential.token,
                    credential.clientId,
                    (credential.allowedEndpoints + url).distinct(),
                    relays = credential.relays
                )
            )
            dao.saveEndpoint(
                EndpointEntity(
                    UUID.randomUUID().toString(),
                    device.id,
                    candidate.host,
                    candidate.port,
                    name,
                    endpoints.size,
                    "direct",
                    true
                )
            )
        }
    suspend fun mode(device: Device, mode: ConnectionMode) = withContext(Dispatchers.IO) {
        dao.device(device.id)?.let { dao.updateDevice(it.copy(connectionMode = mode.name)) }
        Unit
    }
    suspend fun removeRelay(device: Device, id: String) = withContext(Dispatchers.IO) {
        val c = secrets.load(device) ?: throw RemoteFailure(FailureKind.CREDENTIALS)
        secrets.save(
            device,
            Credentials(
                c.endpoint,
                c.agentId,
                c.certificate,
                c.token,
                c.clientId,
                c.allowedEndpoints,
                relays = c.relays.filterNot {
                    it.endpoint.id ==
                        id
                }
            )
        )
        dao.deleteRelay(id)
    }
    suspend fun prefer(device: Device, endpointId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val all = dao.endpoints(device.id)
            require(all.any { it.id == endpointId && it.verified })
            all.sortedBy {
                if (it.id ==
                    endpointId
                ) {
                    -1
                } else {
                    it.priority
                }
            }.forEachIndexed { index, e ->
                dao.saveEndpoint(e.copy(priority = index))
            }
        }
    }
    suspend fun removeEndpoint(device: Device, endpointId: String) = withContext(Dispatchers.IO) {
        val e = dao.endpoints(device.id).first { it.id == endpointId }
        // Primary is also the legacy AAD binding.
        require(e.host != device.host || e.port != device.port)
        val c = secrets.load(device) ?: throw RemoteFailure(FailureKind.CREDENTIALS)
        val url = CredentialStore.endpoint(device.copy(host = e.host, port = e.port))
        secrets.save(
            device,
            Credentials(
                c.endpoint,
                c.agentId,
                c.certificate,
                c.token,
                c.clientId,
                c.allowedEndpoints - url,
                relays = c.relays
            )
        )
        dao.deleteEndpoint(endpointId)
    }
}
