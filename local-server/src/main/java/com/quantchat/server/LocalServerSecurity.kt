package com.quantchat.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

enum class LocalServerHostMode(
    val bindHost: String,
    val label: String
) {
    LOOPBACK_ONLY("127.0.0.1", "Loopback only (127.0.0.1)"),
    LAN_OPT_IN("0.0.0.0", "Opt-in LAN (0.0.0.0)")
}

data class LocalServerConfig(
    val hostMode: LocalServerHostMode = LocalServerHostMode.LOOPBACK_ONLY,
    val port: Int = LocalHttpServer.DEFAULT_PORT,
    val requireTokenOnLoopback: Boolean = false,
    val bearerToken: String = "",
    val idleTimeoutMinutes: Int = DEFAULT_IDLE_TIMEOUT_MINUTES,
    val advertisedLanIp: String? = null
) {
    fun requiresAuth(): Boolean =
        hostMode == LocalServerHostMode.LAN_OPT_IN || requireTokenOnLoopback

    fun isValidPort(): Boolean =
        port == 0 || port in MIN_PORT..MAX_PORT

    fun effectiveHostForDisplay(): String =
        if (hostMode == LocalServerHostMode.LAN_OPT_IN) {
            advertisedLanIp?.takeIf { it.isNotBlank() } ?: hostMode.bindHost
        } else {
            hostMode.bindHost
        }

    companion object {
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val DEFAULT_IDLE_TIMEOUT_MINUTES = 15
    }
}

enum class RequestAuthOutcome(val label: String) {
    ALLOWED_NO_AUTH("OPEN"),
    ALLOWED_TOKEN("TOKEN OK"),
    REJECTED_MISSING_TOKEN("401 NO TOKEN"),
    REJECTED_INVALID_TOKEN("401 BAD TOKEN")
}

data class AccessLogEntry(
    val id: Long,
    val timestampMs: Long,
    val clientIp: String,
    val method: String,
    val path: String,
    val statusCode: Int,
    val durationMs: Long,
    val authOutcome: RequestAuthOutcome
)

data class LanNetworkPreflight(
    val lanAvailable: Boolean,
    val lanIpAddress: String? = null,
    val reason: String? = null
)

object LocalServerTokenGenerator {
    private val secureRandom = SecureRandom()
    private const val TOKEN_PREFIX = "qc_"
    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    fun generateToken(length: Int = 32): String {
        val sb = StringBuilder(TOKEN_PREFIX.length + length)
        sb.append(TOKEN_PREFIX)
        repeat(length) {
            sb.append(ALPHABET[secureRandom.nextInt(ALPHABET.length)])
        }
        return sb.toString()
    }

    fun extractBearerToken(authorizationHeader: String?): String? {
        if (authorizationHeader.isNullOrBlank()) return null
        val trimmed = authorizationHeader.trim()
        if (!trimmed.regionMatches(0, "Bearer", 0, 6, ignoreCase = true)) return null
        if (trimmed.length <= 6 || !trimmed[6].isWhitespace()) return null
        return trimmed.substring(6).trim().takeIf { it.isNotEmpty() }
    }

    fun verifyBearerToken(authorizationHeader: String?, expectedToken: String): RequestAuthOutcome {
        val presented = extractBearerToken(authorizationHeader)
            ?: return RequestAuthOutcome.REJECTED_MISSING_TOKEN
        val expectedBytes = expectedToken.toByteArray(StandardCharsets.UTF_8)
        val actualBytes = presented.toByteArray(StandardCharsets.UTF_8)
        return if (expectedBytes.isNotEmpty() && MessageDigest.isEqual(expectedBytes, actualBytes)) {
            RequestAuthOutcome.ALLOWED_TOKEN
        } else {
            RequestAuthOutcome.REJECTED_INVALID_TOKEN
        }
    }

    fun maskedPreview(token: String): String {
        if (token.isBlank()) return "Not generated"
        if (token.length <= 8) return "••••••••"
        return "${token.take(5)}••••••••${token.takeLast(4)}"
    }
}

class LocalAccessLogBuffer(private val maxEntries: Int = 50) {
    private val lock = Any()
    private val entries = ArrayDeque<AccessLogEntry>(maxEntries)
    private var nextId = 1L

    private val _logs = MutableStateFlow<List<AccessLogEntry>>(emptyList())
    val logs: StateFlow<List<AccessLogEntry>> = _logs.asStateFlow()

    fun record(
        timestampMs: Long,
        clientIp: String,
        method: String,
        path: String,
        statusCode: Int,
        durationMs: Long,
        authOutcome: RequestAuthOutcome
    ) {
        val sanitizedPath = path.substringBefore('?').ifBlank { "/" }
        val sanitizedMethod = method.uppercase().take(12)
        val sanitizedIp = clientIp.trim().ifBlank { "unknown" }
        synchronized(lock) {
            if (entries.size >= maxEntries) {
                entries.removeLast()
            }
            entries.addFirst(
                AccessLogEntry(
                    id = nextId++,
                    timestampMs = timestampMs,
                    clientIp = sanitizedIp,
                    method = sanitizedMethod,
                    path = sanitizedPath,
                    statusCode = statusCode,
                    durationMs = durationMs.coerceAtLeast(0L),
                    authOutcome = authOutcome
                )
            )
            _logs.value = entries.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            _logs.value = emptyList()
        }
    }
}
