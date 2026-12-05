package com.example.data

import android.content.Context
import com.quantchat.diagnostics.AgentDiagnosticTracker
import com.quantchat.diagnostics.DefaultDiagnosticController
import com.quantchat.diagnostics.DefaultMetricsCollector
import com.quantchat.diagnostics.DiagnosticBundleExporter
import com.quantchat.diagnostics.DiagnosticCapabilities
import com.quantchat.diagnostics.DiagnosticController
import com.quantchat.diagnostics.DiagnosticDeviceState
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticExportResult
import com.quantchat.diagnostics.DiagnosticHealth
import com.quantchat.diagnostics.DiagnosticModule
import com.quantchat.diagnostics.DiagnosticOperationContext
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticRuntimeInfo
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticStorage
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.diagnostics.MetricsCollector
import com.quantchat.diagnostics.NativeLogFileManager
import com.quantchat.diagnostics.SqliteDiagnosticStorage
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.vulkan.VulkanNativeBridge
import com.quantchat.engine.vulkan.VulkanNativeDiagnosticAdapter
import com.quantchat.hardware.ThermalSeverity
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.model.StorageSpaceSnapshot
import com.quantchat.resource.AdmissionVerdict
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.server.LocalServerState
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Coordinates subsystem registration, SQLite diagnostic persistence, metrics collection,
 * rotating native logs, and bundle export for QuantChat's Diagnostics System inside :app.
 * Strictly reports real initialization and readiness state without fabricating PASS on registration.
 */
class QuantDiagnosticCoordinator(
    private val orchestratorSnapshotProvider: () -> OrchestratorSnapshot,
    private val runtimeStateProvider: () -> LocalRuntimeState,
    private val localWeightsProvider: () -> List<LocalWeightFile>,
    private val storageSnapshotProvider: () -> StorageSpaceSnapshot,
    private val activeDownloadProvider: () -> ActiveDownloadState,
    private val localServerStateProvider: () -> LocalServerState,
    private val backgroundStatusProvider: () -> BackgroundServicesStatus,
    context: Context? = null
) {
    private val appContext: Context? = context?.applicationContext

    val diagnosticStorage: DiagnosticStorage? = appContext?.let { ctx ->
        runCatching { SqliteDiagnosticStorage(ctx) }.getOrNull()
    }

    val nativeLogManager: NativeLogFileManager? = appContext?.let { ctx ->
        val dir = File(ctx.filesDir, "diagnostics/native_logs")
        NativeLogFileManager(logDirectory = dir)
    }

    val metricsCollector: MetricsCollector = DefaultMetricsCollector(
        storage = diagnosticStorage
    )

    val controller: DiagnosticController = DefaultDiagnosticController(
        appVersion = AppReleaseInfo.versionName,
        runtimeVersion = "quantchat-orchestrator-1",
        deviceStateProvider = { snapshotDeviceState() },
        storage = diagnosticStorage,
        metrics = metricsCollector,
        nativeLogManager = nativeLogManager
    )

    val bundleExporter: DiagnosticBundleExporter = DiagnosticBundleExporter(
        controller = controller,
        storage = diagnosticStorage,
        metricsCollector = metricsCollector,
        nativeLogManager = nativeLogManager
    )

    val agentDiagnosticTracker: AgentDiagnosticTracker = AgentDiagnosticTracker(controller)

    val healthSnapshotFlow: StateFlow<Map<DiagnosticSubsystem, DiagnosticHealth>>
        get() = controller.registry.healthSnapshotFlow

    init {
        if (nativeLogManager != null && VulkanNativeBridge.isLibraryAvailable()) {
            val cppLogDir = File(appContext!!.filesDir, "diagnostics/native_logs")
            cppLogDir.mkdirs()
            runCatching { VulkanNativeBridge.configureNativeLogging(cppLogDir) }
        }
        controller.registerNativeAdapter(VulkanNativeDiagnosticAdapter())
        registerAllCanonicalSubsystems()
    }

    fun refreshAllSubsystems() {
        controller.refreshSubsystemHealth(null)
    }

    fun drainNativeDiagnostics(context: DiagnosticOperationContext? = null): Int =
        controller.drainNativeAdapters(context)

    fun recordAgentWorkflowAttempt(workflowName: String): DiagnosticOperationContext {
        val opCtx = controller.beginOperation(
            module = DiagnosticSubsystem.AGENT_MANAGER,
            operationName = "agent_workflow",
            metadata = mapOf("workflow" to workflowName)
        )
        controller.record(
            module = DiagnosticSubsystem.AGENT_MANAGER,
            eventType = "agent_workflow_unavailable",
            severity = DiagnosticSeverity.WARNING,
            result = DiagnosticResult.NOT_AVAILABLE,
            errorCode = DiagnosticErrorCode.SUBSYSTEM_UNAVAILABLE,
            operationContext = opCtx,
            diagnosticDetails = mapOf(
                "reason" to "Agent Manager is not implemented in this version"
            )
        )
        return opCtx
    }

    suspend fun exportDiagnosticBundle(
        outputDirectory: File? = null,
        zipOutputFile: File? = null
    ): DiagnosticExportResult {
        val targetDir = outputDirectory ?: File(
            appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp"),
            "diagnostic_bundle_${System.currentTimeMillis()}"
        )
        val snap = orchestratorSnapshotProvider()
        val rt = runtimeStateProvider()
        val activeModelName = (rt as? LocalRuntimeState.Ready)?.file?.displayFileName
            ?: snap.activeModelHeader?.modelName
        val runtimeInfo = DiagnosticRuntimeInfo(
            appVersion = AppReleaseInfo.versionName,
            appVersionCode = AppReleaseInfo.versionCode,
            runtimeVersion = "quantchat-orchestrator-1",
            gitCommit = AppReleaseInfo.gitSha,
            activeBackend = snap.backendRuntimeStatus.activeBackend.name,
            activeModelName = activeModelName,
            activeModelRole = snap.activeModelRole.name
        )
        return bundleExporter.exportBundle(
            outputDirectory = targetDir,
            runtimeInfo = runtimeInfo,
            zipOutputFile = zipOutputFile
        )
    }

    fun shutdown() {
        if (VulkanNativeBridge.isLibraryAvailable()) {
            runCatching { VulkanNativeBridge.shutdownNativeLogging() }
        }
        controller.shutdown()
    }

    private fun snapshotDeviceState(): DiagnosticDeviceState {
        val snap = orchestratorSnapshotProvider()
        val bg = backgroundStatusProvider()
        return DiagnosticDeviceState(
            availableRamMb = snap.liveMetrics?.availableRamMb,
            thermalStatusCode = snap.liveMetrics?.thermalSeverity?.statusCode,
            activeBackend = snap.backendRuntimeStatus.activeBackend.name,
            isAppForeground = bg.appInForeground
        )
    }

    private fun registerAllCanonicalSubsystems() {
        val modules: List<DiagnosticModule> = listOf(
            // 1. CPU Manager
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.CPU_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("cpu_topology", "thread_scheduler")
                )
            ) {
                val snap = orchestratorSnapshotProvider()
                val profile = snap.hardwareProfile
                val decision = snap.schedulingDecision
                if (profile == null) {
                    DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.CPU_MANAGER,
                        registered = true,
                        initialized = false,
                        status = DiagnosticResult.NOT_TESTED,
                        lastErrorCode = DiagnosticErrorCode.NOT_INITIALIZED,
                        summary = "CPU topology not yet probed"
                    )
                } else {
                    DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.CPU_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "${profile.cpuClusters.topologyLabel} · ${decision?.effectiveThreads ?: snap.recommendedThreads}T",
                        details = mapOf(
                            "cores" to profile.cpuClusters.totalCores.toString(),
                            "simd" to profile.cpuFeatures.sorted().joinToString(",").ifEmpty { "none" }
                        )
                    )
                }
            },

            // 2. GPU / Vulkan Backend
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    supportsNativeEvents = true,
                    declaredChecks = setOf("jni_library_load", "vulkan_probe")
                )
            ) {
                val snap = orchestratorSnapshotProvider()
                val probe = snap.vulkanCapabilities
                val nativeLoaded = VulkanNativeBridge.isLibraryAvailable()
                when {
                    probe == null -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                        registered = true,
                        initialized = false,
                        status = DiagnosticResult.NOT_TESTED,
                        lastErrorCode = if (nativeLoaded) null else DiagnosticErrorCode.SUBSYSTEM_UNAVAILABLE,
                        summary = if (nativeLoaded) "Native Vulkan library loaded; awaiting probe" else "Vulkan JNI probe not executed yet"
                    )
                    probe.isUsableForInference -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = probe.selfTestSummary,
                        details = mapOf(
                            "device" to (probe.deviceName ?: "Vulkan GPU"),
                            "api" to (probe.vulkanApiVersionLabel ?: probe.systemVulkanVersion)
                        )
                    )
                    else -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.NOT_AVAILABLE,
                        lastErrorCode = DiagnosticErrorCode.GPU_BACKEND_FAILED,
                        summary = probe.reason ?: probe.selfTestSummary
                    )
                }
            },

            // 3. Memory Manager
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.MEMORY_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("process_memory_probe", "five_term_admission")
                )
            ) {
                val snap = orchestratorSnapshotProvider()
                val metrics = snap.liveMetrics
                val admission = snap.lastAdmission
                when {
                    metrics == null -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.MEMORY_MANAGER,
                        registered = true,
                        initialized = false,
                        status = DiagnosticResult.NOT_TESTED,
                        lastErrorCode = DiagnosticErrorCode.NOT_INITIALIZED,
                        summary = "Memory telemetry not sampled yet"
                    )
                    metrics.lowMemory || admission?.verdict == AdmissionVerdict.BLOCKED -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.MEMORY_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.WARNING,
                        lastErrorCode = DiagnosticErrorCode.INSUFFICIENT_MEMORY,
                        summary = admission?.blockReason ?: "Low OS memory headroom (${metrics.availableRamMb}MB free)"
                    )
                    else -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.MEMORY_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "${metrics.availableRamMb}MB free / ${metrics.totalRamMb}MB total"
                    )
                }
            },

            // 4. Thermal Manager
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.THERMAL_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("power_manager_thermal")
                )
            ) {
                val snap = orchestratorSnapshotProvider()
                val metrics = snap.liveMetrics
                val thermal = snap.thermalState
                when {
                    metrics == null -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.THERMAL_MANAGER,
                        registered = true,
                        initialized = false,
                        status = DiagnosticResult.NOT_TESTED,
                        lastErrorCode = DiagnosticErrorCode.NOT_INITIALIZED,
                        summary = "Thermal monitor not sampled yet"
                    )
                    thermal.severity == ThermalSeverity.UNAVAILABLE -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.THERMAL_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.NOT_AVAILABLE,
                        lastErrorCode = DiagnosticErrorCode.SUBSYSTEM_UNAVAILABLE,
                        summary = "PowerManager thermal API unavailable"
                    )
                    thermal.inferenceBlocked -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.THERMAL_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.FAIL,
                        lastErrorCode = DiagnosticErrorCode.THERMAL_SHUTDOWN,
                        summary = thermal.lastThermalEventNote ?: "Critical thermal shutdown"
                    )
                    thermal.severity.statusCode >= 2 -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.THERMAL_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.WARNING,
                        lastErrorCode = DiagnosticErrorCode.THERMAL_THROTTLED,
                        summary = thermal.lastThermalEventNote ?: "Thermal throttling active"
                    )
                    else -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.THERMAL_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "Thermal ${thermal.severity.label}"
                    )
                }
            },

            // 5. Inference Engine
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.INFERENCE_ENGINE,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    supportsLatencyMetrics = true,
                    declaredChecks = setOf("engine_lifecycle")
                )
            ) {
                val snap = orchestratorSnapshotProvider()
                val rt = runtimeStateProvider()
                when (val lc = snap.lifecycleState) {
                    is EngineLifecycleState.Uninitialized -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.INFERENCE_ENGINE,
                        registered = true,
                        initialized = false,
                        status = DiagnosticResult.NOT_TESTED,
                        lastErrorCode = DiagnosticErrorCode.NOT_INITIALIZED,
                        summary = "Engine not initialized yet"
                    )
                    is EngineLifecycleState.Faulted -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.INFERENCE_ENGINE,
                        registered = true,
                        initialized = false,
                        status = DiagnosticResult.FAIL,
                        lastErrorCode = DiagnosticErrorCode.GENERATION_FAILED,
                        summary = lc.error.message
                    )
                    else -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.INFERENCE_ENGINE,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "Lifecycle=${lc::class.simpleName} · Backend=${snap.backendRuntimeStatus.activeBackend.label} · Ui=${rt::class.simpleName}"
                    )
                }
            },

            // 6. Session Manager
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.SESSION_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("kv_manifest_cache")
                )
            ) {
                val snap = orchestratorSnapshotProvider()
                val cache = snap.activeSessionCache
                val invalidation = snap.lastSessionInvalidation
                when {
                    invalidation != null -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.SESSION_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.WARNING,
                        lastErrorCode = DiagnosticErrorCode.SESSION_CORRUPTED,
                        summary = "KV cache invalidated: ${invalidation.humanMessage}",
                        details = mapOf("reasonCode" to invalidation.reasonCode)
                    )
                    cache != null -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.SESSION_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "Active KV session ${cache.sessionId} (${cache.cachedTokens} tokens)"
                    )
                    else -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.SESSION_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.NOT_TESTED,
                        summary = "SessionManager ready; no active KV cache restored yet"
                    )
                }
            },

            // 7. Model Manager
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.MODEL_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("local_weights_catalog", "storage_budget")
                )
            ) {
                val files = localWeightsProvider()
                val storage = storageSnapshotProvider()
                if (storage.isLowStorage) {
                    DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.MODEL_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.WARNING,
                        lastErrorCode = DiagnosticErrorCode.INSUFFICIENT_STORAGE,
                        summary = "Low storage (${storage.availableBytes / (1024L * 1024L)}MB free); ${files.size} weight file(s)"
                    )
                } else {
                    DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.MODEL_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "${files.size} local GGUF file(s) tracked"
                    )
                }
            },

            // 8. Download Manager
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("http_resumable_download")
                )
            ) {
                val dl = activeDownloadProvider()
                when (dl.phase) {
                    DownloadPhase.ERROR_AUTH_REQUIRED,
                    DownloadPhase.ERROR_NETWORK -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.FAIL,
                        lastErrorCode = if (dl.phase == DownloadPhase.ERROR_AUTH_REQUIRED) {
                            DiagnosticErrorCode.PERMISSION_DENIED
                        } else {
                            DiagnosticErrorCode.NETWORK_ERROR
                        },
                        summary = dl.errorMessage ?: "Model download failed (${dl.phase.name})"
                    )
                    DownloadPhase.IDLE -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.NOT_TESTED,
                        summary = "Downloader idle"
                    )
                    else -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "Download ${dl.phase.name}: ${dl.fileName}"
                    )
                }
            },

            // 9. Local HTTP API
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.LOCAL_HTTP_API,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("loopback_router", "auth_gate")
                )
            ) {
                when (val srv = localServerStateProvider()) {
                    is LocalServerState.Stopped -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.LOCAL_HTTP_API,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.NOT_TESTED,
                        summary = "Local HTTP API stopped (standby)"
                    )
                    is LocalServerState.Running -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.LOCAL_HTTP_API,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = "Listening on ${srv.baseUrl} (${srv.requestsServed} served)"
                    )
                    is LocalServerState.Error -> DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.LOCAL_HTTP_API,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.FAIL,
                        lastErrorCode = DiagnosticErrorCode.HTTP_BIND_FAILED,
                        summary = srv.message
                    )
                }
            },

            // 10. Android Lifecycle
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.ANDROID_LIFECYCLE,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = true,
                    declaredChecks = setOf("fgs_host", "notification_permission")
                )
            ) {
                val bg = backgroundStatusProvider()
                if (!bg.notificationsPermissionGranted) {
                    DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.ANDROID_LIFECYCLE,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.WARNING,
                        lastErrorCode = DiagnosticErrorCode.PERMISSION_DENIED,
                        summary = "POST_NOTIFICATIONS permission not granted for FGS indicators"
                    )
                } else {
                    DiagnosticHealth(
                        subsystem = DiagnosticSubsystem.ANDROID_LIFECYCLE,
                        registered = true,
                        initialized = true,
                        status = DiagnosticResult.PASS,
                        summary = if (bg.appInForeground) "Host active (Foreground)" else "Host active (Background)"
                    )
                }
            },

            // 11. Agent Manager (explicitly unimplemented — must never report PASS)
            SubsystemModuleAdapter(
                subsystem = DiagnosticSubsystem.AGENT_MANAGER,
                capabilities = DiagnosticCapabilities(
                    supportsSelfCheck = false,
                    supportsAsyncEvents = false
                )
            ) {
                DiagnosticHealth(
                    subsystem = DiagnosticSubsystem.AGENT_MANAGER,
                    registered = true,
                    initialized = false,
                    status = DiagnosticResult.NOT_AVAILABLE,
                    lastErrorCode = DiagnosticErrorCode.SUBSYSTEM_UNAVAILABLE,
                    summary = "Agent Manager subsystem is not implemented in this version"
                )
            }
        )

        modules.forEach { module ->
            controller.registerSubsystem(module)
        }
    }
}

private class SubsystemModuleAdapter(
    override val subsystem: DiagnosticSubsystem,
    override val capabilities: DiagnosticCapabilities,
    private val probe: () -> DiagnosticHealth
) : DiagnosticModule {
    override fun currentHealth(): DiagnosticHealth = probe().copy(
        capabilities = capabilities,
        lastCheckedAtMs = System.currentTimeMillis()
    )
}
