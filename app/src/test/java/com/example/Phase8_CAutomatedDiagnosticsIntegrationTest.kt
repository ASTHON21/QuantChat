package com.example

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.data.ActiveDownloadState
import com.example.data.AppReleaseInfo
import com.example.data.HuggingFaceModelRepository
import com.example.data.LocalRuntimeState
import com.example.data.QuantDiagnosticCoordinator
import com.example.data.StorageMaintenanceRunner
import com.example.data.local.AppChatDatabase
import com.example.data.local.ChatRepository
import com.quantchat.diagnostics.AgentDiagnosticTracker
import com.quantchat.diagnostics.DefaultDiagnosticController
import com.quantchat.diagnostics.DefaultMetricsCollector
import com.quantchat.diagnostics.DiagnosticDeviceState
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticMetricId
import com.quantchat.diagnostics.DiagnosticMetricQuery
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.diagnostics.SqliteDiagnosticStorage
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.BenchmarkMeasurementMode
import com.quantchat.engine.core.BenchmarkResult
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.DeviceCapabilities
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineModelDetails
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.integration.BackgroundExecutionHost
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.integration.BackgroundTaskRegistry
import com.quantchat.integration.DownloadServiceSnapshot
import com.quantchat.integration.ForegroundLaunchOutcome
import com.quantchat.integration.ForegroundServiceLauncher
import com.quantchat.integration.InferenceForegroundService
import com.quantchat.integration.InferenceServiceSnapshot
import com.quantchat.integration.LifecycleDiagnosticBridge
import com.quantchat.integration.LocalApiForegroundService
import com.quantchat.integration.MaintenanceReport
import com.quantchat.integration.ModelDownloadService
import com.quantchat.integration.ModelMaintenanceWorker
import com.quantchat.model.LocalModelRegistry
import com.quantchat.model.ModelFileLifecycleManager
import com.quantchat.model.SafeDeleteOutcome
import com.quantchat.model.StorageSpaceChecker
import com.quantchat.model.StorageSpaceSnapshot
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.session.KvCacheFingerprintSpec
import com.quantchat.session.SessionCacheManager
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerHostMode
import com.quantchat.server.LocalServerState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase8_CAutomatedDiagnosticsIntegrationTest {

    private lateinit var appContext: Context
    private lateinit var tempRoot: File
    private val createdDbs = mutableListOf<String>()
    private var savedBackgroundHost: BackgroundExecutionHost? = null

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        tempRoot = File(appContext.cacheDir, "p8c_test_${System.nanoTime()}").apply { mkdirs() }
        savedBackgroundHost = BackgroundTaskRegistry.host
        LifecycleDiagnosticBridge.controller = null
        BackgroundTaskRegistry.setAppInForeground(true)
        MmapLifecycleRegistry.resetForTests()
        StorageSpaceChecker.statOverrideForTests = null
        configureShadowMemory(totalRamMb = 8_192L, availRamMb = 4_096L, thresholdMb = 256L, lowMemory = false)
    }

    @After
    fun tearDown() {
        LifecycleDiagnosticBridge.controller = null
        val restoreHost = savedBackgroundHost
        if (restoreHost != null) {
            BackgroundTaskRegistry.registerHost(restoreHost)
        } else {
            BackgroundTaskRegistry.clearHostForTests()
        }
        MmapLifecycleRegistry.resetForTests()
        StorageSpaceChecker.statOverrideForTests = null
        File(appContext.filesDir, "models").deleteRecursively()
        tempRoot.deleteRecursively()
        createdDbs.forEach { appContext.deleteDatabase(it) }
        createdDbs.clear()
    }

    private fun newDbController(): Pair<SqliteDiagnosticStorage, DefaultDiagnosticController> {
        val dbName = "p8c_diag_${System.nanoTime()}.db"
        createdDbs += dbName
        val storage = SqliteDiagnosticStorage(appContext, dbName)
        val metrics = DefaultMetricsCollector(storage = storage)
        val controller = DefaultDiagnosticController(
            appVersion = AppReleaseInfo.versionName,
            runtimeVersion = "quantchat-p8c-test",
            deviceStateProvider = { DiagnosticDeviceState(availableRamMb = 4096L) },
            storage = storage,
            metrics = metrics
        )
        return storage to controller
    }

    private fun configureShadowMemory(
        totalRamMb: Long,
        availRamMb: Long,
        thresholdMb: Long,
        lowMemory: Boolean
    ) {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().apply {
            totalMem = totalRamMb * 1024L * 1024L
            availMem = availRamMb * 1024L * 1024L
            threshold = thresholdMb * 1024L * 1024L
            this.lowMemory = lowMemory
        }
        shadowOf(am).setMemoryInfo(info)
    }

    private fun configureOnlineWifi(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork
        if (network != null) {
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(cm).setNetworkCapabilities(network, caps)
        }
    }

    private fun buildValidGgufBytes(totalSize: Int = 2048, arch: String = "qwen3"): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeIntLe(v: Int) {
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        }
        fun writeLongLe(v: Long) {
            out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        }
        fun writeGgufString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeLongLe(bytes.size.toLong())
            out.write(bytes)
        }

        out.write(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))
        writeIntLe(3)
        writeLongLe(0L) // tensor_count
        writeLongLe(1L) // kv_count
        writeGgufString("general.architecture")
        writeIntLe(8) // GGUF_TYPE_STRING
        writeGgufString(arch)

        val current = out.toByteArray()
        if (current.size >= totalSize) return current
        val padded = ByteArray(totalSize)
        System.arraycopy(current, 0, padded, 0, current.size)
        for (i in current.size until totalSize) {
            padded[i] = ((i * 31) and 0xFF).toByte()
        }
        return padded
    }

    private fun writeValidGgufFile(target: File, extraPayloadBytes: Int = 128): File {
        target.parentFile?.mkdirs()
        val bytes = buildValidGgufBytes(totalSize = 64 + extraPayloadBytes)
        target.writeBytes(bytes)
        return target
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class ScriptedBackend(
        private val backendId: String = "scripted-cpu",
        private val backendType: AcceleratorBackendType = AcceleratorBackendType.CPU,
        private val failLoadWith: Throwable? = null,
        private val failGenerateWith: Throwable? = null,
        var loadSessionReturnCount: Int = 24
    ) : InferenceBackend {
        override val versionInfo = EngineVersionInfo(backendId, "llama.cpp", "0.4.1", "arm64-v8a")
        override val capabilities = EngineCapabilities(
            supportedBackends = setOf(backendType),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = true,
            supportsNativeBenchmark = false,
            supportsGpuOffload = backendType == AcceleratorBackendType.VULKAN_GPU,
            supportsNpuOffload = false
        )
        private val _state = MutableStateFlow<EngineLifecycleState>(
            EngineLifecycleState.Initialized(versionInfo, capabilities)
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = _state

        override val runtimeCapabilities: RuntimeCapabilities
            get() = if (_state.value is EngineLifecycleState.Ready) {
                RuntimeCapabilities(
                    chat = true,
                    streaming = true,
                    sessionPersistence = true,
                    tokenization = true,
                    embeddings = true,
                    benchmarking = true,
                    localHttpServer = true,
                    gpuOffload = backendType == AcceleratorBackendType.VULKAN_GPU,
                    npuOffload = false
                )
            } else {
                RuntimeCapabilities.UNLOADED_DEFAULT
            }

        private var savedSessionBytes: ByteArray = "KV_SNAPSHOT".toByteArray()

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String): Boolean = true

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            failLoadWith?.let { throw it }
            val details = EngineModelDetails(
                architecture = "qwen2",
                contextLength = model.contextSize,
                modelRole = model.modelRole
            )
            val ready = EngineLifecycleState.Ready(model.modelId, 1, model, null, details)
            _state.value = ready
            return ready
        }

        override suspend fun unload() {
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            failGenerateWith?.let { throw it }
            emit(GenerationEvent.TokenDelta("Hello", 1))
            emit(GenerationEvent.TokenDelta("Hello world", 2))
            emit(
                GenerationEvent.Completed(
                    finalText = "Hello world",
                    elapsedMs = 40L,
                    tokenCount = 2,
                    tokensPerSecond = 50f,
                    wasStopped = false
                )
            )
        }

        override suspend fun cancel() {}

        override suspend fun tokenize(text: String): IntArray =
            text.split(" ").filter { it.isNotEmpty() }.mapIndexed { idx, _ -> idx + 10 }.toIntArray()

        override suspend fun detokenize(tokens: IntArray): String =
            tokens.joinToString(" ") { "tok$it" }

        override suspend fun embed(text: String): FloatArray = floatArrayOf(0.6f, 0.8f, 0.0f)

        override suspend fun formatChat(turns: List<ChatTurn>, template: String): String? = null

        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int): SessionSaveResult {
            val file = File(path)
            file.parentFile?.mkdirs()
            file.writeBytes(savedSessionBytes)
            return SessionSaveResult(sessionId = sessionId, path = path, tokensSaved = 24)
        }

        override suspend fun loadSession(sessionId: SessionId, path: String): Int {
            val file = File(path)
            return if (file.exists()) loadSessionReturnCount else -1
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult =
            BenchmarkResult(
                prefillTokensPerSec = 120f,
                decodeTokensPerSec = 22f,
                prefillTokens = prefillTokens,
                decodeTokens = decodeTokens,
                elapsedMs = 150L,
                isNativeBench = false,
                notes = "Scripted segmented timing ($backendId)",
                measurementMode = BenchmarkMeasurementMode.SEGMENTED_INFERENCE
            )
    }

    @Test
    fun `1 CPU topology thermal API distinction and critical thermal immediate persistence`() = runBlocking {
        val (storage, controller) = newDbController()
        try {
            val modelsDir = File(tempRoot, "models_1").apply { mkdirs() }
            val sessionDir = File(tempRoot, "sessions_1").apply { mkdirs() }
            val hw = HardwareCapabilityManager(appContext)
            val rm = RuntimeResourceManager(hw)
            val orchestrator = RuntimeOrchestrator(
                primaryBackend = ScriptedBackend(),
                hardwareManager = hw,
                resourceManager = rm,
                modelRegistry = LocalModelRegistry(modelsDir),
                sessionManager = SessionCacheManager(sessionDir)
            )
            orchestrator.attachDiagnosticController(controller)
            orchestrator.initialize()
            orchestrator.updateScheduleConfig(
                mode = CpuScheduleMode.ECO,
                autoThermalDownshift = true,
                manualThreadsOverride = null,
                calibratedOptimalThreads = null,
                calibratedDeviceSignature = null
            )

            // Exercise CRITICAL transition (immediate SQLite persistence) and UNAVAILABLE distinction (-1 unknown OS status)
            hw.onPlatformThermalStatusChanged(PowerManager.THERMAL_STATUS_CRITICAL)
            hw.onPlatformThermalStatusChanged(-1)
            val capAfterUnavailable = hw.getDeviceCapabilities()
            assertEquals(DeviceCapabilities.THERMAL_STATUS_UNKNOWN, capAfterUnavailable.thermalStatus)

            controller.flushPendingPersistence()
            val allEvents = storage.queryEvents(DiagnosticEventQuery(limit = 100, ascending = true))
            val cpuProbe = allEvents.firstOrNull { it.eventType == "cpu_topology_probed" }
            assertNotNull(cpuProbe)
            assertEquals("false", cpuProbe!!.diagnosticDetails["affinity_control_supported"])
            assertEquals("false", cpuProbe.diagnosticDetails["frequency_control_supported"])

            assertTrue(allEvents.any { it.eventType == "schedule_config_updated" })
            val thermalMonitor = allEvents.firstOrNull { it.eventType == "thermal_monitoring_started" }
            assertNotNull(thermalMonitor)

            val criticalChange = allEvents.firstOrNull {
                it.eventType == "thermal_status_changed" && it.severity == DiagnosticSeverity.CRITICAL
            }
            assertNotNull(criticalChange)
            assertEquals(DiagnosticErrorCode.THERMAL_SHUTDOWN, criticalChange!!.errorCode)

            val unavailableChange = allEvents.firstOrNull {
                it.eventType == "thermal_status_changed" && it.result == DiagnosticResult.NOT_AVAILABLE
            }
            assertNotNull(unavailableChange)

            val thermalMetric = storage.queryMetrics(
                DiagnosticMetricQuery(metricName = DiagnosticMetricId.THERMAL_STATUS_CODE.metricName)
            )
            assertTrue(thermalMetric.isNotEmpty())
        } finally {
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `2 memory snapshots peak memory metric pressure admission block and OOM immediate persistence`() = runBlocking {
        val (storage, controller) = newDbController()
        try {
            val modelsDir = File(tempRoot, "models_2").apply { mkdirs() }
            val sessionDir = File(tempRoot, "sessions_2").apply { mkdirs() }
            val gguf = writeValidGgufFile(File(modelsDir, "tiny.gguf"), 512)

            val hw = HardwareCapabilityManager(appContext)
            val orchestrator = RuntimeOrchestrator(
                primaryBackend = ScriptedBackend(),
                hardwareManager = hw,
                resourceManager = RuntimeResourceManager(hw),
                modelRegistry = LocalModelRegistry(modelsDir),
                sessionManager = SessionCacheManager(sessionDir)
            )
            orchestrator.attachDiagnosticController(controller)
            orchestrator.initialize()
            orchestrator.loadModel(ModelId("tiny.gguf"), "tiny.gguf", gguf, contextSize = 512, threads = 2)
            orchestrator.unloadModel()

            // Trigger OS low-memory pressure + blocked admission
            configureShadowMemory(totalRamMb = 1_024L, availRamMb = 16L, thresholdMb = 512L, lowMemory = true)
            var admissionBlocked = false
            try {
                orchestrator.loadModel(ModelId("tiny.gguf"), "tiny.gguf", gguf, contextSize = 8192, threads = 2)
            } catch (_: EngineError.InsufficientMemory) {
                admissionBlocked = true
            }
            assertTrue(admissionBlocked)

            // Trigger OutOfMemoryError in backend -> immediate persistence
            configureShadowMemory(totalRamMb = 8_192L, availRamMb = 4_096L, thresholdMb = 256L, lowMemory = false)
            val oomOrchestrator = RuntimeOrchestrator(
                primaryBackend = ScriptedBackend(failLoadWith = OutOfMemoryError("Simulated native OOM")),
                hardwareManager = hw,
                resourceManager = RuntimeResourceManager(hw),
                modelRegistry = LocalModelRegistry(modelsDir),
                sessionManager = SessionCacheManager(sessionDir)
            )
            oomOrchestrator.attachDiagnosticController(controller)
            var threwOom = false
            try {
                oomOrchestrator.loadModel(ModelId("tiny.gguf"), "tiny.gguf", gguf, contextSize = 512, threads = 2)
            } catch (_: OutOfMemoryError) {
                threwOom = true
            }
            assertTrue(threwOom)

            // Synchronous OOM must be queryable immediately before flushing async channel
            val immediateOom = storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.MEMORY_MANAGER, eventType = "memory_allocation_failed")
            )
            assertEquals(1, immediateOom.size)
            assertEquals(DiagnosticSeverity.CRITICAL, immediateOom[0].severity)
            assertEquals(DiagnosticErrorCode.INSUFFICIENT_MEMORY, immediateOom[0].errorCode)

            controller.flushPendingPersistence()
            val allEvents = storage.queryEvents(DiagnosticEventQuery(limit = 200))
            assertTrue(allEvents.any { it.eventType == "memory_snapshot_before" })
            assertTrue(allEvents.any { it.eventType == "memory_snapshot_after" })
            assertTrue(allEvents.any { it.eventType == "memory_pressure_detected" })
            assertTrue(allEvents.any { it.eventType == "model_load_blocked_admission" })

            val peakMetrics = storage.queryMetrics(
                DiagnosticMetricQuery(metricName = DiagnosticMetricId.PEAK_MEMORY_MB.metricName)
            )
            assertTrue(peakMetrics.isNotEmpty())
        } finally {
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `3 vulkan to cpu failover records actual_backend per inference and full engine metrics`() = runBlocking {
        val (storage, controller) = newDbController()
        try {
            val modelsDir = File(tempRoot, "models_3").apply { mkdirs() }
            val sessionDir = File(tempRoot, "sessions_3").apply { mkdirs() }
            val gguf = writeValidGgufFile(File(modelsDir, "chat.gguf"), 512)

            val usableProbe = VulkanProbeResult(
                status = VulkanProbeStatus.AVAILABLE,
                nativeLibraryLoaded = true,
                systemVulkanSupported = true,
                systemVulkanVersion = "1.3.0",
                deviceName = "Adreno 750 Test",
                vendorLabel = "Qualcomm (Adreno)",
                driverVersionLabel = "512.762",
                vulkanApiVersionLabel = "1.3.260",
                supports16BitStorage = true,
                supportsFp16Compute = true,
                supportsCooperativeMatrix = false,
                deviceLocalHeapMb = 4096L,
                hostVisibleHeapMb = 2048L,
                recommendedMaxOffloadMb = 2048L,
                bufferTransferSelfTestPassed = true,
                operatorSelfTestPassed = true,
                selfTestSummary = "Vulkan test probe ok"
            )
            val hw = HardwareCapabilityManager(
                context = appContext,
                vulkanNativeProbe = { usableProbe }
            )
            val failingGpu = ScriptedBackend(
                backendId = "vulkan-gpu",
                backendType = AcceleratorBackendType.VULKAN_GPU,
                failGenerateWith = EngineError.GenerationFailed("Simulated Vulkan dispatch error")
            )
            val cpuFallback = ScriptedBackend(backendId = "llamacpp-cpu", backendType = AcceleratorBackendType.CPU)

            val orchestrator = RuntimeOrchestrator(
                primaryBackend = cpuFallback,
                hardwareManager = hw,
                resourceManager = RuntimeResourceManager(hw),
                modelRegistry = LocalModelRegistry(modelsDir),
                sessionManager = SessionCacheManager(sessionDir),
                vulkanBackend = failingGpu,
                vulkanProbeProvider = { usableProbe }
            )
            orchestrator.attachDiagnosticController(controller)
            orchestrator.initialize()
            orchestrator.loadModel(ModelId("chat.gguf"), "chat.gguf", gguf, contextSize = 512, threads = 2)

            orchestrator.streamChat(
                threadId = "t1",
                modelId = ModelId("chat.gguf"),
                systemPrompt = "Be concise.",
                history = emptyList(),
                userPrompt = "Ping",
                modelFamilyHint = "qwen2",
                contextSize = 512,
                maxTokens = 32,
                temperature = 0.2f
            ).collect()

            orchestrator.tokenizeText("hello world")
            orchestrator.detokenizeTokens(intArrayOf(10, 11))
            orchestrator.runTokenizeRoundTrip("hello world")
            orchestrator.generateEmbedding("embed text")
            orchestrator.runBenchmark()
            orchestrator.calibrateOptimalThreads()
            orchestrator.unloadModel()

            controller.flushPendingPersistence()
            val events = storage.queryEvents(DiagnosticEventQuery(limit = 300, ascending = true))

            assertTrue(events.any { it.eventType == "vulkan_probe_completed" && it.diagnosticDetails["device"] == "Adreno 750 Test" })
            assertTrue(events.any { it.eventType == "gpu_buffer_allocation_test" })
            assertTrue(events.any { it.eventType == "gpu_offload_configured" })
            assertTrue(events.any { it.eventType == "cpu_fallback_triggered" })

            val promptEvt = events.firstOrNull { it.eventType == "prompt_processed" }
            assertNotNull(promptEvt)
            assertEquals("CPU", promptEvt!!.diagnosticDetails["actual_backend"])

            val infCompleted = events.firstOrNull { it.eventType == "inference_completed" }
            assertNotNull(infCompleted)
            assertEquals("CPU", infCompleted!!.diagnosticDetails["actual_backend"])

            assertTrue(events.any { it.eventType == "tokenization_completed" })
            assertTrue(events.any { it.eventType == "detokenization_completed" })
            assertTrue(events.any { it.eventType == "tokenization_round_trip_completed" })
            assertTrue(events.any { it.eventType == "embedding_completed" })
            assertTrue(events.any { it.eventType == "benchmark_completed" })
            assertTrue(events.any { it.eventType == "calibration_completed" })
            assertTrue(events.any { it.eventType == "model_unload_completed" })

            val allMetrics = storage.queryMetrics(DiagnosticMetricQuery(limit = 200))
            assertTrue(allMetrics.any { it.metricName == DiagnosticMetricId.MODEL_LOAD_DURATION_MS.metricName })
            assertTrue(allMetrics.any { it.metricName == DiagnosticMetricId.TIME_TO_FIRST_TOKEN_MS.metricName })
            assertTrue(allMetrics.any { it.metricName == DiagnosticMetricId.PROMPT_PROCESSING_TPS.metricName })
            assertTrue(allMetrics.any { it.metricName == DiagnosticMetricId.GENERATION_TPS.metricName })
        } finally {
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `4 session manager reports absence corruption mismatches and verified restore honestly`() = runBlocking {
        val (storage, controller) = newDbController()
        try {
            val sessionDir = File(tempRoot, "sessions_4").apply { mkdirs() }
            val sessionMgr = SessionCacheManager(sessionDir).apply {
                diagnosticController = controller
            }
            val backend = ScriptedBackend().apply {
                loadModel(ModelConfig(ModelId("m1.gguf"), "m1.gguf", "m1.gguf", "file://m1.gguf", 512, 2))
            }
            val spec = KvCacheFingerprintSpec(
                modelId = "m1.gguf",
                modelFileSizeBytes = 1024L,
                contextSize = 512,
                systemPromptSha256 = "abc123"
            )

            // 1. Absent
            val absent = sessionMgr.inspectAndRestoreSession(backend, "thread_absent", spec)
            assertNull(absent.metadata)
            assertNull(absent.invalidation)
            assertFalse(absent.isHit)

            // 2. Save + Verified restore
            val saved = sessionMgr.persistSessionWithSpec(backend, "thread_ok", spec, maxTokens = 512, turnCount = 2)
            assertNotNull(saved)
            val restored = sessionMgr.inspectAndRestoreSession(backend, "thread_ok", spec)
            assertTrue(restored.isHit)
            assertNotNull(restored.metadata)

            // 3. Backend returns -1 -> session_restoration_failed (never reported verified)
            backend.loadSessionReturnCount = -1
            val failedRestore = sessionMgr.inspectAndRestoreSession(backend, "thread_ok", spec)
            assertFalse(failedRestore.isHit)
            assertNotNull(failedRestore.invalidation)
            backend.loadSessionReturnCount = 24

            // 4. Compatibility mismatch (contextSize changed)
            sessionMgr.persistSessionWithSpec(backend, "thread_mismatch", spec, maxTokens = 512, turnCount = 1)
            val changedSpec = spec.copy(contextSize = 1024)
            val mismatched = sessionMgr.inspectAndRestoreSession(backend, "thread_mismatch", changedSpec)
            assertFalse(mismatched.isHit)
            assertNotNull(mismatched.invalidation)

            // 5. Corrupt manifest JSON
            sessionMgr.persistSessionWithSpec(backend, "thread_corrupt", spec, maxTokens = 512, turnCount = 1)
            File(sessionDir, "thread_corrupt.manifest.json").writeText("{not-json!!!")
            val corrupt = sessionMgr.inspectAndRestoreSession(backend, "thread_corrupt", spec)
            assertFalse(corrupt.isHit)
            assertNotNull(corrupt.invalidation)

            // 6. Legacy .meta format
            File(sessionDir, "thread_legacy.llama_session").writeText("legacy_bin")
            File(sessionDir, "thread_legacy.meta").writeText("old_hash")
            val legacy = sessionMgr.inspectAndRestoreSession(backend, "thread_legacy", spec)
            assertFalse(legacy.isHit)
            assertNotNull(legacy.invalidation)

            controller.flushPendingPersistence()
            val events = storage.queryEvents(DiagnosticEventQuery(module = DiagnosticSubsystem.SESSION_MANAGER, limit = 100))
            assertTrue(events.any { it.eventType == "session_snapshot_absent" })
            assertTrue(events.any { it.eventType == "session_save_completed" })
            assertTrue(events.any { it.eventType == "session_restored_verified" })
            assertTrue(events.any { it.eventType == "session_restoration_failed" })
            assertTrue(events.any { it.eventType == "session_compatibility_failed" })
            assertEquals(2, events.count { it.eventType == "session_corrupted" })
        } finally {
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `5 download resume SHA-256 verification SAF import delete guard and token scrubbing`() = runBlocking {
        val (storage, controller) = newDbController()
        val server = ServerSocket(0, 6, InetAddress.getByName("127.0.0.1"))
        val fullPayload = buildValidGgufBytes(totalSize = 4096, arch = "qwen3")
        val fullSha = sha256Hex(fullPayload)
        val splitOffset = 1536
        val requestCounter = AtomicInteger(0)

        val serverThread = thread(start = true, isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    val reqNum = requestCounter.incrementAndGet()
                    sock.use { client ->
                        val reader = BufferedInputStream(client.getInputStream()).bufferedReader()
                        val headers = mutableMapOf<String, String>()
                        var requestLine = reader.readLine()
                        val firstLine = requestLine.orEmpty()
                        while (!requestLine.isNullOrEmpty()) {
                            val idx = requestLine.indexOf(':')
                            if (idx > 0) {
                                headers[requestLine.substring(0, idx).trim().lowercase()] =
                                    requestLine.substring(idx + 1).trim()
                            }
                            requestLine = reader.readLine()
                        }
                        val out = client.getOutputStream()
                        if (firstLine.contains("resume-ok") && reqNum == 1) {
                            val hdr = (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${fullPayload.size}\r\n" +
                                    "ETag: \"p8c-v1\"\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray()
                            out.write(hdr)
                            out.write(fullPayload, 0, splitOffset)
                            out.flush()
                        } else if (firstLine.contains("resume-ok")) {
                            val start = headers["range"]?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull() ?: 0
                            val remaining = fullPayload.size - start
                            val hdr = (
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Length: $remaining\r\n" +
                                    "Content-Range: bytes $start-${fullPayload.size - 1}/${fullPayload.size}\r\n" +
                                    "ETag: \"p8c-v1\"\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray()
                            out.write(hdr)
                            out.write(fullPayload, start, remaining)
                            out.flush()
                        } else {
                            // Complete payload that fails expected SHA-256 verification
                            val hdr = (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${fullPayload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray()
                            out.write(hdr)
                            out.write(fullPayload)
                            out.flush()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        try {
            configureOnlineWifi(appContext)
            StorageSpaceChecker.statOverrideForTests = { (512L * 1024L * 1024L) to (1024L * 1024L * 1024L) }

            val repo = HuggingFaceModelRepository(appContext).apply {
                diagnosticController = controller
            }
            assertTrue("Expected online Wi-Fi state before loopback download", repo.isNetworkConnected())
            repo.modelsDirectory.listFiles()?.forEach { it.delete() }

            // 1. Loopback download interruption + HTTP 206 resume + SHA-256 verification
            val resumeOpCtx = controller.beginOperation(
                module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                operationName = "loopback_download_resume"
            )
            val resumeUrl = "http://127.0.0.1:${server.localPort}/resume-ok/model.gguf"
            var interrupted = false
            try {
                repo.streamDownloadFile(
                    repoId = "Qwen/Test-GGUF",
                    rfilename = "model.gguf",
                    downloadUrl = resumeUrl,
                    token = null,
                    expectedTotalBytes = fullPayload.size.toLong(),
                    expectedSha256 = fullSha,
                    operationContext = resumeOpCtx
                ) {}
            } catch (_: Exception) {
                interrupted = true
            }
            assertTrue("Expected initial partial stream to fail on premature EOF (requests=${requestCounter.get()})", interrupted)

            var verifiedCompleted = false
            repo.streamDownloadFile(
                repoId = "Qwen/Test-GGUF",
                rfilename = "model.gguf",
                downloadUrl = resumeUrl,
                token = null,
                expectedTotalBytes = fullPayload.size.toLong(),
                expectedSha256 = fullSha,
                operationContext = resumeOpCtx
            ) { sample ->
                if (sample.completed && sample.verifiedSha256 == fullSha) {
                    verifiedCompleted = true
                }
            }
            assertTrue("Expected resumed download to complete with verified SHA-256", verifiedCompleted)

            // 2. Wrong SHA-256 -> immediate model_verification_failed
            val badShaUrl = "http://127.0.0.1:${server.localPort}/bad-sha/bad.gguf"
            var badShaThrew = false
            try {
                repo.streamDownloadFile(
                    repoId = "Qwen/BadSha",
                    rfilename = "bad.gguf",
                    downloadUrl = badShaUrl,
                    token = null,
                    expectedTotalBytes = fullPayload.size.toLong(),
                    expectedSha256 = "0".repeat(64),
                    operationContext = resumeOpCtx
                ) {}
            } catch (_: Exception) {
                badShaThrew = true
            }
            assertTrue("Expected SHA-256 mismatch download to throw", badShaThrew)

            val immediateVerifyFail = storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.MODEL_MANAGER, eventType = "model_verification_failed")
            )
            assertEquals("Expected immediate model_verification_failed count == 1", 1, immediateVerifyFail.size)

            // 3. SAF import & invalid extension error
            val sampleFile = writeValidGgufFile(File(tempRoot, "saf_import.gguf"), 256)
            val imported = repo.importLocalGgufUri(Uri.fromFile(sampleFile))
            assertTrue("Expected imported SAF file to end with .gguf, got ${imported.diskFileName}", imported.diskFileName.endsWith(".gguf"))

            val badTxt = File(tempRoot, "not_a_model.txt").apply { writeText("hello") }
            var badFailed = false
            try {
                repo.importLocalGgufUri(Uri.fromFile(badTxt))
            } catch (_: Exception) {
                badFailed = true
            }
            assertTrue("Expected corrupt non-GGUF SAF import to throw", badFailed)

            // 4. Delete guard on active mmap lease
            val importedDisk = repo.resolveLocalFile(imported.diskFileName)!!
            val lease = MmapLifecycleRegistry.acquireReadMapping(
                file = importedDisk,
                modelId = "test-model",
                backendId = "llamacpp",
                useMmap = true
            )
            val blockedDelete = ModelFileLifecycleManager.deleteSafely(importedDisk)
            assertTrue("Expected deleteSafely to be blocked while mmap lease is active, got $blockedDelete", blockedDelete is SafeDeleteOutcome.BlockedActiveMapping)
            MmapLifecycleRegistry.releaseMapping(lease)

            // 5. Offline Hub call with secret token -> must NOT leak token
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            shadowOf(cm).setActiveNetworkInfo(null)
            shadowOf(cm).setDefaultNetworkActive(false)
            assertFalse("Expected offline connectivity before Hub search", repo.isNetworkConnected())
            val secretToken = "hf_SUPER_SECRET_TOKEN_XYZ_12345"
            var searchThrew = false
            try {
                repo.searchGgufModels("qwen", secretToken)
            } catch (_: Exception) {
                searchThrew = true
            }
            assertTrue("Expected offline searchGgufModels to throw", searchThrew)

            // 6. StorageMaintenanceRunner sweep
            val chatRepo = ChatRepository(AppChatDatabase.getInstance(appContext).chatDao())
            val sweepReport = StorageMaintenanceRunner.sweep(
                hfRepository = repo,
                chatRepository = chatRepo,
                sessionManager = SessionCacheManager(File(tempRoot, "sessions_5")),
                checkUpdatesOnline = false,
                diagnosticController = controller
            )
            assertTrue("Expected >= 1 verified GGUF file in sweep, got ${sweepReport.verifiedGgufCount}", sweepReport.verifiedGgufCount >= 1)

            controller.flushPendingPersistence()
            val allEvents = storage.queryEvents(DiagnosticEventQuery(limit = 150))
            val eventSummary = allEvents.joinToString { "${it.eventType}:${it.diagnosticDetails}" }
            assertTrue("Missing download_resumed(206_append) in [$eventSummary]", allEvents.any { it.eventType == "download_resumed" && it.diagnosticDetails["range_mode"] == "206_append" })
            assertTrue("Missing model_sha256_verified in [$eventSummary]", allEvents.any { it.eventType == "model_sha256_verified" })
            assertTrue("Missing model_imported_saf in [$eventSummary]", allEvents.any { it.eventType == "model_imported_saf" })
            assertTrue("Missing model_import_failed in [$eventSummary]", allEvents.any { it.eventType == "model_import_failed" })
            assertTrue("Missing hub_search_failed in [$eventSummary]", allEvents.any { it.eventType == "hub_search_failed" })
            assertTrue("Missing model_update_check_completed in [$eventSummary]", allEvents.any { it.eventType == "model_update_check_completed" })

            allEvents.forEach { evt ->
                val serialized = evt.diagnosticDetails.entries.joinToString { "${it.key}=${it.value}" }
                assertFalse("HF token leaked into diagnostic event", serialized.contains(secretToken))
            }
        } finally {
            server.close()
            serverThread.interrupt()
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `6 local HTTP API emits startup routes auth rejection without token leak 503 unavailable and SSE lifecycle`() = runBlocking {
        val (storage, controller) = newDbController()
        val backend = ScriptedBackend()
        val router = LocalOpenAiRouter(backend = backend)
        val server = LocalHttpServer(router).apply {
            diagnosticController = controller
        }
        try {
            // Invalid port check
            val invalidState = server.startAndAwait(LocalServerConfig(port = 80))
            assertTrue(invalidState is LocalServerState.Error)

            val port = ServerSocket(0).use { it.localPort }
            val bearerSecret = "qc-secret-bearer-token-987654"
            val cfg = LocalServerConfig(
                hostMode = LocalServerHostMode.LOOPBACK_ONLY,
                port = port,
                requireTokenOnLoopback = true,
                bearerToken = bearerSecret,
                idleTimeoutMinutes = 0
            )
            val started = server.startAndAwait(cfg)
            assertTrue(started is LocalServerState.Running)

            // Unauthenticated -> 401
            val unauthConn = (URL("http://127.0.0.1:$port/v1/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
            }
            assertEquals(401, unauthConn.responseCode)
            unauthConn.disconnect()

            // Authenticated while unloaded -> 503 model_not_loaded
            val unloadedConn = (URL("http://127.0.0.1:$port/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $bearerSecret")
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                outputStream.use {
                    it.write("""{"model":"test","messages":[{"role":"user","content":"hi"}]}""".toByteArray())
                }
            }
            assertEquals(503, unloadedConn.responseCode)
            unloadedConn.disconnect()

            // Load model and execute SSE stream -> http_sse_stream_started + completed
            backend.loadModel(ModelConfig(ModelId("http.gguf"), "http.gguf", "http.gguf", "file://http.gguf", 512, 2))
            val sseConn = (URL("http://127.0.0.1:$port/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $bearerSecret")
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                outputStream.use {
                    it.write("""{"model":"http.gguf","stream":true,"messages":[{"role":"user","content":"ping"}]}""".toByteArray())
                }
            }
            assertEquals(200, sseConn.responseCode)
            val ssePayload = sseConn.inputStream.bufferedReader().readText()
            assertTrue(ssePayload.contains("[DONE]"))
            sseConn.disconnect()

            server.stop()
            controller.flushPendingPersistence()

            val httpEvents = storage.queryEvents(DiagnosticEventQuery(module = DiagnosticSubsystem.LOCAL_HTTP_API, limit = 100))
            assertTrue(httpEvents.any { it.eventType == "http_server_start_failed" })
            assertTrue(httpEvents.any { it.eventType == "http_server_started" && it.diagnosticDetails["endpoints"]?.contains("/v1/chat/completions") == true })
            assertTrue(httpEvents.any { it.eventType == "http_request_auth_rejected" })
            assertTrue(httpEvents.any { it.eventType == "http_request_model_unavailable" && it.diagnosticDetails["reason"] == "model_not_loaded" })
            assertTrue(httpEvents.any { it.eventType == "http_sse_stream_started" })
            assertTrue(httpEvents.any { it.eventType == "http_sse_stream_completed" })
            assertTrue(httpEvents.any { it.eventType == "http_server_stopped" })

            httpEvents.forEach { evt ->
                val text = evt.diagnosticDetails.values.joinToString(" ")
                assertFalse("Bearer token leaked into HTTP diagnostics", text.contains(bearerSecret))
            }
            val latencyMetrics = storage.queryMetrics(
                DiagnosticMetricQuery(metricName = DiagnosticMetricId.HTTP_REQUEST_LATENCY_MS.metricName)
            )
            assertTrue(latencyMetrics.isNotEmpty())
        } finally {
            server.stop()
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `7 android lifecycle captures FGS timeout task removed background block workmanager and process restart`() = runBlocking {
        val (storage, controller) = newDbController()
        try {
            // 1. Buffer process restart diagnostics BEFORE attaching DiagnosticController (tests pre-init queue)
            val prefs = appContext.getSharedPreferences(QuantChatApplication.PREFS_LIFECYCLE_MARKER, Context.MODE_PRIVATE)
            prefs.edit()
                .putInt(QuantChatApplication.KEY_LAST_PID, 999_999)
                .putLong(QuantChatApplication.KEY_LAST_STARTED_AT_MS, System.currentTimeMillis() - 10_000L)
                .putBoolean(QuantChatApplication.KEY_CLEAN_EXIT, false)
                .commit()

            val app = appContext as QuantChatApplication
            app.recordProcessStartDiagnostics()
            LifecycleDiagnosticBridge.controller = controller

            // 2. Drive real Application.ActivityLifecycleCallbacks via a lightweight ComponentActivity
            val actController = Robolectric.buildActivity(ComponentActivity::class.java)
            val savedBundle = Bundle().apply { putString("restore", "1") }
            actController.create(savedBundle).start().stop().destroy()

            // 3. Background FGS block
            BackgroundTaskRegistry.setAppInForeground(false)
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            shadowOf(am).setProcesses(
                listOf(
                    ActivityManager.RunningAppProcessInfo(
                        appContext.packageName,
                        android.os.Process.myPid(),
                        arrayOf(appContext.packageName)
                    ).apply {
                        importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
                    }
                )
            )
            val blockedOutcome = ForegroundServiceLauncher.startOrUpdateDownloadService(
                appContext,
                DownloadServiceSnapshot(isRunning = true, modelName = "test.gguf")
            )
            assertEquals(ForegroundLaunchOutcome.BLOCKED_BACKGROUND_RESTRICTION, blockedOutcome)

            // 4. FGS timeout & task removed (isolate from QuantChatApplication lazy QuantRuntimeHost singleton)
            BackgroundTaskRegistry.registerHost(object : BackgroundExecutionHost {
                override fun isThermalBlockingNonEssentialMaintenance(): Boolean = false
                override fun onPauseDownloadFromNotification() {}
                override fun onCancelDownloadFromNotification() {}
                override fun onStopInferenceFromNotification() {}
                override suspend fun runMaintenanceSweep(checkUpdatesOnline: Boolean) = MaintenanceReport()
                override fun createLaunchMainIntent(openModelsTab: Boolean) = Intent()
            })
            val dlSvc = Robolectric.buildService(ModelDownloadService::class.java).create().get()
            dlSvc.onTimeout(1, 0)

            BackgroundTaskRegistry.updateInferenceService(
                InferenceServiceSnapshot(isRunning = true, modelName = "test.gguf")
            )
            val infSvc = Robolectric.buildService(InferenceForegroundService::class.java).create().get()
            infSvc.onTaskRemoved(Intent())

            val apiSvc = Robolectric.buildService(LocalApiForegroundService::class.java).create().get()
            apiSvc.onTaskRemoved(Intent())

            // 5. WorkManager skip (no host), thermal deferral, and completion
            BackgroundTaskRegistry.clearHostForTests()
            val skipWorker = TestListenableWorkerBuilder<ModelMaintenanceWorker>(appContext).build()
            assertTrue(skipWorker.doWork() is ListenableWorker.Result.Success)

            BackgroundTaskRegistry.registerHost(object : BackgroundExecutionHost {
                override fun isThermalBlockingNonEssentialMaintenance(): Boolean = true
                override fun onPauseDownloadFromNotification() {}
                override fun onCancelDownloadFromNotification() {}
                override fun onStopInferenceFromNotification() {}
                override suspend fun runMaintenanceSweep(checkUpdatesOnline: Boolean) = MaintenanceReport()
                override fun createLaunchMainIntent(openModelsTab: Boolean) = Intent()
            })
            val deferWorker = TestListenableWorkerBuilder<ModelMaintenanceWorker>(appContext).build()
            assertTrue(deferWorker.doWork() is ListenableWorker.Result.Retry)

            BackgroundTaskRegistry.registerHost(object : BackgroundExecutionHost {
                override fun isThermalBlockingNonEssentialMaintenance(): Boolean = false
                override fun onPauseDownloadFromNotification() {}
                override fun onCancelDownloadFromNotification() {}
                override fun onStopInferenceFromNotification() {}
                override suspend fun runMaintenanceSweep(checkUpdatesOnline: Boolean) =
                    MaintenanceReport(verifiedGgufCount = 2)
                override fun createLaunchMainIntent(openModelsTab: Boolean) = Intent()
            })
            val okWorker = TestListenableWorkerBuilder<ModelMaintenanceWorker>(appContext).build()
            assertTrue(okWorker.doWork() is ListenableWorker.Result.Success)

            controller.flushPendingPersistence()
            val lifecycleEvents = storage.queryEvents(DiagnosticEventQuery(module = DiagnosticSubsystem.ANDROID_LIFECYCLE, limit = 150))

            assertTrue(lifecycleEvents.any { it.eventType == "process_prior_unclean_termination" })
            assertTrue(lifecycleEvents.any { it.eventType == "process_started" })
            assertTrue(lifecycleEvents.any { it.eventType == "activity_created" && it.diagnosticDetails["recreated"] == "true" })
            assertTrue(lifecycleEvents.any { it.eventType == "app_foreground_entered" })
            assertTrue(lifecycleEvents.any { it.eventType == "app_background_entered" })
            assertTrue(lifecycleEvents.any { it.eventType == "activity_destroyed" })
            assertTrue(lifecycleEvents.any { it.eventType == "fgs_launch_blocked_background" && it.errorCode == DiagnosticErrorCode.LIFECYCLE_BACKGROUND_RESTRICTED })
            assertTrue(lifecycleEvents.any { it.eventType == "fgs_download_timeout" && it.errorCode == DiagnosticErrorCode.LIFECYCLE_BACKGROUND_RESTRICTED })
            assertTrue(lifecycleEvents.any { it.eventType == "fgs_inference_task_removed" })
            assertTrue(lifecycleEvents.any { it.eventType == "fgs_local_api_task_removed" })
            assertTrue(lifecycleEvents.any { it.eventType == "work_maintenance_skipped_no_host" })
            assertTrue(lifecycleEvents.any { it.eventType == "work_maintenance_deferred_thermal" })
            assertTrue(lifecycleEvents.any { it.eventType == "work_maintenance_completed" })
        } finally {
            controller.shutdown()
            storage.closeStorage()
        }
    }

    @Test
    fun `8 agent diagnostic tracker correlates multi-agent workflow timeline while AGENT_MANAGER remains NOT_AVAILABLE`() = runBlocking {
        val (storage, controller) = newDbController()
        val coordinator = QuantDiagnosticCoordinator(
            orchestratorSnapshotProvider = {
                OrchestratorSnapshot(
                    lifecycleState = EngineLifecycleState.Uninitialized,
                    versionInfo = EngineVersionInfo("cpu", "llama.cpp", "0.4.0", "arm64-v8a"),
                    capabilities = EngineCapabilities(
                        supportedBackends = setOf(AcceleratorBackendType.CPU),
                        supportsStreaming = false,
                        supportsKvSession = false,
                        supportsTokenize = false,
                        supportsEmbedding = false,
                        supportsNativeBenchmark = false,
                        supportsGpuOffload = false,
                        supportsNpuOffload = false
                    )
                )
            },
            runtimeStateProvider = { LocalRuntimeState.Unloaded() },
            localWeightsProvider = { emptyList() },
            storageSnapshotProvider = { StorageSpaceSnapshot(1000L, 500L, 0L, 0L) },
            activeDownloadProvider = { ActiveDownloadState() },
            localServerStateProvider = { LocalServerState.Stopped },
            backgroundStatusProvider = { BackgroundServicesStatus() },
            context = appContext
        )
        try {
            val tracker = AgentDiagnosticTracker(controller)
            val wf = tracker.beginWorkflow(workflowName = "research_and_summarize", agentId = "planner_1")
            tracker.recordAgentInit(wf, agentRole = "planner")
            tracker.recordTaskAssigned(wf, taskName = "search_local_docs", assigneeAgentId = "retriever_1")
            tracker.recordSequentialTransition(wf, fromStage = "plan", toStage = "retrieve")
            tracker.recordSearchOperation(wf, searchScope = "local_notes", resultCount = 4, durationMs = 18L)
            tracker.recordContextHandoff(wf, fromAgentId = "retriever_1", toAgentId = "writer_1", tokenBudget = 1024)
            tracker.recordToolExecution(wf, toolName = "markdown_formatter", success = true, durationMs = 9L)
            tracker.recordRetry(wf, stepName = "cite_check", attempt = 2, maxAttempts = 3, reason = "transient_parse")
            tracker.recordTimeout(wf, stepName = "remote_lookup", timeoutMs = 1500L)
            tracker.recordCancellation(wf, reason = "user_cancelled_step")
            tracker.recordWorkflowCompleted(wf)

            controller.flushPendingPersistence()
            val timeline = controller.getOperationTimeline(wf.workflowId)
            assertEquals(11, timeline.events.size)
            assertTrue(timeline.events.all { it.operationId == wf.workflowId && it.module == DiagnosticSubsystem.AGENT_MANAGER })

            // Honest subsystem status remains NOT_AVAILABLE on coordinator
            val agentHealth = coordinator.controller.registry.healthOf(DiagnosticSubsystem.AGENT_MANAGER)
            assertTrue(agentHealth.registered)
            assertFalse(agentHealth.initialized)
            assertEquals(DiagnosticResult.NOT_AVAILABLE, agentHealth.status)
            assertEquals(DiagnosticErrorCode.SUBSYSTEM_UNAVAILABLE, agentHealth.lastErrorCode)

            // Regression check: QuantRuntimeHost constructs cleanly with diagnosticCoordinator initialized after all StateFlows
            val host = com.example.data.QuantRuntimeHost(appContext, autoInitialize = false)
            try {
                val snapHealth = host.diagnosticController.registry.healthSnapshotFlow.value
                assertEquals(11, snapHealth.size)
                assertEquals(DiagnosticResult.NOT_AVAILABLE, snapHealth[DiagnosticSubsystem.AGENT_MANAGER]?.status)
            } finally {
                host.localHttpServer.stop()
                host.diagnosticCoordinator.shutdown()
            }
        } finally {
            coordinator.shutdown()
            controller.shutdown()
            storage.closeStorage()
        }
    }
}
