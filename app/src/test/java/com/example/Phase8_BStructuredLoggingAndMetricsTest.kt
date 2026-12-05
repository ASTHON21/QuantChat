package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.ActiveDownloadState
import com.example.data.LocalRuntimeState
import com.example.data.QuantDiagnosticCoordinator
import com.quantchat.diagnostics.DefaultDiagnosticController
import com.quantchat.diagnostics.DefaultMetricsCollector
import com.quantchat.diagnostics.DiagnosticBundleExporter
import com.quantchat.diagnostics.DiagnosticDeviceState
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticEvent
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticMetricId
import com.quantchat.diagnostics.DiagnosticMetricQuery
import com.quantchat.diagnostics.DiagnosticPrivacyFilter
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticRetentionPolicy
import com.quantchat.diagnostics.DiagnosticRuntimeInfo
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.diagnostics.NativeLogFileManager
import com.quantchat.diagnostics.SqliteDiagnosticStorage
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.BenchmarkMeasurementMode
import com.quantchat.engine.core.BenchmarkResult
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineModelDetails
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.vulkan.VulkanNativeBridge
import com.quantchat.engine.vulkan.VulkanNativeDiagnosticAdapter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.model.StorageSpaceSnapshot
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerHostMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase8_BStructuredLoggingAndMetricsTest {

    private lateinit var appContext: Context
    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        tempRoot = File(appContext.cacheDir, "p8b_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
        appContext.databaseList()
            .filter { it.startsWith("p8b_test_") }
            .forEach { appContext.deleteDatabase(it) }
    }

    @Test
    fun `sqlite storage persists filters paginates and reconstructs operation timelines`() = runBlocking {
        val dbName = "p8b_test_events_${System.nanoTime()}.db"
        val storage = SqliteDiagnosticStorage(appContext, dbName)
        try {
            val baseTs = 1_733_000_000_000L
            val events = listOf(
                DiagnosticEvent(
                    timestamp = baseTs + 100L,
                    operationId = "op_load_1",
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "gguf_verified",
                    severity = DiagnosticSeverity.INFO,
                    result = DiagnosticResult.PASS,
                    errorCode = DiagnosticErrorCode.NONE,
                    appVersion = "2.15.2.1",
                    runtimeVersion = "quantchat-test-rt",
                    diagnosticDetails = mapOf("arch" to "qwen2")
                ),
                DiagnosticEvent(
                    timestamp = baseTs + 250L,
                    operationId = "op_load_1",
                    module = DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                    eventType = "vulkan_init_warning",
                    severity = DiagnosticSeverity.WARNING,
                    result = DiagnosticResult.RECOVERED,
                    errorCode = DiagnosticErrorCode.GPU_BACKEND_FAILED,
                    durationMs = 150L,
                    appVersion = "2.15.2.1",
                    runtimeVersion = "quantchat-test-rt",
                    deviceState = DiagnosticDeviceState(availableRamMb = 3200L, thermalStatusCode = 1)
                ),
                DiagnosticEvent(
                    timestamp = baseTs + 500L,
                    operationId = "op_http_2",
                    module = DiagnosticSubsystem.LOCAL_HTTP_API,
                    eventType = "http_request_failed",
                    severity = DiagnosticSeverity.ERROR,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    durationMs = 42L,
                    appVersion = "2.15.2.1",
                    runtimeVersion = "quantchat-test-rt"
                ),
                DiagnosticEvent(
                    timestamp = baseTs + 750L,
                    operationId = "op_load_1",
                    module = DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "model_ready",
                    severity = DiagnosticSeverity.INFO,
                    result = DiagnosticResult.PASS,
                    appVersion = "2.15.2.1",
                    runtimeVersion = "quantchat-test-rt"
                )
            )
            storage.insertEvents(events)

            assertEquals(4L, storage.countEvents())

            // Time-range & severity filters
            val warnPlus = storage.queryEvents(
                DiagnosticEventQuery(
                    minSeverity = DiagnosticSeverity.WARNING,
                    startTimeMs = baseTs + 200L,
                    endTimeMs = baseTs + 600L
                )
            )
            assertEquals(2, warnPlus.size)

            // Module filter
            val httpOnly = storage.queryEvents(DiagnosticEventQuery(module = DiagnosticSubsystem.LOCAL_HTTP_API))
            assertEquals(1, httpOnly.size)
            assertEquals("op_http_2", httpOnly[0].operationId)

            // Pagination
            val page1 = storage.queryEvents(DiagnosticEventQuery(limit = 2, offset = 0, ascending = true))
            val page2 = storage.queryEvents(DiagnosticEventQuery(limit = 2, offset = 2, ascending = true))
            assertEquals(listOf(baseTs + 100L, baseTs + 250L), page1.map { it.timestamp })
            assertEquals(listOf(baseTs + 500L, baseTs + 750L), page2.map { it.timestamp })

            // Metrics + operation timeline correlation
            val collector = DefaultMetricsCollector(storage = storage)
            collector.recordDuration(
                metricId = DiagnosticMetricId.MODEL_LOAD_DURATION_MS,
                durationMs = 650L,
                operationId = "op_load_1"
            )
            delay(80L)

            val timeline = storage.getOperationTimeline("op_load_1")
            assertEquals("op_load_1", timeline.operationId)
            assertEquals(3, timeline.events.size)
            assertEquals(DiagnosticSubsystem.MODEL_MANAGER, timeline.rootModule)
            assertTrue(timeline.metrics.any { it.metricName == DiagnosticMetricId.MODEL_LOAD_DURATION_MS.metricName })
            collector.shutdown()
        } finally {
            storage.closeStorage()
        }
    }

    @Test
    fun `sqlite migrates cleanly from schema v1 to v2 preserving existing rows`() = runBlocking {
        val dbName = "p8b_test_migrate_${System.nanoTime()}.db"
        val dbFile = appContext.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Create genuine v1 database manually and insert pre-migration records
        val v1Db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            SqliteDiagnosticStorage.createV1Schema(v1Db)
            v1Db.version = 1
            v1Db.execSQL(
                """
                INSERT INTO ${SqliteDiagnosticStorage.TABLE_EVENTS}
                (event_id, timestamp_ms, operation_id, module, event_type, severity, severity_rank, result, error_code, duration_ms, app_version, runtime_version, device_state_json, details_json)
                VALUES ('legacy_evt_1', 1732900000000, 'op_legacy', 'inference_engine', 'legacy_event', 'INFO', 1, 'PASS', 'NONE', 120, '2.15.1.1', 'rt-1', '{}', '{"kept":"true"}')
                """.trimIndent()
            )
        } finally {
            v1Db.close()
        }

        val storage = SqliteDiagnosticStorage(appContext, dbName)
        try {
            val stats = storage.stats()
            assertEquals(2, stats.schemaVersion)
            assertEquals(1L, stats.eventCount)

            val migratedEvents = storage.queryEvents(DiagnosticEventQuery(operationId = "op_legacy"))
            assertEquals(1, migratedEvents.size)
            assertEquals("true", migratedEvents[0].diagnosticDetails["kept"])

            // Verify v2 counters table & schema meta work post-migration
            val collector = DefaultMetricsCollector(storage = storage)
            collector.incrementCounter("post_upgrade_counter", delta = 3L, module = DiagnosticSubsystem.MEMORY_MANAGER)
            delay(80L)
            val counters = storage.loadCounters()
            assertEquals(3L, counters.firstOrNull { it.counterName == "post_upgrade_counter" }?.value)
            collector.shutdown()
        } finally {
            storage.closeStorage()
        }
    }

    @Test
    fun `sqlite handles database corruption and retention limits safely`() = runBlocking {
        val dbName = "p8b_test_corrupt_${System.nanoTime()}.db"
        val storage = SqliteDiagnosticStorage(appContext, dbName)
        try {
            val now = System.currentTimeMillis()
            val batch = (1..25).map { idx ->
                DiagnosticEvent(
                    timestamp = now - (25 - idx) * 1_000L,
                    operationId = "op_$idx",
                    module = DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "evt_$idx",
                    severity = DiagnosticSeverity.INFO,
                    result = DiagnosticResult.PASS,
                    appVersion = "2.15.2.1",
                    runtimeVersion = "quantchat-test-rt"
                )
            }
            storage.insertEvents(batch)
            assertEquals(25L, storage.countEvents())

            val report = storage.enforceRetention(
                policy = DiagnosticRetentionPolicy(
                    maxAgeMs = 100_000L,
                    maxEvents = 10,
                    maxMetrics = 10,
                    maxDatabaseBytes = 10L * 1024L * 1024L
                ),
                nowMs = now
            )
            assertEquals(15, report.deletedOverflowEvents)
            assertEquals(10L, storage.countEvents())
        } finally {
            storage.closeStorage()
        }

        // Now corrupt the database file bytes on disk and verify clean recovery
        val dbFile = appContext.getDatabasePath(dbName)
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
        dbFile.writeBytes(ByteArray(256) { 0x5A.toByte() })

        val recoveredStorage = SqliteDiagnosticStorage(appContext, dbName)
        try {
            // Query/write after corruption triggers recovery instead of crashing
            recoveredStorage.insertEvents(
                listOf(
                    DiagnosticEvent(
                        module = DiagnosticSubsystem.ANDROID_LIFECYCLE,
                        eventType = "post_recovery",
                        severity = DiagnosticSeverity.INFO,
                        result = DiagnosticResult.RECOVERED,
                        appVersion = "2.15.2.1",
                        runtimeVersion = "quantchat-test-rt"
                    )
                )
            )
            val stats = recoveredStorage.stats()
            assertTrue(stats.recoveryCount >= 1)
            assertEquals(1L, stats.eventCount)
        } finally {
            recoveredStorage.closeStorage()
        }
    }

    @Test
    fun `native log manager rotates files safely tolerates corruption and enforces privacy`() = runBlocking {
        val logDir = File(tempRoot, "native_logs")
        val logManager = NativeLogFileManager(
            logDirectory = logDir,
            maxFileBytes = 1024L,
            maxRotatedFiles = 3
        )
        try {
            // Write enough lines to force rotation across quantchat_native_0..2.log
            repeat(40) { i ->
                assertTrue(
                    logManager.tryLogNativeEvent(
                        operationId = "op_native_$i",
                        module = DiagnosticSubsystem.GPU_VULKAN_BACKEND,
                        eventType = "native_decode_step",
                        severity = DiagnosticSeverity.WARNING,
                        result = DiagnosticResult.WARNING,
                        errorCode = DiagnosticErrorCode.GPU_BACKEND_FAILED,
                        details = mapOf(
                            "step" to i.toString(),
                            "api_key" to "hf_superSecretTokenValue12345",
                            "user_prompt" to "Confidential private prompt text"
                        )
                    )
                )
            }
            val files = logManager.flushNowForExport()
            assertTrue("Expected rotated log files (>1), got ${files.size}", files.size >= 2)
            assertTrue(files.size <= 3)

            // Inject corrupted C++ log bytes & ensure readSanitizedLines recovers cleanly
            val corruptCpp = File(logDir, "quantchat_cpp_0.log")
            corruptCpp.writeBytes(
                byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x80.toByte()) +
                    "native_err token=hf_leakedCppToken9999\n".toByteArray(Charsets.UTF_8)
            )

            val sanitizedMap = logManager.readSanitizedLines()
            val allText = sanitizedMap.values.flatten().joinToString("\n")
            assertFalse(allText.contains("hf_superSecretTokenValue12345"))
            assertFalse(allText.contains("Confidential private prompt text"))
            assertFalse(allText.contains("hf_leakedCppToken9999"))
            assertTrue(allText.contains(DiagnosticPrivacyFilter.REDACTED_SECRET))
        } finally {
            logManager.shutdown()
        }
    }

    @Test
    fun `privacy redaction and non blocking burst persist cleanly and export sanitized bundle`() = runBlocking {
        val dbName = "p8b_test_bundle_${System.nanoTime()}.db"
        val storage = SqliteDiagnosticStorage(appContext, dbName)
        val logDir = File(tempRoot, "bundle_native_logs")
        val logManager = NativeLogFileManager(logDirectory = logDir)
        val metrics = DefaultMetricsCollector(storage = storage)
        val controller = DefaultDiagnosticController(
            appVersion = "2.15.2.1",
            runtimeVersion = "quantchat-test-rt",
            storage = storage,
            metrics = metrics,
            nativeLogManager = logManager
        )
        try {
            val nativeNowMs = System.currentTimeMillis()
            val adapter = VulkanNativeDiagnosticAdapter(
                recordSupplier = {
                    VulkanNativeBridge.parseNativeDiagnosticLines(
                        "ts=$nativeNowMs\top=op_burst_main\tmod=gpu_vulkan_backend\tevt=native_model_load_failed\tsev=ERROR\tres=FAIL\terr=DIAG_MODEL_LOAD_FAILED\tdur=19\tdet=hf_token=hf_abc123456789;reason=bad_fd\n"
                    )
                },
                bridgeAvailabilityCheck = { true }
            )
            controller.registerNativeAdapter(adapter)
            controller.drainNativeAdapters()

            val opCtx = controller.beginOperation(
                module = DiagnosticSubsystem.INFERENCE_ENGINE,
                operationName = "burst_correlation_test",
                metadata = mapOf(
                    "authorization" to "Bearer qc_secretBearer99999",
                    "prompt" to "Private user message that must not be stored"
                )
            )

            // Non-blocking burst of 400 events + metrics; caller thread must not stall on disk
            val startNs = System.nanoTime()
            repeat(400) { idx ->
                controller.record(
                    module = DiagnosticSubsystem.INFERENCE_ENGINE,
                    eventType = "burst_evt",
                    severity = DiagnosticSeverity.INFO,
                    result = DiagnosticResult.PASS,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf(
                        "seq" to idx.toString(),
                        "password" to "hunter2_secret"
                    )
                )
            }
            metrics.recordGauge(DiagnosticMetricId.GENERATION_TPS, 18.4, operationId = opCtx.operationId)
            metrics.recordDuration(DiagnosticMetricId.TIME_TO_FIRST_TOKEN_MS, 210L, operationId = opCtx.operationId)
            val callerElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Expected non-blocking submit under 2000ms, took ${callerElapsedMs}ms", callerElapsedMs < 2_000L)

            // Wait briefly for async IO persistence to flush
            var tries = 0
            while (storage.countEvents() < 401L && tries < 60) {
                delay(25L)
                tries++
            }
            assertEquals(401L, storage.countEvents())

            // Export full bundle + ZIP and validate zero leakage
            val bundleDir = File(tempRoot, "exported_bundle")
            val zipOut = File(tempRoot, "exported_bundle.zip")
            val exporter = DiagnosticBundleExporter(controller, storage, metrics, logManager)
            val exportRes = exporter.exportBundle(
                outputDirectory = bundleDir,
                runtimeInfo = DiagnosticRuntimeInfo(
                    appVersion = "2.15.2.1",
                    appVersionCode = 19,
                    runtimeVersion = "quantchat-test-rt",
                    gitCommit = "abc1234",
                    activeBackend = "CPU"
                ),
                zipOutputFile = zipOut
            )

            assertTrue(exportRes.manifestFile.exists())
            assertTrue(zipOut.exists())
            assertTrue(exportRes.eventCount >= 400)

            val manifestJson = JSONObject(exportRes.manifestFile.readText())
            assertEquals("2.15.2.1", manifestJson.getString("app_version"))
            assertEquals(19, manifestJson.getInt("app_version_code"))
            assertEquals("abc1234", manifestJson.getString("git_commit"))
            assertTrue(manifestJson.getBoolean("privacy_redaction_applied"))

            val eventsRaw = File(bundleDir, "events.json").readText()
            assertFalse(eventsRaw.contains("qc_secretBearer99999"))
            assertFalse(eventsRaw.contains("hunter2_secret"))
            assertFalse(eventsRaw.contains("hf_abc123456789"))
            assertFalse(eventsRaw.contains("Private user message that must not be stored"))
            assertTrue(eventsRaw.contains(DiagnosticPrivacyFilter.REDACTED_SECRET))
            assertTrue(eventsRaw.contains(DiagnosticPrivacyFilter.REDACTED_PRIVATE_CONTENT))

            ZipFile(zipOut).use { zip ->
                assertNotNull(zip.getEntry("manifest.json"))
                assertNotNull(zip.getEntry("events.json"))
                assertNotNull(zip.getEntry("metrics.json"))
                assertNotNull(zip.getEntry("runtime_info.json"))
                assertNotNull(zip.getEntry("subsystem_health.json"))
            }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `local http server records operation latency metrics without recording auth tokens`() = runBlocking {
        val dbName = "p8b_test_http_${System.nanoTime()}.db"
        val storage = SqliteDiagnosticStorage(appContext, dbName)
        val metrics = DefaultMetricsCollector(storage = storage)
        val controller = DefaultDiagnosticController(
            appVersion = "2.15.2.1",
            runtimeVersion = "quantchat-test-rt",
            storage = storage,
            metrics = metrics
        )

        val port = ServerSocket(0).use { it.localPort }
        val router = LocalOpenAiRouter(
            backend = object : InferenceBackend {
                override val versionInfo = EngineVersionInfo("cpu", "test", "1.0", "jvm")
                override val capabilities = EngineCapabilities(
                    supportedBackends = setOf(AcceleratorBackendType.CPU),
                    supportsStreaming = false,
                    supportsKvSession = false,
                    supportsTokenize = false,
                    supportsEmbedding = false,
                    supportsNativeBenchmark = false,
                    supportsGpuOffload = false,
                    supportsNpuOffload = false
                )
                override val lifecycleState = MutableStateFlow<EngineLifecycleState>(
                    EngineLifecycleState.Uninitialized
                )
                override suspend fun initialize(config: EngineConfig) = Unit
                override suspend fun validateModelFile(fileUri: String) = true
                override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready =
                    error("Unused")
                override suspend fun unload() = Unit
                override fun generate(request: GenerationRequest) = emptyFlow<GenerationEvent>()
                override suspend fun cancel() = Unit
                override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int) =
                    SessionSaveResult(sessionId, path, 0)
                override suspend fun loadSession(sessionId: SessionId, path: String) = 0
                override suspend fun formatChat(turns: List<ChatTurn>, template: String): String? = null
                override suspend fun tokenize(text: String) = IntArray(0)
                override suspend fun detokenize(tokens: IntArray) = ""
                override suspend fun embed(text: String) = FloatArray(0)
                override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int) =
                    BenchmarkResult(0f, 0f, prefillTokens, decodeTokens, 10L, false, "test", BenchmarkMeasurementMode.SEGMENTED_INFERENCE)
            }
        )
        val server = LocalHttpServer(router).apply {
            diagnosticController = controller
        }

        try {
            server.startAndAwait(
                LocalServerConfig(
                    hostMode = LocalServerHostMode.LOOPBACK_ONLY,
                    port = port,
                    requireTokenOnLoopback = true,
                    bearerToken = "qc_topSecretHttpToken8888",
                    idleTimeoutMinutes = 0
                )
            )

            val conn = (URL("http://127.0.0.1:$port/v1/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer qc_topSecretHttpToken8888")
            }
            assertEquals(200, conn.responseCode)
            conn.disconnect()

            var tries = 0
            while (storage.countEvents() == 0L && tries < 40) {
                delay(25L)
                tries++
            }
            val httpEvents = storage.queryEvents(DiagnosticEventQuery(module = DiagnosticSubsystem.LOCAL_HTTP_API))
            assertTrue(httpEvents.isNotEmpty())
            val serialized = httpEvents.joinToString { it.diagnosticDetails.toString() }
            assertFalse(serialized.contains("qc_topSecretHttpToken8888"))

            val latencySamples = metrics.queryHistoricalMetrics(
                DiagnosticMetricQuery(metricName = DiagnosticMetricId.HTTP_REQUEST_LATENCY_MS.metricName)
            )
            assertTrue(latencySamples.isNotEmpty())
        } finally {
            server.stop()
            controller.shutdown()
        }
    }

    @Test
    fun `coordinator with android context records honest agent workflow unavailable timeline`() = runBlocking {
        val emptySnapshot = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Uninitialized,
            versionInfo = EngineVersionInfo("cpu", "llama.cpp", "0.4.0", "jvm"),
            capabilities = EngineCapabilities(
                supportedBackends = emptySet(),
                supportsStreaming = false,
                supportsKvSession = false,
                supportsTokenize = false,
                supportsEmbedding = false,
                supportsNativeBenchmark = false,
                supportsGpuOffload = false,
                supportsNpuOffload = false
            )
        )
        val coordinator = QuantDiagnosticCoordinator(
            orchestratorSnapshotProvider = { emptySnapshot },
            runtimeStateProvider = { LocalRuntimeState.Unloaded() },
            localWeightsProvider = { emptyList() },
            storageSnapshotProvider = {
                StorageSpaceSnapshot(
                    totalBytes = 32L * 1024 * 1024 * 1024,
                    availableBytes = 16L * 1024 * 1024 * 1024,
                    modelsUsedBytes = 0L,
                    partialUsedBytes = 0L
                )
            },
            activeDownloadProvider = { ActiveDownloadState() },
            localServerStateProvider = { com.quantchat.server.LocalServerState.Stopped },
            backgroundStatusProvider = { BackgroundServicesStatus() },
            context = appContext
        )
        try {
            val agentOp = coordinator.recordAgentWorkflowAttempt("planned_tool_call")
            delay(80L)
            val timeline = coordinator.controller.getOperationTimeline(agentOp.operationId)
            assertTrue(timeline.events.any { it.result == DiagnosticResult.NOT_AVAILABLE && it.module == DiagnosticSubsystem.AGENT_MANAGER })

            val bundleOut = File(tempRoot, "coord_bundle")
            val exported = coordinator.exportDiagnosticBundle(outputDirectory = bundleOut)
            assertTrue(exported.manifestFile.exists())
        } finally {
            coordinator.shutdown()
        }
    }
}
