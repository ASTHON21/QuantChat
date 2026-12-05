package com.quantchat.server

import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.EmbeddingResult
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.server.LocalOpenAiPayloads.applyStopSequences
import com.quantchat.server.LocalOpenAiPayloads.buildBufferedCompletionJson
import com.quantchat.server.LocalOpenAiPayloads.buildChatSseChunk
import com.quantchat.server.LocalOpenAiPayloads.buildTextSseChunk
import com.quantchat.server.LocalOpenAiPayloads.capabilitiesToJson
import com.quantchat.server.LocalOpenAiPayloads.errorJson
import com.quantchat.server.LocalOpenAiPayloads.fallbackRuntimeStatus
import com.quantchat.server.LocalOpenAiPayloads.parseEmbeddingInputs
import com.quantchat.server.LocalOpenAiPayloads.parsePromptText
import com.quantchat.server.LocalOpenAiPayloads.parseSamplingOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.sqrt

class LocalOpenAiRouter(
    private val backend: InferenceBackend,
    private val capabilitiesProvider: () -> RuntimeCapabilities = { backend.runtimeCapabilities },
    private val activeModelRoleProvider: () -> ModelCapabilityRole = {
        val ready = backend.lifecycleState.value as? EngineLifecycleState.Ready
        ready?.modelDetails?.modelRole?.takeIf { it != ModelCapabilityRole.UNKNOWN }
            ?: ready?.config?.modelRole
            ?: ModelCapabilityRole.UNKNOWN
    },
    private val embedProvider: (suspend (String) -> EmbeddingResult)? = null,
    private val runtimeStatusProvider: (() -> RuntimeStatusReport)? = null,
    private val unloadProvider: (suspend () -> RuntimeUnloadOutcome)? = null,
    private val externalBusyProvider: () -> Boolean = { false }
) {
    private val executionMutex = Mutex()
    private val createdAtMs = System.currentTimeMillis()

    @Volatile
    var diagnosticController: com.quantchat.diagnostics.DiagnosticController? = null

    suspend fun routeRequest(
        method: String,
        path: String,
        body: String
    ): HttpRouteResult {
        val stripped = path.substringBefore('?')
        val normalizedPath = if (stripped.length > 1) stripped.trimEnd('/') else stripped
        return when {
            method.equals("GET", ignoreCase = true) && normalizedPath == "/health" ->
                handleHealth()

            method.equals("GET", ignoreCase = true) && normalizedPath == "/v1/models" ->
                handleModels()

            method.equals("GET", ignoreCase = true) &&
                (normalizedPath == "/v1/runtime" || normalizedPath == "/v1/capabilities") ->
                handleRuntimeCapabilities()

            method.equals("GET", ignoreCase = true) && normalizedPath == "/v1/runtime/status" ->
                handleRuntimeStatus()

            method.equals("POST", ignoreCase = true) && normalizedPath == "/v1/runtime/unload" ->
                handleRuntimeUnload()

            method.equals("POST", ignoreCase = true) && normalizedPath == "/v1/chat/completions" ->
                handleChatCompletion(body)

            method.equals("POST", ignoreCase = true) && normalizedPath == "/v1/completions" ->
                handleTextCompletion(body)

            method.equals("POST", ignoreCase = true) && normalizedPath == "/v1/embeddings" ->
                handleEmbeddings(body)

            else -> HttpRouteResult(
                statusCode = 404,
                statusText = "Not Found",
                body = errorJson("Unknown endpoint $method $normalizedPath", "invalid_request_error")
            )
        }
    }

    suspend fun handleHttpRequest(
        method: String,
        path: String,
        body: String
    ): HttpRouteResult {
        val result = routeRequest(method, path, body)
        val streamFn = result.sseStream ?: return result
        val buffer = StringBuilder()
        val collectorWriter = object : SseEventWriter {
            override suspend fun sendData(jsonPayload: String): Boolean {
                buffer.append("data: ").append(jsonPayload).append("\n\n")
                return true
            }

            override suspend fun sendDone(): Boolean {
                buffer.append("data: [DONE]\n\n")
                return true
            }
        }
        streamFn(collectorWriter)
        return result.copy(body = buffer.toString(), sseStream = null)
    }

    private fun handleHealth(): HttpRouteResult {
        val state = backend.lifecycleState.value
        val ready = state as? EngineLifecycleState.Ready
        val busy = isBusyState(state) || executionMutex.isLocked || externalBusyProvider()
        val payload = JSONObject().apply {
            put("status", "ok")
            put("uptime_ms", (System.currentTimeMillis() - createdAtMs).coerceAtLeast(0L))
            put("model_loaded", ready != null)
            put("busy", busy)
            put("engine", backend.versionInfo.engineName)
            put("backend_id", backend.versionInfo.backendId)
        }
        return HttpRouteResult(200, "OK", body = payload.toString())
    }

    private fun handleModels(): HttpRouteResult {
        val data = JSONArray()
        val ready = backend.lifecycleState.value as? EngineLifecycleState.Ready
        val caps = capabilitiesProvider()
        val role = activeModelRoleProvider()
        if (ready != null) {
            data.put(
                JSONObject().apply {
                    put("id", ready.config.displayName)
                    put("object", "model")
                    put("owned_by", "quantchat-local")
                    put("context_length", ready.config.contextSize)
                    put("model_role", role.name)
                    put("model_role_label", role.label)
                    put("capabilities", capabilitiesToJson(caps))
                }
            )
        }
        val payload = JSONObject().apply {
            put("object", "list")
            put("data", data)
        }
        return HttpRouteResult(200, "OK", body = payload.toString())
    }

    private fun handleRuntimeCapabilities(): HttpRouteResult {
        val state = backend.lifecycleState.value
        val ready = state as? EngineLifecycleState.Ready
        val caps = capabilitiesProvider()
        val role = activeModelRoleProvider()
        val busy = isBusyState(state) || executionMutex.isLocked || externalBusyProvider()
        val payload = JSONObject().apply {
            put("object", "runtime.capabilities")
            put("model_loaded", ready != null)
            put("active_model_id", ready?.modelId?.value ?: JSONObject.NULL)
            put("active_model_name", ready?.config?.displayName ?: JSONObject.NULL)
            put("active_model_role", role.name)
            put("active_model_role_label", role.label)
            put("busy", busy)
            put("capabilities", capabilitiesToJson(caps))
            put("endpoints", JSONObject().apply {
                put("/health", true)
                put("/v1/models", true)
                put("/v1/runtime", true)
                put("/v1/runtime/status", true)
                put("/v1/runtime/unload", ready != null && !busy)
                put("/v1/capabilities", true)
                put("/v1/chat/completions", ready != null && caps.chat && !busy)
                put("/v1/completions", ready != null && caps.chat && !busy)
                put("/v1/embeddings", ready != null && caps.embeddings && !busy)
            })
        }
        return HttpRouteResult(200, "OK", body = payload.toString())
    }

    private fun handleRuntimeStatus(): HttpRouteResult {
        val report = runtimeStatusProvider?.invoke()
            ?: fallbackRuntimeStatus(backend, activeModelRoleProvider())
        val payload = JSONObject().apply {
            put("object", "runtime.status")
            put("model_loaded", report.modelLoaded)
            put("active_model_id", report.activeModelId ?: JSONObject.NULL)
            put("active_model_name", report.activeModelName ?: JSONObject.NULL)
            put("active_model_role", report.activeModelRole)
            put("load_state", report.loadState)
            put("backend", report.activeBackend)
            put("cpu_threads", report.cpuThreads)
            put("gpu_offload_layers", report.gpuOffloadLayers)
            put("total_model_layers", report.totalModelLayers)
            put("memory_used_mb", report.memoryUsedMb)
            put("memory_available_mb", report.memoryAvailableMb)
            put("memory_total_mb", report.memoryTotalMb)
            put("thermal_severity", report.thermalSeverity)
            put("thermal_status_code", report.thermalStatusCode)
            put("active_task", report.activeTask)
        }
        return HttpRouteResult(200, "OK", body = payload.toString())
    }

    private suspend fun handleRuntimeUnload(): HttpRouteResult {
        if (executionMutex.isLocked || isBusyState(backend.lifecycleState.value) || externalBusyProvider()) {
            return HttpRouteResult(
                statusCode = 503,
                statusText = "Service Unavailable",
                body = errorJson(
                    "Cannot unload model while inference, calibration, or benchmarking is active.",
                    "engine_busy"
                )
            )
        }
        return executionMutex.withLock {
            if (isBusyState(backend.lifecycleState.value) || externalBusyProvider()) {
                return@withLock HttpRouteResult(
                    statusCode = 503,
                    statusText = "Service Unavailable",
                    body = errorJson("Local engine became busy; retry unload after active task completes.", "engine_busy")
                )
            }
            if (unloadProvider != null) {
                when (val outcome = unloadProvider.invoke()) {
                    is RuntimeUnloadOutcome.Unloaded -> buildUnloadJson(true, "unloaded", outcome.previousModelId)
                    RuntimeUnloadOutcome.NoModelLoaded -> buildUnloadJson(false, "already_unloaded", null)
                    is RuntimeUnloadOutcome.Busy -> HttpRouteResult(503, "Service Unavailable", body = errorJson(outcome.reason, "engine_busy"))
                }
            } else {
                val ready = backend.lifecycleState.value as? EngineLifecycleState.Ready
                if (ready == null) {
                    buildUnloadJson(false, "already_unloaded", null)
                } else {
                    backend.unload()
                    buildUnloadJson(true, "unloaded", ready.modelId.value)
                }
            }
        }
    }

    private fun buildUnloadJson(unloaded: Boolean, status: String, prevId: String?): HttpRouteResult =
        HttpRouteResult(
            statusCode = 200,
            statusText = "OK",
            body = JSONObject().apply {
                put("object", "runtime.unload")
                put("unloaded", unloaded)
                put("status", status)
                put("previous_model_id", prevId ?: JSONObject.NULL)
            }.toString()
        )

    private suspend fun handleChatCompletion(body: String): HttpRouteResult {
        checkReadyOrBusyError()?.let { return it }
        val preCaps = capabilitiesProvider()
        if (!preCaps.chat) {
            return HttpRouteResult(
                statusCode = 400,
                statusText = "Bad Request",
                body = errorJson(
                    "Active model (${activeModelRoleProvider().label}) does not support chat completions.",
                    "unsupported_capability"
                )
            )
        }

        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return HttpRouteResult(400, "Bad Request", body = errorJson("Invalid JSON request body.", "invalid_request_error"))
        val messagesJson = json.optJSONArray("messages")
            ?: return HttpRouteResult(400, "Bad Request", body = errorJson("Missing required 'messages' array.", "invalid_request_error"))

        var systemPrompt = ""
        val turns = mutableListOf<ChatTurn>()
        for (i in 0 until messagesJson.length()) {
            val item = messagesJson.optJSONObject(i) ?: continue
            val role = item.optString("role", "user")
            val content = item.optString("content", "")
            if (role == "system") {
                systemPrompt = if (systemPrompt.isBlank()) content else "$systemPrompt\n$content"
            } else if (content.isNotBlank()) {
                turns += ChatTurn(role = role, content = content)
            }
        }

        val lastUserIdx = turns.indexOfLast { it.role == "user" }
        val userPrompt = if (lastUserIdx >= 0) turns[lastUserIdx].content else ""
        val history = if (lastUserIdx > 0) turns.subList(0, lastUserIdx) else emptyList()
        if (turns.isEmpty() && systemPrompt.isBlank()) {
            return HttpRouteResult(
                statusCode = 400,
                statusText = "Bad Request",
                body = errorJson("At least one non-empty message is required.", "invalid_request_error")
            )
        }

        val sampling = parseSamplingOptions(json)
        if (sampling.stream && !preCaps.streaming) {
            return HttpRouteResult(400, "Bad Request", body = errorJson("Active backend does not support SSE streaming.", "unsupported_capability"))
        }
        val mergedStops = (sampling.customStops + GenerationRequest.DEFAULT_STOP_TOKENS).distinct()

        return if (sampling.stream) {
            prepareSseGeneration(true, systemPrompt, history, userPrompt, sampling, mergedStops, useRawPrompt = false)
        } else {
            executeBufferedGeneration(true, systemPrompt, history, userPrompt, sampling, mergedStops, useRawPrompt = false)
        }
    }

    private suspend fun handleTextCompletion(body: String): HttpRouteResult {
        checkReadyOrBusyError()?.let { return it }
        val preCaps = capabilitiesProvider()
        if (!preCaps.chat) {
            return HttpRouteResult(
                statusCode = 400,
                statusText = "Bad Request",
                body = errorJson(
                    "Active model (${activeModelRoleProvider().label}) does not support text completions.",
                    "unsupported_capability"
                )
            )
        }

        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return HttpRouteResult(400, "Bad Request", body = errorJson("Invalid JSON request body.", "invalid_request_error"))
        val promptText = parsePromptText(json)
        if (promptText.isBlank()) {
            return HttpRouteResult(400, "Bad Request", body = errorJson("Missing required non-empty 'prompt' field.", "invalid_request_error"))
        }

        val sampling = parseSamplingOptions(json)
        if (sampling.stream && !preCaps.streaming) {
            return HttpRouteResult(400, "Bad Request", body = errorJson("Active backend does not support SSE streaming.", "unsupported_capability"))
        }
        val mergedStops = (sampling.customStops + GenerationRequest.DEFAULT_STOP_TOKENS).distinct()

        return if (sampling.stream) {
            prepareSseGeneration(false, "", emptyList(), promptText, sampling, mergedStops, useRawPrompt = true)
        } else {
            executeBufferedGeneration(false, "", emptyList(), promptText, sampling, mergedStops, useRawPrompt = true)
        }
    }

    private suspend fun executeBufferedGeneration(
        isChatCompletion: Boolean,
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        sampling: SamplingOptions,
        mergedStops: List<String>,
        useRawPrompt: Boolean
    ): HttpRouteResult {
        if (executionMutex.isLocked) {
            return HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is currently busy.", "engine_busy"))
        }
        return executionMutex.withLock {
            checkReadyOrBusyError()?.let { return@withLock it }
            val ready = backend.lifecycleState.value as EngineLifecycleState.Ready
            if (!capabilitiesProvider().chat) {
                return@withLock HttpRouteResult(400, "Bad Request", body = errorJson("Active model does not support completions.", "unsupported_capability"))
            }

            val request = GenerationRequest(
                modelId = ready.modelId,
                systemPrompt = systemPrompt,
                history = history,
                userPrompt = userPrompt,
                modelFamilyHint = ready.config.displayName,
                maxTokens = sampling.maxTokens,
                temperature = sampling.temperature,
                topP = sampling.topP,
                stopTokens = mergedStops,
                useRawPrompt = useRawPrompt
            )

            var customStopMatched = false
            val completed = try {
                var lastEvent: GenerationEvent.Completed? = null
                backend.generate(request).collect { evt ->
                    when (evt) {
                        is GenerationEvent.TokenDelta -> {
                            val (_, matched) = applyStopSequences(evt.accumulatedText, sampling.customStops)
                            if (matched && !customStopMatched) {
                                customStopMatched = true
                                backend.cancel()
                            }
                        }
                        is GenerationEvent.Completed -> lastEvent = evt
                    }
                }
                lastEvent
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineError.ContextOverflow) {
                return@withLock HttpRouteResult(400, "Bad Request", body = errorJson(e.message, "context_length_exceeded"))
            } catch (e: EngineError.UnsupportedCapability) {
                return@withLock HttpRouteResult(400, "Bad Request", body = errorJson(e.message, "unsupported_capability"))
            } catch (e: EngineError.ThermalShutdown) {
                return@withLock HttpRouteResult(503, "Service Unavailable", body = errorJson(e.reason, "thermal_shutdown"))
            } catch (e: EngineError.Cancelled) {
                return@withLock HttpRouteResult(503, "Service Unavailable", body = errorJson(e.reason, "cancelled"))
            } catch (err: Throwable) {
                return@withLock HttpRouteResult(500, "Internal Server Error", body = errorJson(err.message ?: "Local inference failed.", "engine_error"))
            } ?: return@withLock HttpRouteResult(500, "Internal Server Error", body = errorJson("Local model returned no completion event.", "engine_error"))

            val (trimmedText, hitStopAtEnd) = applyStopSequences(completed.finalText, sampling.customStops)
            val finishReason = when {
                hitStopAtEnd || customStopMatched || completed.wasStopped -> "stop"
                completed.tokenCount >= sampling.maxTokens -> "length"
                else -> "stop"
            }
            val prefix = if (isChatCompletion) "chatcmpl-" else "cmpl-"
            val jsonBody = buildBufferedCompletionJson(
                isChatCompletion = isChatCompletion,
                id = prefix + UUID.randomUUID().toString().take(12),
                modelName = ready.config.displayName,
                text = trimmedText,
                finishReason = finishReason,
                tokenCount = completed.tokenCount,
                elapsedMs = completed.elapsedMs
            )
            HttpRouteResult(200, "OK", body = jsonBody)
        }
    }

    private fun prepareSseGeneration(
        isChatCompletion: Boolean,
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        sampling: SamplingOptions,
        mergedStops: List<String>,
        useRawPrompt: Boolean
    ): HttpRouteResult {
        if (executionMutex.isLocked) {
            return HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is currently busy.", "engine_busy"))
        }
        val streamId = (if (isChatCompletion) "chatcmpl-" else "cmpl-") + UUID.randomUUID().toString().take(12)
        val createdSec = System.currentTimeMillis() / 1000L

        return HttpRouteResult(
            statusCode = 200,
            statusText = "OK",
            contentType = "text/event-stream; charset=utf-8",
            onClientDisconnect = {
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                    eventType = "http_sse_stream_cancelled",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                    result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED,
                    diagnosticDetails = mapOf(
                        "stream_id" to streamId,
                        "client_disconnected" to "true"
                    )
                )
                runCatching { backend.cancel() }
            },
            sseStream = { writer ->
                executionMutex.withLock {
                    val ready = backend.lifecycleState.value as? EngineLifecycleState.Ready
                    if (ready == null || !capabilitiesProvider().chat) {
                        diagnosticController?.record(
                            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                            eventType = "http_request_model_unavailable",
                            severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                            result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                            errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_SERVER_BUSY,
                            diagnosticDetails = mapOf("reason" to "model_unavailable_before_sse")
                        )
                        writer.sendData(errorJson("Model became unavailable before streaming started.", "engine_busy"))
                        writer.sendDone()
                        return@withLock
                    }
                    val modelName = ready.config.displayName
                    diagnosticController?.record(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                        eventType = "http_sse_stream_started",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                        result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                        diagnosticDetails = mapOf(
                            "stream_id" to streamId,
                            "is_chat" to isChatCompletion.toString(),
                            "model" to modelName
                        )
                    )
                    if (isChatCompletion) {
                        val roleChunk = buildChatSseChunk(streamId, createdSec, modelName, "assistant", null, null)
                        if (!writer.sendData(roleChunk)) {
                            diagnosticController?.record(
                                module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                                eventType = "http_sse_stream_cancelled",
                                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                                result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED,
                                diagnosticDetails = mapOf(
                                    "stream_id" to streamId,
                                    "client_disconnected" to "true"
                                )
                            )
                            runCatching { backend.cancel() }
                            return@withLock
                        }
                    }

                    val request = GenerationRequest(
                        modelId = ready.modelId,
                        systemPrompt = systemPrompt,
                        history = history,
                        userPrompt = userPrompt,
                        modelFamilyHint = modelName,
                        maxTokens = sampling.maxTokens,
                        temperature = sampling.temperature,
                        topP = sampling.topP,
                        stopTokens = mergedStops,
                        useRawPrompt = useRawPrompt
                    )

                    var emittedLength = 0
                    var clientDisconnected = false
                    var customStopMatched = false
                    var finishReason = "stop"
                    var streamFailed = false

                    try {
                        backend.generate(request).collect { event ->
                            when (event) {
                                is GenerationEvent.TokenDelta -> {
                                    val (cleanText, hitStop) = applyStopSequences(event.accumulatedText, sampling.customStops)
                                    if (cleanText.length > emittedLength) {
                                        val delta = cleanText.substring(emittedLength)
                                        emittedLength = cleanText.length
                                        val chunkJson = if (isChatCompletion) {
                                            buildChatSseChunk(streamId, createdSec, modelName, null, delta, null)
                                        } else {
                                            buildTextSseChunk(streamId, createdSec, modelName, delta, null)
                                        }
                                        if (!writer.sendData(chunkJson)) {
                                            clientDisconnected = true
                                            backend.cancel()
                                            throw CancellationException("SSE client disconnected")
                                        }
                                    }
                                    if (hitStop && !customStopMatched) {
                                        customStopMatched = true
                                        finishReason = "stop"
                                        backend.cancel()
                                    }
                                }
                                is GenerationEvent.Completed -> {
                                    val (cleanFinal, hitStop) = applyStopSequences(event.finalText, sampling.customStops)
                                    if (!customStopMatched && !clientDisconnected && cleanFinal.length > emittedLength) {
                                        val tail = cleanFinal.substring(emittedLength)
                                        emittedLength = cleanFinal.length
                                        val tailChunk = if (isChatCompletion) {
                                            buildChatSseChunk(streamId, createdSec, modelName, null, tail, null)
                                        } else {
                                            buildTextSseChunk(streamId, createdSec, modelName, tail, null)
                                        }
                                        if (!writer.sendData(tailChunk)) clientDisconnected = true
                                    }
                                    finishReason = if (!hitStop && !customStopMatched && event.tokenCount >= sampling.maxTokens) "length" else "stop"
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        runCatching { backend.cancel() }
                        diagnosticController?.record(
                            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                            eventType = "http_sse_stream_cancelled",
                            severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                            result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                            errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED,
                            diagnosticDetails = mapOf(
                                "stream_id" to streamId,
                                "client_disconnected" to clientDisconnected.toString()
                            )
                        )
                        if (!clientDisconnected) throw e
                    } catch (err: Throwable) {
                        streamFailed = true
                        diagnosticController?.record(
                            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                            eventType = "http_sse_stream_failed",
                            severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                            result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                            errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED,
                            diagnosticDetails = mapOf(
                                "stream_id" to streamId,
                                "error" to (err.message ?: err::class.simpleName.orEmpty())
                            )
                        )
                        if (!clientDisconnected) writer.sendData(errorJson(err.message ?: "Streaming error", "engine_error"))
                    }

                    if (!clientDisconnected && !streamFailed) {
                        val finalChunk = if (isChatCompletion) {
                            buildChatSseChunk(streamId, createdSec, modelName, null, null, finishReason)
                        } else {
                            buildTextSseChunk(streamId, createdSec, modelName, "", finishReason)
                        }
                        if (writer.sendData(finalChunk)) writer.sendDone()
                        diagnosticController?.record(
                            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                            eventType = "http_sse_stream_completed",
                            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                            result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                            diagnosticDetails = mapOf(
                                "stream_id" to streamId,
                                "finish_reason" to finishReason,
                                "emitted_chars" to emittedLength.toString()
                            )
                        )
                    }
                }
            }
        )
    }

    private suspend fun handleEmbeddings(body: String): HttpRouteResult {
        checkReadyOrBusyError()?.let { return it }
        val preCaps = capabilitiesProvider()
        if (!preCaps.embeddings) {
            return HttpRouteResult(
                statusCode = 400,
                statusText = "Bad Request",
                body = errorJson(
                    "Embeddings are disabled for active runtime/model (${activeModelRoleProvider().label}). Load a dedicated embedding GGUF on CPU to enable /v1/embeddings.",
                    "unsupported_capability"
                )
            )
        }

        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return HttpRouteResult(400, "Bad Request", body = errorJson("Invalid JSON.", "invalid_request_error"))
        val inputs = parseEmbeddingInputs(json)
        if (inputs.isEmpty()) {
            return HttpRouteResult(400, "Bad Request", body = errorJson("Missing non-empty 'input' string or array.", "invalid_request_error"))
        }
        if (executionMutex.isLocked) {
            return HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is currently busy.", "engine_busy"))
        }

        return executionMutex.withLock {
            checkReadyOrBusyError()?.let { return@withLock it }
            val ready = backend.lifecycleState.value as EngineLifecycleState.Ready
            if (!capabilitiesProvider().embeddings) {
                return@withLock HttpRouteResult(400, "Bad Request", body = errorJson("Embeddings are disabled for active model.", "unsupported_capability"))
            }

            val results = mutableListOf<EmbeddingResult>()
            try {
                for (item in inputs) {
                    val res = if (embedProvider != null) {
                        embedProvider.invoke(item)
                    } else {
                        val startMs = System.currentTimeMillis()
                        val vec = backend.embed(item)
                        if (vec.isEmpty()) throw EngineError.UnsupportedCapability("embeddings", "Backend returned an empty embedding vector.")
                        var sumSq = 0.0
                        for (v in vec) sumSq += v.toDouble() * v.toDouble()
                        EmbeddingResult(
                            vector = vec,
                            dimensions = vec.size,
                            l2Norm = sqrt(sumSq).toFloat(),
                            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                            modelId = ready.modelId.value,
                            backendId = backend.versionInfo.backendId
                        )
                    }
                    results += res
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineError.UnsupportedCapability) {
                return@withLock HttpRouteResult(400, "Bad Request", body = errorJson(e.message, "unsupported_capability"))
            } catch (e: EngineError.ThermalShutdown) {
                return@withLock HttpRouteResult(503, "Service Unavailable", body = errorJson(e.reason, "thermal_shutdown"))
            } catch (e: EngineError.Cancelled) {
                return@withLock HttpRouteResult(503, "Service Unavailable", body = errorJson(e.reason, "cancelled"))
            } catch (err: Throwable) {
                return@withLock HttpRouteResult(500, "Internal Server Error", body = errorJson(err.message ?: "Embedding generation failed.", "engine_error"))
            }

            val first = results.first()
            val payload = JSONObject().apply {
                put("object", "list")
                put("model", ready.config.displayName)
                put("dimensions", first.dimensions)
                put("l2_norm", first.l2Norm.toDouble())
                put("elapsed_ms", results.sumOf { it.elapsedMs })
                put("data", JSONArray().apply {
                    results.forEachIndexed { idx, res ->
                        put(JSONObject().apply {
                            put("object", "embedding")
                            put("index", idx)
                            put("embedding", JSONArray().apply { res.vector.forEach { put(it.toDouble()) } })
                        })
                    }
                })
            }
            HttpRouteResult(200, "OK", body = payload.toString())
        }
    }

    private fun isBusyState(state: EngineLifecycleState): Boolean =
        state is EngineLifecycleState.Generating ||
            state is EngineLifecycleState.Benchmarking ||
            state is EngineLifecycleState.LoadingModel ||
            state is EngineLifecycleState.Unloading

    private fun checkReadyOrBusyError(): HttpRouteResult? {
        val state = backend.lifecycleState.value
        val result = when {
            state is EngineLifecycleState.Generating -> HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is currently generating (${state.tokensEmitted} tokens emitted).", "engine_busy"))
            state is EngineLifecycleState.Benchmarking -> HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is currently running a benchmark.", "engine_busy"))
            state is EngineLifecycleState.LoadingModel || state is EngineLifecycleState.Unloading -> HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is transitioning model state.", "engine_busy"))
            state !is EngineLifecycleState.Ready -> HttpRouteResult(503, "Service Unavailable", body = errorJson("No local GGUF model loaded in QuantChat.", "model_not_loaded"))
            externalBusyProvider() -> HttpRouteResult(503, "Service Unavailable", body = errorJson("Local engine is busy with an active app task.", "engine_busy"))
            else -> null
        }
        if (result != null) {
            val reason = if (state !is EngineLifecycleState.Ready &&
                state !is EngineLifecycleState.Generating &&
                state !is EngineLifecycleState.Benchmarking &&
                state !is EngineLifecycleState.LoadingModel &&
                state !is EngineLifecycleState.Unloading
            ) {
                "model_not_loaded"
            } else {
                "engine_busy"
            }
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                eventType = "http_request_model_unavailable",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_SERVER_BUSY,
                diagnosticDetails = mapOf(
                    "reason" to reason,
                    "lifecycle_state" to (state::class.simpleName ?: "Unknown")
                )
            )
        }
        return result
    }
}
