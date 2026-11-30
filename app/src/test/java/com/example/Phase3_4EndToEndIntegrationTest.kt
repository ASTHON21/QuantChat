package com.example

import android.app.ActivityManager
import android.content.Context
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
import com.quantchat.engine.core.ContextTokenBreakdown
import com.quantchat.engine.core.EmbeddingResult
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineError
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
import com.quantchat.engine.core.TokenizeRoundTripResult
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.model.GgufHeaderMetadata
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerState
import com.quantchat.session.ContextBudgetSnapshot
import com.quantchat.session.SessionCacheManager
import com.quantchat.session.SessionCacheMetadata
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3_4EndToEndIntegrationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FullChainFakeBackend : InferenceBackend {
        override val versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.0", "arm64-v8a")
        override val capabilities = EngineCapabilities(
            supportedBackends = setOf(AcceleratorBackendType.CPU),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = true,
            supportsNativeBenchmark = false,
            supportsGpuOffload = false,
            supportsNpuOffload = false
        )

        private val _state = MutableStateFlow<EngineLifecycleState>(
            EngineLifecycleState.Initialized(versionInfo, capabilities)
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = _state

        @Volatile
        var slowStreamDelayMs: Long = 0L

        @Volatile
        private var cancelled = false

        private var activeModel: ModelConfig? = null
        private var activeDetails: EngineModelDetails? = null
        private var activeSession: SessionId? = null
        private var lastSavedTokens = 64

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String): Boolean = true

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            activeModel = model
            activeSession = null
            val role = model.modelRole
            val details = EngineModelDetails(
                architecture = if (role == ModelCapabilityRole.DEDICATED_EMBEDDING) "nomic-bert" else "qwen3",
                contextLength = model.contextSize,
                vocabSize = if (role == ModelCapabilityRole.DEDICATED_EMBEDDING) 30522 else 151936,
                modelRole = role
            )
            activeDetails = details
            val ready = EngineLifecycleState.Ready(
                modelId = model.modelId,
                contextId = 7,
                config = model,
                activeSessionId = null,
                modelDetails = details
            )
            _state.value = ready
            return ready
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            val model = activeModel ?: throw EngineError.GenerationFailed("No model loaded")
            cancelled = false
            _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, 0)
            try {
                val pieces = listOf("Local ", "GGUF ", "pipeline ", "verified.")
                val acc = StringBuilder()
                for ((idx, piece) in pieces.withIndex()) {
                    if (cancelled) {
                        _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
                        emit(
                            GenerationEvent.Completed(
                                finalText = acc.toString(),
                                elapsedMs = 25L,
                                tokenCount = idx,
                                tokensPerSecond = 20f,
                                wasStopped = true
                            )
                        )
                        return@flow
                    }
                    if (slowStreamDelayMs > 0L) delay(slowStreamDelayMs)
                    if (cancelled) {
                        _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
                        emit(
                            GenerationEvent.Completed(
                                finalText = acc.toString(),
                                elapsedMs = 25L,
                                tokenCount = idx,
                                tokensPerSecond = 20f,
                                wasStopped = true
                            )
                        )
                        return@flow
                    }
                    acc.append(piece)
                    _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, idx + 1)
                    emit(GenerationEvent.TokenDelta(acc.toString(), idx + 1))
                }
                lastSavedTokens += 16
                _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
                emit(
                    GenerationEvent.Completed(
                        finalText = acc.toString(),
                        elapsedMs = 80L,
                        tokenCount = pieces.size,
                        tokensPerSecond = 50f,
                        wasStopped = false
                    )
                )
            } finally {
                _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
            }
        }

        override suspend fun cancel() {
            cancelled = true
            activeModel?.let { model ->
                _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
            }
        }

        override suspend fun unload() {
            activeModel = null
            activeSession = null
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult {
            return BenchmarkResult(
                prefillTokensPerSec = 160f,
                decodeTokensPerSec = 28f,
                prefillTokens = prefillTokens,
                decodeTokens = decodeTokens,
                elapsedMs = 350L,
                isNativeBench = false,
                notes = "Segmented timing on FullChainFakeBackend",
                measurementMode = BenchmarkMeasurementMode.SEGMENTED_INFERENCE,
                prefillElapsedMs = 120L,
                decodeElapsedMs = 230L
            )
        }

        override suspend fun tokenize(text: String): IntArray =
            text.encodeToByteArray().map { it.toInt() and 0xFF }.toIntArray()

        override suspend fun detokenize(tokens: IntArray): String {
            if (tokens.isEmpty()) return ""
            return ByteArray(tokens.size) { tokens[it].toByte() }.toString(Charsets.UTF_8)
        }

        override suspend fun embed(text: String): FloatArray {
            if (!runtimeCapabilities.embeddings) {
                throw EngineError.UnsupportedCapability("embeddings", "Chat model cannot emit embeddings")
            }
            return floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        }

        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int): SessionSaveResult {
            File(path).apply {
                parentFile?.mkdirs()
                writeText("KV_SNAPSHOT:${sessionId.value}:$lastSavedTokens")
            }
            activeSession = sessionId
            activeModel?.let { model ->
                _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
            }
            return SessionSaveResult(sessionId, path, lastSavedTokens)
        }

        override suspend fun loadSession(sessionId: SessionId, path: String): Int {
            val file = File(path)
            if (!file.exists()) return -1
            activeSession = sessionId
            activeModel?.let { model ->
                _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, activeSession, activeDetails)
            }
            return lastSavedTokens
        }

        override suspend fun formatChat(turns: List<ChatTurn>, template: String): String =
            turns.joinToString("\n") { "${it.role}:${it.content}" }
    }

    private fun writeSyntheticGguf(
        file: File,
        architecture: String,
        generalType: String? = null,
        poolingType: Int? = null,
        fileTypeCode: Int = 15,
        vocabSize: Int = 151936,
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
        entries += "general.name" to (8 to file.nameWithoutExtension)
        entries += "general.file_type" to (4 to fileTypeCode)
        entries += "$architecture.context_length" to (4 to 32768)
        entries += "$architecture.embedding_length" to (4 to 2560)
        entries += "$architecture.block_count" to (4 to 32)
        entries += "$architecture.attention.head_count_kv" to (4 to 8)
        entries += "$architecture.vocab_size" to (4 to vocabSize)
        entries += "tokenizer.ggml.model" to (8 to "gpt2")
        entries += "tokenizer.ggml.pre" to (8 to "qwen2")
        if (generalType != null) entries += "general.type" to (8 to generalType)
        if (poolingType != null) entries += "$architecture.pooling_type" to (5 to poolingType)
        if (hasChatTemplate) {
            entries += "tokenizer.chat_template" to (8 to "{% for m in messages %}{{ m.content }}{% endfor %}")
        }

        out.add('G'.code.toByte()); out.add('G'.code.toByte()); out.add('U'.code.toByte()); out.add('F'.code.toByte())
        putIntLE(3)
        putLongLE(128L)
        putLongLE(entries.size.toLong())
        entries.forEach { (key, tv) ->
            putGgufString(key)
            putIntLE(tv.first)
            when (tv.first) {
                8 -> putGgufString(tv.second as String)
                4, 5 -> putIntLE(tv.second as Int)
            }
        }
        while (out.size < 2048) out.add(0)
        file.writeBytes(out.toByteArray())
    }

    @Test
    fun `end-to-end pipeline covers model load, gguf role, capabilities, streaming, cancel, kv hit, invalidation, and http server`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 8L * 1024L * 1024L * 1024L
            availMem = 4L * 1024L * 1024L * 1024L
            threshold = 256L * 1024L * 1024L
            lowMemory = false
        })

        val tempRoot = createTempDirectory("phase34_e2e").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        val backend = FullChainFakeBackend()
        val probe = VulkanProbeResult(
            status = VulkanProbeStatus.UNSUPPORTED_DEVICE,
            nativeLibraryLoaded = false
        )
        val hardwareManager = HardwareCapabilityManager(
            context = context,
            vulkanNativeProbe = { probe }
        )
        val orchestrator = RuntimeOrchestrator(
            primaryBackend = backend,
            hardwareManager = hardwareManager,
            resourceManager = RuntimeResourceManager(hardwareManager),
            modelRegistry = LocalModelRegistry(modelsDir),
            sessionManager = SessionCacheManager(sessionsDir),
            vulkanProbeProvider = { probe }
        )
        val router = LocalOpenAiRouter(
            backend = orchestrator.backend,
            capabilitiesProvider = { orchestrator.snapshot.value.runtimeCapabilities },
            activeModelRoleProvider = { orchestrator.snapshot.value.activeModelRole },
            embedProvider = { text -> orchestrator.generateEmbedding(text) }
        )
        val httpServer = LocalHttpServer(router)

        try {
            orchestrator.initialize()

            // 1. Load generative chat GGUF -> role, header metadata, RuntimeCapabilities
            val chatFile = File(modelsDir, "qwen3-4b-q4km.gguf")
            writeSyntheticGguf(chatFile, architecture = "qwen3", fileTypeCode = 15, vocabSize = 151936, hasChatTemplate = true)
            orchestrator.loadModel(ModelId(chatFile.name), "Qwen3-4B", chatFile, 2048, 4)

            val loadedSnap = orchestrator.snapshot.value
            assertEquals(ModelCapabilityRole.GENERATIVE_CHAT, loadedSnap.activeModelRole)
            assertNotNull(loadedSnap.activeModelHeader)
            assertEquals("qwen3", loadedSnap.activeModelHeader?.architecture)
            assertEquals(151936, loadedSnap.activeModelHeader?.vocabSize)
            assertTrue(loadedSnap.runtimeCapabilities.chat)
            assertTrue(loadedSnap.runtimeCapabilities.tokenization)
            assertFalse(loadedSnap.runtimeCapabilities.embeddings)
            assertTrue(loadedSnap.runtimeCapabilities.benchmarking)

            // 2. Turn 1 streamChat -> emits tokens, persists structured v2 .manifest.json + .llama_session
            val turn1Events = orchestrator.streamChat(
                threadId = "thread_e2e",
                modelId = ModelId(chatFile.name),
                systemPrompt = "Be concise.",
                history = emptyList(),
                userPrompt = "Ping",
                modelFamilyHint = "qwen3",
                contextSize = 2048,
                maxTokens = 128,
                temperature = 0.2f
            ).toList()
            assertTrue(turn1Events.last() is GenerationEvent.Completed)
            assertFalse((turn1Events.last() as GenerationEvent.Completed).wasStopped)

            val sessionFile = File(sessionsDir, "thread_e2e.llama_session")
            val manifestFile = File(sessionsDir, "thread_e2e.manifest.json")
            assertTrue(sessionFile.exists())
            assertTrue(manifestFile.exists())
            val savedCacheTurn1 = orchestrator.snapshot.value.activeSessionCache
            assertNotNull(savedCacheTurn1)
            val savedFingerprintTurn1 = savedCacheTurn1!!.fingerprint

            // 3. Turn 2 with identical config -> KV Cache HIT
            orchestrator.streamChat(
                threadId = "thread_e2e",
                modelId = ModelId(chatFile.name),
                systemPrompt = "Be concise.",
                history = listOf(ChatTurn("user", "Ping"), ChatTurn("assistant", "Local GGUF pipeline verified.")),
                userPrompt = "Follow up",
                modelFamilyHint = "qwen3",
                contextSize = 2048,
                maxTokens = 128,
                temperature = 0.2f
            ).toList()
            assertTrue(orchestrator.snapshot.value.lastContextBudget?.kvCacheHit == true)

            // 4. Turn 3 cancelled mid-stream -> Ready state recovered, healthy KV snapshot NOT overwritten
            val manifestBeforeCancel = manifestFile.readText()
            backend.slowStreamDelayMs = 80L
            val cancelledEvents = mutableListOf<GenerationEvent>()
            val cancelJob = launch {
                orchestrator.streamChat(
                    threadId = "thread_e2e",
                    modelId = ModelId(chatFile.name),
                    systemPrompt = "Be concise.",
                    history = listOf(ChatTurn("user", "Ping")),
                    userPrompt = "Cancel me",
                    modelFamilyHint = "qwen3",
                    contextSize = 2048,
                    maxTokens = 128,
                    temperature = 0.2f
                ).collect { cancelledEvents += it }
            }
            delay(40L)
            orchestrator.stopGeneration()
            cancelJob.join()
            backend.slowStreamDelayMs = 0L

            assertTrue(orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Ready)
            val stoppedCompletion = cancelledEvents.lastOrNull() as? GenerationEvent.Completed
            assertTrue(stoppedCompletion?.wasStopped == true)
            assertEquals(manifestBeforeCancel, manifestFile.readText())

            // 5. Turn 4 changes contextSize (2048 -> 4096) -> invalidates old cache & emits rebuild event
            orchestrator.streamChat(
                threadId = "thread_e2e",
                modelId = ModelId(chatFile.name),
                systemPrompt = "Be concise.",
                history = listOf(ChatTurn("user", "Ping")),
                userPrompt = "New context",
                modelFamilyHint = "qwen3",
                contextSize = 4096,
                maxTokens = 128,
                temperature = 0.2f
            ).toList()
            assertEquals(
                "CONTEXT_WINDOW_CHANGED",
                orchestrator.snapshot.value.lastSessionInvalidation?.reasonCode
            )
            assertTrue(
                orchestrator.snapshot.value.activeSessionCache?.fingerprint != savedFingerprintTurn1
            )

            // 6. Start loopback HTTP server -> verify live /v1/capabilities, /v1/chat/completions, & role switching
            val serverState = httpServer.startAndAwait(port = 0)
            assertTrue(serverState is LocalServerState.Running)
            val running = serverState as LocalServerState.Running
            orchestrator.updateLocalHttpServerState(true)
            assertTrue(orchestrator.snapshot.value.runtimeCapabilities.localHttpServer)

            val chatConn = (URL("${running.baseUrl}/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val chatBytes = """{"messages":[{"role":"user","content":"Hello server"}]}""".toByteArray(Charsets.UTF_8)
            chatConn.setFixedLengthStreamingMode(chatBytes.size)
            chatConn.outputStream.use { it.write(chatBytes) }
            assertEquals(200, chatConn.responseCode)

            // Switch to dedicated embedding GGUF -> /v1/chat/completions gated (400), /v1/embeddings succeeds (200)
            val embFile = File(modelsDir, "nomic-emb-q8.gguf")
            writeSyntheticGguf(
                embFile,
                architecture = "nomic-bert",
                generalType = "embedding",
                poolingType = 1,
                fileTypeCode = 7,
                vocabSize = 30522
            )
            orchestrator.loadModel(ModelId(embFile.name), "Nomic-Emb", embFile, 512, 4)
            assertEquals(ModelCapabilityRole.DEDICATED_EMBEDDING, orchestrator.snapshot.value.activeModelRole)
            assertFalse(orchestrator.snapshot.value.runtimeCapabilities.chat)
            assertTrue(orchestrator.snapshot.value.runtimeCapabilities.embeddings)

            val gatedChatConn = (URL("${running.baseUrl}/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            gatedChatConn.setFixedLengthStreamingMode(chatBytes.size)
            gatedChatConn.outputStream.use { it.write(chatBytes) }
            assertEquals(400, gatedChatConn.responseCode)

            val embConn = (URL("${running.baseUrl}/embeddings").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val embBytes = """{"input":"Embed E2E vector"}""".toByteArray(Charsets.UTF_8)
            embConn.setFixedLengthStreamingMode(embBytes.size)
            embConn.outputStream.use { it.write(embBytes) }
            assertEquals(200, embConn.responseCode)
            val embJson = JSONObject(embConn.inputStream.bufferedReader().readText())
            assertEquals(4, embJson.getInt("dimensions"))

            httpServer.stop()
            orchestrator.updateLocalHttpServerState(false)
            assertFalse(orchestrator.snapshot.value.runtimeCapabilities.localHttpServer)
        } finally {
            httpServer.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `native api self-check ui renders custom probe input, token ids, embedding slice preview, kv status, and gguf metadata`() {
        val chatHeader = GgufHeaderMetadata(
            ggufVersion = 3,
            tensorCount = 398L,
            kvCount = 29L,
            architecture = "qwen3",
            modelName = "Qwen3-4B-Instruct",
            declaredContextLength = 32768,
            embeddingLength = 2560,
            blockCount = 36,
            kvHeadCount = 8,
            tokenizerModel = "gpt2",
            modelType = "text",
            fileTypeCode = 15,
            fileTypeLabel = "Q4_K_M",
            poolingType = 0,
            tokenizerPre = "qwen2",
            vocabSize = 151936,
            bosTokenId = 151643,
            eosTokenId = 151645,
            hasChatTemplate = true,
            chatTemplateSha256 = "abcdef1234567890",
            modelRole = ModelCapabilityRole.GENERATIVE_CHAT,
            roleClassificationReason = "GGUF tokenizer.chat_template present (qwen3 generative chat)"
        )
        val chatCaps = RuntimeCapabilities(
            chat = true,
            streaming = true,
            sessionPersistence = true,
            tokenization = true,
            embeddings = false,
            benchmarking = true,
            localHttpServer = false,
            gpuOffload = false,
            npuOffload = false
        )
        val chatSnapshot = com.quantchat.resource.OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Ready(
                modelId = ModelId("qwen3.gguf"),
                contextId = 1,
                config = ModelConfig(ModelId("qwen3.gguf"), "Qwen3-4B", "/tmp/qwen3.gguf", "file:///tmp/qwen3.gguf", 2048)
            ),
            versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.0", "arm64-v8a"),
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
            lastContextBudget = ContextBudgetSnapshot(
                promptTokens = 412,
                contextLimit = 2048,
                trimmedTurnsCount = 1,
                keptTurns = emptyList(),
                kvCacheHit = true
            ),
            activeSessionCache = SessionCacheMetadata(
                threadId = "t1",
                sessionId = SessionId("t1_abc"),
                fingerprint = "abc123456789def",
                cachedTokens = 380,
                cacheFilePath = "/tmp/t1.llama_session",
                turnCount = 4,
                kvFormat = "F16",
                backendType = "CPU",
                contextSize = 2048
            ),
            runtimeCapabilities = chatCaps,
            activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT,
            activeModelRoleReason = chatHeader.roleClassificationReason,
            activeModelHeader = chatHeader
        )

        val useEmbeddingMode = androidx.compose.runtime.mutableStateOf(false)
        val embSnapshot = chatSnapshot.copy(
            runtimeCapabilities = chatCaps.copy(chat = false, embeddings = true, benchmarking = false),
            activeModelRole = ModelCapabilityRole.DEDICATED_EMBEDDING,
            activeModelHeader = chatHeader.copy(
                architecture = "nomic-bert",
                modelType = "embedding",
                poolingType = 1,
                hasChatTemplate = false,
                modelRole = ModelCapabilityRole.DEDICATED_EMBEDDING
            )
        )

        composeRule.setContent {
            QuantChatTheme {
                ConsoleScreen(
                    currentSettings = InferenceSettings(),
                    orchestratorSnapshot = if (useEmbeddingMode.value) embSnapshot else chatSnapshot,
                    localServerState = LocalServerState.Stopped,
                    isModelReady = true,
                    onRunTokenizerRoundTrip = { input ->
                        val ids = input.encodeToByteArray().map { it.toInt() and 0xFF }.toIntArray()
                        TokenizeRoundTripResult(
                            inputText = input,
                            tokenIds = ids,
                            decodedText = input,
                            tokenCount = ids.size,
                            elapsedMs = 3L,
                            roundTripExact = true
                        )
                    },
                    onRunEmbeddingTest = {
                        EmbeddingResult(
                            vector = floatArrayOf(0.11f, -0.22f, 0.33f, -0.44f, 0.55f, -0.66f, 0.77f),
                            dimensions = 384,
                            l2Norm = 1.0f,
                            elapsedMs = 9L,
                            modelId = "nomic-emb.gguf",
                            backendId = "llamacpp-cpu"
                        )
                    },
                    onRunContextBreakdown = { input ->
                        val p = input.length.coerceAtLeast(1)
                        ContextTokenBreakdown(
                            systemPromptTokens = 18,
                            historyTokens = 44,
                            userPromptTokens = p,
                            totalPromptTokens = 62 + p,
                            contextLimit = 2048,
                            availableGenerationTokens = 2048 - (62 + p)
                        )
                    }
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("native_kv_status_value").performScrollTo().assertTextContains("KV HIT", substring = true)
        composeRule.onNodeWithTag("gguf_metadata_inspector_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("gguf_metadata_inspector_toggle").assertTextContains("qwen3", substring = true)

        // Custom text input -> Tokenize round-trip + Token IDs preview + Check Ctx
        composeRule.onNodeWithTag("native_probe_input").performScrollTo().performTextReplacement("Hello GGUF 3.4")
        composeRule.onNodeWithTag("native_tokenizer_test_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("native_tokenizer_result").performScrollTo().assertTextContains("14 tokens", substring = true)
        composeRule.onNodeWithTag("native_tokenizer_ids_preview").performScrollTo().assertTextContains("IDs: [72, 101", substring = true)

        composeRule.onNodeWithTag("native_context_probe_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("native_context_probe_result").performScrollTo().assertTextContains("sys=18t", substring = true)
        composeRule.onNodeWithTag("native_embedding_test_button").assertTextContains("Gated", substring = true)

        // Switch to dedicated embedding model -> Test Embed shows dimensions & first 6 vector slice preview
        useEmbeddingMode.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("native_embedding_test_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("native_embedding_result").performScrollTo().assertTextContains("384d", substring = true)
        composeRule.onNodeWithTag("native_embedding_preview").performScrollTo().assertTextContains("Preview[0..5]: [0.1100, -0.2200", substring = true)
    }
}
