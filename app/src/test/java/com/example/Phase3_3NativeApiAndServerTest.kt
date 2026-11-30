package com.example

import android.app.ActivityManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.InferenceSettings
import com.example.ui.screens.ConsoleScreen
import com.example.ui.theme.QuantChatTheme
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.BenchmarkMeasurementMode
import com.quantchat.engine.core.BenchmarkResult
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.DeviceCapabilities
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineModelDetails
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.HardwareCapabilityProvider
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.ResilientFailoverBackend
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.engine.llamacpp.LlamaCppBackend
import com.quantchat.engine.vulkan.VulkanLlamaBackend
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerState
import com.quantchat.session.SessionCacheManager
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3_3NativeApiAndServerTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeNativeApiBackend(
        private val backendId: String = "fake-cpu",
        private val supportEmbeddings: Boolean = true,
        private val embeddingVector: FloatArray = floatArrayOf(3f, 4f, 0f),
        private val benchDelayMs: Long = 0L
    ) : InferenceBackend {
        override val versionInfo = EngineVersionInfo(backendId, "FakeEngine", "1.0", "arm64-v8a")
        override val capabilities = EngineCapabilities(
            supportedBackends = setOf(AcceleratorBackendType.CPU),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = supportEmbeddings,
            supportsNativeBenchmark = false,
            supportsGpuOffload = false,
            supportsNpuOffload = false
        )

        private val _state = MutableStateFlow<EngineLifecycleState>(
            EngineLifecycleState.Initialized(versionInfo, capabilities)
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = _state

        @Volatile
        private var cancelFlag = false
        private var currentModel: ModelConfig? = null
        private var currentDetails: EngineModelDetails? = null
        var benchmarkCalls = 0

        fun forceLifecycleState(state: EngineLifecycleState) {
            _state.value = state
        }

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String): Boolean = true

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            currentModel = model
            val role = if (model.modelRole != ModelCapabilityRole.UNKNOWN) {
                model.modelRole
            } else if (model.enableEmbedding) {
                ModelCapabilityRole.DEDICATED_EMBEDDING
            } else {
                ModelCapabilityRole.GENERATIVE_CHAT
            }
            val details = EngineModelDetails(
                architecture = if (role == ModelCapabilityRole.DEDICATED_EMBEDDING) "nomic-bert" else "qwen3",
                contextLength = model.contextSize,
                modelRole = role
            )
            currentDetails = details
            val ready = EngineLifecycleState.Ready(model.modelId, 11, model, modelDetails = details)
            _state.value = ready
            return ready
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            val model = currentModel ?: throw EngineError.GenerationFailed("Model not loaded")
            _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, 1)
            emit(GenerationEvent.TokenDelta("Hello ", 1))
            _state.value = EngineLifecycleState.Ready(model.modelId, 11, model, request.sessionId, currentDetails)
            emit(GenerationEvent.Completed("Hello world", 20L, 2, 100f, false))
        }

        override suspend fun cancel() {
            cancelFlag = true
            currentModel?.let {
                _state.value = EngineLifecycleState.Ready(it.modelId, 11, it, modelDetails = currentDetails)
            }
        }

        override suspend fun unload() {
            currentModel = null
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult {
            val model = currentModel ?: throw EngineError.GenerationFailed("Not loaded")
            benchmarkCalls++
            cancelFlag = false
            _state.value = EngineLifecycleState.Benchmarking(model.modelId)
            try {
                if (benchDelayMs > 0L) {
                    val steps = (benchDelayMs / 20L).coerceAtLeast(1L)
                    repeat(steps.toInt()) {
                        if (cancelFlag) throw EngineError.Cancelled("Benchmark cancelled")
                        delay(20L)
                    }
                }
                if (cancelFlag) throw EngineError.Cancelled("Benchmark cancelled")
                return BenchmarkResult(
                    prefillTokensPerSec = 180f,
                    decodeTokensPerSec = 24f,
                    prefillTokens = prefillTokens,
                    decodeTokens = decodeTokens,
                    elapsedMs = 420L,
                    isNativeBench = false,
                    notes = "Segmented Prefill/Decode Timing on FakeEngine",
                    measurementMode = BenchmarkMeasurementMode.SEGMENTED_INFERENCE,
                    prefillElapsedMs = 150L,
                    decodeElapsedMs = 270L
                )
            } finally {
                _state.value = EngineLifecycleState.Ready(model.modelId, 11, model, modelDetails = currentDetails)
            }
        }

        override suspend fun tokenize(text: String): IntArray =
            text.encodeToByteArray().map { it.toInt() and 0xFF }.toIntArray()

        override suspend fun detokenize(tokens: IntArray): String {
            if (tokens.isEmpty()) return ""
            return ByteArray(tokens.size) { tokens[it].toByte() }.toString(Charsets.UTF_8)
        }

        override suspend fun embed(text: String): FloatArray {
            if (!runtimeCapabilities.embeddings) {
                throw EngineError.UnsupportedCapability("embeddings", "Embeddings disabled on active model")
            }
            return embeddingVector
        }

        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int): SessionSaveResult =
            SessionSaveResult(sessionId, path, 0)

        override suspend fun loadSession(sessionId: SessionId, path: String): Int = 0
        override suspend fun formatChat(turns: List<ChatTurn>, template: String): String = ""
    }

    private fun writeSyntheticGguf(
        file: File,
        architecture: String,
        generalType: String? = null,
        poolingType: Int? = null,
        hasChatTemplate: Boolean = false
    ) {
        val out = ArrayList<Byte>()
        fun putIntLE(v: Int) {
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array().forEach { out.add(it) }
        }
        fun putLongLE(v: Long) {
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array().forEach { out.add(it) }
        }
        fun putGgufString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            putLongLE(bytes.size.toLong())
            bytes.forEach { out.add(it) }
        }
        val entries = mutableListOf<Pair<String, Pair<Int, Any>>>()
        entries += "general.architecture" to (8 to architecture)
        entries += "$architecture.block_count" to (4 to 32)
        if (generalType != null) entries += "general.type" to (8 to generalType)
        if (poolingType != null) entries += "$architecture.pooling_type" to (5 to poolingType)
        if (hasChatTemplate) entries += "tokenizer.chat_template" to (8 to "{% for m in messages %}{{ m.content }}{% endfor %}")

        out.add('G'.code.toByte()); out.add('G'.code.toByte()); out.add('U'.code.toByte()); out.add('F'.code.toByte())
        putIntLE(3) // version
        putLongLE(0L) // tensors
        putLongLE(entries.size.toLong()) // kv count
        entries.forEach { (key, typeVal) ->
            putGgufString(key)
            putIntLE(typeVal.first)
            when (typeVal.first) {
                8 -> putGgufString(typeVal.second as String)
                4, 5 -> putIntLE(typeVal.second as Int)
            }
        }
        while (out.size < 2048) out.add(0)
        file.writeBytes(out.toByteArray())
    }

    private fun buildOrchestrator(
        context: Context,
        modelsDir: File,
        sessionsDir: File,
        cpuBackend: InferenceBackend,
        vulkanBackend: InferenceBackend? = null,
        probeResult: VulkanProbeResult = VulkanProbeResult(VulkanProbeStatus.NATIVE_LIBRARY_MISSING, reason = "test")
    ): RuntimeOrchestrator {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 8L * 1024L * 1024L * 1024L
            availMem = 4096L * 1024L * 1024L
            lowMemory = false
        })
        val hardwareManager = HardwareCapabilityManager(
            context = context,
            vulkanNativeProbe = { probeResult }
        )
        val resourceManager = RuntimeResourceManager(hardwareManager)
        val modelRegistry = LocalModelRegistry(modelsDir)
        val sessionManager = SessionCacheManager(sessionsDir)
        val failover = ResilientFailoverBackend(
            fallbackCpuBackend = cpuBackend,
            primaryGpuBackend = vulkanBackend,
            probeProvider = { probeResult },
            capabilityProvider = hardwareManager
        )
        return RuntimeOrchestrator(
            primaryBackend = failover,
            hardwareManager = hardwareManager,
            resourceManager = resourceManager,
            modelRegistry = modelRegistry,
            sessionManager = sessionManager
        )
    }

    @Test
    fun `tokenize detokenize round trip and context token breakdown flow through orchestrator`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = createTempDirectory("phase33_tok").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        try {
            val chatFile = File(modelsDir, "qwen3_chat.gguf")
            writeSyntheticGguf(chatFile, architecture = "qwen3", hasChatTemplate = true)
            val backend = FakeNativeApiBackend()
            val orchestrator = buildOrchestrator(context, modelsDir, sessionsDir, backend)
            orchestrator.initialize()

            var unloadedRejected = false
            try {
                orchestrator.runTokenizeRoundTrip("hello")
            } catch (_: EngineError.UnsupportedCapability) {
                unloadedRejected = true
            }
            assertTrue("Tokenizing before model load must fail cleanly", unloadedRejected)

            orchestrator.loadModel(ModelId(chatFile.name), "Qwen3 Chat", chatFile, 2048, 4)

            val roundTrip = orchestrator.runTokenizeRoundTrip("QuantChat UTF-8 测试 🚀")
            assertTrue(roundTrip.roundTripExact)
            assertEquals("QuantChat UTF-8 测试 🚀", roundTrip.decodedText)
            assertTrue(roundTrip.tokenCount > 10)
            assertArrayEquals(roundTrip.tokenIds, orchestrator.tokenizeText("QuantChat UTF-8 测试 🚀"))
            assertEquals("", orchestrator.detokenizeTokens(intArrayOf()))

            val breakdown = orchestrator.computeContextTokenBreakdown(
                systemPrompt = "System prompt",
                history = listOf(ChatTurn("user", "First turn"), ChatTurn("assistant", "Reply")),
                userPrompt = "Next question?",
                contextSize = 1024
            )
            assertTrue(breakdown.systemPromptTokens > 0)
            assertTrue(breakdown.historyTokens > 0)
            assertTrue(breakdown.userPromptTokens > 0)
            assertEquals(
                breakdown.systemPromptTokens + breakdown.historyTokens + breakdown.userPromptTokens,
                breakdown.totalPromptTokens
            )
            assertEquals(1024 - breakdown.totalPromptTokens, breakdown.availableGenerationTokens)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `embedding pipeline respects RuntimeCapabilities and rejects empty vectors or incompatible models`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = createTempDirectory("phase33_emb").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        try {
            val chatFile = File(modelsDir, "chat_model.gguf")
            writeSyntheticGguf(chatFile, architecture = "llama", hasChatTemplate = true)
            val embFile = File(modelsDir, "encoder_v1.gguf")
            writeSyntheticGguf(embFile, architecture = "nomic-bert", generalType = "embedding", poolingType = 1)

            val backend = FakeNativeApiBackend(embeddingVector = floatArrayOf(3f, 4f, 0f))
            val orchestrator = buildOrchestrator(context, modelsDir, sessionsDir, backend)
            orchestrator.initialize()

            // Generative chat model must reject embeddings cleanly
            orchestrator.loadModel(ModelId(chatFile.name), "Chat Model", chatFile, 2048, 4)
            assertFalse(orchestrator.snapshot.value.runtimeCapabilities.embeddings)
            var chatRejected = false
            try {
                orchestrator.generateEmbedding("Embed me")
            } catch (_: EngineError.UnsupportedCapability) {
                chatRejected = true
            }
            assertTrue("Generative chat model must throw UnsupportedCapability on embed", chatRejected)

            // Dedicated embedding model succeeds and computes dimensions & L2 norm
            orchestrator.loadModel(ModelId(embFile.name), "Encoder v1", embFile, 512, 4)
            assertTrue(orchestrator.snapshot.value.runtimeCapabilities.embeddings)
            assertFalse(orchestrator.snapshot.value.runtimeCapabilities.chat)

            val result = orchestrator.generateEmbedding("Semantic vector input")
            assertEquals(3, result.dimensions)
            assertTrue(abs(result.l2Norm - 5.0f) < 0.001f)
            assertTrue(result.elapsedMs >= 1L)
            assertEquals(embFile.name, result.modelId)

            // Empty vector guard
            val emptyVecBackend = FakeNativeApiBackend(embeddingVector = floatArrayOf())
            val emptyOrchestrator = buildOrchestrator(context, modelsDir, sessionsDir, emptyVecBackend)
            emptyOrchestrator.initialize()
            emptyOrchestrator.loadModel(ModelId(embFile.name), "Encoder Empty", embFile, 512, 4)
            var emptyRejected = false
            try {
                emptyOrchestrator.generateEmbedding("Empty test")
            } catch (_: EngineError.UnsupportedCapability) {
                emptyRejected = true
            }
            assertTrue("Empty native embedding vector must throw UnsupportedCapability", emptyRejected)

            // Vulkan and CPU backend capabilities report honestly
            val vulkanBackend = VulkanLlamaBackend()
            assertFalse(vulkanBackend.capabilities.supportsEmbedding)
            assertFalse(vulkanBackend.capabilities.supportsNativeBenchmark)
            var vulkanEmbRejected = false
            try {
                vulkanBackend.embed("test")
            } catch (_: EngineError.UnsupportedCapability) {
                vulkanEmbRejected = true
            }
            assertTrue(vulkanEmbRejected)

            val cpuRealBackend = LlamaCppBackend(context.contentResolver)
            assertFalse(cpuRealBackend.capabilities.supportsNativeBenchmark)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `benchmark calibration uses segmented timing, supports cancellation without failover, and gates on capability`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = createTempDirectory("phase33_bench").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        try {
            val chatFile = File(modelsDir, "qwen3.gguf")
            writeSyntheticGguf(chatFile, architecture = "qwen3", hasChatTemplate = true)
            val embFile = File(modelsDir, "bge.gguf")
            writeSyntheticGguf(embFile, architecture = "bert", generalType = "embedding", poolingType = 2)

            val cpuBackend = FakeNativeApiBackend(backendId = "cpu-fallback", benchDelayMs = 400L)
            val gpuBackend = FakeNativeApiBackend(backendId = "vulkan-gpu", benchDelayMs = 600L)
            val usableProbe = VulkanProbeResult(
                status = VulkanProbeStatus.AVAILABLE,
                nativeLibraryLoaded = true,
                deviceLocalHeapMb = 4096L,
                recommendedMaxOffloadMb = 2048L,
                bufferTransferSelfTestPassed = true,
                operatorSelfTestPassed = true
            )
            val orchestrator = buildOrchestrator(
                context = context,
                modelsDir = modelsDir,
                sessionsDir = sessionsDir,
                cpuBackend = cpuBackend,
                vulkanBackend = gpuBackend,
                probeResult = usableProbe
            )
            orchestrator.initialize()
            orchestrator.loadModel(ModelId(chatFile.name), "Qwen3", chatFile, 2048, 4)
            assertEquals(
                AcceleratorBackendType.VULKAN_GPU,
                orchestrator.snapshot.value.backendRuntimeStatus.activeBackend
            )

            // 1. Mid-run cancellation throws EngineError.Cancelled without GPU->CPU failover
            val benchDeferred = async { runCatching { orchestrator.runBenchmark() } }
            delay(80L)
            orchestrator.cancelBenchmark()
            val benchOutcome = benchDeferred.await()
            val benchCancelled = benchOutcome.exceptionOrNull() is EngineError.Cancelled
            assertTrue("Cancelling active benchmark must throw EngineError.Cancelled", benchCancelled)
            assertEquals("Cancelled GPU benchmark must NOT fail over to CPU", 0, cpuBackend.benchmarkCalls)
            assertFalse(orchestrator.snapshot.value.isBenchmarking)
            assertTrue(orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Ready)

            // 2. Non-cancelled benchmark reports segmented inference timing honestly (isNativeBench = false)
            val fastCpu = FakeNativeApiBackend(benchDelayMs = 0L)
            val fastOrchestrator = buildOrchestrator(context, modelsDir, sessionsDir, fastCpu)
            fastOrchestrator.initialize()
            fastOrchestrator.loadModel(ModelId(chatFile.name), "Qwen3", chatFile, 2048, 4)
            val result = fastOrchestrator.runBenchmark()
            assertFalse("Benchmark must honestly report isNativeBench=false", result.isNativeBench)
            assertEquals(BenchmarkMeasurementMode.SEGMENTED_INFERENCE, result.measurementMode)
            assertTrue(result.prefillElapsedMs > 0L && result.decodeElapsedMs > 0L)

            // 3. Dedicated embedding model gates benchmarking cleanly
            fastOrchestrator.loadModel(ModelId(embFile.name), "BGE", embFile, 512, 4)
            assertFalse(fastOrchestrator.snapshot.value.runtimeCapabilities.benchmarking)
            var embBenchRejected = false
            try {
                fastOrchestrator.runBenchmark()
            } catch (_: EngineError.UnsupportedCapability) {
                embBenchRejected = true
            }
            assertTrue("Embedding model must reject benchmarking", embBenchRejected)

            // 4. CRITICAL thermal state stops benchmarkWithThreads with EngineError.ThermalShutdown
            val criticalProvider = object : HardwareCapabilityProvider {
                private val flow = MutableStateFlow(
                    DeviceCapabilities(
                        cpuCores = 8,
                        cpuFeatures = setOf("NEON"),
                        gpuBackends = emptySet(),
                        npuAvailable = false,
                        availableMemoryBytes = 4096L * 1024L * 1024L,
                        thermalStatus = DeviceCapabilities.THERMAL_STATUS_CRITICAL
                    )
                )
                override val deviceCapabilities: StateFlow<DeviceCapabilities> = flow
                override fun getDeviceCapabilities(): DeviceCapabilities = flow.value
            }
            val criticalFailover = ResilientFailoverBackend(
                fallbackCpuBackend = fastCpu,
                capabilityProvider = criticalProvider
            )
            criticalFailover.initialize(EngineConfig())
            var criticalBlocked = false
            try {
                criticalFailover.benchmarkWithThreads(threads = 4, prefillTokens = 32, decodeTokens = 16)
            } catch (_: EngineError.ThermalShutdown) {
                criticalBlocked = true
            }
            assertTrue("CRITICAL thermal state must reject benchmarkWithThreads", criticalBlocked)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `local http server enforces capability gates, busy state, loopback binding, and served counter`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = createTempDirectory("phase33_http").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        val backend = FakeNativeApiBackend(supportEmbeddings = true, embeddingVector = floatArrayOf(1f, 2f, 2f))
        val orchestrator = buildOrchestrator(context, modelsDir, sessionsDir, backend)
        orchestrator.initialize()

        val router = LocalOpenAiRouter(
            backend = orchestrator.backend,
            capabilitiesProvider = { orchestrator.snapshot.value.runtimeCapabilities },
            activeModelRoleProvider = { orchestrator.snapshot.value.activeModelRole },
            embedProvider = { text -> orchestrator.generateEmbedding(text) }
        )
        val server = LocalHttpServer(router)

        try {
            // Unloaded capabilities check
            val unloadedCaps = router.handleHttpRequest("GET", "/v1/capabilities", "")
            assertEquals(200, unloadedCaps.statusCode)
            val unloadedJson = JSONObject(unloadedCaps.body)
            assertFalse(unloadedJson.getBoolean("model_loaded"))

            // Load chat model -> /v1/chat/completions succeeds, /v1/embeddings gated
            val chatFile = File(modelsDir, "chat.gguf")
            writeSyntheticGguf(chatFile, architecture = "qwen3", hasChatTemplate = true)
            orchestrator.loadModel(ModelId(chatFile.name), "Qwen3", chatFile, 2048, 4)

            val chatOk = router.handleHttpRequest(
                "POST",
                "/v1/chat/completions",
                """{"messages":[{"role":"user","content":"Hi"}]}"""
            )
            assertEquals(200, chatOk.statusCode)

            val embBlocked = router.handleHttpRequest(
                "POST",
                "/v1/embeddings",
                """{"input":"Hello"}"""
            )
            assertEquals(400, embBlocked.statusCode)
            assertTrue(embBlocked.body.contains("unsupported_capability"))

            // Busy foreground benchmark/inference state returns 503 engine_busy
            val slowBackend = FakeNativeApiBackend(supportEmbeddings = true, benchDelayMs = 300L)
            val slowOrch = buildOrchestrator(context, modelsDir, sessionsDir, slowBackend)
            slowOrch.initialize()
            slowOrch.loadModel(ModelId(chatFile.name), "Qwen3 Busy", chatFile, 2048, 4)
            val slowRouter = LocalOpenAiRouter(
                backend = slowOrch.backend,
                capabilitiesProvider = { slowOrch.snapshot.value.runtimeCapabilities },
                activeModelRoleProvider = { slowOrch.snapshot.value.activeModelRole }
            )
            val activeBench = async { slowOrch.runBenchmark() }
            delay(60L)
            val busyRes = slowRouter.handleHttpRequest(
                "POST",
                "/v1/chat/completions",
                """{"messages":[{"role":"user","content":"Concurrent"}]}"""
            )
            assertEquals(503, busyRes.statusCode)
            assertTrue(busyRes.body.contains("engine_busy"))
            activeBench.await()

            // Direct Generating state guard on LocalOpenAiRouter also returns 503 engine_busy
            slowBackend.forceLifecycleState(
                EngineLifecycleState.Generating(ModelId(chatFile.name), null, tokensEmitted = 5)
            )
            val genBusyRouter = LocalOpenAiRouter(slowBackend)
            val genBusyRes = genBusyRouter.handleHttpRequest(
                "POST",
                "/v1/chat/completions",
                """{"messages":[{"role":"user","content":"Concurrent"}]}"""
            )
            assertEquals(503, genBusyRes.statusCode)
            assertTrue(genBusyRes.body.contains("engine_busy"))

            // Load embedding model -> /v1/embeddings succeeds over real 127.0.0.1 loopback TCP
            val embFile = File(modelsDir, "emb.gguf")
            writeSyntheticGguf(embFile, architecture = "nomic-bert", generalType = "embedding", poolingType = 1)
            orchestrator.loadModel(ModelId(embFile.name), "Nomic Emb", embFile, 512, 4)

            val runningState = server.startAndAwait(port = 0)
            assertTrue(runningState is LocalServerState.Running)
            val running = runningState as LocalServerState.Running
            assertEquals("127.0.0.1", running.host)
            orchestrator.updateLocalHttpServerState(true)
            assertTrue(orchestrator.snapshot.value.runtimeCapabilities.localHttpServer)

            val chatBlockedOnEmb = router.handleHttpRequest(
                "POST",
                "/v1/chat/completions",
                """{"messages":[{"role":"user","content":"Hi"}]}"""
            )
            assertEquals(400, chatBlockedOnEmb.statusCode)
            assertTrue(chatBlockedOnEmb.body.contains("unsupported_capability"))

            // Real HTTP GET /v1/capabilities over loopback socket
            val capsConn = (URL("${running.baseUrl}/capabilities").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
            }
            assertEquals(200, capsConn.responseCode)
            val capsBody = capsConn.inputStream.bufferedReader().readText()
            val capsJson = JSONObject(capsBody)
            assertEquals("DEDICATED_EMBEDDING", capsJson.getString("active_model_role"))
            assertTrue(capsJson.getJSONObject("endpoints").getBoolean("/v1/embeddings"))
            assertFalse(capsJson.getJSONObject("endpoints").getBoolean("/v1/chat/completions"))

            // Real HTTP POST /v1/embeddings over loopback socket
            val embConn = (URL("${running.baseUrl}/embeddings").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 2000
                readTimeout = 2000
            }
            val payloadBytes = """{"input":"Vectorize me"}""".toByteArray(Charsets.UTF_8)
            embConn.setFixedLengthStreamingMode(payloadBytes.size)
            embConn.outputStream.use { it.write(payloadBytes) }
            assertEquals(200, embConn.responseCode)
            val embBody = embConn.inputStream.bufferedReader().readText()
            val embJson = JSONObject(embBody)
            assertEquals(3, embJson.getInt("dimensions"))
            assertTrue(abs(embJson.getDouble("l2_norm") - 3.0) < 0.01)

            val updatedRunning = server.state.value as LocalServerState.Running
            assertTrue("Server requestsServed must increment", updatedRunning.requestsServed >= 2L)

            server.stop()
            orchestrator.updateLocalHttpServerState(false)
            assertTrue(server.state.value is LocalServerState.Stopped)
            assertFalse(orchestrator.snapshot.value.runtimeCapabilities.localHttpServer)
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `settings ui renders local http server toggle, live route gates, and honest benchmark mode`() {
        var toggledState: Boolean? = null
        val caps = RuntimeCapabilities(
            chat = true,
            streaming = true,
            sessionPersistence = true,
            tokenization = true,
            embeddings = false,
            benchmarking = true,
            localHttpServer = true,
            gpuOffload = false,
            npuOffload = false
        )
        val bench = BenchmarkResult(
            prefillTokensPerSec = 142.5f,
            decodeTokensPerSec = 19.4f,
            prefillTokens = 64,
            decodeTokens = 24,
            elapsedMs = 1500L,
            isNativeBench = false,
            notes = "Measured via segmented prompt-eval/token-gen loops (not standalone llama-bench).",
            measurementMode = BenchmarkMeasurementMode.SEGMENTED_INFERENCE
        )
        val snapshot = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Ready(
                modelId = ModelId("qwen3.gguf"),
                contextId = 1,
                config = ModelConfig(ModelId("qwen3.gguf"), "Qwen3", "/tmp/qwen3.gguf", "file:///tmp/qwen3.gguf", 2048)
            ),
            versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.0", "arm64-v8a"),
            capabilities = EngineCapabilities(
                supportedBackends = setOf(AcceleratorBackendType.CPU),
                supportsStreaming = true,
                supportsKvSession = true,
                supportsTokenize = true,
                supportsEmbedding = true,
                supportsNativeBenchmark = false,
                supportsGpuOffload = false,
                supportsNpuOffload = false
            ),
            lastBenchmark = bench,
            runtimeCapabilities = caps,
            activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT
        )

        composeRule.setContent {
            QuantChatTheme {
                ConsoleScreen(
                    currentSettings = InferenceSettings(),
                    orchestratorSnapshot = snapshot,
                    localServerState = LocalServerState.Running("127.0.0.1", 11435, requestsServed = 7),
                    isModelReady = true,
                    onToggleLocalHttpServer = { toggledState = it }
                )
            }
        }

        composeRule.onNodeWithTag("local_http_server_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("local_http_server_status").assertTextContains("RUNNING")
        composeRule.onNodeWithTag("local_http_server_url").assertTextContains("http://127.0.0.1:11435/v1")
        composeRule.onNodeWithTag("local_http_server_requests").assertTextContains("7")
        composeRule.onNodeWithTag("http_gate_chat").assertTextContains("READY")
        composeRule.onNodeWithTag("http_gate_embeddings").assertTextContains("GATED", substring = true)

        composeRule.onNodeWithTag("local_http_server_switch").performClick()
        assertEquals(false, toggledState)

        composeRule.onNodeWithTag("benchmark_summary_text").performScrollTo().assertTextContains("Segmented Prefill/Decode Timing", substring = true)
        composeRule.onNodeWithTag("benchmark_notes_text").performScrollTo().assertTextContains("not standalone llama-bench", substring = true)
    }
}
