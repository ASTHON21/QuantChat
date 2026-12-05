package com.quantchat.engine.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ResilientFailoverBackend(
    private val fallbackCpuBackend: InferenceBackend,
    private val primaryGpuBackend: InferenceBackend? = null,
    private val probeProvider: suspend () -> VulkanProbeResult = {
        VulkanProbeResult(
            status = VulkanProbeStatus.NATIVE_LIBRARY_MISSING,
            reason = "No Vulkan backend configured."
        )
    },
    private val npuBackend: NpuInferenceBackend? = null,
    private val capabilityProvider: HardwareCapabilityProvider? = null,
    private val severeThermalPacingMs: Long = DeviceCapabilitiesPolicy.SEVERE_TOKEN_PACING_DELAY_MS
) : InferenceBackend {

    fun npuInferenceBackend(): NpuInferenceBackend? = npuBackend

    fun currentDeviceCapabilities(): DeviceCapabilities? = capabilityProvider?.getDeviceCapabilities()

    private val routeMutex = Mutex()

    @Volatile
    private var activeBackend: InferenceBackend = fallbackCpuBackend

    @Volatile
    private var preference: AcceleratorPreference = AcceleratorPreference.AUTO

    @Volatile
    private var lastLoadedModel: ModelConfig? = null

    @Volatile
    private var gpuInitFailureReason: String? = null

    @Volatile
    var diagnosticController: com.quantchat.diagnostics.DiagnosticController? = null
        set(value) {
            field = value
            propagateDiagnosticsToChildren()
        }

    @Volatile
    var activeOperationContext: com.quantchat.diagnostics.DiagnosticOperationContext? = null
        set(value) {
            field = value
            propagateDiagnosticsToChildren()
        }

    private fun propagateDiagnosticsToChildren() {
        runCatching {
            fallbackCpuBackend.javaClass.getMethod("setDiagnosticController", com.quantchat.diagnostics.DiagnosticController::class.java)
                .invoke(fallbackCpuBackend, diagnosticController)
            fallbackCpuBackend.javaClass.getMethod("setActiveOperationContext", com.quantchat.diagnostics.DiagnosticOperationContext::class.java)
                .invoke(fallbackCpuBackend, activeOperationContext)
        }
        primaryGpuBackend?.let { gpu ->
            runCatching {
                gpu.javaClass.getMethod("setDiagnosticController", com.quantchat.diagnostics.DiagnosticController::class.java)
                    .invoke(gpu, diagnosticController)
                gpu.javaClass.getMethod("setActiveOperationContext", com.quantchat.diagnostics.DiagnosticOperationContext::class.java)
                    .invoke(gpu, activeOperationContext)
            }
        }
    }

    private val _lifecycleState = MutableStateFlow(fallbackCpuBackend.lifecycleState.value)
    override val lifecycleState: StateFlow<EngineLifecycleState> = _lifecycleState.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(
        BackendRuntimeStatus(
            activeBackend = AcceleratorBackendType.CPU,
            requestedPreference = AcceleratorPreference.AUTO,
            statusSummary = "CPU Runtime Ready",
            activeDeviceLabel = "CPU"
        )
    )
    val runtimeStatus: StateFlow<BackendRuntimeStatus> = _runtimeStatus.asStateFlow()

    private val _lastProbeResult = MutableStateFlow<VulkanProbeResult?>(null)
    val lastProbeResult: StateFlow<VulkanProbeResult?> = _lastProbeResult.asStateFlow()

    override val versionInfo: EngineVersionInfo
        get() = activeBackend.versionInfo

    override val capabilities: EngineCapabilities
        get() {
            val cpuCaps = fallbackCpuBackend.capabilities
            val probe = _lastProbeResult.value
            val gpuSupported = primaryGpuBackend != null && (probe?.isUsableForInference == true)
            val backends = if (gpuSupported) {
                cpuCaps.supportedBackends + AcceleratorBackendType.VULKAN_GPU
            } else {
                cpuCaps.supportedBackends
            }
            val unavailableReason = when {
                gpuSupported -> null
                probe != null -> probe.reason ?: probe.selfTestSummary
                primaryGpuBackend == null -> cpuCaps.gpuUnavailableReason
                else -> "Vulkan capability probe not yet executed."
            }
            return cpuCaps.copy(
                supportedBackends = backends,
                supportsGpuOffload = gpuSupported,
                gpuUnavailableReason = unavailableReason
            )
        }

    override val runtimeCapabilities: RuntimeCapabilities
        get() {
            val probeUsable = primaryGpuBackend != null && (_lastProbeResult.value?.isUsableForInference == true)
            val current = activeBackend
            val base = current.runtimeCapabilities
            val isLoaded = current.lifecycleState.value is EngineLifecycleState.Ready
            return base.copy(
                gpuOffload = if (isLoaded) {
                    current === primaryGpuBackend && base.gpuOffload
                } else {
                    probeUsable
                },
                npuOffload = npuBackend?.capabilities?.supportsNpuOffload == true
            )
        }

    fun setPreference(newPreference: AcceleratorPreference) {
        preference = newPreference
        val current = _runtimeStatus.value
        _runtimeStatus.value = current.copy(requestedPreference = newPreference)
    }

    fun currentPreference(): AcceleratorPreference = preference

    fun activeBackendType(): AcceleratorBackendType =
        if (primaryGpuBackend != null && activeBackend === primaryGpuBackend) {
            AcceleratorBackendType.VULKAN_GPU
        } else {
            AcceleratorBackendType.CPU
        }

    suspend fun probeVulkan(): VulkanProbeResult {
        val startMs = System.currentTimeMillis()
        val result = runCatching { probeProvider() }.getOrElse { err ->
            VulkanProbeResult(
                status = VulkanProbeStatus.PROBE_FAILED,
                nativeLibraryLoaded = false,
                selfTestSummary = "Vulkan probe failed: ${err.message ?: err::class.simpleName}",
                reason = err.message ?: err::class.simpleName
            )
        }
        _lastProbeResult.value = result
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val ctrl = diagnosticController
        if (ctrl != null) {
            val opCtx = activeOperationContext
            ctrl.drainNativeAdapters(opCtx)
            ctrl.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                eventType = "vulkan_probe_completed",
                severity = if (result.isUsableForInference) {
                    com.quantchat.diagnostics.DiagnosticSeverity.INFO
                } else {
                    com.quantchat.diagnostics.DiagnosticSeverity.WARNING
                },
                result = if (result.isUsableForInference) {
                    com.quantchat.diagnostics.DiagnosticResult.PASS
                } else {
                    com.quantchat.diagnostics.DiagnosticResult.NOT_AVAILABLE
                },
                errorCode = if (result.isUsableForInference) {
                    com.quantchat.diagnostics.DiagnosticErrorCode.NONE
                } else {
                    com.quantchat.diagnostics.DiagnosticErrorCode.GPU_BACKEND_FAILED
                },
                operationContext = opCtx,
                durationMs = elapsedMs,
                diagnosticDetails = mapOf(
                    "status" to result.status.name,
                    "device" to (result.deviceName ?: "none"),
                    "vendor" to (result.vendorLabel ?: "unknown"),
                    "driver_version" to (result.driverVersionLabel ?: "unknown"),
                    "vulkan_api" to (result.vulkanApiVersionLabel ?: result.systemVulkanVersion),
                    "buffer_self_test" to result.bufferTransferSelfTestPassed.toString(),
                    "operator_self_test" to result.operatorSelfTestPassed.toString(),
                    "device_local_mb" to result.deviceLocalHeapMb.toString(),
                    "recommended_offload_mb" to result.recommendedMaxOffloadMb.toString()
                )
            )
            ctrl.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                eventType = "gpu_buffer_allocation_test",
                severity = if (result.bufferTransferSelfTestPassed) {
                    com.quantchat.diagnostics.DiagnosticSeverity.INFO
                } else {
                    com.quantchat.diagnostics.DiagnosticSeverity.WARNING
                },
                result = when {
                    !result.nativeLibraryLoaded -> com.quantchat.diagnostics.DiagnosticResult.NOT_AVAILABLE
                    result.bufferTransferSelfTestPassed -> com.quantchat.diagnostics.DiagnosticResult.PASS
                    else -> com.quantchat.diagnostics.DiagnosticResult.FAIL
                },
                errorCode = if (result.bufferTransferSelfTestPassed || !result.nativeLibraryLoaded) {
                    com.quantchat.diagnostics.DiagnosticErrorCode.NONE
                } else {
                    com.quantchat.diagnostics.DiagnosticErrorCode.GPU_BACKEND_FAILED
                },
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "buffer_transfer_passed" to result.bufferTransferSelfTestPassed.toString(),
                    "host_visible_mb" to result.hostVisibleHeapMb.toString(),
                    "device_local_mb" to result.deviceLocalHeapMb.toString()
                )
            )
            ctrl.metrics?.recordGauge(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.GPU_BACKEND_STATUS,
                value = if (result.isUsableForInference) 1.0 else -1.0,
                operationId = opCtx?.operationId
            )
        }
        return result
    }

    override suspend fun initialize(config: EngineConfig) {
        routeMutex.withLock {
            val initStart = System.currentTimeMillis()
            propagateDiagnosticsToChildren()
            fallbackCpuBackend.initialize(config.copy(preferredBackend = AcceleratorBackendType.CPU))
            gpuInitFailureReason = null
            primaryGpuBackend?.let { gpu ->
                runCatching { gpu.initialize(config) }
                    .onFailure { err ->
                        val reason = "Vulkan backend initialization failed (${err.message ?: err::class.simpleName})."
                        gpuInitFailureReason = reason
                        diagnosticController?.record(
                            module = com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                            eventType = "gpu_backend_init_failed",
                            severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                            result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                            errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GPU_BACKEND_FAILED,
                            operationContext = activeOperationContext,
                            diagnosticDetails = mapOf("reason" to reason)
                        )
                    }
            }
            val probe = probeVulkan()
            activeBackend = fallbackCpuBackend
            _lifecycleState.value = fallbackCpuBackend.lifecycleState.value
            _runtimeStatus.value = BackendRuntimeStatus(
                activeBackend = AcceleratorBackendType.CPU,
                requestedPreference = preference,
                statusSummary = if (gpuInitFailureReason == null && probe.isUsableForInference) {
                    "Vulkan Probe Ready (${probe.deviceName ?: "GPU"})"
                } else {
                    "CPU Ready · ${gpuInitFailureReason ?: probe.status.label}"
                },
                fallbackOccurred = gpuInitFailureReason != null,
                fallbackReason = gpuInitFailureReason ?: if (probe.isUsableForInference) null else probe.reason,
                activeDeviceLabel = "CPU"
            )
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "engine_initialized",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = activeOperationContext,
                durationMs = (System.currentTimeMillis() - initStart).coerceAtLeast(0L),
                diagnosticDetails = mapOf(
                    "cpu_backend" to fallbackCpuBackend.versionInfo.backendId,
                    "gpu_attached" to (primaryGpuBackend != null).toString(),
                    "vulkan_usable" to (gpuInitFailureReason == null && probe.isUsableForInference).toString()
                )
            )
        }
    }

    override suspend fun validateModelFile(fileUri: String): Boolean =
        fallbackCpuBackend.validateModelFile(fileUri)

    override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready =
        routeMutex.withLock {
            val preLoadCaps = capabilityProvider?.getDeviceCapabilities()
            if (preLoadCaps?.isCriticalThermal == true) {
                throw EngineError.ThermalShutdown(
                    thermalStatus = preLoadCaps.thermalStatus,
                    reason = "Device is in CRITICAL thermal state; model loading blocked to protect hardware."
                )
            }
            val pref = preference
            val totalLayers = model.totalLayers.coerceAtLeast(0)

            if (pref == AcceleratorPreference.CPU_ONLY) {
                return@withLock loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0),
                    requestedPreference = pref,
                    requestedGpuLayers = 0,
                    totalLayers = totalLayers,
                    fallbackOccurred = false,
                    fallbackReason = null,
                    statusSummary = "CPU Only (Selected)"
                )
            }

            if (model.modelRole == ModelCapabilityRole.DEDICATED_EMBEDDING) {
                return@withLock loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0, enableEmbedding = true),
                    requestedPreference = pref,
                    requestedGpuLayers = 0,
                    totalLayers = totalLayers,
                    fallbackOccurred = false,
                    fallbackReason = null,
                    statusSummary = "CPU Runtime (Dedicated Embedding)"
                )
            }

            if (model.gpuLayers <= 0) {
                return@withLock loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0),
                    requestedPreference = pref,
                    requestedGpuLayers = 0,
                    totalLayers = totalLayers,
                    fallbackOccurred = false,
                    fallbackReason = null,
                    statusSummary = "CPU Runtime (0 GPU layers)"
                )
            }

            val gpuBackend = primaryGpuBackend
            if (gpuBackend == null) {
                return@withLock loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0),
                    requestedPreference = pref,
                    requestedGpuLayers = model.gpuLayers,
                    totalLayers = totalLayers,
                    fallbackOccurred = true,
                    fallbackReason = "Vulkan engine backend is not attached in this build.",
                    statusSummary = "CPU Fallback (No Vulkan Module)"
                )
            }

            val initFailReason = gpuInitFailureReason
            if (initFailReason != null) {
                runCatching { gpuBackend.unload() }
                return@withLock loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0),
                    requestedPreference = pref,
                    requestedGpuLayers = model.gpuLayers,
                    totalLayers = totalLayers,
                    fallbackOccurred = true,
                    fallbackReason = initFailReason,
                    statusSummary = "CPU Fallback (GPU Init Failed)"
                )
            }

            val probe = probeVulkan()
            if (!probe.isUsableForInference) {
                runCatching { gpuBackend.unload() }
                val reason = probe.reason ?: probe.selfTestSummary
                return@withLock loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0),
                    requestedPreference = pref,
                    requestedGpuLayers = model.gpuLayers,
                    totalLayers = totalLayers,
                    fallbackOccurred = true,
                    fallbackReason = reason,
                    statusSummary = "CPU Fallback (${probe.status.label})"
                )
            }

            val capSnapshot = capabilityProvider?.getDeviceCapabilities()
            if (capSnapshot != null) {
                val gate = DeviceCapabilitiesPolicy.evaluateGpuEligibility(capSnapshot, pref)
                if (!gate.gpuEligible) {
                    runCatching { gpuBackend.unload() }
                    return@withLock loadCpuOnlyLocked(
                        model = model.copy(gpuLayers = 0),
                        requestedPreference = pref,
                        requestedGpuLayers = model.gpuLayers,
                        totalLayers = totalLayers,
                        fallbackOccurred = true,
                        fallbackReason = gate.reason ?: "Blocked by DeviceCapabilities policy.",
                        statusSummary = if (capSnapshot.isSevereThermal) "CPU Thermal Guard" else "CPU Policy Fallback"
                    )
                }
            }

            // Unload CPU context before mapping tensors via Vulkan GPU
            runCatching { fallbackCpuBackend.unload() }

            try {
                val ready = gpuBackend.loadModel(model)
                activeBackend = gpuBackend
                lastLoadedModel = model
                _lifecycleState.value = gpuBackend.lifecycleState.value
                val denom = if (totalLayers > 0) totalLayers else model.gpuLayers
                val gpuLabel = probe.deviceName ?: "Vulkan GPU"
                _runtimeStatus.value = BackendRuntimeStatus(
                    activeBackend = AcceleratorBackendType.VULKAN_GPU,
                    requestedPreference = pref,
                    requestedGpuLayers = model.gpuLayers,
                    appliedGpuLayers = model.gpuLayers,
                    totalModelLayers = totalLayers,
                    fallbackOccurred = false,
                    statusSummary = "GPU · VK ${model.gpuLayers}/${denom}L",
                    fallbackReason = null,
                    activeDeviceLabel = gpuLabel
                )
                diagnosticController?.let { ctrl ->
                    ctrl.record(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                        eventType = "gpu_offload_configured",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                        result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                        operationContext = activeOperationContext,
                        diagnosticDetails = mapOf(
                            "applied_gpu_layers" to model.gpuLayers.toString(),
                            "total_layers" to denom.toString(),
                            "device" to gpuLabel
                        )
                    )
                    ctrl.metrics?.recordGauge(
                        metricId = com.quantchat.diagnostics.DiagnosticMetricId.GPU_BACKEND_STATUS,
                        value = 1.0,
                        operationId = activeOperationContext?.operationId,
                        tags = mapOf("gpu_layers" to model.gpuLayers.toString())
                    )
                }
                ready
            } catch (e: CancellationException) {
                _lifecycleState.value = activeBackend.lifecycleState.value
                throw e
            } catch (t: Throwable) {
                runCatching { gpuBackend.unload() }
                val reason = "Vulkan load failed (${t.message ?: t::class.simpleName}); switched to CPU."
                loadCpuOnlyLocked(
                    model = model.copy(gpuLayers = 0),
                    requestedPreference = pref,
                    requestedGpuLayers = model.gpuLayers,
                    totalLayers = totalLayers,
                    fallbackOccurred = true,
                    fallbackReason = reason,
                    statusSummary = "CPU Fallback (Vulkan Error)"
                )
            }
        }

    private suspend fun loadCpuOnlyLocked(
        model: ModelConfig,
        requestedPreference: AcceleratorPreference,
        requestedGpuLayers: Int,
        totalLayers: Int,
        fallbackOccurred: Boolean,
        fallbackReason: String?,
        statusSummary: String
    ): EngineLifecycleState.Ready {
        primaryGpuBackend?.let { gpu ->
            runCatching { gpu.unload() }
        }
        val ready = try {
            fallbackCpuBackend.loadModel(model)
        } finally {
            activeBackend = fallbackCpuBackend
            _lifecycleState.value = fallbackCpuBackend.lifecycleState.value
        }
        lastLoadedModel = model
        _runtimeStatus.value = BackendRuntimeStatus(
            activeBackend = AcceleratorBackendType.CPU,
            requestedPreference = requestedPreference,
            requestedGpuLayers = requestedGpuLayers,
            appliedGpuLayers = 0,
            totalModelLayers = totalLayers,
            fallbackOccurred = fallbackOccurred,
            statusSummary = statusSummary,
            fallbackReason = fallbackReason,
            activeDeviceLabel = "CPU"
        )
        val ctrl = diagnosticController
        if (ctrl != null) {
            val opCtx = activeOperationContext
            if (fallbackOccurred) {
                ctrl.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                    eventType = "cpu_fallback_triggered",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                    result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GPU_BACKEND_FAILED,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf(
                        "requested_gpu_layers" to requestedGpuLayers.toString(),
                        "reason" to (fallbackReason ?: statusSummary)
                    )
                )
            }
            ctrl.metrics?.recordGauge(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.GPU_BACKEND_STATUS,
                value = if (fallbackOccurred) 0.0 else if (requestedPreference == AcceleratorPreference.CPU_ONLY) 0.0 else -1.0,
                operationId = opCtx?.operationId,
                tags = mapOf("mode" to statusSummary)
            )
        }
        return ready
    }

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = channelFlow {
        val initialBackend = activeBackend
        val capSnapshot = capabilityProvider?.getDeviceCapabilities()
        if (capSnapshot?.isCriticalThermal == true) {
            _runtimeStatus.value = _runtimeStatus.value.copy(
                statusSummary = "Thermal Critical · Stopped"
            )
            throw EngineError.ThermalShutdown(
                thermalStatus = capSnapshot.thermalStatus,
                reason = "Device reached CRITICAL thermal status — inference stopped and resources will be released."
            )
        }
        val effectiveRequest = if (capSnapshot != null) {
            DeviceCapabilitiesPolicy.applyThermalDownshift(request, capSnapshot)
        } else {
            request
        }
        if (capSnapshot?.isThermallyThrottled == true) {
            val currentStatus = _runtimeStatus.value
            val suffix = if (capSnapshot.isSevereThermal) {
                " · Thermal Guard (${effectiveRequest.threadsOverride ?: capSnapshot.cpuCores}T · Paced)"
            } else {
                " · Thermal Guard (${effectiveRequest.threadsOverride ?: capSnapshot.cpuCores}T)"
            }
            if (!currentStatus.statusSummary.contains("Thermal Guard")) {
                _runtimeStatus.value = currentStatus.copy(
                    statusSummary = currentStatus.statusSummary + suffix
                )
            }
        }
        var emittedAnyToken = false
        var generationSucceeded = false
        _lifecycleState.value = EngineLifecycleState.Generating(
            modelId = lastLoadedModel?.modelId ?: request.modelId,
            sessionId = request.sessionId,
            tokensEmitted = 0
        )

        try {
            initialBackend.generate(effectiveRequest).collect { event ->
                val liveCaps = capabilityProvider?.getDeviceCapabilities()
                if (liveCaps?.isCriticalThermal == true) {
                    runCatching { initialBackend.cancel() }
                    _runtimeStatus.value = _runtimeStatus.value.copy(
                        statusSummary = "Thermal Critical · Stopped"
                    )
                    throw EngineError.ThermalShutdown(
                        thermalStatus = liveCaps.thermalStatus,
                        reason = "Thermal status escalated to CRITICAL mid-generation — stopped inference."
                    )
                }
                if (event is GenerationEvent.TokenDelta) {
                    emittedAnyToken = true
                    if (liveCaps?.isSevereThermal == true && severeThermalPacingMs > 0L) {
                        delay(severeThermalPacingMs)
                    }
                }
                if (event is GenerationEvent.Completed) {
                    generationSucceeded = true
                }
                _lifecycleState.value = initialBackend.lifecycleState.value
                send(event)
            }
        } catch (e: EngineError.ThermalShutdown) {
            throw e
        } catch (e: EngineError.Cancelled) {
            throw e
        } catch (e: EngineError.ContextOverflow) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val isGpuActive = primaryGpuBackend != null && initialBackend === primaryGpuBackend
            if (!isGpuActive || generationSucceeded) {
                throw t
            }

            val loadedModel = lastLoadedModel
            val failMsg = t.message ?: t::class.simpleName ?: "Vulkan runtime error"

            if (!emittedAnyToken && loadedModel != null) {
                // Safe pre-decode failover: unload broken GPU context, load CPU context, retry seamlessly
                val failoverReady = routeMutex.withLock {
                    runCatching { primaryGpuBackend.unload() }
                    loadCpuOnlyLocked(
                        model = loadedModel.copy(gpuLayers = 0),
                        requestedPreference = preference,
                        requestedGpuLayers = loadedModel.gpuLayers,
                        totalLayers = loadedModel.totalLayers,
                        fallbackOccurred = true,
                        fallbackReason = "Vulkan prefill/decode error ($failMsg); fell back to CPU.",
                        statusSummary = "CPU Auto-Fallback"
                    )
                }
                _lifecycleState.value = failoverReady
                fallbackCpuBackend.generate(effectiveRequest).collect { event ->
                    _lifecycleState.value = fallbackCpuBackend.lifecycleState.value
                    send(event)
                }
            } else {
                // Stream already started on GPU; clean up GPU and switch future turns to CPU
                routeMutex.withLock {
                    runCatching { primaryGpuBackend.unload() }
                    activeBackend = fallbackCpuBackend
                    if (loadedModel != null) {
                        runCatching { fallbackCpuBackend.loadModel(loadedModel.copy(gpuLayers = 0)) }
                    }
                    _runtimeStatus.value = BackendRuntimeStatus(
                        activeBackend = AcceleratorBackendType.CPU,
                        requestedPreference = preference,
                        requestedGpuLayers = loadedModel?.gpuLayers ?: 0,
                        appliedGpuLayers = 0,
                        totalModelLayers = loadedModel?.totalLayers ?: 0,
                        fallbackOccurred = true,
                        statusSummary = "CPU Auto-Fallback",
                        fallbackReason = "Vulkan interrupted mid-stream ($failMsg); switched to CPU for next turns.",
                        activeDeviceLabel = "CPU"
                    )
                }
                diagnosticController?.let { ctrl ->
                    ctrl.record(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                        eventType = "cpu_fallback_triggered",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                        result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                        errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GPU_BACKEND_FAILED,
                        operationContext = activeOperationContext,
                        diagnosticDetails = mapOf("stage" to "mid_stream", "reason" to failMsg)
                    )
                    ctrl.metrics?.recordGauge(
                        metricId = com.quantchat.diagnostics.DiagnosticMetricId.GPU_BACKEND_STATUS,
                        value = 0.0,
                        operationId = activeOperationContext?.operationId,
                        tags = mapOf("stage" to "mid_stream")
                    )
                }
                throw EngineError.GpuBackendError(
                    reason = "Vulkan generation interrupted ($failMsg). Switched runtime to safe CPU mode.",
                    fallbackEligible = true,
                    cause = t
                )
            }
        } finally {
            _lifecycleState.value = activeBackend.lifecycleState.value
        }
    }

    override suspend fun cancel() {
        runCatching { activeBackend.cancel() }
        _lifecycleState.value = activeBackend.lifecycleState.value
    }

    override suspend fun unload() {
        routeMutex.withLock {
            runCatching { primaryGpuBackend?.unload() }
            runCatching { fallbackCpuBackend.unload() }
            activeBackend = fallbackCpuBackend
            lastLoadedModel = null
            _lifecycleState.value = fallbackCpuBackend.lifecycleState.value
            _runtimeStatus.value = BackendRuntimeStatus(
                activeBackend = AcceleratorBackendType.CPU,
                requestedPreference = preference,
                statusSummary = "Unloaded",
                activeDeviceLabel = "CPU"
            )
        }
    }

    override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult =
        benchmarkWithThreads(
            threads = lastLoadedModel?.threads ?: 4,
            prefillTokens = prefillTokens,
            decodeTokens = decodeTokens
        )

    override suspend fun benchmarkWithThreads(
        threads: Int,
        prefillTokens: Int,
        decodeTokens: Int
    ): BenchmarkResult {
        val current = activeBackend
        val capSnapshot = capabilityProvider?.getDeviceCapabilities()
        if (capSnapshot?.isCriticalThermal == true) {
            throw EngineError.ThermalShutdown(
                thermalStatus = capSnapshot.thermalStatus,
                reason = "Device reached CRITICAL thermal status — benchmark stopped."
            )
        }
        _lifecycleState.value = EngineLifecycleState.Benchmarking(
            lastLoadedModel?.modelId ?: ModelId("benchmark")
        )
        return try {
            val res = current.benchmarkWithThreads(threads, prefillTokens, decodeTokens)
            _lifecycleState.value = current.lifecycleState.value
            res
        } catch (e: EngineError.Cancelled) {
            _lifecycleState.value = activeBackend.lifecycleState.value
            throw e
        } catch (e: EngineError.ThermalShutdown) {
            _lifecycleState.value = activeBackend.lifecycleState.value
            throw e
        } catch (e: EngineError.UnsupportedCapability) {
            _lifecycleState.value = activeBackend.lifecycleState.value
            throw e
        } catch (e: CancellationException) {
            _lifecycleState.value = activeBackend.lifecycleState.value
            throw e
        } catch (t: Throwable) {
            val loadedModel = lastLoadedModel
            val gpuBackend = primaryGpuBackend
            if (gpuBackend != null && current === gpuBackend && loadedModel != null) {
                routeMutex.withLock {
                    runCatching { gpuBackend.unload() }
                    loadCpuOnlyLocked(
                        model = loadedModel.copy(gpuLayers = 0),
                        requestedPreference = preference,
                        requestedGpuLayers = loadedModel.gpuLayers,
                        totalLayers = loadedModel.totalLayers,
                        fallbackOccurred = true,
                        fallbackReason = "Vulkan benchmark failed (${t.message ?: t::class.simpleName}); ran on CPU.",
                        statusSummary = "CPU Auto-Fallback"
                    )
                }
                fallbackCpuBackend.benchmarkWithThreads(threads, prefillTokens, decodeTokens)
            } else {
                _lifecycleState.value = activeBackend.lifecycleState.value
                throw t
            }
        }
    }

    override suspend fun tokenize(text: String): IntArray = activeBackend.tokenize(text)

    override suspend fun detokenize(tokens: IntArray): String = activeBackend.detokenize(tokens)

    override suspend fun embed(text: String): FloatArray = activeBackend.embed(text)

    override suspend fun saveSession(
        sessionId: SessionId,
        path: String,
        maxTokens: Int
    ): SessionSaveResult = activeBackend.saveSession(sessionId, path, maxTokens)

    override suspend fun loadSession(sessionId: SessionId, path: String): Int =
        activeBackend.loadSession(sessionId, path)

    override suspend fun formatChat(turns: List<ChatTurn>, template: String): String? =
        activeBackend.formatChat(turns, template)
}
