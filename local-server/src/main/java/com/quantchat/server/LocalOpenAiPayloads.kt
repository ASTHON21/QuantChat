package com.quantchat.server

import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.RuntimeCapabilities
import org.json.JSONArray
import org.json.JSONObject

internal data class SamplingOptions(
    val maxTokens: Int,
    val temperature: Float,
    val topP: Float,
    val customStops: List<String>,
    val stream: Boolean
)

internal object LocalOpenAiPayloads {

    fun parsePromptText(json: JSONObject): String {
        val promptValue = json.opt("prompt")
        return if (promptValue is String) {
            promptValue
        } else if (promptValue is JSONArray) {
            (0 until promptValue.length())
                .mapNotNull { idx -> promptValue.optString(idx).takeIf { it.isNotEmpty() } }
                .firstOrNull()
                .orEmpty()
        } else {
            ""
        }
    }

    fun parseEmbeddingInputs(json: JSONObject): List<String> {
        val rawInput = json.opt("input")
        return if (rawInput is String) {
            if (rawInput.isNotBlank()) listOf(rawInput) else emptyList()
        } else if (rawInput is JSONArray) {
            (0 until rawInput.length())
                .mapNotNull { idx -> rawInput.optString(idx).takeIf { it.isNotBlank() } }
        } else {
            emptyList()
        }
    }

    fun parseSamplingOptions(json: JSONObject): SamplingOptions {
        val maxTokens = json.optInt("max_tokens", 512).coerceIn(1, 8192)
        val temperature = json.optDouble("temperature", 0.3).toFloat().coerceIn(0f, 2.0f)
        val topP = json.optDouble("top_p", 0.92).toFloat().coerceIn(0.01f, 1.0f)
        val stream = json.optBoolean("stream", false)
        val stops = mutableListOf<String>()
        if (json.has("stop") && !json.isNull("stop")) {
            val rawStop = json.opt("stop")
            if (rawStop is String) {
                if (rawStop.isNotEmpty()) stops += rawStop
            } else if (rawStop is JSONArray) {
                for (i in 0 until minOf(rawStop.length(), 16)) {
                    val entry = rawStop.optString(i, "")
                    if (entry.isNotEmpty()) stops += entry
                }
            }
        }
        return SamplingOptions(
            maxTokens = maxTokens,
            temperature = temperature,
            topP = topP,
            customStops = stops.distinct(),
            stream = stream
        )
    }

    fun applyStopSequences(text: String, customStops: List<String>): Pair<String, Boolean> {
        if (customStops.isEmpty() || text.isEmpty()) return text to false
        var earliestIdx = -1
        for (stop in customStops) {
            if (stop.isEmpty()) continue
            val idx = text.indexOf(stop)
            if (idx >= 0 && (earliestIdx == -1 || idx < earliestIdx)) {
                earliestIdx = idx
            }
        }
        return if (earliestIdx >= 0) {
            text.substring(0, earliestIdx) to true
        } else {
            text to false
        }
    }

    fun buildChatSseChunk(
        id: String,
        createdSec: Long,
        model: String,
        role: String?,
        content: String?,
        finishReason: String?
    ): String {
        val delta = JSONObject().apply {
            if (role != null) put("role", role)
            if (content != null) put("content", content)
        }
        val choice = JSONObject().apply {
            put("index", 0)
            put("delta", delta)
            put("finish_reason", finishReason ?: JSONObject.NULL)
        }
        return JSONObject().apply {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", createdSec)
            put("model", model)
            put("choices", JSONArray().apply { put(choice) })
        }.toString()
    }

    fun buildTextSseChunk(
        id: String,
        createdSec: Long,
        model: String,
        text: String,
        finishReason: String?
    ): String {
        val choice = JSONObject().apply {
            put("index", 0)
            put("text", text)
            put("finish_reason", finishReason ?: JSONObject.NULL)
        }
        return JSONObject().apply {
            put("id", id)
            put("object", "text_completion")
            put("created", createdSec)
            put("model", model)
            put("choices", JSONArray().apply { put(choice) })
        }.toString()
    }

    fun buildBufferedCompletionJson(
        isChatCompletion: Boolean,
        id: String,
        modelName: String,
        text: String,
        finishReason: String,
        tokenCount: Int,
        elapsedMs: Long
    ): String {
        val json = if (isChatCompletion) {
            JSONObject().apply {
                put("id", id)
                put("object", "chat.completion")
                put("created", System.currentTimeMillis() / 1000L)
                put("model", modelName)
                put("choices", JSONArray().apply {
                    put(JSONObject().apply {
                        put("index", 0)
                        put("message", JSONObject().apply {
                            put("role", "assistant")
                            put("content", text)
                        })
                        put("finish_reason", finishReason)
                    })
                })
                put("usage", JSONObject().apply {
                    put("completion_tokens", tokenCount)
                    put("elapsed_ms", elapsedMs)
                })
            }
        } else {
            JSONObject().apply {
                put("id", id)
                put("object", "text_completion")
                put("created", System.currentTimeMillis() / 1000L)
                put("model", modelName)
                put("choices", JSONArray().apply {
                    put(JSONObject().apply {
                        put("index", 0)
                        put("text", text)
                        put("finish_reason", finishReason)
                    })
                })
                put("usage", JSONObject().apply {
                    put("completion_tokens", tokenCount)
                    put("elapsed_ms", elapsedMs)
                })
            }
        }
        return json.toString()
    }

    fun capabilitiesToJson(caps: RuntimeCapabilities): JSONObject =
        JSONObject().apply {
            put("chat", caps.chat)
            put("streaming", caps.streaming)
            put("session_persistence", caps.sessionPersistence)
            put("tokenization", caps.tokenization)
            put("embeddings", caps.embeddings)
            put("benchmarking", caps.benchmarking)
            put("local_http_server", caps.localHttpServer)
            put("gpu_offload", caps.gpuOffload)
            put("npu_offload", caps.npuOffload)
        }

    fun fallbackRuntimeStatus(
        backend: InferenceBackend,
        role: ModelCapabilityRole
    ): RuntimeStatusReport {
        val state = backend.lifecycleState.value
        val ready = state as? EngineLifecycleState.Ready
        val loadStateLabel = when (state) {
            EngineLifecycleState.Uninitialized -> "UNINITIALIZED"
            is EngineLifecycleState.Initialized -> "IDLE"
            is EngineLifecycleState.LoadingModel -> "LOADING"
            is EngineLifecycleState.Ready -> "READY"
            is EngineLifecycleState.Generating -> "GENERATING"
            is EngineLifecycleState.Benchmarking -> "BENCHMARKING"
            is EngineLifecycleState.Unloading -> "UNLOADING"
            is EngineLifecycleState.Faulted -> "FAULTED"
        }
        val activeTask = when (state) {
            is EngineLifecycleState.Generating -> "GENERATING"
            is EngineLifecycleState.Benchmarking -> "BENCHMARKING"
            is EngineLifecycleState.LoadingModel -> "LOADING_MODEL"
            is EngineLifecycleState.Unloading -> "UNLOADING"
            else -> "IDLE"
        }
        return RuntimeStatusReport(
            modelLoaded = ready != null,
            activeModelId = ready?.modelId?.value,
            activeModelName = ready?.config?.displayName,
            activeModelRole = role.name,
            loadState = loadStateLabel,
            activeBackend = backend.versionInfo.backendId,
            cpuThreads = ready?.config?.threads ?: 0,
            gpuOffloadLayers = ready?.config?.gpuLayers ?: 0,
            totalModelLayers = ready?.config?.totalLayers ?: 0,
            memoryUsedMb = 0L,
            memoryAvailableMb = 0L,
            memoryTotalMb = 0L,
            thermalSeverity = "NOMINAL",
            thermalStatusCode = 0,
            activeTask = activeTask
        )
    }

    fun errorJson(message: String, type: String): String =
        JSONObject().apply {
            put("error", JSONObject().apply {
                put("message", message)
                put("type", type)
                put("code", type)
            })
        }.toString()
}
