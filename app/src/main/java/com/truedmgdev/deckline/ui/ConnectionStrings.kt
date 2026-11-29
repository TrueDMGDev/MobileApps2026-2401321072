package com.truedmgdev.deckline.ui

import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.data.remote.ConnectionStatus
import com.truedmgdev.deckline.data.remote.FailureKind

fun ConnectionStatus.label(): Int = when (this) {
    ConnectionStatus.RELAY_DENIED -> R.string.relay_denied
    ConnectionStatus.AGENT_OFFLINE -> R.string.relay_offline
    ConnectionStatus.RELAY_BUSY -> R.string.relay_busy
    ConnectionStatus.RELAY_UNREACHABLE -> R.string.relay_unreachable
    ConnectionStatus.UNPAIRED -> R.string.connection_unpaired
    ConnectionStatus.DISCONNECTED -> R.string.connection_disconnected
    ConnectionStatus.CONNECTING -> R.string.connection_connecting
    ConnectionStatus.VERIFYING_TRUST -> R.string.connection_verifying
    ConnectionStatus.AUTHENTICATING -> R.string.connection_authenticating
    ConnectionStatus.CONNECTED -> R.string.connection_connected
    ConnectionStatus.RECONNECTING -> R.string.connection_reconnecting
    ConnectionStatus.PERMISSION_DENIED -> R.string.connection_permission
    ConnectionStatus.AUTHENTICATION_FAILED -> R.string.connection_authentication
    ConnectionStatus.CERTIFICATE_MISMATCH -> R.string.connection_certificate
    ConnectionStatus.INCOMPATIBLE_API -> R.string.connection_api
    ConnectionStatus.CREDENTIALS_UNAVAILABLE -> R.string.connection_credentials
    ConnectionStatus.INVALID_RESPONSE -> R.string.connection_malformed
    ConnectionStatus.UNREACHABLE -> R.string.connection_unreachable
}
fun FailureKind.label(): Int = when (this) {
    FailureKind.RELAY_DENIED -> R.string.relay_denied
    FailureKind.AGENT_OFFLINE -> R.string.relay_offline
    FailureKind.RELAY_BUSY -> R.string.relay_busy
    FailureKind.RELAY_UNREACHABLE -> R.string.relay_unreachable
    FailureKind.AUTHENTICATION -> R.string.connection_authentication
    FailureKind.CERTIFICATE, FailureKind.IDENTITY -> R.string.connection_certificate
    FailureKind.INCOMPATIBLE_API -> R.string.connection_api
    FailureKind.PERMISSION -> R.string.connection_permission
    FailureKind.CREDENTIALS -> R.string.connection_credentials
    FailureKind.MALFORMED -> R.string.connection_malformed
    FailureKind.UNREACHABLE -> R.string.connection_unreachable
}
