package com.example.data

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.MainActivity
import com.example.data.local.AppChatDatabase
import com.example.data.local.ChatRepository
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticMetricId
import com.quantchat.diagnostics.DiagnosticOperationContext
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.ContextTokenBreakdown
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.EmbeddingResult
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.NpuInferenceBackend
import com.quantchat.engine.core.SafeDeleteCheck
import com.quantchat.engine.core.TokenizeRoundTripResult
import com.quantchat.engine.llamacpp.LlamaCppBackend
import com.quantchat.engine.vulkan.VulkanLlamaBackend
import com.quantchat.engine.vulkan.VulkanNativeBridge
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.integration.BackgroundExecutionHost
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.integration.BackgroundTaskRegistry
import com.quantchat.integration.DownloadServiceSnapshot
import com.quantchat.integration.ForegroundServiceLauncher
import com.quantchat.integration.InferenceServiceSnapshot
import com.quantchat.integration.LifecycleDiagnosticBridge
import com.quantchat.integration.LocalApiServiceSnapshot
import com.quantchat.diagnostics.DiagnosticController
import com.quantchat.integration.MaintenanceReport
import com.quantchat.integration.ModelMaintenanceWorker
import com.quantchat.integration.SystemIntegrationBridge
import com.quantchat.model.GgufHeaderParser
import com.quantchat.model.LocalModelRegistry
import com.quantchat.model.ModelFileLifecycleManager
import com.quantchat.model.SafeDeleteOutcome
import com.quantchat.model.StorageSpaceSnapshot
import com.quantchat.resource.AdmissionDowngradeSuggestion
import com.quantchat.resource.AdmissionVerdict
import com.quantchat.resource.IdleUnloadResult
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.server.AccessLogEntry
import com.quantchat.server.LanNetworkPreflight
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerHostMode
import com.quantchat.server.LocalServerState
import com.quantchat.server.LocalServerTokenGenerator
import com.quantchat.server.RuntimeStatusReport
import com.quantchat.server.RuntimeUnloadOutcome
import com.quantchat.session.SessionCacheManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

private const val HOST_TAG = "QuantRuntimeHost"
private const val STALE_PART_FILE_AGE_MS = 7L * 24L * 3600L * 1000L
private const val NOTIFICATION_UPDATE_INTERVAL_MS = 500L

data class BlockedAdmissionPrompt(
    val file: LocalWeightFile,
    val assessment: com.quantchat.resource.AdmissionAssessment
)

internal object StorageMaintenanceRunner {
    suspend fun sweep(
        hfRepository: HuggingFaceModelRepository,
        chatRepository: ChatRepository,
        sessionManager: SessionCacheManager,
        activeDownloadPartFileName: String? = null,
        hfToken: String? = null,
        checkUpdatesOnline: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        diagnosticController: DiagnosticController? = null
    ): MaintenanceReport = withContext(Dispatchers.IO) {
        val stalePartsRemoved = ModelFileLifecycleManager.pruneExpiredPartFilesSafely(
            modelsDir = hfRepository.modelsDirectory,
            activePartFileName = activeDownloadPartFileName,
            maxAgeMs = STALE_PART_FILE_AGE_MS,
            nowMs = nowMs
        )
        var verifiedGguf = 0
        var corruptGguf = 0

        val files = hfRepository.modelsDirectory.listFiles().orEmpty()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(".gguf", ignoreCase = true)) {
                if (GgufHeaderParser.isValidMagic(file)) {
                    verifiedGguf++
                } else {
                    corruptGguf++
                }
            }
        }

        val validThreads = runCatching { chatRepository.getAllThreadIdsSync() }.getOrNull()
        val prunedSessions = sessionManager.pruneOrphanedCaches(
            validThreadIds = validThreads,
            nowMs = nowMs
        )

        val updateNote = if (!checkUpdatesOnline) {
            "Online update check skipped"
        } else if (!hfRepository.isNetworkConnected()) {
            "Offline — deferred remote update check"
        } else {
            val trackedCurated = CuratedModelsCatalog.curatedModels.firstOrNull()
            if (trackedCurated != null) {
                runCatching {
                    val remoteFiles = hfRepository.fetchModelGgufFiles(trackedCurated.repoId, hfToken)
                    "Catalog synced (${remoteFiles.size} GGUF builds checked)"
                }.getOrElse {
                    "Remote catalog check skipped (${it.javaClass.simpleName})"
                }
            } else {
                "Up to date"
            }
        }

        diagnosticController?.record(
            module = DiagnosticSubsystem.MODEL_MANAGER,
            eventType = "model_update_check_completed",
            severity = if (corruptGguf > 0) DiagnosticSeverity.WARNING else DiagnosticSeverity.INFO,
            result = if (corruptGguf > 0) DiagnosticResult.WARNING else DiagnosticResult.PASS,
            errorCode = if (corruptGguf > 0) DiagnosticErrorCode.VERIFICATION_FAILED else DiagnosticErrorCode.NONE,
            diagnosticDetails = mapOf(
                "verified_gguf" to verifiedGguf.toString(),
                "corrupt_gguf" to corruptGguf.toString(),
                "stale_parts_removed" to stalePartsRemoved.toString(),
                "pruned_sessions" to prunedSessions.toString(),
                "update_note" to updateNote
            )
        )

        val summary = buildString {
            append("$verifiedGguf GGUF verified")
            if (corruptGguf > 0) append(", $corruptGguf invalid")
            if (stalePartsRemoved > 0) append(", $stalePartsRemoved stale .part removed")
            if (prunedSessions > 0) append(", $prunedSessions orphan KV pruned")
            append(" · ").append(updateNote)
        }

        MaintenanceReport(
            ranAtMs = nowMs,
            stalePartFilesRemoved = stalePartsRemoved,
            verifiedGgufCount = verifiedGguf,
            corruptGgufCount = corruptGguf,
            prunedSessionFiles = prunedSessions,
            updateCheckSummary = updateNote,
            deferredByThermal = false,
            summary = summary
        )
    }
}

class QuantRuntimeHost internal constructor(
    context: Context,
    private val autoInitialize: Boolean = true
) : BackgroundExecutionHost {

    val appContext: Context = context.applicationContext
    val hostScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val hfRepository = HuggingFaceModelRepository(appContext)
    val chatRepository = ChatRepository(AppChatDatabase.getInstance(appContext).chatDao())

    private val cpuBackend: InferenceBackend = LlamaCppBackend(appContext.contentResolver)
    private val vulkanBackend: InferenceBackend = VulkanLlamaBackend()
    private val npuBackend = NpuInferenceBackend()

    val hardwareManager = HardwareCapabilityManager(
        context = appContext,
        vulkanNativeProbe = { VulkanNativeBridge.probeVulkanCapabilities() },
        npuNativeProbe = { VulkanNativeBridge.probeNpuRuntime() }
    )
    val resourceManager = RuntimeResourceManager(hardwareManager)
    val modelRegistry = LocalModelRegistry(hfRepository.modelsDirectory)
    val sessionManager = SessionCacheManager(File(appContext.filesDir, "sessions"))

    val orchestrator = RuntimeOrchestrator(
        primaryBackend = cpuBackend,
        hardwareManager = hardwareManager,
        resourceManager = resourceManager,
        modelRegistry = modelRegistry,
        sessionManager = sessionManager,
        vulkanBackend = vulkanBackend,
        vulkanProbeProvider = { hardwareManager.probeVulkanCapabilities() },
        npuBackend = npuBackend,
        strictArtifactVerification = true
    )

    val localHttpServer = LocalHttpServer(
        LocalOpenAiRouter(
            backend = orchestrator.backend,
            capabilitiesProvider = { orchestrator.snapshot.value.runtimeCapabilities },
            activeModelRoleProvider = { orchestrator.snapshot.value.activeModelRole },
            embedProvider = { text -> orchestrator.generateEmbedding(text) },
            runtimeStatusProvider = { buildHttpRuntimeStatusReport() },
            unloadProvider = {
                when (val outcome = orchestrator.unloadModelIfIdle()) {
                    is IdleUnloadResult.Unloaded -> {
                        _runtimeState.value = LocalRuntimeState.Unloaded()
                        RuntimeUnloadOutcome.Unloaded(outcome.previousModelId)
                    }
                    IdleUnloadResult.NoModelLoaded -> RuntimeUnloadOutcome.NoModelLoaded
                    is IdleUnloadResult.Busy -> RuntimeUnloadOutcome.Busy(outcome.reason)
                }
            },
            externalBusyProvider = {
                orchestrator.isBusy() || _isGenerating.value || loadJob?.isActive == true
            }
        )
    )

    val orchestratorSnapshot: StateFlow<OrchestratorSnapshot> = orchestrator.snapshot
    val localServerState: StateFlow<LocalServerState> = localHttpServer.state
    val localServerAccessLogs: StateFlow<List<AccessLogEntry>> = localHttpServer.accessLogs
    val backgroundServicesStatus: StateFlow<BackgroundServicesStatus> = BackgroundTaskRegistry.status

    val allThreads: Flow<List<ChatThread>> = chatRepository.allThreads
    val allMessagesByThread: Flow<Map<String, List<ChatMessage>>> = chatRepository.allMessagesByThread
    val hfTokenFlow: Flow<String> = hfRepository.hfTokenFlow
    val inferenceSettingsFlow: Flow<InferenceSettings> = hfRepository.inferenceSettingsFlow

    private val _streamingMessage = MutableStateFlow<ChatMessage?>(null)
    val streamingMessage: StateFlow<ChatMessage?> = _streamingMessage.asStateFlow()

    private val _runtimeState = MutableStateFlow<LocalRuntimeState>(LocalRuntimeState.Unloaded())
    val runtimeState: StateFlow<LocalRuntimeState> = _runtimeState.asStateFlow()

    private val _inferenceSettings = MutableStateFlow(InferenceSettings())
    val inferenceSettings: StateFlow<InferenceSettings> = _inferenceSettings.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _activeDownload = MutableStateFlow(ActiveDownloadState())
    val activeDownload: StateFlow<ActiveDownloadState> = _activeDownload.asStateFlow()

    private val _localWeightFiles = MutableStateFlow<List<LocalWeightFile>>(emptyList())
    val localWeightFiles: StateFlow<List<LocalWeightFile>> = _localWeightFiles.asStateFlow()

    private val _hfAuthState = MutableStateFlow(HfAuthState())
    val hfAuthState: StateFlow<HfAuthState> = _hfAuthState.asStateFlow()

    private val _isOnline = MutableStateFlow(hfRepository.isNetworkConnected())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isImportingLocalFile = MutableStateFlow(false)
    val isImportingLocalFile: StateFlow<Boolean> = _isImportingLocalFile.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _blockedAdmissionPrompt = MutableStateFlow<BlockedAdmissionPrompt?>(null)
    val blockedAdmissionPrompt: StateFlow<BlockedAdmissionPrompt?> = _blockedAdmissionPrompt.asStateFlow()

    private val _storageSnapshot = MutableStateFlow(hfRepository.inspectStorageSpace())
    val storageSnapshot: StateFlow<StorageSpaceSnapshot> = _storageSnapshot.asStateFlow()

    private val _pendingDeleteConfirmation = MutableStateFlow<LocalWeightFile?>(null)
    val pendingDeleteConfirmation: StateFlow<LocalWeightFile?> = _pendingDeleteConfirmation.asStateFlow()

    val diagnosticCoordinator = QuantDiagnosticCoordinator(
        orchestratorSnapshotProvider = { orchestratorSnapshot.value },
        runtimeStateProvider = { _runtimeState.value },
        localWeightsProvider = { _localWeightFiles.value },
        storageSnapshotProvider = { _storageSnapshot.value },
        activeDownloadProvider = { _activeDownload.value },
        localServerStateProvider = { localServerState.value },
        backgroundStatusProvider = { backgroundServicesStatus.value },
        context = appContext
    )
    val diagnosticController = diagnosticCoordinator.controller

    @Volatile
    private var activeDownloadOpCtx: DiagnosticOperationContext? = null
    private var lastDownloadMetricAtMs: Long = 0L

    @Volatile
    var downloadJob: Job? = null
        private set

    @Volatile
    var loadJob: Job? = null
        private set

    @Volatile
    var generationJob: Job? = null
        private set

    @Volatile
    var calibrationJob: Job? = null
        private set

    @Volatile
    var benchmarkJob: Job? = null
        private set

    private var metadataJob: Job? = null
    private var lastDownloadNotifyMs: Long = 0L
    private var lastInferenceNotifyMs: Long = 0L
    private var lastLocalApiNotifyMs: Long = 0L

    init {
        BackgroundTaskRegistry.registerHost(this)
        BackgroundTaskRegistry.refreshNotificationPermission(appContext)
        orchestrator.attachDiagnosticController(diagnosticController)
        (cpuBackend as? LlamaCppBackend)?.diagnosticController = diagnosticController
        (vulkanBackend as? VulkanLlamaBackend)?.diagnosticController = diagnosticController
        localHttpServer.diagnosticController = diagnosticController
        hfRepository.diagnosticController = diagnosticController
        LifecycleDiagnosticBridge.controller = diagnosticController
        diagnosticController.record(
            module = DiagnosticSubsystem.ANDROID_LIFECYCLE,
            eventType = "runtime_host_initialized",
            severity = DiagnosticSeverity.INFO,
            result = DiagnosticResult.PASS,
            diagnosticDetails = mapOf(
                "auto_initialize" to autoInitialize.toString(),
                "notifications_granted" to BackgroundTaskRegistry.status.value.notificationsPermissionGranted.toString()
            )
        )
        if (autoInitialize) {
            startObserversAndRestore()
        }
    }

    private fun startObserversAndRestore() {
        hostScope.launch {
            orchestrator.initialize()
        }
        hostScope.launch {
            var lastBaseUrl: String? = null
            var lastLan = false
            var lastIdle = -1
            var lastRequests = -1L
            localHttpServer.state.collect { serverState ->
                orchestrator.updateLocalHttpServerState(serverState is LocalServerState.Running)
                if (serverState is LocalServerState.Running) {
                    val now = System.currentTimeMillis()
                    val configChanged = lastBaseUrl != serverState.baseUrl ||
                        lastLan != serverState.lanAccessEnabled ||
                        lastIdle != serverState.idleTimeoutMinutes
                    val requestsChanged = lastRequests != serverState.requestsServed
                    if (configChanged || (requestsChanged && now - lastLocalApiNotifyMs >= NOTIFICATION_UPDATE_INTERVAL_MS)) {
                        lastBaseUrl = serverState.baseUrl
                        lastLan = serverState.lanAccessEnabled
                        lastIdle = serverState.idleTimeoutMinutes
                        lastRequests = serverState.requestsServed
                        lastLocalApiNotifyMs = now
                        val modelName = (_runtimeState.value as? LocalRuntimeState.Ready)?.file?.displayFileName ?: ""
                        ForegroundServiceLauncher.startOrUpdateLocalApiService(
                            appContext,
                            LocalApiServiceSnapshot(
                                isRunning = true,
                                endpointUrl = serverState.baseUrl,
                                modelName = modelName,
                                lanAccessEnabled = serverState.lanAccessEnabled,
                                idleTimeoutMinutes = serverState.idleTimeoutMinutes,
                                phaseLabel = "Listening (${serverState.requestsServed} req)"
                            )
                        )
                    }
                } else {
                    lastBaseUrl = null
                    lastRequests = -1L
                    val existing = BackgroundTaskRegistry.status.value.localApiService
                    if (existing.isRunning || existing.foregroundActive) {
                        ForegroundServiceLauncher.stopLocalApiService(appContext, "Stopped")
                    }
                }
            }
        }
        hostScope.launch {
            runtimeState.collect { rtState ->
                val running = localHttpServer.state.value as? LocalServerState.Running ?: return@collect
                val modelName = (rtState as? LocalRuntimeState.Ready)?.file?.displayFileName ?: ""
                ForegroundServiceLauncher.startOrUpdateLocalApiService(
                    appContext,
                    LocalApiServiceSnapshot(
                        isRunning = true,
                        endpointUrl = running.baseUrl,
                        modelName = modelName,
                        lanAccessEnabled = running.lanAccessEnabled,
                        idleTimeoutMinutes = running.idleTimeoutMinutes,
                        phaseLabel = "Listening (${running.requestsServed} req)"
                    )
                )
            }
        }
        hostScope.launch {
            var lastHandledEmergencyCount = 0
            orchestrator.snapshot
                .map { it.thermalState }
                .distinctUntilChanged()
                .collect { thermal ->
                    if (thermal.nonEssentialTasksPaused && thermal.autoProtectionEnabled) {
                        if (_activeDownload.value.phase == DownloadPhase.DOWNLOADING) {
                            pauseActiveDownload(pausedByThermal = true)
                            _snackbarMessage.value =
                                "Thermal Guard (${thermal.severity.label}): paused active model download."
                        }
                        if (calibrationJob?.isActive == true) {
                            calibrationJob?.cancel()
                            _snackbarMessage.value =
                                "Thermal Guard (${thermal.severity.label}): paused thread calibration."
                        }
                        if (benchmarkJob?.isActive == true) {
                            benchmarkJob?.cancel()
                            _snackbarMessage.value =
                                "Thermal Guard (${thermal.severity.label}): paused hardware benchmark."
                        }
                    }
                    if (thermal.inferenceBlocked && thermal.autoProtectionEnabled) {
                        loadJob?.cancel()
                        if (_isGenerating.value || generationJob?.isActive == true) {
                            generationJob?.cancel()
                            _streamingMessage.value = null
                            _isGenerating.value = false
                            ForegroundServiceLauncher.stopInferenceService(
                                appContext,
                                "Stopped (Critical thermal protection)"
                            )
                        }
                        if (_runtimeState.value is LocalRuntimeState.Ready ||
                            _runtimeState.value is LocalRuntimeState.Loading ||
                            thermal.emergencyReleaseCount > lastHandledEmergencyCount
                        ) {
                            lastHandledEmergencyCount = thermal.emergencyReleaseCount
                            _runtimeState.value = LocalRuntimeState.Unloaded(
                                "Stopped & released due to Critical device temperature."
                            )
                            _snackbarMessage.value =
                                "CRITICAL temperature: stopped inference and safely released model resources."
                        }
                    }
                }
        }
        hostScope.launch {
            hfRepository.hfTokenFlow.collect { token ->
                _hfAuthState.value = HfAuthState(token = token, isLoaded = true)
            }
        }
        hostScope.launch {
            hfRepository.inferenceSettingsFlow.collect { settings ->
                _inferenceSettings.value = settings
                orchestrator.updateScheduleConfig(
                    mode = settings.scheduleMode,
                    autoThermalDownshift = settings.autoThermalDownshift,
                    manualThreadsOverride = settings.manualThreadsOverride,
                    calibratedOptimalThreads = settings.calibratedOptimalThreads,
                    calibratedDeviceSignature = settings.calibratedDeviceSignature
                )
                orchestrator.updateAcceleratorConfig(
                    preference = settings.acceleratorPreference,
                    autoGpuLayerOffload = settings.autoGpuLayerOffload,
                    manualGpuLayers = settings.manualGpuLayers
                )
            }
        }
        refreshLocalWeights()
        val pendingPart = hfRepository.restorePendingPartialDownload()
        if (pendingPart != null && _activeDownload.value.phase == DownloadPhase.IDLE) {
            _activeDownload.value = ActiveDownloadState(
                modelId = pendingPart.modelId.ifBlank { pendingPart.repoId },
                modelDisplayName = pendingPart.modelDisplayName.ifBlank { pendingPart.rfilename },
                repoId = pendingPart.repoId,
                fallbackOpenRepoId = null,
                fileName = pendingPart.rfilename,
                downloadUrl = pendingPart.downloadUrl,
                expectedSha256 = pendingPart.expectedSha256,
                bytesDownloaded = pendingPart.bytesOnDisk,
                totalBytes = pendingPart.expectedTotalBytes,
                speedBytesPerSec = 0L,
                etaSeconds = 0,
                phase = DownloadPhase.PAUSED,
                errorMessage = null,
                pausedByThermal = false
            )
        }
        hostScope.launch {
            val savedSettings = hfRepository.inferenceSettingsFlow.first()
            val lastFile = savedSettings.lastLoadedDiskFileName
            if (!lastFile.isNullOrBlank()) {
                val match = hfRepository.listLocalWeightFiles()
                    .firstOrNull { !it.isPartial && it.diskFileName == lastFile }
                if (match != null) {
                    loadLocalModel(match)
                }
            }
        }
    }

    // --- BackgroundExecutionHost implementation ---

    override fun isThermalBlockingNonEssentialMaintenance(): Boolean {
        val thermal = orchestrator.snapshot.value.thermalState
        return thermal.nonEssentialTasksPaused && thermal.autoProtectionEnabled
    }

    override fun onPauseDownloadFromNotification() {
        hostScope.launch {
            pauseActiveDownload(pausedByThermal = false)
        }
    }

    override fun onCancelDownloadFromNotification() {
        hostScope.launch {
            dismissOrCancelDownload()
        }
    }

    override fun onStopInferenceFromNotification() {
        hostScope.launch {
            stopGeneration()
        }
    }

    override fun onStopLocalApiFromNotification() {
        hostScope.launch {
            stopLocalHttpServer()
        }
    }

    override suspend fun runMaintenanceSweep(checkUpdatesOnline: Boolean): MaintenanceReport {
        val activeDownloadName = _activeDownload.value
            .takeIf { it.phase == DownloadPhase.DOWNLOADING }
            ?.let { "${it.repoId.replace("/", "_slash_")}__${it.fileName.substringAfterLast("/")}.part" }
        val token = _hfAuthState.value.token.takeIf { it.isNotBlank() }

        val report = StorageMaintenanceRunner.sweep(
            hfRepository = hfRepository,
            chatRepository = chatRepository,
            sessionManager = sessionManager,
            activeDownloadPartFileName = activeDownloadName,
            hfToken = token,
            checkUpdatesOnline = checkUpdatesOnline,
            diagnosticController = diagnosticController
        )
        withContext(Dispatchers.Main.immediate) {
            refreshLocalWeights()
        }
        return report
    }

    override fun createLaunchMainIntent(openModelsTab: Boolean): Intent {
        return Intent(appContext, MainActivity::class.java).apply {
            if (openModelsTab) {
                action = SystemIntegrationBridge.ACTION_OPEN_MODELS
            }
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
    }

    fun enqueueImmediateMaintenance() {
        ModelMaintenanceWorker.enqueueImmediateCheck(appContext, checkOnlineUpdates = true)
        _snackbarMessage.value = "Scheduled ModelMaintenanceWorker sweep."
    }

    fun refreshNotificationPermission() {
        BackgroundTaskRegistry.refreshNotificationPermission(appContext)
    }

    fun postSnackbar(message: String?) {
        _snackbarMessage.value = message
    }

    // --- Runtime & Orchestrator Controls ---

    fun loadLocalModel(file: LocalWeightFile) {
        if (file.isPartial) {
            _snackbarMessage.value = "Cannot load incomplete .part file. Resume download first."
            return
        }
        val diskFile = hfRepository.resolveLocalFile(file.diskFileName)
        if (diskFile == null) {
            _runtimeState.value = LocalRuntimeState.Error(file, "Weight file not found on device storage.")
            refreshLocalWeights()
            return
        }

        loadJob?.cancel()
        loadJob = hostScope.launch {
            if (_isGenerating.value || generationJob?.isActive == true) {
                orchestrator.stopGeneration()
                generationJob?.join()
            }
            _runtimeState.value = LocalRuntimeState.Loading(file)
            ForegroundServiceLauncher.startOrUpdateInferenceService(
                appContext,
                InferenceServiceSnapshot(
                    isRunning = true,
                    modelName = file.displayFileName,
                    phaseLabel = "Loading GGUF into native memory",
                    backendLabel = _inferenceSettings.value.acceleratorPreference.label
                )
            )
            try {
                val settings = _inferenceSettings.value
                val outcome = orchestrator.loadModel(
                    modelId = ModelId(file.diskFileName),
                    displayName = file.displayFileName,
                    diskFile = diskFile,
                    contextSize = settings.contextSize,
                    threads = settings.threads
                )
                _runtimeState.value = LocalRuntimeState.Ready(
                    file = file.copy(
                        headerMetadata = outcome.headerMetadata,
                        admission = outcome.admission
                    ),
                    contextId = outcome.readyState.contextId,
                    contextSize = settings.contextSize,
                    threads = settings.threads,
                    modelDetails = outcome.readyState.modelDetails,
                    headerMetadata = outcome.headerMetadata
                )
                hfRepository.saveLastLoadedModel(file.diskFileName)
                val snap = orchestrator.snapshot.value
                val backendStatus = snap.backendRuntimeStatus
                val isDedicatedEmbedding = snap.activeModelRole == ModelCapabilityRole.DEDICATED_EMBEDDING ||
                    outcome.readyState.modelDetails?.modelRole == ModelCapabilityRole.DEDICATED_EMBEDDING
                _snackbarMessage.value = when {
                    isDedicatedEmbedding ->
                        "Loaded ${file.displayFileName} as Dedicated Embedding model (CPU runtime · chat disabled)."
                    backendStatus.fallbackOccurred ->
                        "Vulkan fallback → safe CPU mode (${backendStatus.fallbackReason ?: "incompatible driver"})"
                    backendStatus.activeBackend == AcceleratorBackendType.VULKAN_GPU ->
                        "Loaded ${file.displayFileName} on ${backendStatus.activeDeviceLabel} (${backendStatus.appliedGpuLayers}/${backendStatus.totalModelLayers}L)"
                    outcome.admission.verdict == AdmissionVerdict.WARNING ->
                        "Loaded ${file.displayFileName} (${outcome.admission.summary})"
                    else ->
                        "Loaded ${file.displayFileName} into offline CPU runtime."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineError.InsufficientMemory) {
                Log.w(HOST_TAG, "Memory admission blocked model load: ${e.message}")
                val blocked = orchestrator.snapshot.value.lastAdmission
                if (blocked != null) {
                    _blockedAdmissionPrompt.value = BlockedAdmissionPrompt(
                        file = file.copy(admission = blocked),
                        assessment = blocked
                    )
                }
                _runtimeState.value = LocalRuntimeState.Unloaded("Blocked by memory admission guard")
                _snackbarMessage.value = blocked?.summary ?: e.message
                refreshLocalWeights()
            } catch (e: EngineError.ThermalShutdown) {
                Log.w(HOST_TAG, "Thermal guard blocked model load: ${e.message}")
                _runtimeState.value = LocalRuntimeState.Unloaded("Blocked by Critical thermal guard")
                _snackbarMessage.value = e.reason
            } catch (e: EngineError.InvalidModelFormat) {
                Log.w(HOST_TAG, "Model verification blocked load: ${e.message}")
                _runtimeState.value = LocalRuntimeState.Error(file = file, message = e.reason)
                _snackbarMessage.value = "Integrity check failed: ${e.reason}"
            } catch (e: EngineError.FileLocked) {
                Log.w(HOST_TAG, "File lock blocked model load: ${e.message}")
                _runtimeState.value = LocalRuntimeState.Unloaded(e.reason)
                _snackbarMessage.value = e.reason
            } catch (e: EngineError) {
                Log.e(HOST_TAG, "EngineError loading local GGUF model", e)
                _runtimeState.value = LocalRuntimeState.Error(file = file, message = e.message)
                _snackbarMessage.value = "Failed to load ${file.displayFileName}."
            } catch (e: Exception) {
                Log.e(HOST_TAG, "Failed to load local GGUF model", e)
                _runtimeState.value = LocalRuntimeState.Error(
                    file = file,
                    message = e.localizedMessage ?: "Failed to initialize native llama.cpp context."
                )
                _snackbarMessage.value = "Failed to load ${file.displayFileName}."
            } finally {
                if (!_isGenerating.value) {
                    ForegroundServiceLauncher.stopInferenceService(appContext, "Model ready / Idle")
                }
            }
        }
    }

    fun dismissBlockedAdmission() {
        _blockedAdmissionPrompt.value = null
    }

    fun applyDowngradeAndLoad(prompt: BlockedAdmissionPrompt, suggestion: AdmissionDowngradeSuggestion) {
        _blockedAdmissionPrompt.value = null
        hostScope.launch {
            val current = _inferenceSettings.value
            val downgraded = if (suggestion.targetGpuLayers == 0 && current.acceleratorPreference != AcceleratorPreference.CPU_ONLY) {
                current.copy(
                    contextSize = suggestion.targetContextSize,
                    autoGpuLayerOffload = false,
                    manualGpuLayers = 0,
                    acceleratorPreference = AcceleratorPreference.CPU_ONLY
                )
            } else {
                current.copy(contextSize = suggestion.targetContextSize)
            }
            _inferenceSettings.value = downgraded
            orchestrator.updateAcceleratorConfig(
                preference = downgraded.acceleratorPreference,
                autoGpuLayerOffload = downgraded.autoGpuLayerOffload,
                manualGpuLayers = downgraded.manualGpuLayers
            )
            hfRepository.saveInferenceSettings(downgraded)
            refreshLocalWeights()
            loadLocalModel(prompt.file)
        }
    }

    fun unloadLocalModel() {
        loadJob?.cancel()
        hostScope.launch {
            if (_isGenerating.value || generationJob?.isActive == true) {
                orchestrator.stopGeneration()
                generationJob?.join()
            }
            ForegroundServiceLauncher.stopInferenceService(appContext, "Unloaded")
            orchestrator.unloadModel()
            _runtimeState.value = LocalRuntimeState.Unloaded("Model unloaded from memory.")
            hfRepository.saveLastLoadedModel(null)
            _snackbarMessage.value = "Unloaded local model to free RAM."
        }
    }

    fun stopGeneration() {
        hostScope.launch {
            orchestrator.stopGeneration()
            ForegroundServiceLauncher.stopInferenceService(appContext, "Stopped by user")
        }
    }

    fun sendChatMessage(threadId: String, rawText: String, recentThreads: List<ChatThread>) {
        val promptText = rawText.trim()
        if (promptText.isEmpty() || _isGenerating.value) return

        val readyState = _runtimeState.value as? LocalRuntimeState.Ready
        if (readyState == null) {
            _snackbarMessage.value = "Load a downloaded .gguf model first to run offline chat."
            return
        }
        val snapshot = orchestrator.snapshot.value
        if (!snapshot.runtimeCapabilities.chat) {
            val roleLabel = snapshot.activeModelRole.label
            _snackbarMessage.value =
                "${readyState.file.displayFileName} ($roleLabel) does not support generative chat completions."
            return
        }

        val nowMs = System.currentTimeMillis()
        val userMsg = ChatMessage(
            id = "usr_${UUID.randomUUID().toString().take(8)}",
            threadId = threadId,
            role = ChatRole.USER,
            text = promptText,
            timestampMs = nowMs,
            timestampLabel = ChatRepository.formatTimestamp(nowMs)
        )

        val currentThread = recentThreads.firstOrNull { it.id == threadId }
        val updatedTitle = if (currentThread == null || currentThread.title == "New Chat") {
            promptText.replace('\n', ' ').trim().take(40)
        } else {
            currentThread.title
        }

        generationJob?.cancel()
        _isGenerating.value = true
        lastInferenceNotifyMs = 0L

        ForegroundServiceLauncher.startOrUpdateInferenceService(
            appContext,
            InferenceServiceSnapshot(
                isRunning = true,
                modelName = readyState.file.displayFileName,
                phaseLabel = "Evaluating prompt",
                tokenCount = 0,
                backendLabel = orchestrator.snapshot.value.backendRuntimeStatus.activeBackend.label
            )
        )

        generationJob = hostScope.launch {
            try {
                val priorHistory = chatRepository.getRecentMessagesSync(threadId)
                    .filter { !it.isError && it.text.isNotBlank() }
                    .map { ChatTurn(role = it.role.raw, content = it.text) }

                chatRepository.upsertThread(
                    ChatThread(
                        id = threadId,
                        title = updatedTitle,
                        preview = promptText.replace('\n', ' ').take(90),
                        modelFileName = readyState.file.displayFileName,
                        updatedAtMs = nowMs,
                        timestampLabel = ChatRepository.formatTimestamp(nowMs)
                    )
                )
                chatRepository.upsertMessage(userMsg)

                val aiMsgId = "ai_${UUID.randomUUID().toString().take(8)}"
                val aiStartMs = System.currentTimeMillis()
                _streamingMessage.value = ChatMessage(
                    id = aiMsgId,
                    threadId = threadId,
                    role = ChatRole.ASSISTANT,
                    text = "",
                    modelLabel = readyState.file.displayFileName,
                    timestampMs = aiStartMs,
                    timestampLabel = ChatRepository.formatTimestamp(aiStartMs),
                    isStreaming = true
                )

                val wasFallbackBefore = orchestrator.snapshot.value.backendRuntimeStatus.fallbackOccurred
                val settings = _inferenceSettings.value
                val modelFamilyHint = "${readyState.file.repoId} ${readyState.file.displayFileName}"
                orchestrator.streamChat(
                    threadId = threadId,
                    modelId = ModelId(readyState.file.diskFileName),
                    systemPrompt = settings.systemPrompt,
                    history = priorHistory,
                    userPrompt = promptText,
                    modelFamilyHint = modelFamilyHint,
                    contextSize = settings.contextSize,
                    maxTokens = settings.maxTokens,
                    temperature = settings.temperature
                ).collect { event ->
                    when (event) {
                        is GenerationEvent.TokenDelta -> {
                            _streamingMessage.update { current ->
                                current?.copy(
                                    text = event.accumulatedText,
                                    tokenCount = event.tokenCount,
                                    isStreaming = true
                                )
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastInferenceNotifyMs >= NOTIFICATION_UPDATE_INTERVAL_MS) {
                                lastInferenceNotifyMs = now
                                ForegroundServiceLauncher.startOrUpdateInferenceService(
                                    appContext,
                                    InferenceServiceSnapshot(
                                        isRunning = true,
                                        modelName = readyState.file.displayFileName,
                                        phaseLabel = "Generating tokens",
                                        tokenCount = event.tokenCount,
                                        backendLabel = orchestrator.snapshot.value.backendRuntimeStatus.activeBackend.label
                                    )
                                )
                            }
                        }

                        is GenerationEvent.Completed -> {
                            val completedAt = System.currentTimeMillis()
                            val finalMsg = ChatMessage(
                                id = aiMsgId,
                                threadId = threadId,
                                role = ChatRole.ASSISTANT,
                                text = event.finalText,
                                modelLabel = readyState.file.displayFileName,
                                latencyMs = event.elapsedMs,
                                tokensPerSec = event.tokensPerSecond,
                                tokenCount = event.tokenCount,
                                timestampMs = completedAt,
                                timestampLabel = ChatRepository.formatTimestamp(completedAt),
                                isStreaming = false,
                                isError = false
                            )
                            chatRepository.upsertMessage(finalMsg)
                            chatRepository.upsertThread(
                                ChatThread(
                                    id = threadId,
                                    title = updatedTitle,
                                    preview = event.finalText.replace('\n', ' ').take(90),
                                    modelFileName = readyState.file.displayFileName,
                                    updatedAtMs = completedAt,
                                    timestampLabel = ChatRepository.formatTimestamp(completedAt)
                                )
                            )
                            _streamingMessage.value = null
                        }
                    }
                }
                val afterStatus = orchestrator.snapshot.value.backendRuntimeStatus
                if (!wasFallbackBefore && afterStatus.fallbackOccurred) {
                    _snackbarMessage.value =
                        "Vulkan fallback → CPU (${afterStatus.fallbackReason ?: "auto failover"})"
                }
            } catch (e: CancellationException) {
                _streamingMessage.value = null
                throw e
            } catch (e: EngineError.ThermalShutdown) {
                Log.w(HOST_TAG, "Generation halted by Critical thermal guard: ${e.message}")
                _streamingMessage.value = null
                _runtimeState.value = LocalRuntimeState.Unloaded("Stopped & released due to Critical device temperature.")
                _snackbarMessage.value = e.reason
            } catch (e: EngineError.ContextOverflow) {
                Log.w(HOST_TAG, "Prompt exceeds context window: ${e.message}")
                val errAt = System.currentTimeMillis()
                val errText = "${e.message} Shorten your prompt or increase Context Window in Inference Settings."
                val errMsg = ChatMessage(
                    id = "err_${UUID.randomUUID().toString().take(8)}",
                    threadId = threadId,
                    role = ChatRole.ASSISTANT,
                    text = errText,
                    modelLabel = readyState.file.displayFileName,
                    timestampMs = errAt,
                    timestampLabel = ChatRepository.formatTimestamp(errAt),
                    isStreaming = false,
                    isError = true
                )
                chatRepository.upsertMessage(errMsg)
                chatRepository.upsertThread(
                    ChatThread(
                        id = threadId,
                        title = updatedTitle,
                        preview = errText.replace('\n', ' ').take(90),
                        modelFileName = readyState.file.displayFileName,
                        updatedAtMs = errAt,
                        timestampLabel = ChatRepository.formatTimestamp(errAt)
                    )
                )
                _streamingMessage.value = null
                _snackbarMessage.value = e.message
            } catch (e: Exception) {
                Log.e(HOST_TAG, "Local llama.cpp generation failed", e)
                val errAt = System.currentTimeMillis()
                val errText = e.localizedMessage ?: "Local GGUF inference failed."
                val errMsg = ChatMessage(
                    id = "err_${UUID.randomUUID().toString().take(8)}",
                    threadId = threadId,
                    role = ChatRole.ASSISTANT,
                    text = errText,
                    modelLabel = readyState.file.displayFileName,
                    timestampMs = errAt,
                    timestampLabel = ChatRepository.formatTimestamp(errAt),
                    isStreaming = false,
                    isError = true
                )
                chatRepository.upsertMessage(errMsg)
                chatRepository.upsertThread(
                    ChatThread(
                        id = threadId,
                        title = updatedTitle,
                        preview = errText.replace('\n', ' ').take(90),
                        modelFileName = readyState.file.displayFileName,
                        updatedAtMs = errAt,
                        timestampLabel = ChatRepository.formatTimestamp(errAt)
                    )
                )
                _streamingMessage.value = null
            } finally {
                _streamingMessage.value = null
                _isGenerating.value = false
                ForegroundServiceLauncher.stopInferenceService(appContext, "Idle")
                orchestrator.syncBackendState()
            }
        }
    }

    fun startStreamDownload(
        modelId: String,
        modelDisplayName: String,
        repoId: String,
        fallbackOpenRepoId: String?,
        fileName: String,
        downloadUrl: String,
        initialTotalBytes: Long,
        expectedSha256: String? = null
    ) {
        val thermal = orchestrator.snapshot.value.thermalState
        if (thermal.nonEssentialTasksPaused && thermal.autoProtectionEnabled) {
            _snackbarMessage.value =
                "Download paused by Thermal Guard (${thermal.severity.label}). Wait for device to cool."
            return
        }

        val downloadOpCtx = diagnosticController.beginOperation(
            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
            operationName = "model_download",
            metadata = mapOf(
                "repo" to repoId,
                "file" to fileName
            )
        )
        activeDownloadOpCtx = downloadOpCtx
        lastDownloadMetricAtMs = 0L

        val partDiskName = "${repoId.replace("/", "_slash_")}__${fileName.substringAfterLast("/")}.part"
        val existingPart = hfRepository.resolveLocalFile(partDiskName)
        val existingPartBytes = existingPart?.length() ?: 0L
        if (initialTotalBytes > 0L) {
            val spaceCheck = hfRepository.checkStorageForBytes(
                totalTargetBytes = initialTotalBytes,
                existingPartialBytes = existingPartBytes
            )
            _storageSnapshot.value = hfRepository.inspectStorageSpace()
            if (!spaceCheck.hasEnoughSpace) {
                val reqMb = (spaceCheck.totalRequiredWithBufferBytes / (1024L * 1024L)).coerceAtLeast(1L)
                val availMb = (spaceCheck.availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
                val msg = "Insufficient storage for $fileName (~${reqMb}MB needed incl. safety buffer, ${availMb}MB free)."
                diagnosticController.record(
                    module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                    eventType = "download_blocked_storage",
                    severity = DiagnosticSeverity.WARNING,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.INSUFFICIENT_STORAGE,
                    operationContext = downloadOpCtx,
                    diagnosticDetails = mapOf(
                        "required_mb" to reqMb.toString(),
                        "available_mb" to availMb.toString()
                    )
                )
                activeDownloadOpCtx = null
                _activeDownload.value = ActiveDownloadState(
                    modelId = modelId,
                    modelDisplayName = modelDisplayName,
                    repoId = repoId,
                    fallbackOpenRepoId = fallbackOpenRepoId,
                    fileName = fileName,
                    downloadUrl = downloadUrl,
                    expectedSha256 = expectedSha256,
                    bytesDownloaded = existingPartBytes,
                    totalBytes = initialTotalBytes,
                    phase = DownloadPhase.ERROR_NETWORK,
                    errorMessage = msg
                )
                _snackbarMessage.value = msg
                return
            }
        }

        downloadJob?.cancel()
        hfRepository.cancelActiveHttpCall()
        _isOnline.value = hfRepository.isNetworkConnected()
        lastDownloadNotifyMs = 0L

        diagnosticController.record(
            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
            eventType = "download_started",
            severity = DiagnosticSeverity.INFO,
            result = DiagnosticResult.PASS,
            operationContext = downloadOpCtx,
            diagnosticDetails = mapOf(
                "resuming" to (existingPartBytes > 0L).toString(),
                "existing_bytes" to existingPartBytes.toString(),
                "expected_bytes" to initialTotalBytes.toString()
            )
        )

        _activeDownload.value = ActiveDownloadState(
            modelId = modelId,
            modelDisplayName = modelDisplayName,
            repoId = repoId,
            fallbackOpenRepoId = fallbackOpenRepoId,
            fileName = fileName,
            downloadUrl = downloadUrl,
            expectedSha256 = expectedSha256,
            bytesDownloaded = existingPartBytes,
            totalBytes = initialTotalBytes,
            speedBytesPerSec = 0L,
            etaSeconds = 0,
            phase = DownloadPhase.DOWNLOADING,
            errorMessage = null,
            pausedByThermal = false
        )

        ForegroundServiceLauncher.startOrUpdateDownloadService(
            appContext,
            DownloadServiceSnapshot(
                isRunning = true,
                modelName = modelDisplayName,
                fileName = fileName,
                bytesDownloaded = existingPartBytes,
                totalBytes = initialTotalBytes,
                statusText = if (existingPartBytes > 0L) "Resuming download..." else "Starting download..."
            )
        )

        downloadJob = hostScope.launch {
            try {
                val token = _hfAuthState.value.token.takeIf { it.isNotBlank() }
                hfRepository.streamDownloadFile(
                    repoId = repoId,
                    rfilename = fileName,
                    downloadUrl = downloadUrl,
                    token = token,
                    expectedTotalBytes = initialTotalBytes,
                    expectedSha256 = expectedSha256,
                    modelId = modelId,
                    modelDisplayName = modelDisplayName,
                    operationContext = downloadOpCtx
                ) { sample ->
                    _activeDownload.update { current ->
                        current.copy(
                            bytesDownloaded = sample.bytesDownloaded,
                            totalBytes = if (sample.totalBytes > 0L) sample.totalBytes else current.totalBytes,
                            speedBytesPerSec = sample.speedBytesPerSec,
                            etaSeconds = sample.etaSeconds,
                            phase = if (sample.completed) DownloadPhase.COMPLETED else DownloadPhase.DOWNLOADING,
                            errorMessage = null,
                            pausedByThermal = false
                        )
                    }
                    val now = System.currentTimeMillis()
                    if (sample.speedBytesPerSec > 0L && (sample.completed || now - lastDownloadMetricAtMs >= 1_500L)) {
                        lastDownloadMetricAtMs = now
                        val mbPerSec = sample.speedBytesPerSec / (1024.0 * 1024.0)
                        diagnosticController.metrics?.recordGauge(
                            metricId = DiagnosticMetricId.DOWNLOAD_THROUGHPUT_MBPS,
                            value = mbPerSec,
                            operationId = downloadOpCtx.operationId,
                            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                            tags = mapOf("file" to fileName)
                        )
                    }
                    if (sample.completed) {
                        diagnosticController.record(
                            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                            eventType = "download_completed",
                            severity = DiagnosticSeverity.INFO,
                            result = DiagnosticResult.PASS,
                            operationContext = downloadOpCtx,
                            diagnosticDetails = mapOf(
                                "bytes_downloaded" to sample.bytesDownloaded.toString()
                            )
                        )
                        if (activeDownloadOpCtx?.operationId == downloadOpCtx.operationId) {
                            activeDownloadOpCtx = null
                        }
                        ForegroundServiceLauncher.stopDownloadService(
                            appContext,
                            finalStatusText = "Completed: $fileName"
                        )
                        refreshLocalWeights()
                        _snackbarMessage.value = "Downloaded $fileName. Ready to load in Downloaded tab."
                    } else {
                        if (now - lastDownloadNotifyMs >= NOTIFICATION_UPDATE_INTERVAL_MS) {
                            lastDownloadNotifyMs = now
                            val current = _activeDownload.value
                            ForegroundServiceLauncher.startOrUpdateDownloadService(
                                appContext,
                                DownloadServiceSnapshot(
                                    isRunning = true,
                                    modelName = current.modelDisplayName,
                                    fileName = current.fileName,
                                    bytesDownloaded = sample.bytesDownloaded,
                                    totalBytes = if (sample.totalBytes > 0L) sample.totalBytes else current.totalBytes,
                                    speedBytesPerSec = sample.speedBytesPerSec,
                                    etaSeconds = sample.etaSeconds,
                                    statusText = "Downloading"
                                )
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HfAuthRequiredException) {
                Log.w(HOST_TAG, "HF auth required for $repoId", e)
                diagnosticController.record(
                    module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                    eventType = "download_auth_required",
                    severity = DiagnosticSeverity.WARNING,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.PERMISSION_DENIED,
                    operationContext = downloadOpCtx,
                    diagnosticDetails = mapOf("reason" to (e.message ?: "HF auth required"))
                )
                if (activeDownloadOpCtx?.operationId == downloadOpCtx.operationId) activeDownloadOpCtx = null
                ForegroundServiceLauncher.stopDownloadService(appContext, "Auth required")
                _activeDownload.update {
                    it.copy(
                        phase = DownloadPhase.ERROR_AUTH_REQUIRED,
                        errorMessage = e.message ?: "Hugging Face token required for gated repo."
                    )
                }
            } catch (e: InsufficientStorageException) {
                Log.w(HOST_TAG, "Insufficient storage downloading $fileName: ${e.message}")
                diagnosticController.record(
                    module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                    eventType = "download_failed_storage",
                    severity = DiagnosticSeverity.ERROR,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.INSUFFICIENT_STORAGE,
                    operationContext = downloadOpCtx,
                    diagnosticDetails = mapOf("reason" to (e.message ?: "Insufficient storage"))
                )
                if (activeDownloadOpCtx?.operationId == downloadOpCtx.operationId) activeDownloadOpCtx = null
                ForegroundServiceLauncher.stopDownloadService(appContext, "Insufficient storage")
                _activeDownload.update {
                    it.copy(
                        phase = DownloadPhase.ERROR_NETWORK,
                        errorMessage = e.message ?: "Insufficient device storage."
                    )
                }
                _snackbarMessage.value = e.message
                refreshLocalWeights()
            } catch (e: HfNetworkException) {
                Log.e(HOST_TAG, "Network error downloading $fileName", e)
                diagnosticController.record(
                    module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                    eventType = "download_failed_network",
                    severity = DiagnosticSeverity.ERROR,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    operationContext = downloadOpCtx,
                    diagnosticDetails = mapOf("reason" to (e.message ?: "Network error"))
                )
                if (activeDownloadOpCtx?.operationId == downloadOpCtx.operationId) activeDownloadOpCtx = null
                ForegroundServiceLauncher.stopDownloadService(appContext, "Network error")
                _activeDownload.update {
                    it.copy(
                        phase = DownloadPhase.ERROR_NETWORK,
                        errorMessage = e.message ?: "Network error during download."
                    )
                }
                refreshLocalWeights()
            } catch (e: Exception) {
                Log.e(HOST_TAG, "Stream download failed for $fileName", e)
                diagnosticController.record(
                    module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                    eventType = "download_failed",
                    severity = DiagnosticSeverity.ERROR,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    operationContext = downloadOpCtx,
                    diagnosticDetails = mapOf("reason" to (e.localizedMessage ?: "Download failed"))
                )
                if (activeDownloadOpCtx?.operationId == downloadOpCtx.operationId) activeDownloadOpCtx = null
                ForegroundServiceLauncher.stopDownloadService(appContext, "Download failed")
                _activeDownload.update {
                    it.copy(
                        phase = DownloadPhase.ERROR_NETWORK,
                        errorMessage = e.localizedMessage ?: "Download failed."
                    )
                }
                refreshLocalWeights()
            }
        }
    }

    fun pauseActiveDownload(pausedByThermal: Boolean = false) {
        downloadJob?.cancel()
        downloadJob = null
        hfRepository.cancelActiveHttpCall()
        diagnosticController.record(
            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
            eventType = "download_paused",
            severity = if (pausedByThermal) DiagnosticSeverity.WARNING else DiagnosticSeverity.INFO,
            result = DiagnosticResult.WARNING,
            errorCode = if (pausedByThermal) DiagnosticErrorCode.THERMAL_THROTTLED else DiagnosticErrorCode.NONE,
            operationContext = activeDownloadOpCtx,
            diagnosticDetails = mapOf("paused_by_thermal" to pausedByThermal.toString())
        )
        _activeDownload.update {
            if (it.phase == DownloadPhase.DOWNLOADING) {
                it.copy(
                    phase = DownloadPhase.PAUSED,
                    speedBytesPerSec = 0L,
                    pausedByThermal = pausedByThermal
                )
            } else {
                it
            }
        }
        ForegroundServiceLauncher.stopDownloadService(
            appContext,
            finalStatusText = if (pausedByThermal) "Paused by Thermal Guard" else "Paused",
            pausedByThermal = pausedByThermal
        )
        refreshLocalWeights()
    }

    fun dismissOrCancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        hfRepository.cancelActiveHttpCall()
        diagnosticController.record(
            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
            eventType = "download_cancelled",
            severity = DiagnosticSeverity.INFO,
            result = DiagnosticResult.WARNING,
            errorCode = DiagnosticErrorCode.OPERATION_CANCELLED,
            operationContext = activeDownloadOpCtx
        )
        activeDownloadOpCtx = null
        _activeDownload.value = ActiveDownloadState()
        ForegroundServiceLauncher.stopDownloadService(appContext, "Cancelled")
        refreshLocalWeights()
    }

    fun startLocalHttpServer(port: Int) {
        if (port !in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT) {
            _snackbarMessage.value = "Port must be between ${LocalServerConfig.MIN_PORT} and ${LocalServerConfig.MAX_PORT}."
            return
        }
        hostScope.launch {
            val saved = _inferenceSettings.value
            val token = saved.localServerBearerToken.ifBlank {
                hfRepository.ensureLocalServerToken()
            }
            if (port != saved.localServerPort || token != saved.localServerBearerToken) {
                hfRepository.saveLocalServerPreferences(
                    port = port,
                    lanEnabled = saved.localServerLanEnabled,
                    requireTokenOnLoopback = saved.localServerRequireTokenOnLoopback,
                    bearerToken = token,
                    idleTimeoutMinutes = saved.localServerIdleTimeoutMinutes
                )
            }
            val config = saved.copy(localServerBearerToken = token).toLocalServerConfig().copy(port = port)
            startLocalHttpServerWithConfig(config)
        }
    }

    fun startLocalHttpServer() {
        hostScope.launch {
            val saved = _inferenceSettings.value
            startLocalHttpServerWithConfig(saved.toLocalServerConfig())
        }
    }

    private suspend fun startLocalHttpServerWithConfig(initialConfig: LocalServerConfig) {
        val saved = _inferenceSettings.value
        val effectiveToken = if (initialConfig.requiresAuth() && initialConfig.bearerToken.isBlank()) {
            hfRepository.ensureLocalServerToken()
        } else if (saved.localServerBearerToken.isBlank()) {
            hfRepository.ensureLocalServerToken()
        } else {
            initialConfig.bearerToken.ifBlank { saved.localServerBearerToken }
        }

        val resolvedConfig = initialConfig.copy(bearerToken = effectiveToken)
        val result = localHttpServer.startAndAwait(
            config = resolvedConfig,
            lanPreflightProvider = { hfRepository.checkLanPreflight() },
            onAutoStopped = { reason ->
                orchestrator.updateLocalHttpServerState(false)
                ForegroundServiceLauncher.stopLocalApiService(appContext, "Idle auto-stopped")
                _snackbarMessage.value = reason
            }
        )
        orchestrator.updateLocalHttpServerState(result is LocalServerState.Running)
        when (result) {
            is LocalServerState.Running -> {
                val activeModelName = (_runtimeState.value as? LocalRuntimeState.Ready)?.file?.displayFileName ?: ""
                ForegroundServiceLauncher.startOrUpdateLocalApiService(
                    appContext,
                    LocalApiServiceSnapshot(
                        isRunning = true,
                        endpointUrl = result.baseUrl,
                        modelName = activeModelName,
                        lanAccessEnabled = result.lanAccessEnabled,
                        idleTimeoutMinutes = result.idleTimeoutMinutes,
                        phaseLabel = "Listening (${result.requestsServed} req)"
                    )
                )
                _snackbarMessage.value = buildString {
                    append("Local OpenAI API listening on ${result.baseUrl}")
                    if (result.lanAccessEnabled) {
                        append(" (LAN Token Auth)")
                    }
                }
            }
            is LocalServerState.Error -> {
                ForegroundServiceLauncher.stopLocalApiService(appContext, "Error")
                _snackbarMessage.value = "Local HTTP server error: ${result.message}"
            }
            LocalServerState.Stopped -> {
                ForegroundServiceLauncher.stopLocalApiService(appContext, "Stopped")
            }
        }
    }

    fun stopLocalHttpServer() {
        localHttpServer.stop()
        orchestrator.updateLocalHttpServerState(false)
        ForegroundServiceLauncher.stopLocalApiService(appContext, "Stopped")
        _snackbarMessage.value = "Local HTTP server stopped."
    }

    fun toggleLocalHttpServer(enabled: Boolean) {
        if (enabled) {
            startLocalHttpServer()
        } else {
            stopLocalHttpServer()
        }
    }

    fun updateLocalServerConfig(
        port: Int,
        lanEnabled: Boolean,
        requireTokenOnLoopback: Boolean,
        idleTimeoutMinutes: Int
    ) {
        if (port !in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT) {
            _snackbarMessage.value = "Port must be between ${LocalServerConfig.MIN_PORT} and ${LocalServerConfig.MAX_PORT}."
            return
        }
        hostScope.launch {
            if (lanEnabled) {
                val preflight = hfRepository.checkLanPreflight()
                if (!preflight.lanAvailable) {
                    _snackbarMessage.value = preflight.reason
                        ?: "Connect to Wi-Fi or Ethernet before enabling LAN access."
                    return@launch
                }
            }
            val current = _inferenceSettings.value
            val token = current.localServerBearerToken.ifBlank {
                hfRepository.ensureLocalServerToken()
            }
            val cleanIdle = idleTimeoutMinutes.coerceIn(0, 240)
            hfRepository.saveLocalServerPreferences(
                port = port,
                lanEnabled = lanEnabled,
                requireTokenOnLoopback = requireTokenOnLoopback,
                bearerToken = token,
                idleTimeoutMinutes = cleanIdle
            )
            val updatedConfig = LocalServerConfig(
                hostMode = if (lanEnabled) LocalServerHostMode.LAN_OPT_IN else LocalServerHostMode.LOOPBACK_ONLY,
                port = port,
                requireTokenOnLoopback = requireTokenOnLoopback,
                bearerToken = token,
                idleTimeoutMinutes = cleanIdle
            )
            if (localHttpServer.state.value is LocalServerState.Running) {
                startLocalHttpServerWithConfig(updatedConfig)
            } else {
                _snackbarMessage.value = if (lanEnabled) {
                    "LAN opt-in saved (port $port, Bearer Token required)."
                } else {
                    "Local API config saved (127.0.0.1:$port)."
                }
            }
        }
    }

    fun rotateLocalServerToken() {
        hostScope.launch {
            val newToken = LocalServerTokenGenerator.generateToken()
            val current = _inferenceSettings.value
            hfRepository.saveLocalServerPreferences(
                port = current.localServerPort,
                lanEnabled = current.localServerLanEnabled,
                requireTokenOnLoopback = current.localServerRequireTokenOnLoopback,
                bearerToken = newToken,
                idleTimeoutMinutes = current.localServerIdleTimeoutMinutes
            )
            localHttpServer.updateLiveTokenIfSameBinding(
                current.copy(localServerBearerToken = newToken).toLocalServerConfig()
            )
            _snackbarMessage.value = "Generated fresh Bearer API Token."
        }
    }

    fun clearLocalServerAccessLogs() {
        localHttpServer.clearAccessLogs()
    }

    fun resolveLanPreflight(): LanNetworkPreflight = hfRepository.checkLanPreflight()

    private fun buildHttpRuntimeStatusReport(): RuntimeStatusReport {
        val snap = orchestrator.snapshot.value
        val state = snap.lifecycleState
        val ready = state as? EngineLifecycleState.Ready
        val metrics = snap.liveMetrics
        val totalRam = metrics?.totalRamMb ?: 0L
        val availRam = metrics?.availableRamMb ?: 0L
        val usedRam = (metrics?.processMemory?.effectiveProcessFootprintMb ?: 0L).takeIf { it > 0L }
            ?: (totalRam - availRam).coerceAtLeast(0L)
        val loadState = when (state) {
            EngineLifecycleState.Uninitialized -> "UNINITIALIZED"
            is EngineLifecycleState.Initialized -> "IDLE"
            is EngineLifecycleState.LoadingModel -> "LOADING"
            is EngineLifecycleState.Ready -> "READY"
            is EngineLifecycleState.Generating -> "GENERATING"
            is EngineLifecycleState.Benchmarking -> "BENCHMARKING"
            is EngineLifecycleState.Unloading -> "UNLOADING"
            is EngineLifecycleState.Faulted -> "FAULTED"
        }
        val activeTask = when {
            snap.calibrationProgress.running -> "CALIBRATING"
            snap.isBenchmarking || state is EngineLifecycleState.Benchmarking -> "BENCHMARKING"
            state is EngineLifecycleState.Generating -> "GENERATING"
            state is EngineLifecycleState.LoadingModel -> "LOADING_MODEL"
            state is EngineLifecycleState.Unloading -> "UNLOADING"
            else -> "IDLE"
        }
        return RuntimeStatusReport(
            modelLoaded = ready != null,
            activeModelId = ready?.modelId?.value,
            activeModelName = ready?.config?.displayName,
            activeModelRole = snap.activeModelRole.name,
            loadState = loadState,
            activeBackend = snap.backendRuntimeStatus.activeBackend.name,
            cpuThreads = snap.schedulingDecision?.effectiveThreads ?: ready?.config?.threads ?: 0,
            gpuOffloadLayers = snap.backendRuntimeStatus.appliedGpuLayers,
            totalModelLayers = snap.backendRuntimeStatus.totalModelLayers,
            memoryUsedMb = usedRam,
            memoryAvailableMb = availRam,
            memoryTotalMb = totalRam,
            thermalSeverity = snap.thermalState.severity.name,
            thermalStatusCode = snap.thermalState.severity.statusCode,
            activeTask = activeTask
        )
    }

    suspend fun tokenizeText(text: String): IntArray = orchestrator.tokenizeText(text)

    suspend fun detokenizeTokens(tokens: IntArray): String = orchestrator.detokenizeTokens(tokens)

    suspend fun runTokenizeRoundTrip(text: String): TokenizeRoundTripResult =
        orchestrator.runTokenizeRoundTrip(text)

    suspend fun computeContextTokenBreakdown(
        systemPrompt: String,
        history: List<ChatTurn>,
        userPrompt: String,
        contextSize: Int = _inferenceSettings.value.contextSize
    ): ContextTokenBreakdown = orchestrator.computeContextTokenBreakdown(
        systemPrompt = systemPrompt,
        history = history,
        userPrompt = userPrompt,
        contextSize = contextSize
    )

    suspend fun generateEmbedding(text: String): EmbeddingResult =
        orchestrator.generateEmbedding(text)

    fun runHardwareBenchmark() {
        val thermal = orchestrator.snapshot.value.thermalState
        if (thermal.nonEssentialTasksPaused && thermal.autoProtectionEnabled) {
            _snackbarMessage.value = "Benchmark paused by Thermal Guard (${thermal.severity.label})."
            return
        }
        if (_isGenerating.value) {
            _snackbarMessage.value = "Wait for active generation to finish before benchmarking."
            return
        }
        if (_runtimeState.value !is LocalRuntimeState.Ready) {
            _snackbarMessage.value = "Load a local GGUF model first to benchmark real hardware throughput."
            return
        }
        val snapshot = orchestrator.snapshot.value
        if (!snapshot.runtimeCapabilities.benchmarking) {
            _snackbarMessage.value =
                "Benchmarking unavailable for ${snapshot.activeModelRole.label} model."
            return
        }
        if (benchmarkJob?.isActive == true || snapshot.isBenchmarking) return

        benchmarkJob = hostScope.launch {
            try {
                val result = orchestrator.runBenchmark()
                _snackbarMessage.value = String.format(
                    Locale.US,
                    "Bench (%s): PP %.1f · TG %.1f tok/s",
                    result.measurementMode.label,
                    result.prefillTokensPerSec,
                    result.decodeTokensPerSec
                )
            } catch (_: CancellationException) {
                _snackbarMessage.value = "Hardware benchmark cancelled."
            } catch (_: EngineError.Cancelled) {
                _snackbarMessage.value = "Hardware benchmark cancelled."
            } catch (e: EngineError.UnsupportedCapability) {
                _snackbarMessage.value = e.message
            } catch (e: EngineError.ThermalShutdown) {
                _snackbarMessage.value = e.reason
            } catch (e: Exception) {
                Log.e(HOST_TAG, "Benchmark failed", e)
                _snackbarMessage.value = e.localizedMessage ?: "Hardware benchmark failed."
            }
        }
    }

    fun cancelHardwareBenchmark() {
        hostScope.launch {
            orchestrator.cancelBenchmark()
            benchmarkJob?.cancel()
            _snackbarMessage.value = "Hardware benchmark cancelled."
        }
    }

    fun calibrateOptimalThreads() {
        val thermal = orchestrator.snapshot.value.thermalState
        if (thermal.nonEssentialTasksPaused && thermal.autoProtectionEnabled) {
            _snackbarMessage.value = "Calibration paused by Thermal Guard (${thermal.severity.label})."
            return
        }
        if (_isGenerating.value) {
            _snackbarMessage.value = "Wait for active generation to finish before calibrating threads."
            return
        }
        if (_runtimeState.value !is LocalRuntimeState.Ready) {
            _snackbarMessage.value = "Load a local GGUF model first to calibrate optimal thread count."
            return
        }
        if (orchestrator.snapshot.value.calibrationProgress.running) return

        calibrationJob?.cancel()
        calibrationJob = hostScope.launch {
            try {
                val result = orchestrator.calibrateOptimalThreads()
                hfRepository.saveCalibratedThreads(result.optimalThreads, result.deviceSignature)
                val bestEntry = result.entries.firstOrNull { it.threads == result.optimalThreads }
                _snackbarMessage.value = if (bestEntry != null) {
                    String.format(
                        Locale.US,
                        "Calibrated optimal: %dT (PP %.1f · TG %.1f tok/s)",
                        result.optimalThreads,
                        bestEntry.prefillTokPerSec,
                        bestEntry.decodeTokPerSec
                    )
                } else {
                    "Calibrated optimal threads: ${result.optimalThreads}T"
                }
            } catch (_: CancellationException) {
                _snackbarMessage.value = "Thread calibration cancelled."
            } catch (e: Exception) {
                Log.e(HOST_TAG, "Thread calibration failed", e)
                _snackbarMessage.value = e.localizedMessage ?: "Thread calibration failed."
            }
        }
    }

    fun cancelCalibration() {
        hostScope.launch {
            orchestrator.cancelCalibration()
            calibrationJob?.cancel()
        }
    }

    fun refreshLocalWeights() {
        val baseFiles = hfRepository.listLocalWeightFiles()
        _localWeightFiles.value = baseFiles
        _storageSnapshot.value = hfRepository.inspectStorageSpace()
        _isOnline.value = hfRepository.isNetworkConnected()

        metadataJob?.cancel()
        metadataJob = hostScope.launch {
            val ctxSize = _inferenceSettings.value.contextSize
            val enriched = baseFiles.map { file ->
                if (file.isPartial) {
                    file
                } else {
                    val diskFile = hfRepository.resolveLocalFile(file.diskFileName)
                    val header = orchestrator.inspectModelMetadata(file.diskFileName)
                    val admission = diskFile?.let {
                        orchestrator.assessAdmission(it, header, ctxSize)
                    }
                    val hasLease = diskFile?.let { MmapLifecycleRegistry.hasActiveMappings(it) } ?: false
                    file.copy(
                        headerMetadata = header,
                        admission = admission,
                        hasActiveMmapLease = hasLease
                    )
                }
            }
            _localWeightFiles.value = enriched
        }
    }

    fun verifyLocalWeightFile(file: LocalWeightFile) {
        if (file.isPartial) {
            _snackbarMessage.value = "Cannot verify partial .part file until download completes."
            return
        }
        val diskFile = hfRepository.resolveLocalFile(file.diskFileName)
        if (diskFile == null) {
            _snackbarMessage.value = "${file.displayFileName} no longer exists on disk."
            refreshLocalWeights()
            return
        }
        hostScope.launch {
            _snackbarMessage.value = "Verifying GGUF header & SHA-256 for ${file.displayFileName}..."
            val verifyOpCtx = diagnosticController.beginOperation(
                module = DiagnosticSubsystem.MODEL_MANAGER,
                operationName = "model_integrity_check",
                metadata = mapOf("file" to file.displayFileName)
            )
            val result = orchestrator.verifyModelFile(
                diskFile = diskFile,
                expectedSizeBytes = file.expectedTotalBytes,
                expectedSha256 = file.expectedSha256,
                computeSha256 = true
            )
            diagnosticController.record(
                module = DiagnosticSubsystem.MODEL_MANAGER,
                eventType = "model_integrity_checked",
                severity = if (result.isValid) DiagnosticSeverity.INFO else DiagnosticSeverity.ERROR,
                result = if (result.isValid) DiagnosticResult.PASS else DiagnosticResult.FAIL,
                errorCode = if (result.isValid) DiagnosticErrorCode.NONE else DiagnosticErrorCode.VERIFICATION_FAILED,
                operationContext = verifyOpCtx,
                durationMs = verifyOpCtx.elapsedMs(),
                diagnosticDetails = buildMap {
                    put("file", file.displayFileName)
                    put("verdict", result.verdict.name)
                    result.actualSha256?.take(12)?.let { put("sha256_prefix", it) }
                    result.failureReason?.let { put("reason", it) }
                }
            )
            refreshLocalWeights()
            _snackbarMessage.value = if (result.isValid) {
                val digestPreview = result.actualSha256?.take(12)?.let { " · sha256:$it…" } ?: ""
                "${result.verdict.label} (${file.displayFileName}$digestPreview)"
            } else {
                result.failureReason ?: "Verification failed for ${file.displayFileName}."
            }
        }
    }

    fun deleteLocalFile(file: LocalWeightFile) {
        val diskFile = hfRepository.resolveLocalFile(file.diskFileName)
        val active = _runtimeState.value
        val isCurrentlyLoaded = (active as? LocalRuntimeState.Ready)?.file?.diskFileName == file.diskFileName ||
            (active as? LocalRuntimeState.Loading)?.file?.diskFileName == file.diskFileName
        val hasMappings = diskFile != null && MmapLifecycleRegistry.hasActiveMappings(diskFile)

        if (isCurrentlyLoaded || hasMappings) {
            diagnosticController.record(
                module = DiagnosticSubsystem.MODEL_MANAGER,
                eventType = "model_delete_blocked_active_mmap",
                severity = DiagnosticSeverity.WARNING,
                result = DiagnosticResult.FAIL,
                errorCode = DiagnosticErrorCode.FILE_LOCK_CONTENTION,
                diagnosticDetails = mapOf(
                    "file" to file.displayFileName,
                    "loaded_in_runtime" to isCurrentlyLoaded.toString(),
                    "active_mmap" to hasMappings.toString()
                )
            )
            if (diskFile != null) {
                MmapLifecycleRegistry.recordBlockedDeleteAttempt(
                    file = diskFile,
                    reason = "Deletion paused for ${file.displayFileName}: active mmap mapping must be unloaded first."
                )
            }
            _pendingDeleteConfirmation.value = file
            return
        }

        executeSafeDelete(file)
    }

    fun dismissDeleteConfirmation() {
        _pendingDeleteConfirmation.value = null
    }

    fun confirmUnloadAndDeleteFile(file: LocalWeightFile) {
        _pendingDeleteConfirmation.value = null
        hostScope.launch {
            val active = _runtimeState.value
            val isCurrentlyLoaded = (active as? LocalRuntimeState.Ready)?.file?.diskFileName == file.diskFileName ||
                (active as? LocalRuntimeState.Loading)?.file?.diskFileName == file.diskFileName
            val diskFile = hfRepository.resolveLocalFile(file.diskFileName)
            val hasMappings = diskFile != null && MmapLifecycleRegistry.hasActiveMappings(diskFile)

            if (isCurrentlyLoaded || hasMappings) {
                loadJob?.cancel()
                if (_isGenerating.value || generationJob?.isActive == true) {
                    orchestrator.stopGeneration()
                    generationJob?.join()
                }
                ForegroundServiceLauncher.stopInferenceService(appContext, "Unloaded before delete")
                orchestrator.unloadModel()
                _runtimeState.value = LocalRuntimeState.Unloaded("Unloaded and unmapped before deletion.")
                hfRepository.saveLastLoadedModel(null)
            }

            if (diskFile != null && MmapLifecycleRegistry.canDeleteSafely(diskFile) !is SafeDeleteCheck.Allowed) {
                diagnosticController.record(
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "model_delete_blocked_lock",
                    severity = DiagnosticSeverity.WARNING,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.FILE_LOCK_CONTENTION,
                    diagnosticDetails = mapOf("file" to file.displayFileName)
                )
                _snackbarMessage.value =
                    "Active mmap or lock still held on ${file.displayFileName}; retry after inference stops."
                refreshLocalWeights()
                return@launch
            }

            executeSafeDelete(file)
        }
    }

    private fun executeSafeDelete(file: LocalWeightFile) {
        hostScope.launch {
            when (val outcome = hfRepository.deleteLocalWeightFileSafely(file.diskFileName)) {
                is SafeDeleteOutcome.Deleted -> {
                    diagnosticController.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "model_deleted",
                        severity = DiagnosticSeverity.INFO,
                        result = DiagnosticResult.PASS,
                        diagnosticDetails = mapOf("file" to file.displayFileName)
                    )
                    refreshLocalWeights()
                    _snackbarMessage.value = "Removed ${file.displayFileName} from device storage."
                }
                is SafeDeleteOutcome.BlockedActiveMapping -> {
                    diagnosticController.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "model_delete_blocked_active_mmap",
                        severity = DiagnosticSeverity.WARNING,
                        result = DiagnosticResult.FAIL,
                        errorCode = DiagnosticErrorCode.FILE_LOCK_CONTENTION,
                        diagnosticDetails = mapOf(
                            "file" to file.displayFileName,
                            "active_lease_count" to outcome.activeLeaseCount.toString()
                        )
                    )
                    _pendingDeleteConfirmation.value = file
                    _snackbarMessage.value =
                        "Blocked deletion: ${outcome.activeLeaseCount} active mmap lease(s) still held."
                }
                is SafeDeleteOutcome.BlockedWriteLock -> {
                    diagnosticController.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "model_delete_blocked_lock",
                        severity = DiagnosticSeverity.WARNING,
                        result = DiagnosticResult.FAIL,
                        errorCode = DiagnosticErrorCode.FILE_LOCK_CONTENTION,
                        diagnosticDetails = mapOf("file" to file.displayFileName)
                    )
                    _snackbarMessage.value =
                        "Cannot delete ${file.displayFileName} while a download/write lock is active."
                }
                is SafeDeleteOutcome.NotFound -> {
                    refreshLocalWeights()
                }
                is SafeDeleteOutcome.Failed -> {
                    diagnosticController.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "model_delete_failed",
                        severity = DiagnosticSeverity.ERROR,
                        result = DiagnosticResult.FAIL,
                        errorCode = DiagnosticErrorCode.INTERNAL_EXCEPTION,
                        diagnosticDetails = mapOf(
                            "file" to file.displayFileName,
                            "reason" to outcome.reason
                        )
                    )
                    _snackbarMessage.value = outcome.reason
                }
            }
        }
    }

    fun setImportingLocalFile(importing: Boolean) {
        _isImportingLocalFile.value = importing
    }

    fun setOnlineState(online: Boolean) {
        _isOnline.value = online
    }

    fun clearActiveDownloadUi() {
        _activeDownload.value = ActiveDownloadState()
    }

    companion object {
        @Volatile
        private var INSTANCE: QuantRuntimeHost? = null

        fun getInstance(context: Context): QuantRuntimeHost {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: QuantRuntimeHost(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
