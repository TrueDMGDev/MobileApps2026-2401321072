package com.truedmgdev.deckline.data.relay

import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import okhttp3.HttpUrl.Companion.toHttpUrl

object RelayValidation {
    fun check(e: RelayEndpoint, admission: String) {
        require(PairingCodec.endpoint(e.url) == e.url)
        require(e.id.matches(Regex("[A-Za-z0-9-]{1,64}")))
        require(e.route.matches(Regex("[A-Za-z0-9_-]{22}")))
        require(admission.matches(Regex("[A-Za-z0-9_-]{43}")))
        require(PairingCodec.endpoint(e.tlsEndpoint) == e.tlsEndpoint)
    }
    fun same(a: RelayEndpoint, b: RelayEndpoint): Boolean =
        a.id == b.id && a.url == b.url && a.route == b.route && a.tlsEndpoint == b.tlsEndpoint
    fun socket(
        e: RelayEndpoint,
        c: Credentials,
        outerTls: javax.net.ssl.SSLContext? = null
    ): TunnelSocketFactory {
        val access =
            c.relays.singleOrNull { same(it.endpoint, e) }
                ?: throw RemoteFailure(FailureKind.CREDENTIALS)
        check(e, access.admission)
        val logical = e.tlsEndpoint.toHttpUrl()
        return TunnelSocketFactory(
            java.net.URI(
                e.url.replaceFirst("https:", "wss:") + "relay/v1/routes/${e.route}/client"
            ),
            "Bearer ${access.admission}",
            logical.host,
            logical.port,
            outerTls ?: javax.net.ssl.SSLContext.getDefault()
        )
    }
    fun client(
        e: RelayEndpoint,
        c: Credentials,
        outerTls: javax.net.ssl.SSLContext? = null
    ): okhttp3.OkHttpClient = configure(
        TrustedTransport.client(c.certificate),
        e,
        socket(e, c, outerTls)
    )
    fun configure(
        client: okhttp3.OkHttpClient,
        e: RelayEndpoint,
        factory: TunnelSocketFactory
    ): okhttp3.OkHttpClient {
        val host = e.tlsEndpoint.toHttpUrl().host
        return client.newBuilder().socketFactory(factory).proxy(java.net.Proxy.NO_PROXY)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    require(hostname == host)
                    return listOf(
                        java.net.InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))
                    )
                }
            }).build()
    }
}
