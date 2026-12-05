package com.quantchat.resource

import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.BackendRuntimeStatus
import com.quantchat.engine.core.BenchmarkResult
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.ContextTokenBreakdown
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.DeviceCapabilities
import com.quantchat.engine.core.EmbeddingResult
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.MmapLifecycleSnapshot
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.NpuCompatibilityReport
import com.quantchat.engine.core.NpuInferenceBackend
import com.quantchat.engine.core.NpuProbeResult
import com.quantchat.engine.core.ResilientFailoverBackend
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.TokenizeRoundTripResult
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.WorkloadClass
import com.quantchat.hardware.DeviceHardwareProfile
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.hardware.LiveDeviceMetrics
import com.quantchat.hardware.ThermalSeverity
import com.quantchat.model.DownloadCheckpointStore
import com.quantchat.model.GgufHeaderMetadata
import com.quantchat.model.LocalModelRegistry
import com.quantchat.model.ModelFileVerifier
import com.quantchat.model.ModelVerificationResult
import com.quantchat.session.ContextBudgetSnapshot
import com.quantchat.session.KvCacheFingerprintSpec
import com.quantchat.session.SessionCacheManager
import com.quantchat.session.SessionCacheMetadata
import com.quantchat.session.SessionInvalidationEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

data class OrchestratorSnapshot(
    val lifecycleState: EngineLifecycleState,
    val versionInfo: EngineVersionInfo,
    val capabilities: EngineCapabilities,
    val hardwareProfile: DeviceHardwareProfile? = null,
    val liveMetrics: LiveDeviceMetrics? = null,
    val recommendedThreads: Int = 4,
    val requestedScheduleMode: CpuScheduleMode = CpuScheduleMode.BALANCED,
    val autoThermalDownshift: Boolean = true,
    val schedulingDecision: ThreadSchedulingDecision? = null,
    val modeThreadPreview: Map<CpuScheduleMode, Int> = emptyMap(),
    val calibrationProgress: CalibrationProgress = CalibrationProgress(),
    val lastCalibration: ThreadCalibrationResult? = null,
    val lastAdmission: AdmissionAssessment? = null,
    val lastBenchmark: BenchmarkResult? = null,
    val lastContextBudget: ContextBudgetSnapshot? = null,
    val activeSessionCache: SessionCacheMetadata? = null,
    val isBenchmarking: Boolean = false,
    val backendRuntimeStatus: BackendRuntimeStatus = BackendRuntimeStatus(),
    val vulkanCapabilities: VulkanProbeResult? = null,
    val gpuOffloadPlan: GpuOffloadPlan? = null,
    val acceleratorPreference: AcceleratorPreference = AcceleratorPreference.AUTO,
    val autoGpuLayerOffload: Boolean = true,
    val manualGpuLayers: Int = 0,
    val npuCapabilities: NpuProbeResult? = null,
    val npuCompatibilityReport: NpuCompatibilityReport? = null,
    val deviceCapabilities: DeviceCapabilities? = null,
    val thermalState: ThermalRuntimeActionState = ThermalRuntimeActionState(),
    val mmapLifecycle: MmapLifecycleSnapshot = MmapLifecycleSnapshot(),
    val runtimeCapabilities: RuntimeCapabilities = RuntimeCapabilities.UNLOADED_DEFAULT,
    val activeModelRole: ModelCapabilityRole = ModelCapabilityRole.UNKNOWN,
    val activeModelRoleReason: String? = null,
    val activeModelHeader: GgufHeaderMetadata? = null,
    val lastSessionInvalidation: SessionInvalidationEvent? = null
)

data class ModelLoadOutcome(
    val readyState: EngineLifecycleState.Ready,
    val headerMetadata: GgufHeaderMetadata?,
    val admission: AdmissionAssessment
)

sealed interface IdleUnloadResult {
    data class Unloaded(val previousModelId: String?) : IdleUnloadResult
    data object NoModelLoaded : IdleUnloadResult
    data class Busy(val reason: String) : IdleUnloadResult
}

class RuntimeOrchestrator(
    primaryBackend: InferenceBackend,
    private val hardwareManager: HardwareCapabilityManager,
    private val resourceManager: RuntimeResourceManager,
    private val modelRegistry: LocalModelRegistry,
    private val sessionManager: SessionCacheManager,
    vulkanBackend: InferenceBackend? = null,
    vulkanProbeProvider: (suspend () -> VulkanProbeResult)? = null,
    private val npuBackend: NpuInferenceBackend? = null,
    severeThermalPacingMs: Long = com.quantchat.engine.core.DeviceCapabilitiesPolicy.SEVERE_TOKEN_PACING_DELAY_MS,
    private val strictArtifactVerification: Boolean = false
) {
    private val resilientBackend: ResilientFailoverBackend = if (primaryBackend is ResilientFailoverBackend) {
        primaryBackend
    } else {
        ResilientFailoverBackend(
            fallbackCpuBackend = primaryBackend,
            primaryGpuBackend = vulkanBackend,
            probeProvider = vulkanProbeProvider ?: { hardwareManager.probeVulkanCapabilities() },
            npuBackend = npuBackend,
            capabilityProvider = hardwareManager,
            severeThermalPacingMs = severeThermalPacingMs
        )
    }

    val backend: InferenceBackend get() = resilientBackend

    private val operationMutex = Mutex()
    private val orchestratorScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val configLock = Any()

    private var requestedMode: CpuScheduleMode = CpuScheduleMode.BALANCED
    private var autoThermalDownshift: Boolean = true
    private var manualThreadsOverride: Int? = null
    private var calibratedOptimalThreads: Int? = null
    private var calibratedDeviceSignature: String? = null
    private var lastWorkload: WorkloadClass = WorkloadClass.STANDARD

    private var acceleratorPreference: AcceleratorPreference = AcceleratorPreference.AUTO
    private var autoGpuLayerOffload: Boolean = true
    private var manualGpuLayers: Int = 0
    private var activeModelId: String? = null
    private var activeModelFilePath: String? = null
    private var activeModelFileSizeBytes: Long = 0L
    private var activeModelHeader: GgufHeaderMetadata? = null
    private var activeModelContextSize: Int = 2048
    private var activeModelRole: ModelCapabilityRole = ModelCapabilityRole.UNKNOWN
    private var activeModelRoleReason: String? = null

    @Volatile
    private var localHttpServerRunning: Boolean = false

    @Volatile
    private var calibrationCancelRequested: Boolean = false

    @Volatile
    private var emergencyReleaseCount: Int = 0

    @Volatile
    private var lastThermalEventNote: String? = null

    private var emergencyThermalJob: Job? = null

    private val peakMemoryMb = AtomicLong(0L)

    @Volatile
    private var diagnosticController: com.quantchat.diagnostics.DiagnosticController? = null

    fun attachDiagnosticController(controller: com.quantchat.diagnostics.DiagnosticController?) {
        diagnosticController = controller
        resilientBackend.diagnosticController = controller
        hardwareManager.diagnosticController = controller
        sessionManager.diagnosticController = controller
    }

    private fun bindOperationContext(opCtx: com.quantchat.diagnostics.DiagnosticOperationContext?) {
        resilientBackend.activeOperationContext = opCtx
        hardwareManager.activeOperationContext = opCtx
        sessionManager.activeOperationContext = opCtx
    }

    private val _snapshot = MutableStateFlow(
        OrchestratorSnapshot(
            lifecycleState = resilientBackend.lifecycleState.value,
            versionInfo = resilientBackend.versionInfo,
            capabilities = resilientBackend.capabilities,
            backendRuntimeStatus = resilientBackend.runtimeStatus.value,
            deviceCapabilities = hardwareManager.deviceCapabilities.value,
            thermalState = ThermalGovernor.evaluate(
                severity = hardwareManager.thermalSeverityFlow.value,
                deviceCapabilities = hardwareManager.deviceCapabilities.value,
                liveMetrics = null,
                autoProtectionEnabled = true,
                requestedThreads = 4
            ),
            mmapLifecycle = MmapLifecycleRegistry.snapshot.value,
            runtimeCapabilities = computeRuntimeCapabilities()
        )
    )
    val snapshot: StateFlow<OrchestratorSnapshot> = _snapshot.asStateFlow()

    init {
        orchestratorScope.launch {
            hardwareManager.thermalSeverityFlow.collect { severity ->
                updateThermalInSnapshot(severity)
            }
        }
        orchestratorScope.launch {
            hardwareManager.deviceCapabilities.collect { caps ->
                _snapshot.update { current ->
                    current.copy(
                        deviceCapabilities = caps,
                        runtimeCapabilities = computeRuntimeCapabilities()
                    )
                }
            }
        }
        orchestratorScope.launch {
            MmapLifecycleRegistry.snapshot.collect { mmapState ->
                _snapshot.update { current ->
                    current.copy(mmapLifecycle = mmapState)
                }
            }
        }
        orchestratorScope.launch {
            resilientBackend.runtimeStatus.collect { status ->
                val (role, reason) = currentActiveRoleInfo()
                _snapshot.update { current ->
                    current.copy(
                        backendRuntimeStatus = status,
                        versionInfo = resilientBackend.versionInfo,
                        capabilities = resilientBackend.capabilities,
                        runtimeCapabilities = computeRuntimeCapabilities(),
                        activeModelRole = role,
                        activeModelRoleReason = reason
                    )
                }
            }
        }
    }

    fun updateLocalHttpServerState(running: Boolean) {
        localHttpServerRunning = running
        _snapshot.update { current ->
            current.copy(runtimeCapabilities = computeRuntimeCapabilities())
        }
    }

    private fun computeRuntimeCapabilities(): RuntimeCapabilities =
        resilientBackend.runtimeCapabilities.copy(localHttpServer = localHttpServerRunning)

    private fun currentActiveRoleInfo(): Pair<ModelCapabilityRole, String?> = synchronized(configLock) {
        activeModelRole to activeModelRoleReason
    }

    suspend fun initialize() {
        hardwareManager.startThermalMonitoring()
        resilientBackend.initialize(EngineConfig())
        refreshDiagnostics()
    }

    fun shutdown() {
        hardwareManager.stopThermalMonitoring()
        orchestratorScope.cancel()
    }

    fun updateScheduleConfig(
        mode: CpuScheduleMode,
        autoThermalDownshift: Boolean,
        manualThreadsOverride: Int?,
        calibratedOptimalThreads: Int?,
        calibratedDeviceSignature: String?
    ) {
        synchronized(configLock) {
            this.requestedMode = mode
            this.autoThermalDownshift = autoThermalDownshift
            this.manualThreadsOverride = manualThreadsOverride
            this.calibratedOptimalThreads = calibratedOptimalThreads
            this.calibratedDeviceSignature = calibratedDeviceSignature
        }
        diagnosticController?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER,
            eventType = "schedule_config_updated",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.PASS,
            diagnosticDetails = mapOf(
                "mode" to mode.name,
                "auto_thermal_downshift" to autoThermalDownshift.toString(),
                "manual_threads" to (manualThreadsOverride?.toString() ?: "auto"),
                "calibrated_threads" to (calibratedOptimalThreads?.toString() ?: "none"),
                "affinity_control_supported" to "false",
                "frequency_control_supported" to "false"
            )
        )
        recomputeSchedulingSnapshot()
    }

    fun updateAcceleratorConfig(
        preference: AcceleratorPreference,
        autoGpuLayerOffload: Boolean,
        manualGpuLayers: Int
    ) {
        synchronized(configLock) {
            this.acceleratorPreference = preference
            this.autoGpuLayerOffload = autoGpuLayerOffload
            this.manualGpuLayers = manualGpuLayers.coerceAtLeast(0)
        }
        resilientBackend.setPreference(preference)
        recomputeSchedulingSnapshot()
    }

    suspend fun runVulkanSelfTest(): VulkanProbeResult {
        val opCtx = diagnosticController?.beginOperation(
            com.quantchat.diagnostics.DiagnosticSubsystem.GPU_VULKAN_BACKEND,
            "vulkan_self_test"
        )
        bindOperationContext(opCtx)
        return try {
            val result = resilientBackend.probeVulkan()
            refreshDiagnostics()
            result
        } finally {
            bindOperationContext(null)
        }
    }

    suspend fun runNpuProbe(): NpuProbeResult {
        val result = hardwareManager.probeNpuCapabilities()
        refreshDiagnostics()
        return result
    }

    suspend fun refreshDiagnostics(): DeviceHardwareProfile {
        val profile = hardwareManager.probeHardware(resilientBackend.capabilities)
        recordLiveHardwareMetrics(profile.liveMetrics, operationId = null)
        val probe = profile.vulkanCapabilities ?: resilientBackend.lastProbeResult.value
        val npuProbe = profile.npuCapabilities
        val caps = hardwareManager.getDeviceCapabilities()
        _snapshot.update { current ->
            val decision = computeDecisionLocked(
                profile = profile,
                thermal = profile.liveMetrics.thermalSeverity,
                workload = lastWorkload
            )
            val previews = computeModePreviewsLocked(profile, profile.liveMetrics.thermalSeverity)
            val offloadPlan = computeOffloadPlanLocked(profile.liveMetrics, probe)
            val compatReport = computeCompatibilityReportLocked(npuProbe, probe)
            val thermalState = buildThermalStateLocked(
                severity = profile.liveMetrics.thermalSeverity,
                caps = caps,
                metrics = profile.liveMetrics,
                fallbackThreads = decision.effectiveThreads
            )
            val (role, reason) = currentActiveRoleInfo()
            current.copy(
                lifecycleState = resilientBackend.lifecycleState.value,
                versionInfo = resilientBackend.versionInfo,
                capabilities = resilientBackend.capabilities,
                hardwareProfile = profile,
                liveMetrics = profile.liveMetrics,
                recommendedThreads = decision.effectiveThreads,
                requestedScheduleMode = requestedMode,
                autoThermalDownshift = autoThermalDownshift,
                schedulingDecision = decision,
                modeThreadPreview = previews,
                backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                vulkanCapabilities = probe,
                gpuOffloadPlan = offloadPlan,
                acceleratorPreference = acceleratorPreference,
                autoGpuLayerOffload = autoGpuLayerOffload,
                manualGpuLayers = manualGpuLayers,
                npuCapabilities = npuProbe,
                npuCompatibilityReport = compatReport,
                deviceCapabilities = caps,
                thermalState = thermalState,
                runtimeCapabilities = computeRuntimeCapabilities(),
                activeModelRole = role,
                activeModelRoleReason = reason,
                activeModelHeader = synchronized(configLock) { activeModelHeader }
            )
        }
        return profile
    }

    private fun recordLiveHardwareMetrics(
        metrics: LiveDeviceMetrics,
        operationId: String?,
        opCtx: com.quantchat.diagnostics.DiagnosticOperationContext? = null
    ) {
        val diagCtrl = diagnosticController ?: return
        val mc = diagCtrl.metrics
        val usedRamMb = metrics.processMemory?.effectiveProcessFootprintMb?.takeIf { it > 0L }
            ?: (metrics.totalRamMb - metrics.availableRamMb).takeIf { it > 0L }
        var currentPeakMb = peakMemoryMb.get()
        if (usedRamMb != null && usedRamMb > 0L) {
            currentPeakMb = peakMemoryMb.updateAndGet { prev -> maxOf(prev, usedRamMb) }
            mc?.recordGauge(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.MEMORY_USED_MB,
                value = usedRamMb.toDouble(),
                operationId = operationId
            )
            mc?.recordGauge(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.PEAK_MEMORY_MB,
                value = currentPeakMb.toDouble(),
                operationId = operationId
            )
        }
        if (metrics.lowMemory) {
            diagCtrl.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.MEMORY_MANAGER,
                eventType = "memory_pressure_detected",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.WARNING,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.INSUFFICIENT_MEMORY,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "available_ram_mb" to metrics.availableRamMb.toString(),
                    "total_ram_mb" to metrics.totalRamMb.toString(),
                    "peak_memory_mb" to currentPeakMb.toString()
                )
            )
        }
        if (metrics.thermalSeverity != ThermalSeverity.UNAVAILABLE) {
            mc?.recordGauge(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.THERMAL_STATUS_CODE,
                value = metrics.thermalSeverity.statusCode.toDouble(),
                operationId = operationId,
                tags = mapOf("severity" to metrics.thermalSeverity.name)
            )
        }
        com.quantchat.hardware.CpuUtilizationSampler.samplePercent()?.let { cpuPct ->
            mc?.recordGauge(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.CPU_UTILIZATION_PCT,
                value = cpuPct,
                operationId = operationId
            )
        }
    }

    private fun recordMemorySnapshot(
        phase: String,
        metrics: LiveDeviceMetrics,
        opCtx: com.quantchat.diagnostics.DiagnosticOperationContext?,
        extraDetails: Map<String, String> = emptyMap()
    ) {
        val diagCtrl = diagnosticController ?: return
        val footprintMb = metrics.processMemory?.effectiveProcessFootprintMb ?: 0L
        val currentPeak = if (footprintMb > 0L) {
            peakMemoryMb.updateAndGet { prev -> maxOf(prev, footprintMb) }
        } else {
            peakMemoryMb.get()
        }
        diagCtrl.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.MEMORY_MANAGER,
            eventType = "memory_snapshot_$phase",
            severity = if (metrics.lowMemory) {
                com.quantchat.diagnostics.DiagnosticSeverity.WARNING
            } else {
                com.quantchat.diagnostics.DiagnosticSeverity.INFO
            },
            result = if (metrics.lowMemory) {
                com.quantchat.diagnostics.DiagnosticResult.WARNING
            } else {
                com.quantchat.diagnostics.DiagnosticResult.PASS
            },
            operationContext = opCtx,
            diagnosticDetails = buildMap {
                put("available_ram_mb", metrics.availableRamMb.toString())
                put("total_ram_mb", metrics.totalRamMb.toString())
                put("process_footprint_mb", footprintMb.toString())
                put("native_heap_mb", (metrics.processMemory?.nativeHeapAllocatedMb ?: 0L).toString())
                put("peak_memory_mb", currentPeak.toString())
                put("low_memory", metrics.lowMemory.toString())
                putAll(extraDetails)
            }
        )
    }

    suspend fun inspectModelMetadata(diskFileName: String): GgufHeaderMetadata? =
        modelRegistry.inspectHeader(diskFileName)

    suspend fun verifyModelFile(
        diskFile: File,
        expectedSizeBytes: Long? = null,
        expectedSha256: String? = null,
        computeSha256: Boolean = true
    ): ModelVerificationResult {
        val savedManifest = DownloadCheckpointStore.readVerifiedManifest(diskFile)
        val result = ModelFileVerifier.verifyComplete(
            file = diskFile,
            expectedSizeBytes = expectedSizeBytes ?: savedManifest?.expectedSizeBytes,
            expectedSha256 = expectedSha256 ?: savedManifest?.expectedSha256,
            computeSha256 = computeSha256
        )
        if (result.isValid) {
            DownloadCheckpointStore.writeVerifiedManifest(diskFile, result)
        }
        return result
    }

    fun assessAdmission(
        diskFile: File,
        header: GgufHeaderMetadata?,
        contextSize: Int,
        plannedGpuLayers: Int? = null,
        totalLayers: Int? = null
    ): AdmissionAssessment {
        val metrics = resourceManager.liveMetrics()
        val probe = _snapshot.value.vulkanCapabilities ?: _snapshot.value.hardwareProfile?.vulkanCapabilities
        val candidatePlan = if (plannedGpuLayers == null) {
            synchronized(configLock) {
                GpuOffloadPlanner.planOffload(
                    fileSizeBytes = diskFile.length().coerceAtLeast(0L),
                    header = header,
                    contextSize = contextSize,
                    availableRamMb = metrics.availableRamMb,
                    lowMemory = metrics.lowMemory,
                    vulkanProbe = probe,
                    preference = acceleratorPreference,
                    autoOffload = autoGpuLayerOffload,
                    manualLayersOverride = manualGpuLayers,
                    thermalSeverity = if (autoThermalDownshift) metrics.thermalSeverity else ThermalSeverity.NOMINAL
                )
            }
        } else {
            null
        }
        val effectiveGpu = plannedGpuLayers ?: candidatePlan?.effectiveLayers ?: 0
        val resolvedTotalLayers = totalLayers ?: candidatePlan?.totalLayers ?: header?.blockCount ?: 32
        val assessment = resourceManager.assessModelAdmission(
            file = diskFile,
            header = header,
            contextSize = contextSize,
            metrics = metrics,
            plannedGpuLayers = effectiveGpu,
            totalLayers = resolvedTotalLayers
        )
        _snapshot.update { it.copy(liveMetrics = metrics, lastAdmission = assessment) }
        return assessment
    }

    suspend fun loadModel(
        modelId: ModelId,
        displayName: String,
        diskFile: File,
        contextSize: Int,
        threads: Int
    ): ModelLoadOutcome = operationMutex.withLock {
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
            operationName = "model_load",
            metadata = mapOf("model_id" to modelId.value, "n_ctx" to contextSize.toString())
        )
        bindOperationContext(opCtx)
        diagCtrl?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
            eventType = "model_load_started",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.NOT_TESTED,
            operationContext = opCtx,
            diagnosticDetails = mapOf("display_name" to displayName)
        )
        if (MmapLifecycleRegistry.isWriteLocked(diskFile)) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.MODEL_MANAGER,
                eventType = "model_load_blocked_file_lock",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.FILE_LOCK_CONTENTION,
                operationContext = opCtx
            )
            bindOperationContext(null)
            throw EngineError.FileLocked(
                fileName = displayName,
                reason = "Model file is locked by an ongoing write or integrity check."
            )
        }
        if (strictArtifactVerification) {
            val savedManifest = DownloadCheckpointStore.readVerifiedManifest(diskFile)
            val verification = ModelFileVerifier.verifyComplete(
                file = diskFile,
                expectedSizeBytes = savedManifest?.expectedSizeBytes,
                expectedSha256 = savedManifest?.expectedSha256,
                computeSha256 = false
            )
            if (!verification.isValid) {
                diagCtrl?.recordImmediate(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "model_verification_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.VERIFICATION_FAILED,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf("verdict" to verification.verdict.name)
                )
                bindOperationContext(null)
                throw EngineError.InvalidModelFormat(
                    fileName = displayName,
                    reason = verification.failureReason ?: "Model file failed integrity check (${verification.verdict.label})."
                )
            }
            if (savedManifest == null) {
                DownloadCheckpointStore.writeVerifiedManifest(diskFile, verification)
            }
        }
        val header = modelRegistry.inspectHeader(diskFile.name)
        val profile = _snapshot.value.hardwareProfile ?: hardwareManager.probeHardware(resilientBackend.capabilities)
        val live = resourceManager.liveMetrics()
        recordLiveHardwareMetrics(live, opCtx?.operationId, opCtx)
        recordMemorySnapshot("before", live, opCtx, mapOf("operation" to "model_load"))
        val thermalAuto = synchronized(configLock) { autoThermalDownshift }
        if (thermalAuto && live.thermalSeverity == ThermalSeverity.CRITICAL) {
            diagCtrl?.recordImmediate(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.THERMAL_MANAGER,
                eventType = "model_load_blocked_thermal",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.CRITICAL,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.THERMAL_SHUTDOWN,
                operationContext = opCtx
            )
            bindOperationContext(null)
            throw EngineError.ThermalShutdown(
                thermalStatus = live.thermalSeverity.statusCode,
                reason = "Device is in CRITICAL thermal state; model loading is paused to protect hardware."
            )
        }
        val probe = profile.vulkanCapabilities ?: resilientBackend.probeVulkan()
        val candidateOffloadPlan = synchronized(configLock) {
            GpuOffloadPlanner.planOffload(
                fileSizeBytes = diskFile.length().coerceAtLeast(0L),
                header = header,
                contextSize = contextSize,
                availableRamMb = live.availableRamMb,
                lowMemory = live.lowMemory,
                vulkanProbe = probe,
                preference = acceleratorPreference,
                autoOffload = autoGpuLayerOffload,
                manualLayersOverride = manualGpuLayers,
                thermalSeverity = if (autoThermalDownshift) live.thermalSeverity else ThermalSeverity.NOMINAL
            )
        }

        val admission = assessAdmission(
            diskFile = diskFile,
            header = header,
            contextSize = contextSize,
            plannedGpuLayers = candidateOffloadPlan.effectiveLayers,
            totalLayers = candidateOffloadPlan.totalLayers
        )
        if (admission.verdict == AdmissionVerdict.BLOCKED) {
            _snapshot.update {
                it.copy(
                    liveMetrics = live,
                    lastAdmission = admission,
                    gpuOffloadPlan = candidateOffloadPlan
                )
            }
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.MEMORY_MANAGER,
                eventType = "model_load_blocked_admission",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.INSUFFICIENT_MEMORY,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "estimated_mb" to admission.estimatedMemoryMb.toString(),
                    "available_mb" to admission.availableMemoryMb.toString()
                )
            )
            bindOperationContext(null)
            throw EngineError.InsufficientMemory(
                requiredMb = admission.estimatedMemoryMb,
                availableMb = admission.availableMemoryMb,
                reason = admission.blockReason ?: admission.summary
            )
        }

        val decision = computeDecisionLocked(
            profile = profile,
            thermal = live.thermalSeverity,
            workload = WorkloadClass.STANDARD
        )
        val initThreads = (decision.effectiveThreads.takeIf { it > 0 } ?: threads).coerceIn(1, 16)

        val detectedRole = header?.modelRole ?: ModelCapabilityRole.UNKNOWN
        val detectedRoleReason = header?.roleClassificationReason

        synchronized(configLock) {
            activeModelId = modelId.value
            activeModelFilePath = diskFile.absolutePath
            activeModelFileSizeBytes = diskFile.length()
            activeModelHeader = header
            activeModelContextSize = contextSize
            activeModelRole = detectedRole
            activeModelRoleReason = detectedRoleReason
        }

        val npuProbe = profile.npuCapabilities ?: hardwareManager.probeNpuCapabilities()
        val offloadPlan = computeOffloadPlanLocked(live, probe)

        val config = ModelConfig(
            modelId = modelId,
            displayName = displayName,
            filePath = diskFile.absolutePath,
            fileUri = "file://${diskFile.absolutePath}",
            contextSize = contextSize,
            batchSize = 512,
            threads = initThreads,
            gpuLayers = offloadPlan.effectiveLayers,
            totalLayers = offloadPlan.totalLayers,
            useMmap = true,
            useMlock = false,
            enableEmbedding = detectedRole == ModelCapabilityRole.DEDICATED_EMBEDDING,
            modelRole = detectedRole
        )

        val ready = try {
            val loaded = resilientBackend.loadModel(config)
            val resolvedRole = loaded.modelDetails?.modelRole
                ?.takeIf { it != ModelCapabilityRole.UNKNOWN }
                ?: detectedRole
            val resolvedReason = loaded.modelDetails?.roleReason ?: detectedRoleReason
            synchronized(configLock) {
                activeModelRole = resolvedRole
                activeModelRoleReason = resolvedReason
            }
            val loadDurationMs = opCtx?.elapsedMs() ?: 0L
            val activeBackendName = resilientBackend.runtimeStatus.value.activeBackend.name
            val plannedKvMb = admission.breakdown?.kvCacheMb ?: 0L
            val plannedWeightsMb = admission.breakdown?.weightsMb ?: 0L
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "model_load_completed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = opCtx,
                durationMs = loadDurationMs,
                diagnosticDetails = mapOf(
                    "backend" to activeBackendName,
                    "actual_backend" to activeBackendName,
                    "gpu_layers" to resilientBackend.runtimeStatus.value.appliedGpuLayers.toString(),
                    "role" to resolvedRole.name,
                    "estimated_weights_mb" to plannedWeightsMb.toString(),
                    "estimated_kv_mb" to plannedKvMb.toString()
                )
            )
            diagCtrl?.metrics?.recordDuration(
                metricId = com.quantchat.diagnostics.DiagnosticMetricId.MODEL_LOAD_DURATION_MS,
                durationMs = loadDurationMs,
                operationId = opCtx?.operationId,
                tags = mapOf("backend" to activeBackendName)
            )
            if (plannedKvMb > 0L) {
                diagCtrl?.metrics?.recordGauge(
                    metricId = com.quantchat.diagnostics.DiagnosticMetricId.KV_CACHE_MEMORY_MB,
                    value = plannedKvMb.toDouble(),
                    operationId = opCtx?.operationId
                )
            }
            loaded
        } catch (t: Throwable) {
            if (t is OutOfMemoryError) {
                diagCtrl?.recordImmediate(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.MEMORY_MANAGER,
                    eventType = "memory_allocation_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.CRITICAL,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.INSUFFICIENT_MEMORY,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf(
                        "model" to displayName,
                        "error" to "OutOfMemoryError"
                    )
                )
            }
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "model_load_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = if (t is EngineError.InsufficientMemory || t is OutOfMemoryError) {
                    com.quantchat.diagnostics.DiagnosticErrorCode.INSUFFICIENT_MEMORY
                } else {
                    com.quantchat.diagnostics.DiagnosticErrorCode.NATIVE_RUNTIME_FAULT
                },
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to (t.message ?: t::class.simpleName.orEmpty()))
            )
            if (resilientBackend.lifecycleState.value !is EngineLifecycleState.Ready) {
                synchronized(configLock) {
                    activeModelId = null
                    activeModelFilePath = null
                    activeModelFileSizeBytes = 0L
                    activeModelHeader = null
                    activeModelRole = ModelCapabilityRole.UNKNOWN
                    activeModelRoleReason = null
                }
            }
            throw t
        } finally {
            val postMetrics = resourceManager.liveMetrics()
            recordLiveHardwareMetrics(postMetrics, opCtx?.operationId, opCtx)
            recordMemorySnapshot(
                phase = "after",
                metrics = postMetrics,
                opCtx = opCtx,
                extraDetails = mapOf(
                    "operation" to "model_load",
                    "estimated_weights_mb" to (admission.breakdown?.weightsMb ?: 0L).toString(),
                    "estimated_kv_mb" to (admission.breakdown?.kvCacheMb ?: 0L).toString()
                )
            )
            bindOperationContext(null)
            val finalProbe = resilientBackend.lastProbeResult.value ?: probe
            val compatReport = computeCompatibilityReportLocked(npuProbe, finalProbe)
            val (role, reason) = currentActiveRoleInfo()
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    versionInfo = resilientBackend.versionInfo,
                    capabilities = resilientBackend.capabilities,
                    hardwareProfile = profile,
                    liveMetrics = postMetrics,
                    recommendedThreads = decision.effectiveThreads,
                    schedulingDecision = decision,
                    modeThreadPreview = computeModePreviewsLocked(profile, postMetrics.thermalSeverity),
                    lastAdmission = admission,
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    vulkanCapabilities = finalProbe,
                    gpuOffloadPlan = offloadPlan,
                    npuCapabilities = npuProbe,
                    npuCompatibilityReport = compatReport,
                    deviceCapabilities = hardwareManager.getDeviceCapabilities(),
                    runtimeCapabilities = computeRuntimeCapabilities(),
                    activeModelRole = role,
                    activeModelRoleReason = reason,
                    activeModelHeader = synchronized(configLock) { activeModelHeader }
                )
            }
        }

        ModelLoadOutcome(
            readyState = ready,
            headerMetadata = header,
            admission = admission
        )
    }

    suspend fun streamChat(
        threadId: String,
        modelId: ModelId,
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        modelFamilyHint: String,
        contextSize: Int,
        maxTokens: Int,
        temperature: Float
    ): Flow<GenerationEvent> {
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
            operationName = "inference_request",
            metadata = mapOf("model_id" to modelId.value, "thread_id" to threadId)
        )
        bindOperationContext(opCtx)

        val currentCaps = computeRuntimeCapabilities()
        if (resilientBackend.lifecycleState.value is EngineLifecycleState.Ready && !currentCaps.chat) {
            val (role, reason) = currentActiveRoleInfo()
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "inference_rejected_unsupported_role",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.UNSUPPORTED_CAPABILITY,
                operationContext = opCtx,
                diagnosticDetails = mapOf("role" to role.name)
            )
            bindOperationContext(null)
            throw EngineError.UnsupportedCapability(
                capability = "chat",
                reason = reason ?: "Active model (${role.label}) does not support generative chat completions."
            )
        }
        val fpSpec = buildSessionFingerprintSpec(
            modelId = modelId,
            contextSize = contextSize,
            systemPrompt = systemPrompt
        )
        val fingerprint = fpSpec.computeHash()
        val restoreOutcome = sessionManager.inspectAndRestoreSession(resilientBackend, threadId, fpSpec)
        val restored = restoreOutcome.metadata
        val invalidation = restoreOutcome.invalidation
        if (invalidation != null) {
            _snapshot.update { current ->
                current.copy(lastSessionInvalidation = invalidation)
            }
        }
        val budget = try {
            sessionManager.prepareContextAndBudget(
                backend = resilientBackend,
                threadId = threadId,
                fingerprint = fingerprint,
                systemPrompt = systemPrompt,
                history = history,
                userPrompt = userPrompt,
                modelFamilyHint = modelFamilyHint,
                contextSize = contextSize,
                maxOutputTokens = maxTokens
            ).copy(kvCacheHit = restored != null)
        } catch (t: Throwable) {
            val errCode = if (t is EngineError.ContextOverflow) {
                com.quantchat.diagnostics.DiagnosticErrorCode.CONTEXT_OVERFLOW
            } else {
                com.quantchat.diagnostics.DiagnosticErrorCode.INTERNAL_EXCEPTION
            }
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.SESSION_MANAGER,
                eventType = "context_budget_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = errCode,
                operationContext = opCtx,
                diagnosticDetails = mapOf("reason" to (t.message ?: t::class.simpleName.orEmpty()))
            )
            bindOperationContext(null)
            throw t
        }

        val workload = resourceManager.classifyWorkload(
            promptChars = userPrompt.length,
            historyTurns = budget.keptTurns.size,
            estimatedPromptTokens = budget.promptTokens,
            contextSize = contextSize
        )
        val metrics = resourceManager.liveMetrics()
        recordLiveHardwareMetrics(metrics, opCtx?.operationId, opCtx)
        recordMemorySnapshot("before", metrics, opCtx, mapOf("operation" to "inference_request"))
        val thermalAuto = synchronized(configLock) { autoThermalDownshift }
        if (thermalAuto && metrics.thermalSeverity == ThermalSeverity.CRITICAL) {
            diagCtrl?.recordImmediate(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.THERMAL_MANAGER,
                eventType = "inference_blocked_thermal",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.CRITICAL,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.THERMAL_SHUTDOWN,
                operationContext = opCtx
            )
            bindOperationContext(null)
            throw EngineError.ThermalShutdown(
                thermalStatus = metrics.thermalSeverity.statusCode,
                reason = "Inference stopped: device reached CRITICAL thermal status."
            )
        }
        val profile = _snapshot.value.hardwareProfile ?: hardwareManager.probeHardware(resilientBackend.capabilities)
        val decision = synchronized(configLock) {
            lastWorkload = workload
            computeDecisionLocked(
                profile = profile,
                thermal = metrics.thermalSeverity,
                workload = workload
            )
        }
        val caps = hardwareManager.getDeviceCapabilities()
        val thermalState = buildThermalStateLocked(metrics.thermalSeverity, caps, metrics, decision.effectiveThreads)

        _snapshot.update {
            val resolvedInvalidation = when {
                restoreOutcome.invalidation != null -> restoreOutcome.invalidation
                restoreOutcome.isHit && it.lastSessionInvalidation?.threadId == threadId -> null
                else -> it.lastSessionInvalidation
            }
            it.copy(
                hardwareProfile = profile,
                lastContextBudget = budget,
                activeSessionCache = restored,
                liveMetrics = metrics,
                recommendedThreads = decision.effectiveThreads,
                schedulingDecision = decision,
                modeThreadPreview = computeModePreviewsLocked(profile, metrics.thermalSeverity),
                backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                deviceCapabilities = caps,
                thermalState = thermalState,
                runtimeCapabilities = computeRuntimeCapabilities(),
                lastSessionInvalidation = resolvedInvalidation
            )
        }

        val activeBackendAtStart = resilientBackend.runtimeStatus.value.activeBackend.name
        diagCtrl?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
            eventType = "inference_started",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.NOT_TESTED,
            operationContext = opCtx,
            diagnosticDetails = mapOf(
                "backend" to activeBackendAtStart,
                "actual_backend" to activeBackendAtStart,
                "threads" to decision.effectiveThreads.toString(),
                "prompt_tokens" to budget.promptTokens.toString(),
                "kept_turns" to budget.keptTurns.size.toString()
            )
        )

        val request = GenerationRequest(
            modelId = modelId,
            sessionId = restored?.sessionId,
            systemPrompt = systemPrompt,
            history = budget.keptTurns,
            userPrompt = userPrompt,
            modelFamilyHint = modelFamilyHint,
            maxTokens = maxTokens,
            temperature = temperature,
            threadsOverride = decision.effectiveThreads,
            threadPriority = decision.priorityHint
        )

        val streamStartMs = System.currentTimeMillis()
        var firstTokenRecorded = false

        return resilientBackend.generate(request).onEach { event ->
            val currentBackendName = resilientBackend.runtimeStatus.value.activeBackend.name
            if (event is GenerationEvent.TokenDelta && !firstTokenRecorded) {
                firstTokenRecorded = true
                val ttftMs = (System.currentTimeMillis() - streamStartMs).coerceAtLeast(1L)
                val prefillTps = if (budget.promptTokens > 0 && ttftMs > 0L) {
                    (budget.promptTokens.toDouble() * 1000.0) / ttftMs.toDouble()
                } else {
                    0.0
                }
                diagCtrl?.metrics?.recordDuration(
                    metricId = com.quantchat.diagnostics.DiagnosticMetricId.TIME_TO_FIRST_TOKEN_MS,
                    durationMs = ttftMs,
                    operationId = opCtx?.operationId
                )
                if (prefillTps > 0.0) {
                    diagCtrl?.metrics?.recordGauge(
                        metricId = com.quantchat.diagnostics.DiagnosticMetricId.PROMPT_PROCESSING_TPS,
                        value = prefillTps,
                        operationId = opCtx?.operationId
                    )
                }
                diagCtrl?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "prompt_processed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                    operationContext = opCtx,
                    durationMs = ttftMs,
                    diagnosticDetails = mapOf(
                        "prompt_tokens" to budget.promptTokens.toString(),
                        "ttft_ms" to ttftMs.toString(),
                        "actual_backend" to currentBackendName
                    )
                )
            }
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    versionInfo = resilientBackend.versionInfo,
                    capabilities = resilientBackend.capabilities,
                    runtimeCapabilities = computeRuntimeCapabilities()
                )
            }
            if (event is GenerationEvent.Completed) {
                val saved = if (!event.wasStopped) {
                    sessionManager.persistSessionWithSpec(
                        backend = resilientBackend,
                        threadId = threadId,
                        spec = fpSpec,
                        maxTokens = contextSize,
                        turnCount = budget.keptTurns.size + 1
                    )
                } else {
                    null
                }
                val postMetrics = resourceManager.liveMetrics()
                recordLiveHardwareMetrics(postMetrics, opCtx?.operationId, opCtx)
                recordMemorySnapshot("after", postMetrics, opCtx, mapOf("operation" to "inference_request"))
                if (event.tokensPerSecond > 0f) {
                    diagCtrl?.metrics?.recordGauge(
                        metricId = com.quantchat.diagnostics.DiagnosticMetricId.GENERATION_TPS,
                        value = event.tokensPerSecond.toDouble(),
                        operationId = opCtx?.operationId
                    )
                }
                if (saved != null) {
                    val cacheBytes = File(saved.cacheFilePath).takeIf { it.exists() }?.length()
                    if (cacheBytes != null && cacheBytes > 0L) {
                        diagCtrl?.metrics?.recordGauge(
                            metricId = com.quantchat.diagnostics.DiagnosticMetricId.KV_CACHE_MEMORY_MB,
                            value = cacheBytes.toDouble() / (1024.0 * 1024.0),
                            operationId = opCtx?.operationId
                        )
                    }
                }
                diagCtrl?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = if (event.wasStopped) "inference_stopped" else "inference_completed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = if (event.wasStopped) com.quantchat.diagnostics.DiagnosticResult.RECOVERED else com.quantchat.diagnostics.DiagnosticResult.PASS,
                    errorCode = if (event.wasStopped) com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED else com.quantchat.diagnostics.DiagnosticErrorCode.NONE,
                    operationContext = opCtx,
                    durationMs = event.elapsedMs,
                    diagnosticDetails = mapOf(
                        "tokens_generated" to event.tokenCount.toString(),
                        "backend" to currentBackendName,
                        "actual_backend" to currentBackendName,
                        "generation_tps" to event.tokensPerSecond.toString(),
                        "peak_memory_mb" to peakMemoryMb.get().toString()
                    )
                )
                diagCtrl?.metrics?.incrementCounter(
                    counterName = "inference_completions_total",
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    operationId = opCtx?.operationId
                )
                _snapshot.update {
                    val postDecision = computeDecisionLocked(
                        profile = profile,
                        thermal = postMetrics.thermalSeverity,
                        workload = lastWorkload
                    )
                    it.copy(
                        lifecycleState = resilientBackend.lifecycleState.value,
                        activeSessionCache = saved,
                        liveMetrics = postMetrics,
                        recommendedThreads = postDecision.effectiveThreads,
                        schedulingDecision = postDecision,
                        modeThreadPreview = computeModePreviewsLocked(profile, postMetrics.thermalSeverity),
                        backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                        versionInfo = resilientBackend.versionInfo,
                        capabilities = resilientBackend.capabilities,
                        runtimeCapabilities = computeRuntimeCapabilities()
                    )
                }
            }
        }.catch { err ->
            val currentBackendName = resilientBackend.runtimeStatus.value.activeBackend.name
            if (err is CancellationException || err is EngineError.Cancelled) {
                diagCtrl?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "inference_cancelled",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf("actual_backend" to currentBackendName)
                )
            } else {
                val errCode = when (err) {
                    is EngineError.ThermalShutdown -> com.quantchat.diagnostics.DiagnosticErrorCode.THERMAL_SHUTDOWN
                    is EngineError.ContextOverflow -> com.quantchat.diagnostics.DiagnosticErrorCode.CONTEXT_OVERFLOW
                    else -> com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED
                }
                diagCtrl?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "inference_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = errCode,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf(
                        "actual_backend" to currentBackendName,
                        "error" to (err.message ?: err::class.simpleName.orEmpty())
                    )
                )
            }
            throw err
        }.onCompletion {
            bindOperationContext(null)
        }
    }

    suspend fun stopGeneration() {
        resilientBackend.cancel()
        _snapshot.update {
            it.copy(
                lifecycleState = resilientBackend.lifecycleState.value,
                backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                runtimeCapabilities = computeRuntimeCapabilities()
            )
        }
    }

    suspend fun unloadModel() {
        operationMutex.withLock {
            val diagCtrl = diagnosticController
            val prevModel = synchronized(configLock) { activeModelId } ?: "none"
            val opCtx = diagCtrl?.beginOperation(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                operationName = "model_unload",
                metadata = mapOf("model_id" to prevModel)
            )
            bindOperationContext(opCtx)
            val preMetrics = resourceManager.liveMetrics()
            recordMemorySnapshot("before", preMetrics, opCtx, mapOf("operation" to "model_unload"))
            try {
                resilientBackend.unload()
                synchronized(configLock) {
                    activeModelId = null
                    activeModelFilePath = null
                    activeModelFileSizeBytes = 0L
                    activeModelHeader = null
                    activeModelRole = ModelCapabilityRole.UNKNOWN
                    activeModelRoleReason = null
                }
                val metrics = resourceManager.liveMetrics()
                recordLiveHardwareMetrics(metrics, opCtx?.operationId, opCtx)
                recordMemorySnapshot("after", metrics, opCtx, mapOf("operation" to "model_unload"))
                diagCtrl?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "model_unload_completed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                    operationContext = opCtx
                )
                val probe = _snapshot.value.vulkanCapabilities
                _snapshot.update {
                    it.copy(
                        lifecycleState = resilientBackend.lifecycleState.value,
                        versionInfo = resilientBackend.versionInfo,
                        capabilities = resilientBackend.capabilities,
                        activeSessionCache = null,
                        lastContextBudget = null,
                        liveMetrics = metrics,
                        backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                        gpuOffloadPlan = computeOffloadPlanLocked(metrics, probe),
                        npuCompatibilityReport = null,
                        deviceCapabilities = hardwareManager.getDeviceCapabilities(),
                        mmapLifecycle = MmapLifecycleRegistry.snapshot.value,
                        runtimeCapabilities = computeRuntimeCapabilities(),
                        activeModelRole = ModelCapabilityRole.UNKNOWN,
                        activeModelRoleReason = null,
                        activeModelHeader = null
                    )
                }
            } finally {
                bindOperationContext(null)
            }
        }
    }

    fun isBusy(): Boolean {
        val state = resilientBackend.lifecycleState.value
        val snap = _snapshot.value
        return operationMutex.isLocked ||
            snap.calibrationProgress.running ||
            snap.isBenchmarking ||
            state is EngineLifecycleState.Generating ||
            state is EngineLifecycleState.Benchmarking ||
            state is EngineLifecycleState.LoadingModel ||
            state is EngineLifecycleState.Unloading
    }

    suspend fun unloadModelIfIdle(): IdleUnloadResult {
        val state = resilientBackend.lifecycleState.value
        val snap = _snapshot.value
        val calRunning = snap.calibrationProgress.running
        val benchRunning = snap.isBenchmarking
        val busy = operationMutex.isLocked ||
            calRunning ||
            benchRunning ||
            state is EngineLifecycleState.Generating ||
            state is EngineLifecycleState.Benchmarking ||
            state is EngineLifecycleState.LoadingModel ||
            state is EngineLifecycleState.Unloading
        if (busy) {
            val activeLabel = when {
                calRunning -> "Calibration"
                benchRunning -> "Benchmarking"
                else -> state::class.simpleName
            }
            return IdleUnloadResult.Busy(
                "Engine is currently busy ($activeLabel); retry unload when idle."
            )
        }
        val prevId = synchronized(configLock) { activeModelId }
            ?: (state as? EngineLifecycleState.Ready)?.modelId?.value
        if (prevId == null) {
            return IdleUnloadResult.NoModelLoaded
        }
        unloadModel()
        return IdleUnloadResult.Unloaded(prevId)
    }

    suspend fun tokenizeText(text: String): IntArray {
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE, "tokenize")
        if (resilientBackend.lifecycleState.value !is EngineLifecycleState.Ready) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "tokenization_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.NOT_INITIALIZED,
                operationContext = opCtx
            )
            throw EngineError.UnsupportedCapability(
                capability = "tokenization",
                reason = "Load a local GGUF model before tokenizing text."
            )
        }
        if (!computeRuntimeCapabilities().tokenization) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "tokenization_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.UNSUPPORTED_CAPABILITY,
                operationContext = opCtx
            )
            throw EngineError.UnsupportedCapability(
                capability = "tokenization",
                reason = "Active backend (${resilientBackend.versionInfo.backendId}) does not expose tokenization."
            )
        }
        return try {
            val tokens = resilientBackend.tokenize(text)
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "tokenization_completed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.DEBUG,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "token_count" to tokens.size.toString(),
                    "actual_backend" to resilientBackend.runtimeStatus.value.activeBackend.name
                )
            )
            tokens
        } catch (t: Throwable) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "tokenization_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.NATIVE_RUNTIME_FAULT,
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to (t.message ?: t::class.simpleName.orEmpty()))
            )
            throw t
        }
    }

    suspend fun detokenizeTokens(tokens: IntArray): String {
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE, "detokenize")
        if (resilientBackend.lifecycleState.value !is EngineLifecycleState.Ready) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "detokenization_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.NOT_INITIALIZED,
                operationContext = opCtx
            )
            throw EngineError.UnsupportedCapability(
                capability = "tokenization",
                reason = "Load a local GGUF model before detokenizing tokens."
            )
        }
        if (!computeRuntimeCapabilities().tokenization) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "detokenization_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.UNSUPPORTED_CAPABILITY,
                operationContext = opCtx
            )
            throw EngineError.UnsupportedCapability(
                capability = "tokenization",
                reason = "Active backend (${resilientBackend.versionInfo.backendId}) does not expose detokenization."
            )
        }
        if (tokens.isEmpty()) return ""
        return try {
            val decoded = resilientBackend.detokenize(tokens)
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "detokenization_completed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.DEBUG,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "token_count" to tokens.size.toString(),
                    "decoded_length" to decoded.length.toString()
                )
            )
            decoded
        } catch (t: Throwable) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "detokenization_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.NATIVE_RUNTIME_FAULT,
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to (t.message ?: t::class.simpleName.orEmpty()))
            )
            throw t
        }
    }

    suspend fun runTokenizeRoundTrip(text: String): TokenizeRoundTripResult {
        if (resilientBackend.lifecycleState.value !is EngineLifecycleState.Ready) {
            throw EngineError.UnsupportedCapability(
                capability = "tokenization",
                reason = "Load a local GGUF model before running a tokenizer round-trip."
            )
        }
        if (!computeRuntimeCapabilities().tokenization) {
            throw EngineError.UnsupportedCapability(
                capability = "tokenization",
                reason = "Active backend (${resilientBackend.versionInfo.backendId}) does not support tokenization."
            )
        }
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE, "tokenize_round_trip")
        val startMs = System.currentTimeMillis()
        val ids = resilientBackend.tokenize(text)
        val decoded = if (ids.isEmpty()) "" else resilientBackend.detokenize(ids)
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        diagCtrl?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
            eventType = "tokenization_round_trip_completed",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.PASS,
            operationContext = opCtx,
            durationMs = elapsedMs,
            diagnosticDetails = mapOf(
                "token_count" to ids.size.toString(),
                "exact" to (decoded == text).toString(),
                "actual_backend" to resilientBackend.runtimeStatus.value.activeBackend.name
            )
        )
        return TokenizeRoundTripResult(
            inputText = text,
            tokenIds = ids,
            decodedText = decoded,
            tokenCount = ids.size,
            elapsedMs = elapsedMs,
            roundTripExact = decoded == text
        )
    }

    suspend fun computeContextTokenBreakdown(
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        contextSize: Int
    ): ContextTokenBreakdown {
        val canTokenize = resilientBackend.lifecycleState.value is EngineLifecycleState.Ready &&
            computeRuntimeCapabilities().tokenization
        suspend fun measureTokens(text: String): Int {
            if (text.isBlank()) return 0
            if (canTokenize) {
                val measured = runCatching { resilientBackend.tokenize(text).size }.getOrNull()
                if (measured != null && measured > 0) return measured
            }
            return ((text.length + 3) / 4).coerceAtLeast(1)
        }

        val systemTokens = measureTokens(systemPrompt)
        var historyTokens = 0
        for (turn in history) {
            if (turn.content.isBlank()) continue
            historyTokens += measureTokens("${turn.role}: ${turn.content}") + 4
        }
        val userTokens = measureTokens(userPrompt)
        val total = systemTokens + historyTokens + userTokens
        return ContextTokenBreakdown(
            systemPromptTokens = systemTokens,
            historyTokens = historyTokens,
            userPromptTokens = userTokens,
            totalPromptTokens = total,
            contextLimit = contextSize.coerceAtLeast(1),
            availableGenerationTokens = (contextSize - total).coerceAtLeast(0)
        )
    }

    suspend fun generateEmbedding(text: String): EmbeddingResult {
        if (text.isBlank()) {
            throw EngineError.GenerationFailed("Embedding input text cannot be blank.")
        }
        val preMetrics = resourceManager.liveMetrics()
        val thermalAuto = synchronized(configLock) { autoThermalDownshift }
        if (thermalAuto && preMetrics.thermalSeverity == ThermalSeverity.CRITICAL) {
            throw EngineError.ThermalShutdown(
                thermalStatus = preMetrics.thermalSeverity.statusCode,
                reason = "Device is in CRITICAL thermal state; embedding inference paused."
            )
        }
        val ready = resilientBackend.lifecycleState.value as? EngineLifecycleState.Ready
            ?: throw EngineError.UnsupportedCapability(
                capability = "embeddings",
                reason = "Load a dedicated embedding GGUF model before generating embeddings."
            )
        val currentCaps = computeRuntimeCapabilities()
        if (!currentCaps.embeddings) {
            val (role, reason) = currentActiveRoleInfo()
            val backendLabel = resilientBackend.activeBackendType().label
            throw EngineError.UnsupportedCapability(
                capability = "embeddings",
                reason = reason ?: "Active model (${role.label}) on $backendLabel does not have embeddings enabled."
            )
        }

        return operationMutex.withLock {
            val postThermal = resourceManager.liveMetrics()
            if (thermalAuto && postThermal.thermalSeverity == ThermalSeverity.CRITICAL) {
                throw EngineError.ThermalShutdown(
                    thermalStatus = postThermal.thermalSeverity.statusCode,
                    reason = "Device is in CRITICAL thermal state; embedding inference paused."
                )
            }
            val lockedReady = resilientBackend.lifecycleState.value as? EngineLifecycleState.Ready
                ?: throw EngineError.UnsupportedCapability(
                    capability = "embeddings",
                    reason = "Model unloaded before embedding execution."
                )
            if (!computeRuntimeCapabilities().embeddings) {
                val (role, reason) = currentActiveRoleInfo()
                throw EngineError.UnsupportedCapability(
                    capability = "embeddings",
                    reason = reason ?: "Active model (${role.label}) does not support embeddings."
                )
            }
            val diagCtrl = diagnosticController
            val opCtx = diagCtrl?.beginOperation(com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE, "embedding_request")
            bindOperationContext(opCtx)
            try {
                val startMs = System.currentTimeMillis()
                val vec = resilientBackend.embed(text)
                if (vec.isEmpty()) {
                    diagCtrl?.record(
                        module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                        eventType = "embedding_failed",
                        severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                        result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                        errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.UNSUPPORTED_CAPABILITY,
                        operationContext = opCtx,
                        diagnosticDetails = mapOf("reason" to "empty_vector")
                    )
                    throw EngineError.UnsupportedCapability(
                        capability = "embeddings",
                        reason = "Native backend returned an empty embedding vector for ${lockedReady.config.displayName}."
                    )
                }
                var sumSq = 0.0
                for (v in vec) {
                    val d = v.toDouble()
                    sumSq += d * d
                }
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                diagCtrl?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "embedding_completed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                    operationContext = opCtx,
                    durationMs = elapsed,
                    diagnosticDetails = mapOf(
                        "dimensions" to vec.size.toString(),
                        "actual_backend" to resilientBackend.runtimeStatus.value.activeBackend.name
                    )
                )
                EmbeddingResult(
                    vector = vec,
                    dimensions = vec.size,
                    l2Norm = sqrt(sumSq).toFloat(),
                    elapsedMs = elapsed,
                    modelId = lockedReady.modelId.value,
                    backendId = resilientBackend.versionInfo.backendId
                )
            } finally {
                bindOperationContext(null)
            }
        }
    }

    suspend fun runBenchmark(): BenchmarkResult = operationMutex.withLock {
        val preMetrics = resourceManager.liveMetrics()
        val thermalAuto = synchronized(configLock) { autoThermalDownshift }
        if (thermalAuto && preMetrics.thermalSeverity == ThermalSeverity.CRITICAL) {
            throw EngineError.ThermalShutdown(
                thermalStatus = preMetrics.thermalSeverity.statusCode,
                reason = "Benchmark stopped by Thermal Guard (CRITICAL). Wait for device to cool."
            )
        }
        if (thermalAuto && preMetrics.thermalSeverity == ThermalSeverity.SEVERE) {
            throw EngineError.GenerationFailed(
                "Benchmark paused by Thermal Guard (${preMetrics.thermalSeverity.label}). Wait for device to cool."
            )
        }
        if (resilientBackend.lifecycleState.value !is EngineLifecycleState.Ready) {
            throw EngineError.UnsupportedCapability(
                capability = "benchmarking",
                reason = "Load a compatible generative GGUF model before running benchmark."
            )
        }
        if (!computeRuntimeCapabilities().benchmarking) {
            val (role, reason) = currentActiveRoleInfo()
            throw EngineError.UnsupportedCapability(
                capability = "benchmarking",
                reason = reason ?: "Active model (${role.label}) does not support generative benchmarking."
            )
        }
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE, "benchmark")
        bindOperationContext(opCtx)
        _snapshot.update { it.copy(isBenchmarking = true) }
        try {
            val activeThreads = _snapshot.value.schedulingDecision?.effectiveThreads
                ?: _snapshot.value.recommendedThreads
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "benchmark_started",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.NOT_TESTED,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "threads" to activeThreads.toString(),
                    "actual_backend" to resilientBackend.runtimeStatus.value.activeBackend.name
                )
            )
            val result = resilientBackend.benchmarkWithThreads(
                threads = activeThreads,
                prefillTokens = 64,
                decodeTokens = 24
            )
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "benchmark_completed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = opCtx,
                durationMs = result.elapsedMs,
                diagnosticDetails = mapOf(
                    "prefill_tps" to result.prefillTokensPerSec.toString(),
                    "decode_tps" to result.decodeTokensPerSec.toString(),
                    "actual_backend" to resilientBackend.runtimeStatus.value.activeBackend.name
                )
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    lastBenchmark = result,
                    liveMetrics = resourceManager.liveMetrics(),
                    isBenchmarking = false,
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    runtimeCapabilities = computeRuntimeCapabilities()
                )
            }
            result
        } catch (e: CancellationException) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "benchmark_cancelled",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED,
                operationContext = opCtx
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    isBenchmarking = false,
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    runtimeCapabilities = computeRuntimeCapabilities()
                )
            }
            throw e
        } catch (e: EngineError) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = if (e is EngineError.Cancelled) "benchmark_cancelled" else "benchmark_failed",
                severity = if (e is EngineError.Cancelled) {
                    com.quantchat.diagnostics.DiagnosticSeverity.INFO
                } else {
                    com.quantchat.diagnostics.DiagnosticSeverity.ERROR
                },
                result = if (e is EngineError.Cancelled) {
                    com.quantchat.diagnostics.DiagnosticResult.RECOVERED
                } else {
                    com.quantchat.diagnostics.DiagnosticResult.FAIL
                },
                errorCode = if (e is EngineError.Cancelled) {
                    com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED
                } else {
                    com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED
                },
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to e.message)
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    isBenchmarking = false,
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    runtimeCapabilities = computeRuntimeCapabilities()
                )
            }
            throw e
        } catch (e: Exception) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "benchmark_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to (e.message ?: e::class.simpleName.orEmpty()))
            )
            _snapshot.update { it.copy(isBenchmarking = false) }
            throw e
        } finally {
            bindOperationContext(null)
        }
    }

    suspend fun cancelBenchmark() {
        resilientBackend.cancel()
        _snapshot.update {
            it.copy(
                lifecycleState = resilientBackend.lifecycleState.value,
                isBenchmarking = false,
                backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                runtimeCapabilities = computeRuntimeCapabilities()
            )
        }
    }

    suspend fun calibrateOptimalThreads(): ThreadCalibrationResult = operationMutex.withLock {
        val preMetrics = resourceManager.liveMetrics()
        val thermalAuto = synchronized(configLock) { autoThermalDownshift }
        if (thermalAuto && (preMetrics.thermalSeverity == ThermalSeverity.SEVERE ||
                preMetrics.thermalSeverity == ThermalSeverity.CRITICAL)
        ) {
            throw EngineError.GenerationFailed(
                "Calibration paused by Thermal Guard (${preMetrics.thermalSeverity.label}). Non-essential sweeps suspended."
            )
        }
        val diagCtrl = diagnosticController
        val opCtx = diagCtrl?.beginOperation(com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER, "thread_calibration")
        bindOperationContext(opCtx)
        calibrationCancelRequested = false
        val profile = _snapshot.value.hardwareProfile ?: hardwareManager.probeHardware(resilientBackend.capabilities)
        val candidates = resourceManager.buildCalibrationCandidates(profile)
        val collected = mutableListOf<ThreadCalibrationEntry>()

        diagCtrl?.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER,
            eventType = "calibration_started",
            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
            result = com.quantchat.diagnostics.DiagnosticResult.NOT_TESTED,
            operationContext = opCtx,
            diagnosticDetails = mapOf("candidates" to candidates.joinToString(","))
        )

        _snapshot.update {
            it.copy(
                isBenchmarking = true,
                hardwareProfile = profile,
                calibrationProgress = CalibrationProgress(
                    running = true,
                    currentThreads = candidates.firstOrNull(),
                    stepIndex = 0,
                    totalSteps = candidates.size,
                    completedEntries = emptyList()
                )
            )
        }

        try {
            candidates.forEachIndexed { index, threadCount ->
                val loopThermal = resourceManager.liveMetrics().thermalSeverity
                if (calibrationCancelRequested || (synchronized(configLock) { autoThermalDownshift } &&
                        (loopThermal == ThermalSeverity.SEVERE || loopThermal == ThermalSeverity.CRITICAL))
                ) {
                    throw CancellationException("Thread calibration paused due to ${loopThermal.label} thermal state.")
                }
                _snapshot.update {
                    it.copy(
                        calibrationProgress = CalibrationProgress(
                            running = true,
                            currentThreads = threadCount,
                            stepIndex = index + 1,
                            totalSteps = candidates.size,
                            completedEntries = collected.toList()
                        )
                    )
                }

                val benchResult = resilientBackend.benchmarkWithThreads(
                    threads = threadCount,
                    prefillTokens = 48,
                    decodeTokens = 20
                )

                if (calibrationCancelRequested) {
                    throw CancellationException("Thread calibration cancelled.")
                }

                val entry = resourceManager.scoreCalibrationEntry(threadCount, benchResult)
                collected += entry
                _snapshot.update {
                    it.copy(
                        lastBenchmark = benchResult,
                        liveMetrics = resourceManager.liveMetrics(),
                        calibrationProgress = CalibrationProgress(
                            running = true,
                            currentThreads = threadCount,
                            stepIndex = index + 1,
                            totalSteps = candidates.size,
                            completedEntries = collected.toList()
                        )
                    )
                }
            }

            val best = collected.maxWithOrNull(
                compareBy<ThreadCalibrationEntry> { it.compositeScore }
                    .thenByDescending { -it.threads }
            ) ?: throw EngineError.GenerationFailed("No calibration results collected.")

            val calibrationResult = ThreadCalibrationResult(
                deviceSignature = profile.deviceTopologySignature,
                optimalThreads = best.threads,
                entries = collected.toList(),
                calibratedAtMs = System.currentTimeMillis()
            )

            synchronized(configLock) {
                calibratedOptimalThreads = best.threads
                calibratedDeviceSignature = profile.deviceTopologySignature
            }

            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER,
                eventType = "calibration_completed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                operationContext = opCtx,
                diagnosticDetails = mapOf(
                    "optimal_threads" to best.threads.toString(),
                    "composite_score" to best.compositeScore.toString()
                )
            )

            val updatedDecision = computeDecisionLocked(
                profile = profile,
                thermal = resourceManager.liveMetrics().thermalSeverity,
                workload = lastWorkload
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    isBenchmarking = false,
                    lastCalibration = calibrationResult,
                    calibrationProgress = CalibrationProgress(
                        running = false,
                        currentThreads = null,
                        stepIndex = candidates.size,
                        totalSteps = candidates.size,
                        completedEntries = collected.toList()
                    ),
                    recommendedThreads = updatedDecision.effectiveThreads,
                    schedulingDecision = updatedDecision,
                    modeThreadPreview = computeModePreviewsLocked(profile, resourceManager.liveMetrics().thermalSeverity)
                )
            }
            calibrationResult
        } catch (e: CancellationException) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER,
                eventType = "calibration_cancelled",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.OPERATION_CANCELLED,
                operationContext = opCtx
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    isBenchmarking = false,
                    calibrationProgress = CalibrationProgress(
                        running = false,
                        completedEntries = collected.toList()
                    )
                )
            }
            throw e
        } catch (e: EngineError) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER,
                eventType = "calibration_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to e.message)
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    isBenchmarking = false,
                    calibrationProgress = CalibrationProgress(running = false)
                )
            }
            throw e
        } catch (e: Exception) {
            diagCtrl?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.CPU_MANAGER,
                eventType = "calibration_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.GENERATION_FAILED,
                operationContext = opCtx,
                diagnosticDetails = mapOf("error" to (e.message ?: e::class.simpleName.orEmpty()))
            )
            _snapshot.update {
                it.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    isBenchmarking = false,
                    calibrationProgress = CalibrationProgress(running = false)
                )
            }
            throw e
        } finally {
            calibrationCancelRequested = false
            bindOperationContext(null)
        }
    }

    suspend fun cancelCalibration() {
        calibrationCancelRequested = true
        resilientBackend.cancel()
    }

    fun invalidateThreadSession(threadId: String) {
        sessionManager.invalidateThread(threadId)
        _snapshot.update { current ->
            current.copy(
                activeSessionCache = if (current.activeSessionCache?.threadId == threadId) null else current.activeSessionCache,
                lastContextBudget = if (current.activeSessionCache?.threadId == threadId) null else current.lastContextBudget,
                lastSessionInvalidation = if (current.lastSessionInvalidation?.threadId == threadId) null else current.lastSessionInvalidation
            )
        }
    }

    fun clearSessionInvalidationNotice(threadId: String? = null) {
        _snapshot.update { current ->
            if (threadId == null || current.lastSessionInvalidation?.threadId == threadId) {
                current.copy(lastSessionInvalidation = null)
            } else {
                current
            }
        }
    }

    private fun buildSessionFingerprintSpec(
        modelId: ModelId,
        contextSize: Int,
        systemPrompt: String
    ): KvCacheFingerprintSpec {
        val (header, filePath, fileSizeBytes) = synchronized(configLock) {
            Triple(activeModelHeader, activeModelFilePath, activeModelFileSizeBytes)
        }
        val readyState = resilientBackend.lifecycleState.value as? EngineLifecycleState.Ready
        val details = readyState?.modelDetails
        val verifiedShaPrefix = filePath?.takeIf { it.isNotBlank() }?.let { path ->
            runCatching {
                DownloadCheckpointStore.readVerifiedManifest(File(path))?.actualSha256?.take(16)
            }.getOrNull()
        }
        return sessionManager.buildFingerprintSpec(
            modelId = modelId,
            contextSize = contextSize,
            systemPrompt = systemPrompt,
            modelVersion = header?.modelVersion,
            modelFileSizeBytes = fileSizeBytes,
            modelSha256Prefix = verifiedShaPrefix,
            ggufVersion = header?.ggufVersion,
            architecture = header?.architecture ?: details?.architecture,
            tokenizerModel = header?.tokenizerModel ?: details?.rawMetadata?.get("tokenizer.ggml.model"),
            vocabSize = header?.vocabSize ?: details?.vocabSize,
            chatTemplateSha256 = header?.chatTemplateSha256,
            batchSize = readyState?.config?.batchSize ?: 512,
            kvFormat = KvCacheFingerprintSpec.DEFAULT_KV_FORMAT,
            backendType = resilientBackend.activeBackendType().name
        )
    }

    fun syncBackendState() {
        recomputeSchedulingSnapshot()
    }

    private fun updateThermalInSnapshot(severity: ThermalSeverity) {
        val thermalAuto = synchronized(configLock) { autoThermalDownshift }
        if (thermalAuto && (severity == ThermalSeverity.SEVERE || severity == ThermalSeverity.CRITICAL)) {
            calibrationCancelRequested = true
        }
        val caps = hardwareManager.getDeviceCapabilities()
        var effectiveThreadsAfterThermal: Int? = null
        _snapshot.update { current ->
            val currentMetrics = current.liveMetrics ?: resourceManager.liveMetrics()
            val updatedMetrics = currentMetrics.copy(thermalSeverity = severity)
            val profile = current.hardwareProfile
            val probe = profile?.vulkanCapabilities ?: current.vulkanCapabilities
            val offloadPlan = computeOffloadPlanLocked(updatedMetrics, probe)
            if (profile == null) {
                val thermalState = buildThermalStateLocked(severity, caps, updatedMetrics, current.recommendedThreads)
                effectiveThreadsAfterThermal = current.recommendedThreads.coerceAtMost(thermalState.threadCap)
                current.copy(
                    liveMetrics = updatedMetrics,
                    requestedScheduleMode = requestedMode,
                    autoThermalDownshift = autoThermalDownshift,
                    gpuOffloadPlan = offloadPlan,
                    deviceCapabilities = caps,
                    thermalState = thermalState
                )
            } else {
                val decision = computeDecisionLocked(profile, severity, lastWorkload)
                effectiveThreadsAfterThermal = decision.effectiveThreads
                val thermalState = buildThermalStateLocked(severity, caps, updatedMetrics, decision.effectiveThreads)
                current.copy(
                    liveMetrics = updatedMetrics,
                    recommendedThreads = decision.effectiveThreads,
                    requestedScheduleMode = requestedMode,
                    autoThermalDownshift = autoThermalDownshift,
                    schedulingDecision = decision,
                    modeThreadPreview = computeModePreviewsLocked(profile, severity),
                    gpuOffloadPlan = offloadPlan,
                    deviceCapabilities = caps,
                    thermalState = thermalState
                )
            }
        }
        if (thermalAuto && severity.statusCode >= ThermalSeverity.MODERATE.statusCode) {
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.THERMAL_MANAGER,
                eventType = "thermal_thread_downshift",
                severity = if (severity == ThermalSeverity.CRITICAL) {
                    com.quantchat.diagnostics.DiagnosticSeverity.CRITICAL
                } else {
                    com.quantchat.diagnostics.DiagnosticSeverity.WARNING
                },
                result = com.quantchat.diagnostics.DiagnosticResult.WARNING,
                errorCode = if (severity == ThermalSeverity.CRITICAL) {
                    com.quantchat.diagnostics.DiagnosticErrorCode.THERMAL_SHUTDOWN
                } else {
                    com.quantchat.diagnostics.DiagnosticErrorCode.THERMAL_THROTTLED
                },
                diagnosticDetails = mapOf(
                    "severity" to severity.name,
                    "effective_threads" to (effectiveThreadsAfterThermal?.toString() ?: "unchanged"),
                    "non_essential_paused" to (severity.statusCode >= ThermalSeverity.SEVERE.statusCode).toString()
                )
            )
        }
        if (thermalAuto && severity == ThermalSeverity.CRITICAL) {
            triggerCriticalThermalRelease()
        }
    }

    private fun triggerCriticalThermalRelease() {
        if (emergencyThermalJob?.isActive == true) return
        emergencyThermalJob = orchestratorScope.launch {
            runCatching { resilientBackend.cancel() }
            val hasLoadedResources = synchronized(configLock) { activeModelId != null } ||
                resilientBackend.lifecycleState.value is EngineLifecycleState.Ready ||
                resilientBackend.lifecycleState.value is EngineLifecycleState.Generating ||
                resilientBackend.lifecycleState.value is EngineLifecycleState.LoadingModel
            if (hasLoadedResources) {
                runCatching { unloadModel() }
            }
            emergencyReleaseCount++
            lastThermalEventNote = "CRITICAL thermal status: stopped active inference and released model memory."
            diagnosticController?.recordImmediate(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.THERMAL_MANAGER,
                eventType = "thermal_protection_action",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.CRITICAL,
                result = com.quantchat.diagnostics.DiagnosticResult.RECOVERED,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.THERMAL_SHUTDOWN,
                diagnosticDetails = mapOf(
                    "action" to if (hasLoadedResources) "cancel_and_unload_model" else "cancel_active_tasks",
                    "release_count" to emergencyReleaseCount.toString()
                )
            )
            val metrics = resourceManager.liveMetrics()
            val caps = hardwareManager.getDeviceCapabilities()
            val (role, reason) = currentActiveRoleInfo()
            _snapshot.update { current ->
                current.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    liveMetrics = metrics,
                    deviceCapabilities = caps,
                    thermalState = buildThermalStateLocked(
                        severity = metrics.thermalSeverity,
                        caps = caps,
                        metrics = metrics,
                        fallbackThreads = 1
                    ),
                    runtimeCapabilities = computeRuntimeCapabilities(),
                    activeModelRole = role,
                    activeModelRoleReason = reason
                )
            }
        }
    }

    private fun recomputeSchedulingSnapshot() {
        val metrics = resourceManager.liveMetrics()
        val caps = hardwareManager.getDeviceCapabilities()
        val (role, reason) = currentActiveRoleInfo()
        _snapshot.update { current ->
            val profile = current.hardwareProfile
            val probe = profile?.vulkanCapabilities ?: current.vulkanCapabilities
            val npuProbe = profile?.npuCapabilities ?: current.npuCapabilities
            val offloadPlan = computeOffloadPlanLocked(metrics, probe)
            val compatReport = computeCompatibilityReportLocked(npuProbe, probe)
            if (profile == null) {
                val thermalState = buildThermalStateLocked(metrics.thermalSeverity, caps, metrics, current.recommendedThreads)
                current.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    liveMetrics = metrics,
                    requestedScheduleMode = requestedMode,
                    autoThermalDownshift = autoThermalDownshift,
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    gpuOffloadPlan = offloadPlan,
                    acceleratorPreference = acceleratorPreference,
                    autoGpuLayerOffload = autoGpuLayerOffload,
                    manualGpuLayers = manualGpuLayers,
                    npuCapabilities = npuProbe,
                    npuCompatibilityReport = compatReport,
                    deviceCapabilities = caps,
                    thermalState = thermalState,
                    runtimeCapabilities = computeRuntimeCapabilities(),
                    activeModelRole = role,
                    activeModelRoleReason = reason,
                    activeModelHeader = synchronized(configLock) { activeModelHeader }
                )
            } else {
                val decision = computeDecisionLocked(profile, metrics.thermalSeverity, lastWorkload)
                val thermalState = buildThermalStateLocked(metrics.thermalSeverity, caps, metrics, decision.effectiveThreads)
                current.copy(
                    lifecycleState = resilientBackend.lifecycleState.value,
                    versionInfo = resilientBackend.versionInfo,
                    capabilities = resilientBackend.capabilities,
                    liveMetrics = metrics,
                    recommendedThreads = decision.effectiveThreads,
                    requestedScheduleMode = requestedMode,
                    autoThermalDownshift = autoThermalDownshift,
                    schedulingDecision = decision,
                    modeThreadPreview = computeModePreviewsLocked(profile, metrics.thermalSeverity),
                    backendRuntimeStatus = resilientBackend.runtimeStatus.value,
                    vulkanCapabilities = probe,
                    gpuOffloadPlan = offloadPlan,
                    acceleratorPreference = acceleratorPreference,
                    autoGpuLayerOffload = autoGpuLayerOffload,
                    manualGpuLayers = manualGpuLayers,
                    npuCapabilities = npuProbe,
                    npuCompatibilityReport = compatReport,
                    deviceCapabilities = caps,
                    thermalState = thermalState,
                    runtimeCapabilities = computeRuntimeCapabilities(),
                    activeModelRole = role,
                    activeModelRoleReason = reason,
                    activeModelHeader = synchronized(configLock) { activeModelHeader }
                )
            }
        }
    }

    private fun buildThermalStateLocked(
        severity: ThermalSeverity,
        caps: DeviceCapabilities?,
        metrics: LiveDeviceMetrics?,
        fallbackThreads: Int
    ): ThermalRuntimeActionState = synchronized(configLock) {
        ThermalGovernor.evaluate(
            severity = severity,
            deviceCapabilities = caps,
            liveMetrics = metrics,
            autoProtectionEnabled = autoThermalDownshift,
            requestedThreads = manualThreadsOverride ?: fallbackThreads.coerceAtLeast(1),
            emergencyReleaseCount = emergencyReleaseCount,
            lastThermalEventNote = lastThermalEventNote
        )
    }

    private fun computeCompatibilityReportLocked(
        npuProbe: NpuProbeResult?,
        vulkanProbe: VulkanProbeResult?
    ): NpuCompatibilityReport? = synchronized(configLock) {
        val modelId = activeModelId ?: return@synchronized null
        val path = activeModelFilePath ?: return@synchronized null
        val routedTarget = if (acceleratorPreference != AcceleratorPreference.CPU_ONLY &&
            vulkanProbe?.isUsableForInference == true
        ) {
            "Vulkan GPU (${vulkanProbe.deviceName ?: "GPU"})"
        } else {
            "CPU"
        }
        NpuCompatibilityEvaluator.evaluate(
            modelId = modelId,
            filePath = path,
            header = activeModelHeader,
            npuProbe = npuProbe,
            routedFallbackTarget = routedTarget,
            npuBackend = npuBackend ?: resilientBackend.npuInferenceBackend()
        )
    }

    private fun computeOffloadPlanLocked(
        metrics: LiveDeviceMetrics,
        probe: VulkanProbeResult?
    ): GpuOffloadPlan = synchronized(configLock) {
        GpuOffloadPlanner.planOffload(
            fileSizeBytes = activeModelFileSizeBytes,
            header = activeModelHeader,
            contextSize = activeModelContextSize,
            availableRamMb = metrics.availableRamMb,
            lowMemory = metrics.lowMemory,
            vulkanProbe = probe,
            preference = acceleratorPreference,
            autoOffload = autoGpuLayerOffload,
            manualLayersOverride = manualGpuLayers,
            thermalSeverity = if (autoThermalDownshift) metrics.thermalSeverity else ThermalSeverity.NOMINAL
        )
    }

    private fun computeDecisionLocked(
        profile: DeviceHardwareProfile,
        thermal: ThermalSeverity,
        workload: WorkloadClass
    ): ThreadSchedulingDecision = synchronized(configLock) {
        val validCalibration = if (calibratedDeviceSignature == null ||
            calibratedDeviceSignature == profile.deviceTopologySignature
        ) {
            calibratedOptimalThreads
        } else {
            null
        }
        resourceManager.resolveSchedulingDecision(
            profile = profile,
            requestedMode = requestedMode,
            autoThermalDownshift = autoThermalDownshift,
            thermal = thermal,
            workload = workload,
            calibratedOptimalThreads = validCalibration,
            manualThreadsOverride = manualThreadsOverride
        )
    }

    private fun computeModePreviewsLocked(
        profile: DeviceHardwareProfile,
        thermal: ThermalSeverity
    ): Map<CpuScheduleMode, Int> = synchronized(configLock) {
        val validCalibration = if (calibratedDeviceSignature == null ||
            calibratedDeviceSignature == profile.deviceTopologySignature
        ) {
            calibratedOptimalThreads
        } else {
            null
        }
        CpuScheduleMode.entries.associateWith { mode ->
            resourceManager.resolveSchedulingDecision(
                profile = profile,
                requestedMode = mode,
                autoThermalDownshift = false,
                thermal = thermal,
                workload = WorkloadClass.STANDARD,
                calibratedOptimalThreads = validCalibration,
                manualThreadsOverride = null
            ).effectiveThreads
        }
    }
}
