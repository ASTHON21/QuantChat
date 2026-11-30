package com.example

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.example.data.InferenceSettings
import com.example.ui.screens.ConsoleScreen
import com.example.ui.theme.QuantChatTheme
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
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.integration.BackgroundExecutionHost
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.integration.BackgroundTaskRegistry
import com.quantchat.integration.LocalApiForegroundService
import com.quantchat.integration.LocalApiServiceSnapshot
import com.quantchat.integration.MaintenanceReport
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.IdleUnloadResult
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.example.ui.components.LocalHttpServerCard
import com.quantchat.server.AccessLogEntry
import com.quantchat.server.LanNetworkPreflight
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerHostMode
import com.quantchat.server.LocalServerState
import com.quantchat.server.LocalServerTokenGenerator
import com.quantchat.server.RequestAuthOutcome
import com.quantchat.server.RuntimeStatusReport
import com.quantchat.server.RuntimeUnloadOutcome
import com.quantchat.session.SessionCacheManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4_3PlatformUiAndE2ETest {

    @get:Rule
    val composeRule = createComposeRule()

    private class PlatformFakeBackend : InferenceBackend {
        override val versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.3", "arm64-v8a")
        override val capabilities = EngineCapabilities(
            supportedBackends = setOf(AcceleratorBackendType.CPU),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = false,
            supportsNativeBenchmark = false,
            supportsGpuOffload = false,
            supportsNpuOffload = false
        )
        private val _state = MutableStateFlow<EngineLifecycleState>(
            EngineLifecycleState.Initialized(versionInfo, capabilities)
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = _state

        @Volatile
        var perTokenDelayMs: Long = 0L

        @Volatile
        var generationStartedLatch: CompletableDeferred<Unit>? = null

        @Volatile
        var allowGenerationProceedLatch: CompletableDeferred<Unit>? = null

        private var activeModel: ModelConfig? = null
        private var activeDetails: EngineModelDetails? = null
        private var cancelSignal = CompletableDeferred<Unit>()

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String): Boolean = true

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            activeModel = model
            val details = EngineModelDetails(
                architecture = "qwen3",
                contextLength = model.contextSize,
                modelRole = ModelCapabilityRole.GENERATIVE_CHAT
            )
            activeDetails = details
            return EngineLifecycleState.Ready(model.modelId, 1, model, null, details).also {
                _state.value = it
            }
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            val model = activeModel ?: error("Not loaded")
            cancelSignal = CompletableDeferred()
            _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, 0)
            generationStartedLatch?.complete(Unit)
            val chunks = listOf("Local ", "API ", "Platform.")
            val sb = StringBuilder()
            try {
                allowGenerationProceedLatch?.await()
                for ((idx, chunk) in chunks.withIndex()) {
                    if (perTokenDelayMs > 0L) {
                        kotlinx.coroutines.withTimeoutOrNull(perTokenDelayMs) { cancelSignal.await() }
                    }
                    if (cancelSignal.isCompleted) {
                        emit(GenerationEvent.Completed(sb.toString(), 20L, idx, 25f, wasStopped = true))
                        return@flow
                    }
                    sb.append(chunk)
                    _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, idx + 1)
                    emit(GenerationEvent.TokenDelta(sb.toString(), idx + 1))
                }
                emit(GenerationEvent.Completed(sb.toString(), 60L, chunks.size, 45f, wasStopped = false))
            } finally {
                if (activeModel != null) {
                    _state.value = EngineLifecycleState.Ready(model.modelId, 1, model, null, activeDetails)
                }
            }
        }

        override suspend fun cancel() {
            cancelSignal.complete(Unit)
        }

        override suspend fun unload() {
            activeModel = null
            activeDetails = null
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int) =
            BenchmarkResult(90f, 30f, prefillTokens, decodeTokens, 50L, false, "e2e", BenchmarkMeasurementMode.SEGMENTED_INFERENCE)

        override suspend fun tokenize(text: String) = intArrayOf(1, 2, 3)
        override suspend fun detokenize(tokens: IntArray) = "Local"
        override suspend fun embed(text: String) = floatArrayOf()
        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int) =
            SessionSaveResult(sessionId, path, 0)
        override suspend fun loadSession(sessionId: SessionId, path: String) = 0
        override suspend fun formatChat(turns: List<ChatTurn>, template: String) = ""
    }

    @Test
    fun localApiForegroundService_isDeclaredInManifest_promotesForeground_andHandlesStopAction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        val pkgInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SERVICES)
        val servicesByName = pkgInfo.services?.associateBy { it.name }.orEmpty()
        val apiSvc = servicesByName[LocalApiForegroundService::class.java.name]
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, apiSvc?.foregroundServiceType)

        var stopApiCalled = 0
        BackgroundTaskRegistry.registerHost(object : BackgroundExecutionHost {
            override fun isThermalBlockingNonEssentialMaintenance() = false
            override fun onPauseDownloadFromNotification() = Unit
            override fun onCancelDownloadFromNotification() = Unit
            override fun onStopInferenceFromNotification() = Unit
            override fun onStopLocalApiFromNotification() { stopApiCalled++ }
            override suspend fun runMaintenanceSweep(checkUpdatesOnline: Boolean) = MaintenanceReport()
            override fun createLaunchMainIntent(openModelsTab: Boolean) = Intent(context, MainActivity::class.java)
        })

        BackgroundTaskRegistry.updateLocalApiService(
            LocalApiServiceSnapshot(
                isRunning = true,
                endpointUrl = "http://127.0.0.1:8080/v1",
                modelName = "Qwen3-4B.gguf",
                lanAccessEnabled = false,
                idleTimeoutMinutes = 15,
                phaseLabel = "Listening (0 req)"
            )
        )

        val controller = Robolectric.buildService(
            LocalApiForegroundService::class.java,
            Intent(context, LocalApiForegroundService::class.java).apply {
                action = LocalApiForegroundService.ACTION_START_OR_UPDATE
            }
        ).create().startCommand(0, 1)

        val shadowSvc = shadowOf(controller.get())
        assertTrue(shadowSvc.isLastForegroundNotificationAttached)
        assertTrue(
            shadowOf(shadowSvc.lastForegroundNotification).contentTitle.toString()
                .contains("QuantChat API Server")
        )
        assertTrue(
            shadowOf(shadowSvc.lastForegroundNotification).contentText.toString()
                .contains("127.0.0.1:8080")
        )
        assertTrue(BackgroundTaskRegistry.status.value.localApiService.foregroundActive)

        // Task swipe keeps server alive while running
        controller.get().onTaskRemoved(Intent(Intent.ACTION_MAIN))
        assertTrue(BackgroundTaskRegistry.status.value.localApiService.foregroundActive)

        // Notification Stop button shuts down API server
        controller.get().onStartCommand(
            Intent(context, LocalApiForegroundService::class.java).apply {
                action = LocalApiForegroundService.ACTION_STOP
            },
            0,
            2
        )
        assertEquals(1, stopApiCalled)
        assertFalse(BackgroundTaskRegistry.status.value.localApiService.foregroundActive)
    }

    @Test
    fun phase4E2E_orchestratorRouterAuthSseAndIdleUnload_workTogetherCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 8L * 1024L * 1024L * 1024L
            availMem = 6L * 1024L * 1024L * 1024L
            threshold = 256L * 1024L * 1024L
            lowMemory = false
        })

        val tempRoot = createTempDirectory("phase4_3_e2e").toFile()
        try {
            val modelsDir = File(tempRoot, "models").apply { mkdirs() }
            val ggufFile = File(modelsDir, "Qwen3-Platform.gguf").also { writeMinimalChatGguf(it) }
            val fakeBackend = PlatformFakeBackend()
            val hw = HardwareCapabilityManager(context)
            val orchestrator = RuntimeOrchestrator(
                primaryBackend = fakeBackend,
                hardwareManager = hw,
                resourceManager = RuntimeResourceManager(hw),
                modelRegistry = LocalModelRegistry(modelsDir),
                sessionManager = SessionCacheManager(File(tempRoot, "sessions").apply { mkdirs() }),
                strictArtifactVerification = false
            )
            orchestrator.initialize()
            orchestrator.loadModel(ModelId(ggufFile.name), "Qwen3-Platform", ggufFile, 2048, 4)

            val token = LocalServerTokenGenerator.generateToken()
            val router = LocalOpenAiRouter(
                backend = orchestrator.backend,
                capabilitiesProvider = { orchestrator.snapshot.value.runtimeCapabilities },
                activeModelRoleProvider = { orchestrator.snapshot.value.activeModelRole },
                runtimeStatusProvider = {
                    val s = orchestrator.snapshot.value
                    val ready = s.lifecycleState as? EngineLifecycleState.Ready
                    RuntimeStatusReport(
                        modelLoaded = ready != null,
                        activeModelId = ready?.modelId?.value,
                        activeModelName = ready?.config?.displayName,
                        activeModelRole = s.activeModelRole.name,
                        loadState = if (ready != null) "READY" else "IDLE",
                        activeBackend = s.backendRuntimeStatus.activeBackend.name,
                        cpuThreads = 4,
                        gpuOffloadLayers = 0,
                        totalModelLayers = 24,
                        memoryUsedMb = 512,
                        memoryAvailableMb = 4096,
                        memoryTotalMb = 8192,
                        thermalSeverity = "NONE",
                        thermalStatusCode = 0,
                        activeTask = if (s.lifecycleState is EngineLifecycleState.Generating) "GENERATING" else "IDLE"
                    )
                },
                unloadProvider = {
                    when (val outcome = orchestrator.unloadModelIfIdle()) {
                        is IdleUnloadResult.Unloaded -> RuntimeUnloadOutcome.Unloaded(outcome.previousModelId)
                        IdleUnloadResult.NoModelLoaded -> RuntimeUnloadOutcome.NoModelLoaded
                        is IdleUnloadResult.Busy -> RuntimeUnloadOutcome.Busy(outcome.reason)
                    }
                }
            )
            val server = LocalHttpServer(router)
            val running = server.startAndAwait(
                LocalServerConfig(
                    hostMode = LocalServerHostMode.LOOPBACK_ONLY,
                    port = 0,
                    requireTokenOnLoopback = true,
                    bearerToken = token,
                    idleTimeoutMinutes = 0
                )
            ) as LocalServerState.Running
            orchestrator.updateLocalHttpServerState(true)

            try {
                val base = "http://127.0.0.1:${running.port}"
                val auth = "Bearer $token"

                // Unauthorized blocked
                assertEquals(401, request(base, "GET", "/v1/runtime/status", null, null).first)

                // Runtime status check
                val statusResp = request(base, "GET", "/v1/runtime/status", null, auth)
                assertEquals(200, statusResp.first)
                assertTrue(JSONObject(statusResp.second).getBoolean("model_loaded"))

                // Concurrent busy unload rejected with 503 while SSE stream is actively generating
                val startedLatch = CompletableDeferred<Unit>()
                val proceedLatch = CompletableDeferred<Unit>()
                fakeBackend.generationStartedLatch = startedLatch
                fakeBackend.allowGenerationProceedLatch = proceedLatch
                val chatPayload = JSONObject().apply {
                    put("stream", true)
                    put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                }.toString()
                val sseFuture = async(Dispatchers.IO) { streamSse("$base/v1/chat/completions", chatPayload, auth) }

                kotlinx.coroutines.withTimeout(3_000L) { startedLatch.await() }
                val busyUnload = request(base, "POST", "/v1/runtime/unload", "{}", auth)
                assertEquals(503, busyUnload.first)
                assertEquals("engine_busy", JSONObject(busyUnload.second).getJSONObject("error").getString("code"))

                proceedLatch.complete(Unit)
                val sseLines = sseFuture.await()
                assertTrue(sseLines.any { it.contains("Local ") })
                assertTrue(sseLines.last() == "data: [DONE]")

                // Idle unload succeeds cleanly once backend returns to Ready
                val readyDeadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < readyDeadline &&
                    orchestrator.backend.lifecycleState.value !is EngineLifecycleState.Ready
                ) {
                    delay(15L)
                }
                val idleUnload = request(base, "POST", "/v1/runtime/unload", "{}", auth)
                assertEquals(200, idleUnload.first)
                assertTrue(JSONObject(idleUnload.second).getBoolean("unloaded"))

                assertTrue(server.accessLogs.value.size >= 4)
            } finally {
                server.stop()
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun localHttpServerCard_uiSupportsPortEditLanConfirmTokenRotateIdleChipsAndLogs() {
        val appliedConfigs = mutableListOf<List<Any>>()
        var rotateClicks = 0
        var clearLogClicks = 0
        val token = "qc_1234567890abcdefghijklmnopqrstuv"

        val snapshot = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Ready(
                modelId = ModelId("qwen3.gguf"),
                contextId = 1,
                config = ModelConfig(ModelId("qwen3.gguf"), "Qwen3", "/tmp/qwen3.gguf", "file:///tmp/qwen3.gguf", 2048)
            ),
            versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.3", "arm64-v8a"),
            capabilities = EngineCapabilities(
                supportedBackends = setOf(AcceleratorBackendType.CPU),
                supportsStreaming = true,
                supportsKvSession = true,
                supportsTokenize = true,
                supportsEmbedding = false,
                supportsNativeBenchmark = false,
                supportsGpuOffload = false,
                supportsNpuOffload = false
            ),
            runtimeCapabilities = RuntimeCapabilities(
                chat = true,
                streaming = true,
                sessionPersistence = true,
                tokenization = true,
                embeddings = false,
                benchmarking = true,
                localHttpServer = true,
                gpuOffload = false,
                npuOffload = false
            ),
            activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT
        )
        val settings = InferenceSettings(
            localServerPort = 8080,
            localServerLanEnabled = false,
            localServerRequireTokenOnLoopback = true,
            localServerBearerToken = token,
            localServerIdleTimeoutMinutes = 15
        )
        val sampleLogs = listOf(
            AccessLogEntry(
                id = 1L,
                timestampMs = System.currentTimeMillis(),
                clientIp = "127.0.0.1",
                method = "POST",
                path = "/v1/chat/completions",
                statusCode = 200,
                durationMs = 42L,
                authOutcome = RequestAuthOutcome.ALLOWED_TOKEN
            )
        )

        composeRule.setContent {
            QuantChatTheme {
                ConsoleScreen(
                    currentSettings = settings,
                    orchestratorSnapshot = snapshot,
                    backgroundServicesStatus = BackgroundServicesStatus(
                        localApiService = LocalApiServiceSnapshot(
                            isRunning = true,
                            foregroundActive = true,
                            endpointUrl = "http://127.0.0.1:8080/v1",
                            modelName = "Qwen3-4B.gguf",
                            idleTimeoutMinutes = 15,
                            phaseLabel = "Listening (3 req)"
                        )
                    ),
                    localServerState = LocalServerState.Running(
                        host = "127.0.0.1",
                        port = 8080,
                        requestsServed = 3L,
                        authRequired = true,
                        idleTimeoutMinutes = 15
                    ),
                    localServerAccessLogs = sampleLogs,
                    isModelReady = true,
                    onApplyLocalServerConfig = { p, lan, reqTok, idle ->
                        appliedConfigs += listOf(p, lan, reqTok, idle)
                    },
                    onRotateLocalServerToken = { rotateClicks++ },
                    onClearLocalServerAccessLogs = { clearLogClicks++ }
                )
            }
        }

        // Verify Phase 4 badges & 7-route matrix
        composeRule.onNodeWithTag("local_http_server_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("local_http_fgs_badge").assertTextContains("FGS KEEP-ALIVE")
        composeRule.onNodeWithTag("http_gate_health").performScrollTo().assertTextContains("READY")
        composeRule.onNodeWithTag("http_gate_runtime_status").assertTextContains("READY")
        composeRule.onNodeWithTag("http_gate_unload").assertTextContains("READY (IDLE)")
        composeRule.onNodeWithTag("http_gate_completions").assertTextContains("READY")

        // Port validation error on <1024 then valid apply on 8888
        composeRule.onNodeWithTag("local_http_port_input").performScrollTo().performTextReplacement("80")
        composeRule.onNodeWithTag("apply_http_port_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("http_port_error").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("local_http_port_input").performTextReplacement("8888")
        composeRule.onNodeWithTag("apply_http_port_button").performClick()
        assertEquals(listOf<Any>(8888, false, true, 15), appliedConfigs.last())

        // Opt-in LAN warning banner + confirmation
        composeRule.onNodeWithTag("local_http_lan_switch").performScrollTo().performClick()
        composeRule.onNodeWithTag("lan_security_warning_banner").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("confirm_enable_lan_button").performScrollTo().performClick()
        assertEquals(listOf<Any>(8888, true, true, 15), appliedConfigs.last())

        // Token reveal + rotate
        composeRule.onNodeWithTag("local_http_token_value").performScrollTo().assertTextContains("••••", substring = true)
        composeRule.onNodeWithTag("toggle_reveal_token_button").performClick()
        composeRule.onNodeWithTag("local_http_token_value").assertTextContains(token)
        composeRule.onNodeWithTag("rotate_http_token_button").performClick()
        assertEquals(1, rotateClicks)

        // Idle timeout chip
        composeRule.onNodeWithTag("idle_chip_30").performScrollTo().performClick()
        assertEquals(30, appliedConfigs.last()[3])

        // Access Logs drawer expand + clear
        composeRule.onNodeWithTag("toggle_access_logs_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("access_logs_drawer").performScrollTo().assertTextContains("/v1/chat/completions", substring = true)
        composeRule.onNodeWithTag("clear_access_logs_button").performScrollTo().performClick()
        assertEquals(1, clearLogClicks)
    }

    @Test
    fun localHttpServerCard_showsBusyGates_validatesPortOnStartSwitch_andShowsInlineLanPreflightError() {
        var toggleCalls = 0
        val startedPorts = mutableListOf<Int>()
        var applyCalls = 0

        composeRule.setContent {
            QuantChatTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    LocalHttpServerCard(
                        localServerState = LocalServerState.Stopped,
                        runtimeCapabilities = RuntimeCapabilities(
                            chat = true,
                            streaming = true,
                            sessionPersistence = true,
                            tokenization = true,
                            embeddings = false,
                            benchmarking = true,
                            localHttpServer = true,
                            gpuOffload = false,
                            npuOffload = false
                        ),
                        activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT,
                        isModelReady = true,
                        isEngineBusy = true,
                        onToggleServer = { toggleCalls++ },
                        onStartServerOnPort = { port -> startedPorts += port },
                        serverSettings = InferenceSettings(
                            localServerPort = 8080,
                            localServerBearerToken = "qc_1234567890abcdefghijklmnopqrstuv"
                        ),
                        onApplyServerConfig = { _, _, _, _ -> applyCalls++ },
                        onCheckLanPreflight = {
                            LanNetworkPreflight(
                                lanAvailable = false,
                                lanIpAddress = null,
                                reason = "Connect to Wi-Fi or Ethernet before enabling LAN access."
                            )
                        }
                    )
                }
            }
        }

        // BUSY badge shown when engine is busy
        composeRule.onNodeWithTag("http_gate_unload").performScrollTo().assertTextContains("BUSY")
        composeRule.onNodeWithTag("http_gate_chat").performScrollTo().assertTextContains("BUSY")
        composeRule.onNodeWithTag("http_gate_completions").performScrollTo().assertTextContains("BUSY")

        // Master Start switch rejects invalid port inline without calling toggle/start
        composeRule.onNodeWithTag("local_http_port_input").performScrollTo().performTextReplacement("99")
        composeRule.onNodeWithTag("local_http_server_switch").performScrollTo().performClick()
        composeRule.onNodeWithTag("http_port_error").performScrollTo().assertIsDisplayed()
        assertEquals(0, toggleCalls)
        assertTrue(startedPorts.isEmpty())

        // Master Start switch on valid edited port invokes onStartServerOnPort(8999)
        composeRule.onNodeWithTag("local_http_port_input").performScrollTo().performTextReplacement("8999")
        composeRule.onNodeWithTag("local_http_server_switch").performScrollTo().performClick()
        assertEquals(listOf(8999), startedPorts)

        // Confirming LAN when offline renders inline lan_preflight_error without applying
        composeRule.onNodeWithTag("local_http_lan_switch").performScrollTo().performClick()
        composeRule.onNodeWithTag("confirm_enable_lan_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("lan_preflight_error").performScrollTo().assertTextContains("Wi-Fi", substring = true)
        assertEquals(0, applyCalls)
    }

    private fun writeMinimalChatGguf(file: File) {
        val out = ArrayList<Byte>()
        fun putIntLE(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array().forEach { out.add(it) }
        fun putLongLE(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array().forEach { out.add(it) }
        fun putStr(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            putLongLE(b.size.toLong())
            b.forEach { out.add(it) }
        }
        out.addAll(listOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))
        putIntLE(3); putLongLE(10L); putLongLE(3L)
        putStr("general.architecture"); putIntLE(8); putStr("qwen3")
        putStr("qwen3.block_count"); putIntLE(4); putIntLE(24)
        putStr("tokenizer.chat_template"); putIntLE(8); putStr("{{ messages }}")
        file.writeBytes(out.toByteArray())
    }

    private fun request(base: String, method: String, path: String, body: String?, auth: String?): Pair<Int, String> {
        val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = 3000
            if (auth != null) setRequestProperty("Authorization", auth)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val s = if (code in 200..299) conn.inputStream else conn.errorStream
            code to (s?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            conn.disconnect()
        }
    }

    private fun streamSse(url: String, body: String, auth: String): List<String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Authorization", auth)
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return try {
            val lines = mutableListOf<String>()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data: ")) lines += line
                }
            }
            lines
        } finally {
            conn.disconnect()
        }
    }
}
