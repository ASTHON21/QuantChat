package com.quantchat.engine.llamacpp

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.BenchmarkMeasurementMode
import com.quantchat.engine.core.BenchmarkResult
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineModelDetails
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.InferenceThreadPriority
import com.quantchat.engine.core.MmapLeaseHandle
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.PromptTemplateFormatter
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.nehuatl.llamacpp.LlamaAndroid
import java.io.File
import java.util.Locale

private const val TAG = "LlamaCppBackend"

class LlamaCppBackend(
    contentResolver: ContentResolver
) : InferenceBackend {

    private val llama: LlamaAndroid by lazy { LlamaAndroid(contentResolver) }
    private val engineMutex = Mutex()
    private val tokenLock = Any()

    override val versionInfo: EngineVersionInfo = EngineVersionInfo(
        backendId = "llamacpp-cpu",
        engineName = "llama.cpp (llamacpp-kotlin)",
        engineVersion = "0.4.0",
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
    )

    override val capabilities: EngineCapabilities = EngineCapabilities(
        supportedBackends = setOf(AcceleratorBackendType.CPU),
        supportsStreaming = true,
        supportsKvSession = true,
        supportsTokenize = true,
        supportsEmbedding = true,
        supportsNativeBenchmark = false,
        supportsGpuOffload = false,
        supportsNpuOffload = false,
        gpuUnavailableReason = "llamacpp-kotlin:0.4.0 bundles CPU-only binaries (n_gpu_layers=0).",
        npuUnavailableReason = "No NNAPI / Hexagon NPU delegate in llamacpp-kotlin:0.4.0."
    )

    override val runtimeCapabilities: RuntimeCapabilities
        get() {
            val ctxId = activeContextId
            val cfg = activeModelConfig
            if (ctxId == null || cfg == null) {
                return RuntimeCapabilities.UNLOADED_DEFAULT
            }
            val effectiveRole = activeModelDetails?.modelRole
                ?.takeIf { it != ModelCapabilityRole.UNKNOWN }
                ?: cfg.modelRole
            val isDedicatedEmbedding = effectiveRole == ModelCapabilityRole.DEDICATED_EMBEDDING
            val embeddingsEnabled = isDedicatedEmbedding || cfg.enableEmbedding
            return RuntimeCapabilities(
                chat = !isDedicatedEmbedding,
                streaming = !isDedicatedEmbedding,
                sessionPersistence = !isDedicatedEmbedding,
                tokenization = true,
                embeddings = embeddingsEnabled,
                benchmarking = !isDedicatedEmbedding,
                localHttpServer = false,
                gpuOffload = activeModelDetails?.gpuActive == true,
                npuOffload = false
            )
        }

    @Volatile
    var diagnosticController: com.quantchat.diagnostics.DiagnosticController? = null

    @Volatile
    var activeOperationContext: com.quantchat.diagnostics.DiagnosticOperationContext? = null

    private val _lifecycleState = MutableStateFlow<EngineLifecycleState>(
        EngineLifecycleState.Uninitialized
    )
    override val lifecycleState: StateFlow<EngineLifecycleState> = _lifecycleState.asStateFlow()

    @Volatile
    private var engineConfig: EngineConfig = EngineConfig()

    @Volatile
    private var activeContextId: Int? = null

    @Volatile
    private var activeModelConfig: ModelConfig? = null

    @Volatile
    private var activeModelDetails: EngineModelDetails? = null

    @Volatile
    private var activeSessionId: SessionId? = null

    @Volatile
    private var activeTokenSink: ((String) -> Unit)? = null

    @Volatile
    private var activeMmapLease: MmapLeaseHandle? = null

    @Volatile
    private var stopRequested: Boolean = false

    override suspend fun initialize(config: EngineConfig) {
        engineMutex.withLock {
            engineConfig = config
            if (_lifecycleState.value is EngineLifecycleState.Uninitialized) {
                _lifecycleState.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
            }
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "cpu_engine_initialized",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = activeOperationContext,
                diagnosticDetails = mapOf("backend_id" to versionInfo.backendId, "mmap_enabled" to config.enableMmap.toString())
            )
        }
    }

    override suspend fun validateModelFile(fileUri: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { llama.isGGUF(Uri.parse(fileUri)) }.getOrDefault(false)
    }

    override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready =
        withContext(Dispatchers.IO) {
            engineMutex.withLock {
                unloadLocked()
                _lifecycleState.value = EngineLifecycleState.LoadingModel(
                    modelId = model.modelId,
                    displayName = model.displayName
                )

                val diskFile = File(model.filePath)
                if (!diskFile.exists() || diskFile.length() < 1024L) {
                    val err = EngineError.InvalidModelFormat(
                        model.displayName,
                        "File is missing or incomplete on storage."
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }

                val uri = Uri.parse(model.fileUri)
                val validGguf = runCatching { llama.isGGUF(uri) }.getOrDefault(false)
                if (!validGguf) {
                    val err = EngineError.InvalidModelFormat(
                        model.displayName,
                        "Failed GGUF magic header verification."
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }

                val effectiveMmap = model.useMmap && engineConfig.enableMmap
                val lease = try {
                    MmapLifecycleRegistry.acquireReadMapping(
                        file = diskFile,
                        modelId = model.modelId.value,
                        backendId = versionInfo.backendId,
                        useMmap = effectiveMmap
                    )
                } catch (e: EngineError) {
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, e)
                    throw e
                }

                val pfd = try {
                    ParcelFileDescriptor.open(diskFile, ParcelFileDescriptor.MODE_READ_ONLY).also {
                        MmapLifecycleRegistry.attachPfd(lease, it)
                    }
                } catch (e: Exception) {
                    MmapLifecycleRegistry.releaseMapping(lease)
                    val err = EngineError.BackendInitFailed(
                        "Unable to open read-only file descriptor for ${model.displayName}.",
                        e
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }
                val fd = pfd.detachFd()
                MmapLifecycleRegistry.markPfdDetachedToNative(lease)

                val effectiveEmbedding = model.enableEmbedding ||
                    model.modelRole == ModelCapabilityRole.DEDICATED_EMBEDDING
                val engineParams = mapOf<String, Any>(
                    "model" to model.fileUri,
                    "model_fd" to fd,
                    "n_ctx" to model.contextSize,
                    "n_batch" to model.batchSize,
                    "n_threads" to model.threads,
                    "n_gpu_layers" to 0,
                    "use_mmap" to effectiveMmap,
                    "use_mlock" to (model.useMlock || engineConfig.enableMlock),
                    "embedding" to effectiveEmbedding
                )

                val result = try {
                    llama.startEngine(engineParams) { tokenChunk ->
                        activeTokenSink?.invoke(tokenChunk)
                    }
                } catch (e: CancellationException) {
                    runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    MmapLifecycleRegistry.releaseMapping(lease)
                    _lifecycleState.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
                    throw e
                } catch (oom: OutOfMemoryError) {
                    runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    MmapLifecycleRegistry.releaseMapping(lease)
                    val err = EngineError.InsufficientMemory(
                        requiredMb = (diskFile.length() / (1024L * 1024L)).coerceAtLeast(1L),
                        availableMb = 0L,
                        reason = "OutOfMemoryError loading ${model.displayName}: ${oom.message ?: "heap/native exhausted"}"
                    )
                    diagnosticController?.recordImmediate(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.MEMORY_MANAGER,
                        eventType = "memory_allocation_failed",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.CRITICAL,
                        result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                        errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.INSUFFICIENT_MEMORY,
                        operationContext = activeOperationContext,
                        diagnosticDetails = mapOf("model" to model.displayName, "error" to "OutOfMemoryError")
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                } catch (e: Exception) {
                    runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    MmapLifecycleRegistry.releaseMapping(lease)
                    val err = EngineError.BackendInitFailed(
                        e.localizedMessage ?: "Native llama.cpp startEngine threw an error.",
                        e
                    )
                    diagnosticController?.record(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                        eventType = "native_cpu_backend_init_exception",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                        result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                        errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.NATIVE_RUNTIME_FAULT,
                        operationContext = activeOperationContext,
                        diagnosticDetails = mapOf("model" to model.displayName, "error" to (e.message ?: "exception"))
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }

                if (result == null) {
                    runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    MmapLifecycleRegistry.releaseMapping(lease)
                    val err = EngineError.BackendInitFailed(
                        "Native llama.cpp failed to initialize ${model.displayName}. Verify available RAM and 64-bit ABI support."
                    )
                    diagnosticController?.record(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                        eventType = "native_cpu_model_load_failed",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                        result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                        errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.NATIVE_RUNTIME_FAULT,
                        operationContext = activeOperationContext,
                        diagnosticDetails = mapOf("model" to model.displayName, "n_ctx" to model.contextSize.toString())
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }

                val ctxId = (result["contextId"] as? Number)?.toInt() ?: run {
                    MmapLifecycleRegistry.releaseMapping(lease)
                    val err = EngineError.BackendInitFailed("Native engine returned an invalid context ID.")
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }

                val details = parseModelDetails(result, model)
                activeContextId = ctxId
                activeModelConfig = model.copy(
                    enableEmbedding = effectiveEmbedding || details.modelRole == ModelCapabilityRole.DEDICATED_EMBEDDING,
                    modelRole = details.modelRole.takeIf { it != ModelCapabilityRole.UNKNOWN } ?: model.modelRole
                )
                activeModelDetails = details
                activeSessionId = null
                activeMmapLease = lease

                val ready = EngineLifecycleState.Ready(
                    modelId = model.modelId,
                    contextId = ctxId,
                    config = model,
                    activeSessionId = null,
                    modelDetails = details
                )
                _lifecycleState.value = ready
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "context_created",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                    operationContext = activeOperationContext,
                    diagnosticDetails = mapOf(
                        "backend" to "CPU",
                        "context_id" to ctxId.toString(),
                        "n_ctx" to model.contextSize.toString(),
                        "mmap" to effectiveMmap.toString()
                    )
                )
                Log.d(TAG, "Loaded ${model.displayName} ctx=$ctxId n_ctx=${model.contextSize} T=${model.threads} mmap=$effectiveMmap")
                ready
            }
        }

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = channelFlow {
        stopRequested = false
        val startMs = System.currentTimeMillis()
        val accumulated = StringBuilder()
        var chunkCount = 0

        activeTokenSink = { chunk ->
            if (chunk.isNotEmpty()) {
                val (cleaned, count) = synchronized(tokenLock) {
                    chunkCount++
                    accumulated.append(chunk)
                    PromptTemplateFormatter.stripControlTokens(
                        accumulated.toString(),
                        request.stopTokens
                    ) to chunkCount
                }
                trySend(GenerationEvent.TokenDelta(accumulatedText = cleaned, tokenCount = count))
            }
        }

        val job = launch(Dispatchers.IO) {
            try {
                val completionResult = engineMutex.withLock {
                    if (stopRequested) {
                        return@withLock null
                    }
                    val ctxId = activeContextId
                    val modelCfg = activeModelConfig
                    if (ctxId == null || modelCfg == null || modelCfg.modelId != request.modelId) {
                        throw EngineError.BackendInitFailed("Target model ${request.modelId.value} is not loaded.")
                    }

                    activeSessionId = request.sessionId
                    _lifecycleState.value = EngineLifecycleState.Generating(
                        modelId = modelCfg.modelId,
                        sessionId = request.sessionId,
                        tokensEmitted = 0
                    )

                    val formattedPrompt = if (request.useRawPrompt) {
                        request.userPrompt
                    } else {
                        val turns = PromptTemplateFormatter.buildTurns(
                            systemPrompt = request.systemPrompt,
                            history = request.history,
                            userPrompt = request.userPrompt
                        )
                        formatChatInternal(ctxId, turns, "")
                            ?: PromptTemplateFormatter.formatFallback(
                                modelFamilyHint = request.modelFamilyHint,
                                systemPrompt = request.systemPrompt,
                                history = request.history,
                                userPrompt = request.userPrompt
                            )
                    }

                    val effectiveThreads = (request.threadsOverride ?: modelCfg.threads).coerceIn(1, 16)
                    val completionParams = mapOf<String, Any>(
                        "prompt" to formattedPrompt,
                        "n_predict" to request.maxTokens,
                        "n_threads" to effectiveThreads,
                        "temperature" to request.temperature.toDouble(),
                        "top_k" to request.topK,
                        "top_p" to request.topP.toDouble(),
                        "min_p" to request.minP.toDouble(),
                        "penalty_repeat" to request.repeatPenalty.toDouble(),
                        "emit_partial_completion" to true,
                        "stop" to request.stopTokens
                    )

                    val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
                    applyLegalThreadPriority(request.threadPriority)
                    try {
                        llama.launchCompletion(ctxId, completionParams)
                    } finally {
                        if (prevPriority != null) {
                            runCatching { Process.setThreadPriority(prevPriority) }
                        }
                        if (activeContextId == ctxId) {
                            _lifecycleState.value = EngineLifecycleState.Ready(
                                modelId = modelCfg.modelId,
                                contextId = ctxId,
                                config = modelCfg,
                                activeSessionId = activeSessionId,
                                modelDetails = activeModelDetails
                            )
                        }
                    }
                }

                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val (streamedRaw, streamedCount) = synchronized(tokenLock) {
                    accumulated.toString() to chunkCount
                }

                if (completionResult == null && streamedRaw.isBlank() && !stopRequested) {
                    throw EngineError.GenerationFailed(
                        "Local llama.cpp completion failed. Try reducing context size or reloading the model."
                    )
                }

                val resultText = (completionResult?.get("text") as? String).orEmpty()
                val rawFinal = streamedRaw.ifBlank { resultText }
                val finalText = PromptTemplateFormatter
                    .stripControlTokens(rawFinal, request.stopTokens)
                    .trim()
                val predictedCount = (completionResult?.get("tokens_predicted") as? Number)?.toInt() ?: 0
                val effectiveTokens = maxOf(streamedCount, predictedCount)
                val tokPerSec = if (effectiveTokens > 0) {
                    (effectiveTokens * 1000f) / elapsed.toFloat()
                } else 0f

                send(
                    GenerationEvent.Completed(
                        finalText = finalText.ifEmpty {
                            if (stopRequested) "[Generation stopped]" else "(Empty response from local model)"
                        },
                        elapsedMs = elapsed,
                        tokenCount = effectiveTokens,
                        tokensPerSecond = tokPerSec,
                        wasStopped = stopRequested
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineError) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Local inference failed", e)
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "native_cpu_inference_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED,
                    operationContext = activeOperationContext,
                    diagnosticDetails = mapOf("error" to (e.message ?: e::class.simpleName.orEmpty()))
                )
                throw EngineError.GenerationFailed(e.localizedMessage ?: "Inference failed", e)
            } finally {
                activeTokenSink = null
                close()
            }
        }

        awaitClose {
            activeTokenSink = null
            if (job.isActive) {
                job.cancel()
            }
        }
    }

    override suspend fun cancel() {
        stopRequested = true
        val ctxId = activeContextId ?: return
        withContext(Dispatchers.IO) {
            runCatching { llama.stopCompletion(ctxId) }
                .onFailure { Log.w(TAG, "stopCompletion warning", it) }
        }
    }

    override suspend fun unload() {
        withContext(Dispatchers.IO) {
            engineMutex.withLock {
                unloadLocked()
            }
        }
    }

    override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult =
        benchmarkWithThreads(
            threads = activeModelConfig?.threads ?: 4,
            prefillTokens = prefillTokens,
            decodeTokens = decodeTokens
        )

    override suspend fun benchmarkWithThreads(
        threads: Int,
        prefillTokens: Int,
        decodeTokens: Int
    ): BenchmarkResult = withContext(Dispatchers.IO) {
        stopRequested = false
        engineMutex.withLock {
            if (stopRequested || !isActive) {
                throw EngineError.Cancelled("Benchmark cancelled before execution.")
            }
            val ctxId = activeContextId
            val modelCfg = activeModelConfig
            if (ctxId == null || modelCfg == null) {
                throw EngineError.BackendInitFailed("Load a GGUF model before running hardware benchmark.")
            }
            if (!runtimeCapabilities.benchmarking) {
                val effectiveRole = activeModelDetails?.modelRole ?: modelCfg.modelRole
                throw EngineError.UnsupportedCapability(
                    "benchmarking",
                    "Benchmarking is disabled for ${effectiveRole.label} models."
                )
            }
            val effectiveThreads = threads.coerceIn(1, 16)
            _lifecycleState.value = EngineLifecycleState.Benchmarking(modelCfg.modelId)
            val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
            applyLegalThreadPriority(InferenceThreadPriority.FAVORABLE)
            try {
                val syntheticPrompt = buildString {
                    append("Benchmark sequence: ")
                    repeat(prefillTokens.coerceIn(16, 128)) { idx ->
                        append("token").append(idx % 17).append(' ')
                    }
                }

                var firstTokenAtMs = 0L
                val benchStartMs = System.currentTimeMillis()
                activeTokenSink = { chunk ->
                    if (firstTokenAtMs == 0L && chunk.isNotEmpty()) {
                        firstTokenAtMs = System.currentTimeMillis()
                    }
                }

                val targetDecode = decodeTokens.coerceIn(8, 64)
                val params = mapOf<String, Any>(
                    "prompt" to syntheticPrompt,
                    "n_predict" to targetDecode,
                    "n_threads" to effectiveThreads,
                    "temperature" to 0.0,
                    "emit_partial_completion" to true
                )

                val result = llama.launchCompletion(ctxId, params)
                val endMs = System.currentTimeMillis()
                activeTokenSink = null

                if (stopRequested || !isActive) {
                    throw EngineError.Cancelled("Benchmark cancelled.")
                }

                val actualPrefillTokens = runCatching { tokenizeInternal(ctxId, syntheticPrompt).size }
                    .getOrDefault(prefillTokens)
                    .coerceAtLeast(1)
                val actualDecodeTokens = ((result?.get("tokens_predicted") as? Number)?.toInt() ?: targetDecode)
                    .coerceAtLeast(1)

                val totalMs = (endMs - benchStartMs).coerceAtLeast(1L)
                val prefillMs = if (firstTokenAtMs > benchStartMs) {
                    (firstTokenAtMs - benchStartMs).coerceAtLeast(1L)
                } else {
                    (totalMs / 3L).coerceAtLeast(1L)
                }
                val decodeMs = if (firstTokenAtMs in (benchStartMs + 1) until endMs) {
                    (endMs - firstTokenAtMs).coerceAtLeast(1L)
                } else {
                    totalMs
                }

                val ppRate = (actualPrefillTokens * 1000f) / prefillMs.toFloat()
                val tgRate = (actualDecodeTokens * 1000f) / decodeMs.toFloat()

                BenchmarkResult(
                    prefillTokensPerSec = ppRate,
                    decodeTokensPerSec = tgRate,
                    prefillTokens = actualPrefillTokens,
                    decodeTokens = actualDecodeTokens,
                    elapsedMs = totalMs,
                    isNativeBench = false,
                    notes = "Segmented Prefill/Decode timing (${effectiveThreads}T CPU)",
                    measurementMode = BenchmarkMeasurementMode.SEGMENTED_INFERENCE,
                    prefillElapsedMs = prefillMs,
                    decodeElapsedMs = decodeMs
                )
            } finally {
                if (prevPriority != null) {
                    runCatching { Process.setThreadPriority(prevPriority) }
                }
                activeTokenSink = null
                if (activeContextId == ctxId) {
                    _lifecycleState.value = EngineLifecycleState.Ready(
                        modelId = modelCfg.modelId,
                        contextId = ctxId,
                        config = modelCfg,
                        activeSessionId = activeSessionId,
                        modelDetails = activeModelDetails
                    )
                }
            }
        }
    }

    private fun applyLegalThreadPriority(priority: InferenceThreadPriority) {
        val target = when (priority) {
            InferenceThreadPriority.BACKGROUND -> Process.THREAD_PRIORITY_BACKGROUND
            InferenceThreadPriority.DEFAULT -> Process.THREAD_PRIORITY_DEFAULT
            InferenceThreadPriority.FAVORABLE -> Process.THREAD_PRIORITY_MORE_FAVORABLE
        }
        runCatching { Process.setThreadPriority(target) }
    }

    override suspend fun tokenize(text: String): IntArray = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            val ctxId = activeContextId
                ?: throw EngineError.BackendInitFailed("No active model context for tokenize.")
            tokenizeInternal(ctxId, text)
        }
    }

    override suspend fun detokenize(tokens: IntArray): String = withContext(Dispatchers.IO) {
        if (tokens.isEmpty()) return@withContext ""
        engineMutex.withLock {
            val ctxId = activeContextId
                ?: throw EngineError.BackendInitFailed("No active model context for detokenize.")
            runCatching {
                llama.detokenize(ctxId, tokens.toList()).firstOrNull().orEmpty()
            }.getOrElse { e ->
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "detokenization_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED,
                    operationContext = activeOperationContext,
                    diagnosticDetails = mapOf("error" to (e.message ?: "detokenize exception"))
                )
                if (e is EngineError) throw e
                throw EngineError.GenerationFailed("detokenize failed", e)
            }
        }
    }

    override suspend fun embed(text: String): FloatArray = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            val ctxId = activeContextId
                ?: throw EngineError.BackendInitFailed("No active model context for embedding.")
            val cfg = activeModelConfig
            val effectiveRole = activeModelDetails?.modelRole ?: cfg?.modelRole ?: ModelCapabilityRole.UNKNOWN
            if (!runtimeCapabilities.embeddings) {
                throw EngineError.UnsupportedCapability(
                    "embeddings",
                    "Active model (${effectiveRole.label}) does not enable embeddings. Load a dedicated embedding GGUF model."
                )
            }
            val vector = try {
                val map = llama.embedding(ctxId, text).firstOrNull()
                val raw = map?.get("embedding") ?: map?.values?.firstOrNull {
                    it is FloatArray || it is DoubleArray || it is List<*>
                }
                when (raw) {
                    is FloatArray -> raw
                    is DoubleArray -> FloatArray(raw.size) { raw[it].toFloat() }
                    is List<*> -> raw.mapNotNull { (it as? Number)?.toFloat() }.toFloatArray()
                    else -> floatArrayOf()
                }
            } catch (e: EngineError) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw EngineError.GenerationFailed("embedding failed", e)
            }
            if (vector.isEmpty()) {
                throw EngineError.UnsupportedCapability(
                    "embeddings",
                    "Native llama.cpp returned an empty embedding vector for ${cfg?.displayName ?: "model"}."
                )
            }
            vector
        }
    }

    override suspend fun saveSession(
        sessionId: SessionId,
        path: String,
        maxTokens: Int
    ): SessionSaveResult = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            val ctxId = activeContextId
                ?: throw EngineError.BackendInitFailed("No active model context to save session.")
            try {
                val rawResult: Any? = llama.saveSession(ctxId, path, maxTokens)
                val collected = if (rawResult is Flow<*>) rawResult.firstOrNull() else rawResult
                val map = collected as? Map<*, *>
                val savedTokens = ((map?.get("tokens_saved") ?: map?.get("n_tokens") ?: map?.get("count")) as? Number)
                    ?.toInt()
                    ?.coerceIn(0, maxTokens.coerceAtLeast(0))
                    ?: maxTokens.coerceAtLeast(0)
                activeSessionId = sessionId
                activeModelConfig?.let { modelCfg ->
                    _lifecycleState.value = EngineLifecycleState.Ready(
                        modelId = modelCfg.modelId,
                        contextId = ctxId,
                        config = modelCfg,
                        activeSessionId = sessionId,
                        modelDetails = activeModelDetails
                    )
                }
                SessionSaveResult(sessionId = sessionId, path = path, tokensSaved = savedTokens)
            } catch (e: Exception) {
                if (e is EngineError) throw e
                throw EngineError.SessionCorrupted(sessionId, e.localizedMessage ?: "saveSession failed", e)
            }
        }
    }

    override suspend fun loadSession(sessionId: SessionId, path: String): Int =
        withContext(Dispatchers.IO) {
            engineMutex.withLock {
                val ctxId = activeContextId
                    ?: throw EngineError.BackendInitFailed("No active model context to load session.")
                try {
                    val resultMap = llama.loadSession(ctxId, path).firstOrNull()
                    val loadedTokens = (resultMap?.get("tokens_loaded") as? Number)?.toInt()
                        ?: (resultMap?.get("n_tokens") as? Number)?.toInt()
                        ?: (resultMap?.get("count") as? Number)?.toInt()
                        ?: if (resultMap != null && resultMap["error"] == null) 0 else -1
                    if (loadedTokens < 0) {
                        throw IllegalStateException(resultMap?.get("error")?.toString() ?: "loadSession returned error")
                    }
                    activeSessionId = sessionId
                    val modelCfg = activeModelConfig
                    if (modelCfg != null) {
                        _lifecycleState.value = EngineLifecycleState.Ready(
                            modelId = modelCfg.modelId,
                            contextId = ctxId,
                            config = modelCfg,
                            activeSessionId = sessionId,
                            modelDetails = activeModelDetails
                        )
                    }
                    loadedTokens
                } catch (e: Exception) {
                    throw EngineError.SessionCorrupted(sessionId, e.localizedMessage ?: "loadSession failed", e)
                }
            }
        }

    override suspend fun formatChat(turns: List<ChatTurn>, template: String): String? =
        withContext(Dispatchers.IO) {
            engineMutex.withLock {
                val ctxId = activeContextId ?: return@withLock null
                formatChatInternal(ctxId, turns, template)
            }
        }

    private suspend fun formatChatInternal(
        ctxId: Int,
        turns: List<ChatTurn>,
        template: String
    ): String? {
        val chatMaps = turns.map { mapOf("role" to it.role, "content" to it.content) }
        return runCatching {
            llama.getFormattedChat(ctxId, chatMaps, template).firstOrNull()
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private suspend fun tokenizeInternal(ctxId: Int, text: String): IntArray =
        runCatching {
            val resultMap = llama.tokenize(ctxId, text).firstOrNull()
            val rawTokens = resultMap?.get("tokens") ?: resultMap?.values?.firstOrNull {
                it is IntArray || it is List<*>
            }
            when (rawTokens) {
                is IntArray -> rawTokens
                is List<*> -> rawTokens.mapNotNull { (it as? Number)?.toInt() }.toIntArray()
                else -> intArrayOf()
            }
        }.getOrElse { e ->
            throw EngineError.GenerationFailed("tokenize failed", e)
        }

    private suspend fun unloadLocked() {
        val prevModel = activeModelConfig?.modelId
        val ctxId = activeContextId
        val leaseToRelease = activeMmapLease
        if (ctxId != null || leaseToRelease != null) {
            _lifecycleState.value = EngineLifecycleState.Unloading(prevModel)
        }
        activeContextId = null
        activeModelConfig = null
        activeModelDetails = null
        activeSessionId = null
        activeTokenSink = null
        activeMmapLease = null
        stopRequested = false
        if (ctxId != null) {
            runCatching {
                llama.stopCompletion(ctxId)
                llama.releaseContext(ctxId)
            }.onFailure { Log.w(TAG, "releaseContext warning", it) }
        }
        // Release tracked mmap lease & shared FileLock before completing unload
        MmapLifecycleRegistry.releaseMapping(leaseToRelease)
        if (ctxId != null || leaseToRelease != null) {
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "resources_released",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = activeOperationContext,
                diagnosticDetails = mapOf(
                    "backend" to "CPU",
                    "released_ctx" to (ctxId != null).toString(),
                    "released_mmap_lease" to (leaseToRelease != null).toString()
                )
            )
        }
        _lifecycleState.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
    }

    private fun parseModelDetails(result: Map<String, Any>, config: ModelConfig): EngineModelDetails {
        val gpuActive = result["gpu"] as? Boolean ?: false
        val reasonNoGpu = result["reasonNoGPU"] as? String
        val rawMap = mutableMapOf<String, String>()
        val modelObj = result["model"] as? Map<*, *>
        modelObj?.forEach { (k, v) ->
            if (k != null && v != null) {
                rawMap[k.toString()] = v.toString()
            }
        }
        val metadataMap = (modelObj?.get("metadata") as? Map<*, *>)
        metadataMap?.forEach { (k, v) ->
            if (k != null && v != null) {
                rawMap[k.toString()] = v.toString()
            }
        }
        val arch = rawMap["general.architecture"]
        val desc = (modelObj?.get("desc") as? String) ?: rawMap["general.name"]
        val params = (modelObj?.get("nParams") as? Number)?.toLong()
        val ctxLen = (rawMap["$arch.context_length"]?.toIntOrNull())
        val embLen = (rawMap["$arch.embedding_length"]?.toIntOrNull())
        val poolingType = rawMap["$arch.pooling_type"]?.toIntOrNull()
            ?: rawMap["pooling_type"]?.toIntOrNull()
        val generalType = rawMap["general.type"]?.lowercase(Locale.US)
        val hasTemplate = !rawMap["tokenizer.chat_template"].isNullOrBlank() ||
            (modelObj?.get("isChatSupported") as? Boolean == true)
        val archLower = arch?.lowercase(Locale.US).orEmpty()
        val detectedRole = when {
            generalType == "embedding" || generalType == "encoder" || generalType == "reranker" ->
                ModelCapabilityRole.DEDICATED_EMBEDDING
            archLower in setOf("bert", "nomic-bert", "nomic-bert-moe", "neo-bert", "jina-bert-v2", "roberta", "xlm-roberta", "t5encoder", "bge", "modernbert") ->
                ModelCapabilityRole.DEDICATED_EMBEDDING
            poolingType != null && poolingType > 0 ->
                ModelCapabilityRole.DEDICATED_EMBEDDING
            config.modelRole != ModelCapabilityRole.UNKNOWN ->
                config.modelRole
            hasTemplate || archLower.isNotBlank() ->
                ModelCapabilityRole.GENERATIVE_CHAT
            else -> ModelCapabilityRole.UNKNOWN
        }
        return EngineModelDetails(
            architecture = arch,
            description = desc,
            parameterCount = params,
            contextLength = ctxLen,
            embeddingSize = embLen,
            gpuActive = gpuActive,
            gpuFallbackReason = reasonNoGpu,
            rawMetadata = rawMap,
            modelRole = detectedRole,
            poolingType = poolingType,
            hasChatTemplate = hasTemplate
        )
    }
}
