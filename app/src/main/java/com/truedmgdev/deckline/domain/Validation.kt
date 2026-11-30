package com.truedmgdev.deckline.domain

import com.truedmgdev.deckline.domain.model.WidgetConfig
import java.net.IDN

enum class InputField { NAME, HOST, PORT, TITLE, REFERENCE, SIZE }
enum class InputReason {
    REQUIRED,
    TOO_LONG,
    INVALID_HOST,
    INVALID_PORT,
    INVALID_REFERENCE,
    UNSUPPORTED
}
class InputException(val field: InputField, val reason: InputReason) : IllegalArgumentException()

object Validation {
    fun name(value: String, field: InputField = InputField.NAME): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) throw InputException(field, InputReason.REQUIRED)
        if (trimmed.length > 80 ||
            trimmed.any { it.isISOControl() }
        ) {
            throw InputException(field, InputReason.TOO_LONG)
        }
        return trimmed
    }

    fun port(value: String): Int = value.toIntOrNull()?.takeIf { it in 1..65535 }
        ?: throw InputException(InputField.PORT, InputReason.INVALID_PORT)

    /** Syntax validation only. This does not resolve a hostname or attempt a network connection. */
    fun host(value: String): String {
        val host = value.trim().removeSurrounding("[", "]")
        val valid = when {
            host.contains(':') -> ipv6(host)

            host.all { it.isDigit() || it == '.' } -> ipv4(host)

            else -> runCatching {
                val ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).removeSuffix(".")
                ascii.length in 1..253 && ascii.split('.').all { label ->
                    label.length in 1..63 && label.first().isLetterOrDigit() &&
                        label.last().isLetterOrDigit() &&
                        label.all { it.isLetterOrDigit() || it == '-' }
                }
            }.getOrDefault(false)
        }
        if (!valid) throw InputException(InputField.HOST, InputReason.INVALID_HOST)
        return host
    }

    private fun ipv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 &&
            parts.all {
                it.isNotEmpty() && it.length <= 3 && it.all { char -> char in '0'..'9' } &&
                    it.toInt() in 0..255 &&
                    (it.length == 1 || !it.startsWith('0'))
            }
    }

    private fun ipv6(value: String): Boolean {
        val parts = value.split('%')
        if (parts.size > 2 ||
            (parts.size == 2 && !parts[1].matches(Regex("[A-Za-z0-9_.-]{1,32}")))
        ) {
            return false
        }
        val address = parts[0]
        if (address.count { it == ':' } < 2 || address.contains(":::")) return false
        val halves = address.split("::")
        if (halves.size > 2) return false
        var count = 0
        for (group in address.split(':')) {
            if (group.isEmpty()) continue
            if (group.contains('.')) {
                if (!address.endsWith(group) || !ipv4(group)) return false
                count += 2
            } else {
                if (group.length > 4 || group.any { it.digitToIntOrNull(16) == null }) return false
                count++
            }
        }
        return if (halves.size ==
            2
        ) {
            count < 8
        } else {
            count == 8 && !address.startsWith(':') && !address.endsWith(':')
        }
    }

    fun config(config: WidgetConfig) {
        when (config) {
            is WidgetConfig.Action -> reference(config.actionId, false)

            is WidgetConfig.Metric -> config.gpuId?.let { reference(it, false) }

            is WidgetConfig.Media -> {
                config.playerId?.let { reference(it, false) }
                config.targetId?.let { reference(it, false) }
            }

            WidgetConfig.Unsupported -> throw InputException(
                InputField.REFERENCE,
                InputReason.UNSUPPORTED
            )
        }
    }

    private fun reference(value: String, optional: Boolean) {
        if (value.isEmpty() &&
            !optional
        ) {
            throw InputException(InputField.REFERENCE, InputReason.REQUIRED)
        }
        if (value.length > 128 || value.any { it.isISOControl() || it.isWhitespace() } ||
            value.contains('/') ||
            value.contains('\\')
        ) {
            throw InputException(InputField.REFERENCE, InputReason.INVALID_REFERENCE)
        }
    }

    fun span(span: Int) {
        if (span !in 1..2) throw InputException(InputField.SIZE, InputReason.UNSUPPORTED)
    }
}
