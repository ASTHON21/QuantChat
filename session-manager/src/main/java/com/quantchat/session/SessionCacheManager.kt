package com.quantchat.session

import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.PromptTemplateFormatter
import com.quantchat.engine.core.SessionId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class KvCacheFingerprintSpec(
    val modelId: String,
    val modelVersion: String? = null,
    val modelFileSizeBytes: Long = 0L,
    val modelSha256Prefix: String? = null,
    val ggufVersion: Int? = null,
    val architecture: String? = null,
    val tokenizerModel: String? = null,
    val vocabSize: Int? = null,
    val chatTemplateSha256: String? = null,
    val contextSize: Int,
    val batchSize: Int = 512,
    val kvFormat: String = DEFAULT_KV_FORMAT,
    val backendType: String = "CPU",
    val systemPromptSha256: String
) {
    fun computeHash(): String {
        val canonical = listOf(
            "v=$CURRENT_MANIFEST_SCHEMA_VERSION",
            "modelId=$modelId",
            "modelVer=${modelVersion.orEmpty()}",
            "fileSize=$modelFileSizeBytes",
            "fileSha=${modelSha256Prefix.orEmpty()}",
            "ggufVer=${ggufVersion ?: -1}",
            "arch=${architecture.orEmpty()}",
            "tokModel=${tokenizerModel.orEmpty()}",
            "vocab=${vocabSize ?: -1}",
            "tmplSha=${chatTemplateSha256.orEmpty()}",
            "nCtx=$contextSize",
            "nBatch=$batchSize",
            "kvFmt=$kvFormat",
            "backend=$backendType",
            "sysSha=$systemPromptSha256"
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun toJsonString(indent: String = "  "): String {
        val entries = buildList {
            add(kvStr("modelId", modelId))
            modelVersion?.takeIf { it.isNotBlank() }?.let { add(kvStr("modelVersion", it)) }
            add(kvNum("modelFileSizeBytes", modelFileSizeBytes))
            modelSha256Prefix?.takeIf { it.isNotBlank() }?.let { add(kvStr("modelSha256Prefix", it)) }
            ggufVersion?.let { add(kvNum("ggufVersion", it)) }
            architecture?.takeIf { it.isNotBlank() }?.let { add(kvStr("architecture", it)) }
            tokenizerModel?.takeIf { it.isNotBlank() }?.let { add(kvStr("tokenizerModel", it)) }
            vocabSize?.let { add(kvNum("vocabSize", it)) }
            chatTemplateSha256?.takeIf { it.isNotBlank() }?.let { add(kvStr("chatTemplateSha256", it)) }
            add(kvNum("contextSize", contextSize))
            add(kvNum("batchSize", batchSize))
            add(kvStr("kvFormat", kvFormat))
            add(kvStr("backendType", backendType))
            add(kvStr("systemPromptSha256", systemPromptSha256))
        }
        return entries.joinToString(",\n$indent", prefix = "{\n$indent", postfix = "\n  }")
    }

    companion object {
        const val CURRENT_MANIFEST_SCHEMA_VERSION = 2
        const val DEFAULT_KV_FORMAT = "F16"

        fun fromMap(map: Map<String, String>): KvCacheFingerprintSpec = KvCacheFingerprintSpec(
            modelId = map["modelId"].orEmpty(),
            modelVersion = map["modelVersion"]?.takeIf { it.isNotBlank() },
            modelFileSizeBytes = map["modelFileSizeBytes"]?.toLongOrNull() ?: 0L,
            modelSha256Prefix = map["modelSha256Prefix"]?.takeIf { it.isNotBlank() },
            ggufVersion = map["ggufVersion"]?.toIntOrNull(),
            architecture = map["architecture"]?.takeIf { it.isNotBlank() },
            tokenizerModel = map["tokenizerModel"]?.takeIf { it.isNotBlank() },
            vocabSize = map["vocabSize"]?.toIntOrNull(),
            chatTemplateSha256 = map["chatTemplateSha256"]?.takeIf { it.isNotBlank() },
            contextSize = map["contextSize"]?.toIntOrNull() ?: 0,
            batchSize = map["batchSize"]?.toIntOrNull() ?: 512,
            kvFormat = map["kvFormat"]?.takeIf { it.isNotBlank() } ?: DEFAULT_KV_FORMAT,
            backendType = map["backendType"]?.takeIf { it.isNotBlank() } ?: "CPU",
            systemPromptSha256 = map["systemPromptSha256"].orEmpty()
        )
    }
}

data class SessionCacheManifest(
    val schemaVersion: Int = KvCacheFingerprintSpec.CURRENT_MANIFEST_SCHEMA_VERSION,
    val threadId: String,
    val sessionId: String,
    val fingerprint: String,
    val spec: KvCacheFingerprintSpec,
    val cachedTokens: Int,
    val turnCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long
) {
    fun toJsonString(): String = buildString {
        append("{\n")
        append("  ").append(kvNum("schemaVersion", schemaVersion)).append(",\n")
        append("  ").append(kvStr("threadId", threadId)).append(",\n")
        append("  ").append(kvStr("sessionId", sessionId)).append(",\n")
        append("  ").append(kvStr("fingerprint", fingerprint)).append(",\n")
        append("  \"spec\": ").append(spec.toJsonString("    ")).append(",\n")
        append("  ").append(kvNum("cachedTokens", cachedTokens)).append(",\n")
        append("  ").append(kvNum("turnCount", turnCount)).append(",\n")
        append("  ").append(kvNum("createdAtMs", createdAtMs)).append(",\n")
        append("  ").append(kvNum("updatedAtMs", updatedAtMs)).append("\n")
        append("}")
    }

    companion object {
        fun fromJson(text: String): SessionCacheManifest? = runCatching {
            val trimmed = text.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return@runCatching null
            val parsed = parseFlatAndNestedObjects(trimmed) ?: return@runCatching null
            val top = parsed.first
            val specMap = parsed.second ?: return@runCatching null
            val threadId = top["threadId"]?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val sessionId = top["sessionId"]?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val fingerprint = top["fingerprint"]?.takeIf { it.isNotBlank() } ?: return@runCatching null
            SessionCacheManifest(
                schemaVersion = top["schemaVersion"]?.toIntOrNull() ?: 0,
                threadId = threadId,
                sessionId = sessionId,
                fingerprint = fingerprint,
                spec = KvCacheFingerprintSpec.fromMap(specMap),
                cachedTokens = top["cachedTokens"]?.toIntOrNull() ?: 0,
                turnCount = top["turnCount"]?.toIntOrNull() ?: 0,
                createdAtMs = top["createdAtMs"]?.toLongOrNull() ?: 0L,
                updatedAtMs = top["updatedAtMs"]?.toLongOrNull() ?: 0L
            )
        }.getOrNull()
    }
}

private fun kvStr(key: String, value: String): String =
    "\"${escapeJson(key)}\": \"${escapeJson(value)}\""

private fun kvNum(key: String, value: Number): String =
    "\"${escapeJson(key)}\": $value"

private fun escapeJson(s: String): String = buildString(s.length) {
    for (ch in s) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}

private fun parseFlatAndNestedObjects(json: String): Pair<Map<String, String>, Map<String, String>?>? {
    val top = mutableMapOf<String, String>()
    var specMap: Map<String, String>? = null
    var idx = 0
    val len = json.length

    fun skipWs() {
        while (idx < len && json[idx].isWhitespace()) idx++
    }

    fun readString(): String? {
        skipWs()
        if (idx >= len || json[idx] != '"') return null
        idx++
        val sb = StringBuilder()
        while (idx < len) {
            val ch = json[idx++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (idx >= len) return null
                    when (val esc = json[idx++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (idx + 4 > len) return null
                            val hex = json.substring(idx, idx + 4)
                            sb.append(hex.toInt(16).toChar())
                            idx += 4
                        }
                        else -> sb.append(esc)
                    }
                }
                else -> sb.append(ch)
            }
        }
        return null
    }

    fun readSimpleObject(): Map<String, String>? {
        skipWs()
        if (idx >= len || json[idx] != '{') return null
        idx++
        val result = mutableMapOf<String, String>()
        skipWs()
        if (idx < len && json[idx] == '}') {
            idx++
            return result
        }
        while (idx < len) {
            val key = readString() ?: return null
            skipWs()
            if (idx >= len || json[idx] != ':') return null
            idx++
            skipWs()
            if (idx >= len) return null
            when (json[idx]) {
                '"' -> {
                    val v = readString() ?: return null
                    result[key] = v
                }
                '{' -> {
                    val nested = readSimpleObject() ?: return null
                    if (key == "spec") {
                        specMap = nested
                    }
                }
                else -> {
                    val start = idx
                    while (idx < len && json[idx] != ',' && json[idx] != '}' && !json[idx].isWhitespace()) {
                        idx++
                    }
                    val token = json.substring(start, idx)
                    if (token.isEmpty()) return null
                    if (token != "null") {
                        result[key] = token
                    }
                }
            }
            skipWs()
            if (idx >= len) return null
            when (json[idx]) {
                ',' -> idx++
                '}' -> {
                    idx++
                    return result
                }
                else -> return null
            }
        }
        return null
    }

    val root = readSimpleObject() ?: return null
    skipWs()
    if (idx != len) return null
    top.putAll(root)
    return top to specMap
}

data class SessionInvalidationEvent(
    val threadId: String,
    val reasonCode: String,
    val humanMessage: String,
    val invalidatedAtMs: Long = System.currentTimeMillis()
)

data class SessionRestoreOutcome(
    val metadata: SessionCacheMetadata?,
    val invalidation: SessionInvalidationEvent?,
    val isHit: Boolean = metadata != null
)

data class ContextBudgetSnapshot(
    val promptTokens: Int,
    val contextLimit: Int,
    val trimmedTurnsCount: Int,
    val keptTurns: List<ChatTurn>,
    val kvCacheHit: Boolean,
    val reservedOutputTokens: Int = 0,
    val remainingOutputTokens: Int = (contextLimit - promptTokens).coerceAtLeast(0),
    val totalHistoryTurns: Int = keptTurns.size + trimmedTurnsCount,
    val usedExactTokenizer: Boolean = true
)

data class SessionCacheMetadata(
    val threadId: String,
    val sessionId: SessionId,
    val fingerprint: String,
    val cachedTokens: Int,
    val cacheFilePath: String,
    val turnCount: Int = 0,
    val kvFormat: String = KvCacheFingerprintSpec.DEFAULT_KV_FORMAT,
    val backendType: String = "CPU",
    val contextSize: Int = 0,
    val updatedAtMs: Long = 0L
)

class SessionCacheManager(private val sessionsDir: File) {

    @Volatile
    var diagnosticController: com.quantchat.diagnostics.DiagnosticController? = null

    @Volatile
    var activeOperationContext: com.quantchat.diagnostics.DiagnosticOperationContext? = null

    init {
        if (!sessionsDir.exists()) {
            sessionsDir.mkdirs()
        }
    }

    fun hashText(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.trim().toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun buildFingerprintSpec(
        modelId: ModelId,
        contextSize: Int,
        systemPrompt: String,
        modelVersion: String? = null,
        modelFileSizeBytes: Long = 0L,
        modelSha256Prefix: String? = null,
        ggufVersion: Int? = null,
        architecture: String? = null,
        tokenizerModel: String? = null,
        vocabSize: Int? = null,
        chatTemplateSha256: String? = null,
        batchSize: Int = 512,
        kvFormat: String = KvCacheFingerprintSpec.DEFAULT_KV_FORMAT,
        backendType: String = "CPU"
    ): KvCacheFingerprintSpec = KvCacheFingerprintSpec(
        modelId = modelId.value,
        modelVersion = modelVersion,
        modelFileSizeBytes = modelFileSizeBytes,
        modelSha256Prefix = modelSha256Prefix,
        ggufVersion = ggufVersion,
        architecture = architecture,
        tokenizerModel = tokenizerModel,
        vocabSize = vocabSize,
        chatTemplateSha256 = chatTemplateSha256,
        contextSize = contextSize,
        batchSize = batchSize,
        kvFormat = kvFormat,
        backendType = backendType,
        systemPromptSha256 = hashText(systemPrompt)
    )

    fun buildFingerprint(
        modelId: ModelId,
        contextSize: Int,
        systemPrompt: String
    ): String = buildFingerprintSpec(
        modelId = modelId,
        contextSize = contextSize,
        systemPrompt = systemPrompt
    ).computeHash()

    fun buildFingerprint(spec: KvCacheFingerprintSpec): String = spec.computeHash()

    suspend fun prepareContextAndBudget(
        backend: InferenceBackend,
        threadId: String,
        fingerprint: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        modelFamilyHint: String,
        contextSize: Int,
        maxOutputTokens: Int,
        throwOnOverflow: Boolean = true
    ): ContextBudgetSnapshot {
        val safeContext = contextSize.coerceAtLeast(1)
        val reservedOutput = maxOutputTokens.coerceAtMost(safeContext / 2).coerceAtLeast(0)
        val maxPromptBudget = (safeContext - reservedOutput).coerceAtLeast(128.coerceAtMost(safeContext))

        var candidateHistory = history
        var trimmed = 0

        var (currentTokens, exactUsed) = countPromptTokens(
            backend = backend,
            systemPrompt = systemPrompt,
            history = candidateHistory,
            userPrompt = userPrompt,
            modelFamilyHint = modelFamilyHint
        )

        if (currentTokens > maxPromptBudget && history.isNotEmpty()) {
            if (history.size <= 16) {
                while (currentTokens > maxPromptBudget && candidateHistory.isNotEmpty()) {
                    candidateHistory = candidateHistory.drop(1)
                    trimmed++
                    val counted = countPromptTokens(
                        backend = backend,
                        systemPrompt = systemPrompt,
                        history = candidateHistory,
                        userPrompt = userPrompt,
                        modelFamilyHint = modelFamilyHint
                    )
                    currentTokens = counted.first
                    exactUsed = exactUsed && counted.second
                }
            } else {
                // Binary search minimum drop count from oldest turns to fit within maxPromptBudget.
                var low = 1
                var high = history.size
                var bestDrop = history.size
                var bestTokens = currentTokens
                while (low <= high) {
                    val mid = (low + high) ushr 1
                    val sub = history.drop(mid)
                    val counted = countPromptTokens(
                        backend = backend,
                        systemPrompt = systemPrompt,
                        history = sub,
                        userPrompt = userPrompt,
                        modelFamilyHint = modelFamilyHint
                    )
                    exactUsed = exactUsed && counted.second
                    if (counted.first <= maxPromptBudget) {
                        bestDrop = mid
                        bestTokens = counted.first
                        high = mid - 1
                    } else {
                        low = mid + 1
                    }
                }
                if (bestDrop == history.size) {
                    val emptyCounted = countPromptTokens(
                        backend = backend,
                        systemPrompt = systemPrompt,
                        history = emptyList(),
                        userPrompt = userPrompt,
                        modelFamilyHint = modelFamilyHint
                    )
                    bestTokens = emptyCounted.first
                    exactUsed = exactUsed && emptyCounted.second
                }
                candidateHistory = history.drop(bestDrop)
                trimmed = bestDrop
                currentTokens = bestTokens
            }
        }

        if (throwOnOverflow && candidateHistory.isEmpty() && currentTokens >= safeContext) {
            throw EngineError.ContextOverflow(
                promptTokens = currentTokens,
                contextLimit = safeContext
            )
        }

        val sessionHit = hasValidSnapshot(threadId, fingerprint)
        return ContextBudgetSnapshot(
            promptTokens = currentTokens,
            contextLimit = safeContext,
            trimmedTurnsCount = trimmed,
            keptTurns = candidateHistory,
            kvCacheHit = sessionHit,
            reservedOutputTokens = reservedOutput,
            remainingOutputTokens = (safeContext - currentTokens).coerceAtLeast(0),
            totalHistoryTurns = history.size,
            usedExactTokenizer = exactUsed
        )
    }

    suspend fun inspectAndRestoreSession(
        backend: InferenceBackend,
        threadId: String,
        spec: KvCacheFingerprintSpec
    ): SessionRestoreOutcome = withContext(Dispatchers.IO) {
        val sessionFile = snapshotFile(threadId)
        val manifestFile = manifestFile(threadId)
        val legacyMeta = metaFile(threadId)
        val ctrl = diagnosticController
        val opCtx = activeOperationContext

        if (!sessionFile.exists()) {
            if (manifestFile.exists() || legacyMeta.exists()) {
                runCatching { manifestFile.delete() }
                runCatching { legacyMeta.delete() }
            }
            ctrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_snapshot_absent",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.DEBUG,
                result = com.quantchat.diagnostics.DiagnosticResult.NOT_TESTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("thread_id" to threadId)
            )
            return@withContext SessionRestoreOutcome(metadata = null, invalidation = null)
        }

        if (!manifestFile.exists()) {
            val hadLegacy = legacyMeta.exists()
            invalidateThread(threadId)
            val reasonCode = if (hadLegacy) "LEGACY_FORMAT" else "MISSING_MANIFEST"
            val event = if (hadLegacy) {
                SessionInvalidationEvent(
                    threadId = threadId,
                    reasonCode = "LEGACY_FORMAT",
                    humanMessage = "Detected legacy KV cache format; deleted old cache and will rebuild."
                )
            } else {
                SessionInvalidationEvent(
                    threadId = threadId,
                    reasonCode = "MISSING_MANIFEST",
                    humanMessage = "KV cache manifest missing; cleared stale cache and will rebuild."
                )
            }
            ctrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_corrupted",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.SESSION_CORRUPTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("thread_id" to threadId, "reason_code" to reasonCode)
            )
            return@withContext SessionRestoreOutcome(metadata = null, invalidation = event)
        }

        val manifestText = runCatching { manifestFile.readText() }.getOrNull()
        val savedManifest = manifestText?.let { SessionCacheManifest.fromJson(it) }
        if (savedManifest == null) {
            invalidateThread(threadId)
            ctrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_corrupted",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.SESSION_CORRUPTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("thread_id" to threadId, "reason_code" to "CORRUPT_MANIFEST")
            )
            return@withContext SessionRestoreOutcome(
                metadata = null,
                invalidation = SessionInvalidationEvent(
                    threadId = threadId,
                    reasonCode = "CORRUPT_MANIFEST",
                    humanMessage = "Corrupted KV cache manifest; deleted stale cache and will rebuild."
                )
            )
        }

        if (savedManifest.schemaVersion != KvCacheFingerprintSpec.CURRENT_MANIFEST_SCHEMA_VERSION) {
            invalidateThread(threadId)
            ctrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_compatibility_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.SESSION_CORRUPTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "thread_id" to threadId,
                    "reason_code" to "SCHEMA_MISMATCH",
                    "saved_schema" to savedManifest.schemaVersion.toString()
                )
            )
            return@withContext SessionRestoreOutcome(
                metadata = null,
                invalidation = SessionInvalidationEvent(
                    threadId = threadId,
                    reasonCode = "SCHEMA_MISMATCH",
                    humanMessage = "KV cache schema updated (v${savedManifest.schemaVersion} -> v${KvCacheFingerprintSpec.CURRENT_MANIFEST_SCHEMA_VERSION}); cleared old cache and will rebuild."
                )
            )
        }

        val targetFingerprint = spec.computeHash()
        val mismatch = findSpecMismatch(savedManifest.spec, spec)
        if (mismatch != null || savedManifest.fingerprint != targetFingerprint) {
            invalidateThread(threadId)
            val reasonCode = mismatch?.first ?: "FINGERPRINT_MISMATCH"
            val reasonMsg = mismatch?.second
                ?: "Session configuration changed; cleared stale KV cache and will rebuild."
            ctrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_compatibility_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.WARNING,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.SESSION_CORRUPTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("thread_id" to threadId, "reason_code" to reasonCode)
            )
            return@withContext SessionRestoreOutcome(
                metadata = null,
                invalidation = SessionInvalidationEvent(
                    threadId = threadId,
                    reasonCode = reasonCode,
                    humanMessage = reasonMsg
                )
            )
        }

        val sessionId = SessionId("${threadId}_$targetFingerprint")
        val loadedCount = runCatching {
            backend.loadSession(sessionId, sessionFile.absolutePath)
        }.getOrNull()

        if (loadedCount == null || loadedCount < 0) {
            invalidateThread(threadId)
            ctrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_restoration_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.SESSION_CORRUPTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("thread_id" to threadId, "reason_code" to "NATIVE_LOAD_FAILED")
            )
            return@withContext SessionRestoreOutcome(
                metadata = null,
                invalidation = SessionInvalidationEvent(
                    threadId = threadId,
                    reasonCode = "NATIVE_LOAD_FAILED",
                    humanMessage = "Native KV snapshot rejected by runtime; cleared stale cache and will rebuild."
                )
            )
        }

        // Verified: manifest schema + spec fingerprint matched AND native runtime confirmed loadedCount >= 0
        ctrl?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
            eventType = "session_restored_verified",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.PASS,
            operationContext = opCtx,
            diagnosticDetails = mapOf(
                "thread_id" to threadId,
                "cached_tokens" to loadedCount.toString(),
                "manifest_tokens" to savedManifest.cachedTokens.toString(),
                "backend_type" to savedManifest.spec.backendType
            )
        )

        val metadata = SessionCacheMetadata(
            threadId = threadId,
            sessionId = sessionId,
            fingerprint = targetFingerprint,
            cachedTokens = loadedCount,
            cacheFilePath = sessionFile.absolutePath,
            turnCount = savedManifest.turnCount,
            kvFormat = savedManifest.spec.kvFormat,
            backendType = savedManifest.spec.backendType,
            contextSize = savedManifest.spec.contextSize,
            updatedAtMs = savedManifest.updatedAtMs
        )
        SessionRestoreOutcome(metadata = metadata, invalidation = null)
    }

    suspend fun tryRestoreSession(
        backend: InferenceBackend,
        threadId: String,
        fingerprint: String
    ): SessionCacheMetadata? = withContext(Dispatchers.IO) {
        val sessionFile = snapshotFile(threadId)
        val manifestFile = manifestFile(threadId)
        val legacyMeta = metaFile(threadId)
        if (!sessionFile.exists()) return@withContext null

        val manifest = if (manifestFile.exists()) {
            runCatching { manifestFile.readText() }.getOrNull()?.let { SessionCacheManifest.fromJson(it) }
        } else {
            null
        }
        val matchesManifest = manifest != null &&
            manifest.schemaVersion == KvCacheFingerprintSpec.CURRENT_MANIFEST_SCHEMA_VERSION &&
            manifest.fingerprint == fingerprint

        if (!matchesManifest) {
            if (legacyMeta.exists()) {
                invalidateThread(threadId)
            }
            return@withContext null
        }

        val sessionId = SessionId("${threadId}_$fingerprint")
        val loadedCount = runCatching {
            backend.loadSession(sessionId, sessionFile.absolutePath)
        }.getOrNull()

        if (loadedCount == null || loadedCount < 0) {
            invalidateThread(threadId)
            return@withContext null
        }

        SessionCacheMetadata(
            threadId = threadId,
            sessionId = sessionId,
            fingerprint = fingerprint,
            cachedTokens = loadedCount,
            cacheFilePath = sessionFile.absolutePath,
            turnCount = manifest.turnCount,
            kvFormat = manifest.spec.kvFormat,
            backendType = manifest.spec.backendType,
            contextSize = manifest.spec.contextSize,
            updatedAtMs = manifest.updatedAtMs
        )
    }

    suspend fun persistSessionWithSpec(
        backend: InferenceBackend,
        threadId: String,
        spec: KvCacheFingerprintSpec,
        maxTokens: Int,
        turnCount: Int = 0
    ): SessionCacheMetadata? = persistInternal(
        backend = backend,
        threadId = threadId,
        spec = spec,
        fingerprintOverride = null,
        maxTokens = maxTokens,
        turnCount = turnCount
    )

    suspend fun persistSession(
        backend: InferenceBackend,
        threadId: String,
        fingerprint: String,
        maxTokens: Int
    ): SessionCacheMetadata? {
        val legacySpec = KvCacheFingerprintSpec(
            modelId = "legacy",
            contextSize = maxTokens,
            systemPromptSha256 = fingerprint
        )
        return persistInternal(
            backend = backend,
            threadId = threadId,
            spec = legacySpec,
            fingerprintOverride = fingerprint,
            maxTokens = maxTokens,
            turnCount = 0
        )
    }

    private suspend fun persistInternal(
        backend: InferenceBackend,
        threadId: String,
        spec: KvCacheFingerprintSpec,
        fingerprintOverride: String?,
        maxTokens: Int,
        turnCount: Int
    ): SessionCacheMetadata? = withContext(Dispatchers.IO) {
        val sessionFile = snapshotFile(threadId)
        val manifestFile = manifestFile(threadId)
        val legacyMeta = metaFile(threadId)
        val fingerprint = fingerprintOverride ?: spec.computeHash()
        val sessionId = SessionId("${threadId}_$fingerprint")

        val result = runCatching {
            backend.saveSession(sessionId, sessionFile.absolutePath, maxTokens)
        }.getOrElse { err ->
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "session_save_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.SESSION_CORRUPTED,
                operationContext = activeOperationContext,
                diagnosticDetails = mapOf(
                    "thread_id" to threadId,
                    "error" to (err.message ?: err::class.simpleName.orEmpty())
                )
            )
            return@withContext null
        }

        val nowMs = System.currentTimeMillis()
        val existingCreated = runCatching {
            if (manifestFile.exists()) {
                SessionCacheManifest.fromJson(manifestFile.readText())?.createdAtMs
            } else null
        }.getOrNull() ?: nowMs

        val manifest = SessionCacheManifest(
            schemaVersion = KvCacheFingerprintSpec.CURRENT_MANIFEST_SCHEMA_VERSION,
            threadId = threadId,
            sessionId = sessionId.value,
            fingerprint = fingerprint,
            spec = spec,
            cachedTokens = result.tokensSaved,
            turnCount = turnCount,
            createdAtMs = existingCreated,
            updatedAtMs = nowMs
        )
        runCatching {
            manifestFile.writeText(manifest.toJsonString())
            if (legacyMeta.exists()) {
                legacyMeta.delete()
            }
        }

        diagnosticController?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
            eventType = "session_save_completed",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.PASS,
            operationContext = activeOperationContext,
            diagnosticDetails = mapOf(
                "thread_id" to threadId,
                "cached_tokens" to result.tokensSaved.toString(),
                "turn_count" to turnCount.toString(),
                "backend_type" to spec.backendType
            )
        )

        SessionCacheMetadata(
            threadId = threadId,
            sessionId = sessionId,
            fingerprint = fingerprint,
            cachedTokens = result.tokensSaved,
            cacheFilePath = result.path,
            turnCount = turnCount,
            kvFormat = spec.kvFormat,
            backendType = spec.backendType,
            contextSize = spec.contextSize,
            updatedAtMs = nowMs
        )
    }

    fun readManifest(threadId: String): SessionCacheManifest? {
        val file = manifestFile(threadId)
        if (!file.exists()) return null
        return runCatching { SessionCacheManifest.fromJson(file.readText()) }.getOrNull()
    }

    fun invalidateThread(threadId: String) {
        runCatching { snapshotFile(threadId).delete() }
        runCatching { manifestFile(threadId).delete() }
        runCatching { metaFile(threadId).delete() }
    }

    fun invalidateAll() {
        sessionsDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun pruneOrphanedCaches(
        validThreadIds: Set<String>?,
        maxAgeMs: Long = 14L * 24L * 3600L * 1000L,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val files = sessionsDir.listFiles() ?: return 0
        val validSafeIds = validThreadIds?.map { it.replace(Regex("[^A-Za-z0-9._-]"), "_") }?.toSet()
        var deleted = 0
        for (file in files) {
            val baseName = when {
                file.name.endsWith(".llama_session") -> file.name.removeSuffix(".llama_session")
                file.name.endsWith(".manifest.json") -> file.name.removeSuffix(".manifest.json")
                file.name.endsWith(".meta") -> file.name.removeSuffix(".meta")
                else -> file.name
            }
            val orphaned = validSafeIds != null && baseName !in validSafeIds
            val expired = maxAgeMs > 0L && (nowMs - file.lastModified()) > maxAgeMs
            if (orphaned || expired) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deleted++
                }
            }
        }
        return deleted
    }

    private fun findSpecMismatch(
        saved: KvCacheFingerprintSpec,
        current: KvCacheFingerprintSpec
    ): Pair<String, String>? {
        if (saved.modelId != current.modelId) {
            return "MODEL_CHANGED" to
                "Active model changed (${saved.modelId} -> ${current.modelId}); cleared stale KV cache and will rebuild."
        }
        if (saved.modelVersion != current.modelVersion ||
            saved.modelFileSizeBytes != current.modelFileSizeBytes ||
            saved.modelSha256Prefix != current.modelSha256Prefix ||
            saved.ggufVersion != current.ggufVersion ||
            saved.architecture != current.architecture
        ) {
            val oldTag = saved.modelVersion ?: saved.modelSha256Prefix?.take(8) ?: "${saved.modelFileSizeBytes}B"
            val newTag = current.modelVersion ?: current.modelSha256Prefix?.take(8) ?: "${current.modelFileSizeBytes}B"
            return "MODEL_VERSION_CHANGED" to
                "Model artifact/version changed ($oldTag -> $newTag); cleared stale KV cache and will rebuild."
        }
        if (saved.tokenizerModel != current.tokenizerModel || saved.vocabSize != current.vocabSize) {
            return "TOKENIZER_CHANGED" to
                "Tokenizer mismatch (${saved.tokenizerModel ?: "default"}/${saved.vocabSize ?: "?"} -> ${current.tokenizerModel ?: "default"}/${current.vocabSize ?: "?"}); cleared stale KV cache and will rebuild."
        }
        if (saved.chatTemplateSha256 != current.chatTemplateSha256) {
            return "CHAT_TEMPLATE_CHANGED" to
                "Chat template changed; cleared stale KV cache and will rebuild."
        }
        if (saved.contextSize != current.contextSize) {
            return "CONTEXT_WINDOW_CHANGED" to
                "Context window changed (${saved.contextSize} -> ${current.contextSize}); cleared stale KV cache and will rebuild."
        }
        if (saved.batchSize != current.batchSize) {
            return "BATCH_SIZE_CHANGED" to
                "Batch size changed (${saved.batchSize} -> ${current.batchSize}); cleared stale KV cache and will rebuild."
        }
        if (saved.kvFormat != current.kvFormat) {
            return "KV_FORMAT_CHANGED" to
                "KV cache format changed (${saved.kvFormat} -> ${current.kvFormat}); cleared stale KV cache and will rebuild."
        }
        if (saved.backendType != current.backendType) {
            return "BACKEND_CHANGED" to
                "Inference backend switched (${saved.backendType} -> ${current.backendType}); cleared stale KV cache and will rebuild."
        }
        if (saved.systemPromptSha256 != current.systemPromptSha256) {
            return "SYSTEM_PROMPT_CHANGED" to
                "System prompt changed; cleared stale KV cache and will rebuild."
        }
        return null
    }

    private fun hasValidSnapshot(threadId: String, fingerprint: String): Boolean {
        val sessionFile = snapshotFile(threadId)
        if (!sessionFile.exists()) return false
        val manifestFile = manifestFile(threadId)
        if (!manifestFile.exists()) return false
        val manifest = runCatching {
            SessionCacheManifest.fromJson(manifestFile.readText())
        }.getOrNull()
        return manifest != null &&
            manifest.schemaVersion == KvCacheFingerprintSpec.CURRENT_MANIFEST_SCHEMA_VERSION &&
            manifest.fingerprint == fingerprint
    }

    private suspend fun countPromptTokens(
        backend: InferenceBackend,
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        modelFamilyHint: String
    ): Pair<Int, Boolean> {
        val turns = PromptTemplateFormatter.buildTurns(systemPrompt, history, userPrompt)
        val formatted = runCatching { backend.formatChat(turns, "") }.getOrNull()
            ?: PromptTemplateFormatter.formatFallback(modelFamilyHint, systemPrompt, history, userPrompt)
        val exactTokens = runCatching { backend.tokenize(formatted).size }.getOrNull()
        return if (exactTokens != null) {
            exactTokens to true
        } else {
            (formatted.length / 4).coerceAtLeast(1) to false
        }
    }

    private fun snapshotFile(threadId: String): File {
        val safeId = threadId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(sessionsDir, "$safeId.llama_session")
    }

    private fun manifestFile(threadId: String): File {
        val safeId = threadId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(sessionsDir, "$safeId.manifest.json")
    }

    private fun metaFile(threadId: String): File {
        val safeId = threadId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(sessionsDir, "$safeId.meta")
    }
}
