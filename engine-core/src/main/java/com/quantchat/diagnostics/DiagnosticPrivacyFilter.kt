package com.quantchat.diagnostics

import java.util.Locale

/**
 * Enforces strict privacy and secret-hygiene rules before diagnostic events, metrics,
 * native logs, or export bundles are persisted or serialized.
 *
 * Never records API keys, passwords, authentication tokens, private chat content,
 * or private user document payloads.
 */
object DiagnosticPrivacyFilter {

    const val REDACTED_SECRET = "[REDACTED]"
    const val REDACTED_PRIVATE_CONTENT = "[REDACTED_PRIVATE_CONTENT]"

    private val sensitiveKeyPattern = Regex(
        "(token|secret|password|passwd|api[_-]?key|auth|bearer|authorization|credential|cookie|private[_-]?key|hf_token)",
        RegexOption.IGNORE_CASE
    )

    private val privateContentKeyPattern = Regex(
        "^(prompt|user_prompt|system_prompt|assistant_reply|reply|chat_text|messages|message_text|message_body|raw_body|request_body|response_body|document_text|file_content|private_text|content)$",
        RegexOption.IGNORE_CASE
    )

    private val bearerRegex = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+")
    private val basicAuthRegex = Regex("(?i)\\bBasic\\s+[A-Za-z0-9+/=]+")
    private val hfTokenRegex = Regex("\\bhf_[A-Za-z0-9]{8,}\\b")
    private val skTokenRegex = Regex("\\bsk-[A-Za-z0-9_-]{8,}\\b")
    private val qcTokenRegex = Regex("\\bqc_[A-Za-z0-9_-]{8,}\\b")
    private val keyValSecretRegex = Regex(
        "(?i)(token|api_key|apikey|password|passwd|secret|authorization)\\s*([=:])\\s*([^\\s,;\\t\\n]+)"
    )

    fun isSensitiveKey(key: String): Boolean =
        sensitiveKeyPattern.containsMatchIn(key.trim())

    fun isPrivateContentKey(key: String): Boolean =
        privateContentKeyPattern.matches(key.trim())

    fun sanitizeText(raw: String, maxLength: Int = 512): String {
        if (raw.isEmpty()) return ""
        var cleaned = buildString(raw.length.coerceAtMost(maxLength)) {
            for (ch in raw) {
                if (length >= maxLength) break
                when (ch) {
                    '\u0000' -> Unit
                    '\r', '\n', '\t' -> append(' ')
                    else -> if (!ch.isISOControl()) append(ch)
                }
            }
        }
        cleaned = bearerRegex.replace(cleaned, "Bearer $REDACTED_SECRET")
        cleaned = basicAuthRegex.replace(cleaned, "Basic $REDACTED_SECRET")
        cleaned = hfTokenRegex.replace(cleaned, REDACTED_SECRET)
        cleaned = skTokenRegex.replace(cleaned, REDACTED_SECRET)
        cleaned = qcTokenRegex.replace(cleaned, REDACTED_SECRET)
        cleaned = keyValSecretRegex.replace(cleaned) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$REDACTED_SECRET"
        }
        return cleaned.trim()
    }

    fun sanitizeMap(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(raw.size)
        for ((k, v) in raw) {
            val cleanKey = sanitizeText(k, maxLength = 96)
            if (cleanKey.isBlank()) continue
            val cleanValue = when {
                isSensitiveKey(cleanKey) -> REDACTED_SECRET
                isPrivateContentKey(cleanKey) -> REDACTED_PRIVATE_CONTENT
                else -> sanitizeText(v, maxLength = 512)
            }
            out[cleanKey] = cleanValue
        }
        return out
    }

    fun sanitizeEvent(event: DiagnosticEvent): DiagnosticEvent {
        val cleanDetails = sanitizeMap(event.diagnosticDetails)
        val cleanAttrs = sanitizeMap(event.deviceState.attributes)
        val cleanEventType = sanitizeText(event.eventType, maxLength = 128)
            .ifBlank { "unknown_event" }
            .lowercase(Locale.US)
        return event.copy(
            eventType = cleanEventType,
            deviceState = event.deviceState.copy(attributes = cleanAttrs),
            diagnosticDetails = cleanDetails
        )
    }
}
