package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.ChatThread
import com.example.data.InferenceSettings
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.ui.screens.ChatDetailScreen
import com.example.ui.theme.QuantChatTheme
import com.quantchat.engine.core.AcceleratorBackendType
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
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.ResilientFailoverBackend
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.session.ContextBudgetSnapshot
import com.quantchat.session.SessionCacheManager
import com.quantchat.session.SessionInvalidationEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3_2KvCacheAndCancellationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeSessionBackend(
        private val backendId: String = "fake-cpu",
        var nextGenerationStopped: Boolean = false,
        var throwOnGenerate: Throwable? = null,
        var loadSessionResult: Int = 96
    ) : InferenceBackend {
        override val versionInfo = EngineVersionInfo(backendId, "FakeEngine", "1.0", "arm64-v8a")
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
        override val runtimeCapabilities: RuntimeCapabilities
            get() = if (_state.value is EngineLifecycleState.Ready) {
                RuntimeCapabilities(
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
            } else {
                RuntimeCapabilities.UNLOADED_DEFAULT
            }

        private val _state = MutableStateFlow<EngineLifecycleState>(
            EngineLifecycleState.Initialized(versionInfo, capabilities)
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = _state

        var cancelCalls = 0
        var saveSessionCalls = 0
        var loadSessionCalls = 0
        private var currentModel: ModelConfig? = null
        private var currentDetails: EngineModelDetails? = null

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String): Boolean = true

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            currentModel = model
            val details = EngineModelDetails(
                architecture = "qwen3",
                contextLength = model.contextSize,
                modelRole = ModelCapabilityRole.GENERATIVE_CHAT
            )
            currentDetails = details
            val ready = EngineLifecycleState.Ready(
                modelId = model.modelId,
                contextId = 7,
                config = model,
                modelDetails = details
            )
            _state.value = ready
            return ready
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            throwOnGenerate?.let { throw it }
            val model = currentModel ?: ModelConfig(request.modelId, "fake", "/tmp/fake.gguf", "file:///tmp/fake.gguf", 2048)
            _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, 1)
            emit(GenerationEvent.TokenDelta("Partial ", 1))
            _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, request.sessionId, currentDetails)
            emit(
                GenerationEvent.Completed(
                    finalText = if (nextGenerationStopped) "[Generation stopped]" else "Complete reply",
                    elapsedMs = 35L,
                    tokenCount = if (nextGenerationStopped) 1 else 6,
                    tokensPerSecond = 25f,
                    wasStopped = nextGenerationStopped
                )
            )
        }

        override suspend fun cancel() {
            cancelCalls++
            currentModel?.let { model ->
                _state.value = EngineLifecycleState.Ready(model.modelId, 7, model, modelDetails = currentDetails)
            }
        }

        override suspend fun unload() {
            currentModel = null
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult =
            BenchmarkResult(100f, 20f, prefillTokens, decodeTokens, 100L, false, "fake")

        override suspend fun tokenize(text: String): IntArray =
            IntArray((text.length / 4).coerceAtLeast(1)) { it }

        override suspend fun detokenize(tokens: IntArray): String = "detok"
        override suspend fun embed(text: String): FloatArray = floatArrayOf()

        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int): SessionSaveResult {
            saveSessionCalls++
            File(path).writeText("kv-snap-${saveSessionCalls}")
            return SessionSaveResult(sessionId, path, loadSessionResult.coerceAtLeast(32))
        }

        override suspend fun loadSession(sessionId: SessionId, path: String): Int {
            loadSessionCalls++
            return loadSessionResult
        }

        override suspend fun formatChat(turns: List<ChatTurn>, template: String): String =
            turns.joinToString("\n") { "${it.role}:${it.content}" }
    }

    @Test
    fun `structured kv manifest persists full dimensions and hits when unchanged`() = runBlocking {
        val tempDir = createTempDirectory("phase32_manifest").toFile()
        try {
            val manager = SessionCacheManager(tempDir)
            val backend = FakeSessionBackend()
            val spec = manager.buildFingerprintSpec(
                modelId = ModelId("qwen3-4b.gguf"),
                contextSize = 4096,
                systemPrompt = "You are concise.",
                modelVersion = "1.0.2",
                modelFileSizeBytes = 2_500_000_000L,
                modelSha256Prefix = "abcdef1234567890",
                ggufVersion = 3,
                architecture = "qwen3",
                tokenizerModel = "gpt2",
                vocabSize = 151936,
                chatTemplateSha256 = "1122334455667788",
                batchSize = 512,
                kvFormat = "F16",
                backendType = "CPU"
            )

            val saved = manager.persistSessionWithSpec(
                backend = backend,
                threadId = "thread_alpha",
                spec = spec,
                maxTokens = 4096,
                turnCount = 6
            )
            assertNotNull(saved)
            assertEquals(6, saved!!.turnCount)

            val manifest = manager.readManifest("thread_alpha")
            assertNotNull(manifest)
            assertEquals(2, manifest!!.schemaVersion)
            assertEquals("1.0.2", manifest.spec.modelVersion)
            assertEquals("gpt2", manifest.spec.tokenizerModel)
            assertEquals(151936, manifest.spec.vocabSize)
            assertEquals("1122334455667788", manifest.spec.chatTemplateSha256)
            assertEquals(4096, manifest.spec.contextSize)
            assertEquals(512, manifest.spec.batchSize)
            assertEquals("F16", manifest.spec.kvFormat)
            assertEquals("CPU", manifest.spec.backendType)
            assertEquals(6, manifest.turnCount)

            val restored = manager.inspectAndRestoreSession(backend, "thread_alpha", spec)
            assertTrue(restored.isHit)
            assertNull(restored.invalidation)
            assertNotNull(restored.metadata)
            assertEquals(6, restored.metadata!!.turnCount)
            assertEquals(1, backend.loadSessionCalls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `fingerprint mismatches auto delete stale cache files and emit explicit rebuild reasons`() = runBlocking {
        val tempDir = createTempDirectory("phase32_mismatch").toFile()
        try {
            val manager = SessionCacheManager(tempDir)
            val backend = FakeSessionBackend()
            val baseSpec = manager.buildFingerprintSpec(
                modelId = ModelId("gemma3.gguf"),
                contextSize = 2048,
                systemPrompt = "Default prompt",
                modelVersion = "v1",
                modelFileSizeBytes = 1000L,
                modelSha256Prefix = "aaaa1111bbbb2222",
                ggufVersion = 3,
                architecture = "gemma3",
                tokenizerModel = "sentencepiece",
                vocabSize = 256000,
                chatTemplateSha256 = "tmpl_hash_v1",
                batchSize = 512,
                kvFormat = "F16",
                backendType = "CPU"
            )

            val cases = listOf(
                "CONTEXT_WINDOW_CHANGED" to baseSpec.copy(contextSize = 4096),
                "MODEL_VERSION_CHANGED" to baseSpec.copy(modelVersion = "v2"),
                "TOKENIZER_CHANGED" to baseSpec.copy(vocabSize = 262144),
                "CHAT_TEMPLATE_CHANGED" to baseSpec.copy(chatTemplateSha256 = "tmpl_hash_v2"),
                "BACKEND_CHANGED" to baseSpec.copy(backendType = "VULKAN_GPU"),
                "SYSTEM_PROMPT_CHANGED" to baseSpec.copy(systemPromptSha256 = manager.hashText("Different prompt"))
            )

            cases.forEachIndexed { idx, (expectedCode, mutatedSpec) ->
                val threadId = "thread_case_$idx"
                assertNotNull(manager.persistSessionWithSpec(backend, threadId, baseSpec, 2048, turnCount = 2))
                val sessionFile = File(tempDir, "$threadId.llama_session")
                val manifestFile = File(tempDir, "$threadId.manifest.json")
                assertTrue(sessionFile.exists())
                assertTrue(manifestFile.exists())

                val outcome = manager.inspectAndRestoreSession(backend, threadId, mutatedSpec)
                assertFalse(outcome.isHit)
                assertNull(outcome.metadata)
                assertNotNull(outcome.invalidation)
                assertEquals(expectedCode, outcome.invalidation!!.reasonCode)
                assertTrue(outcome.invalidation!!.humanMessage.contains("rebuild", ignoreCase = true))
                assertFalse("Old .llama_session should be auto-deleted", sessionFile.exists())
                assertFalse("Old .manifest.json should be auto-deleted", manifestFile.exists())
            }

            // Legacy .meta file detection & auto-cleanup
            val legacyThread = "thread_legacy"
            val legacySnap = File(tempDir, "$legacyThread.llama_session").apply { writeText("old-kv") }
            val legacyMeta = File(tempDir, "$legacyThread.meta").apply { writeText("legacyhex") }
            val legacyOutcome = manager.inspectAndRestoreSession(backend, legacyThread, baseSpec)
            assertFalse(legacyOutcome.isHit)
            assertEquals("LEGACY_FORMAT", legacyOutcome.invalidation?.reasonCode)
            assertFalse(legacySnap.exists())
            assertFalse(legacyMeta.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `dynamic context trimming removes 12 turn cap and enforces ContextOverflow`() = runBlocking {
        val tempDir = createTempDirectory("phase32_ctx").toFile()
        try {
            val manager = SessionCacheManager(tempDir)
            val backend = FakeSessionBackend()
            val shortTurns = (1..20).map { idx ->
                ChatTurn(if (idx % 2 == 1) "user" else "assistant", "Turn $idx ok")
            }
            val fullFitBudget = manager.prepareContextAndBudget(
                backend = backend,
                threadId = "t_fit",
                fingerprint = "fp1",
                systemPrompt = "Brief",
                history = shortTurns,
                userPrompt = "Next?",
                modelFamilyHint = "qwen3",
                contextSize = 2048,
                maxOutputTokens = 256
            )
            assertEquals("All 20 short turns must be kept when budget allows", 20, fullFitBudget.keptTurns.size)
            assertEquals(0, fullFitBudget.trimmedTurnsCount)

            val longTurns = (1..30).map { idx ->
                ChatTurn("user", "Message $idx " + "w".repeat(120))
            }
            val trimmedBudget = manager.prepareContextAndBudget(
                backend = backend,
                threadId = "t_trim",
                fingerprint = "fp2",
                systemPrompt = "Brief",
                history = longTurns,
                userPrompt = "Q",
                modelFamilyHint = "qwen3",
                contextSize = 512,
                maxOutputTokens = 256
            )
            assertTrue(trimmedBudget.trimmedTurnsCount > 0)
            assertTrue(trimmedBudget.keptTurns.size < longTurns.size)
            assertTrue(trimmedBudget.promptTokens <= 256)

            var overflowCaught = false
            try {
                manager.prepareContextAndBudget(
                    backend = backend,
                    threadId = "t_overflow",
                    fingerprint = "fp3",
                    systemPrompt = "System",
                    history = emptyList(),
                    userPrompt = "Huge ".repeat(400),
                    modelFamilyHint = "qwen3",
                    contextSize = 256,
                    maxOutputTokens = 64
                )
            } catch (e: EngineError.ContextOverflow) {
                overflowCaught = true
                assertTrue(e.promptTokens >= 256)
                assertEquals(256, e.contextLimit)
            }
            assertTrue("Oversized prompt exceeding contextSize must throw EngineError.ContextOverflow", overflowCaught)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `stopped generation does not overwrite healthy kv cache and preserves ready state`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = createTempDirectory("phase32_orch").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        try {
            val dummyModel = File(modelsDir, "qwen3_test.gguf").apply {
                writeBytes(ByteArray(2048) { 0x42 })
            }
            val cpuBackend = FakeSessionBackend()
            val hardwareManager = HardwareCapabilityManager(
                context = context,
                vulkanNativeProbe = {
                    VulkanProbeResult(VulkanProbeStatus.NATIVE_LIBRARY_MISSING, reason = "test")
                }
            )
            val resourceManager = RuntimeResourceManager(hardwareManager)
            val modelRegistry = LocalModelRegistry(modelsDir)
            val sessionManager = SessionCacheManager(sessionsDir)
            val orchestrator = RuntimeOrchestrator(
                primaryBackend = cpuBackend,
                hardwareManager = hardwareManager,
                resourceManager = resourceManager,
                modelRegistry = modelRegistry,
                sessionManager = sessionManager
            )
            orchestrator.initialize()
            orchestrator.loadModel(
                modelId = ModelId(dummyModel.name),
                displayName = "Qwen3 Test",
                diskFile = dummyModel,
                contextSize = 2048,
                threads = 4
            )

            // Turn 1 succeeds and writes healthy KV cache snapshot
            orchestrator.streamChat(
                threadId = "t_cancel",
                modelId = ModelId(dummyModel.name),
                systemPrompt = "Be helpful",
                history = emptyList(),
                userPrompt = "Hello",
                modelFamilyHint = "qwen3",
                contextSize = 2048,
                maxTokens = 128,
                temperature = 0.2f
            ).collect()

            val snapFile = File(sessionsDir, "t_cancel.llama_session")
            assertTrue(snapFile.exists())
            val healthyContentAfterTurn1 = snapFile.readText()
            val savesAfterTurn1 = cpuBackend.saveSessionCalls
            assertEquals(1, savesAfterTurn1)

            // Turn 2 stops mid-generation -> must NOT overwrite healthy KV snapshot
            cpuBackend.nextGenerationStopped = true
            orchestrator.streamChat(
                threadId = "t_cancel",
                modelId = ModelId(dummyModel.name),
                systemPrompt = "Be helpful",
                history = listOf(ChatTurn("user", "Hello"), ChatTurn("assistant", "Complete reply")),
                userPrompt = "Keep writing",
                modelFamilyHint = "qwen3",
                contextSize = 2048,
                maxTokens = 128,
                temperature = 0.2f
            ).collect()

            assertEquals("Stopped completion must not invoke saveSession", savesAfterTurn1, cpuBackend.saveSessionCalls)
            assertEquals("Healthy snapshot on disk must remain untouched", healthyContentAfterTurn1, snapFile.readText())
            assertTrue(
                "Engine lifecycle must recover to Ready after stop",
                orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Ready
            )

            // EngineError.Cancelled never triggers GPU->CPU failover
            val failoverGpu = FakeSessionBackend(backendId = "fake-gpu", throwOnGenerate = EngineError.Cancelled("stopped"))
            val failover = ResilientFailoverBackend(
                fallbackCpuBackend = cpuBackend,
                primaryGpuBackend = failoverGpu,
                probeProvider = {
                    VulkanProbeResult(
                        status = VulkanProbeStatus.AVAILABLE,
                        nativeLibraryLoaded = true,
                        bufferTransferSelfTestPassed = true,
                        operatorSelfTestPassed = true
                    )
                }
            )
            failover.initialize(EngineConfig())
            failover.loadModel(
                ModelConfig(
                    modelId = ModelId(dummyModel.name),
                    displayName = "Qwen3 Test",
                    filePath = dummyModel.absolutePath,
                    fileUri = dummyModel.toURI().toString(),
                    contextSize = 2048,
                    gpuLayers = 16
                )
            )
            var cancelledCaught = false
            try {
                failover.generate(
                    GenerationRequest(
                        modelId = ModelId(dummyModel.name),
                        systemPrompt = "",
                        history = emptyList(),
                        userPrompt = "Hi",
                        modelFamilyHint = "qwen3"
                    )
                ).collect()
            } catch (_: EngineError.Cancelled) {
                cancelledCaught = true
            }
            assertTrue(cancelledCaught)
            assertFalse(failover.runtimeStatus.value.fallbackOccurred)

            // Manual thread KV invalidation cleans disk files cleanly
            orchestrator.invalidateThreadSession("t_cancel")
            assertFalse(snapFile.exists())
            assertNull(sessionManager.readManifest("t_cancel"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `chat detail screen displays kv cache rebuild banner, reset button, and dismisses cleanly`() {
        var resetClicks = 0
        var dismissClicks = 0
        val file = LocalWeightFile(
            diskFileName = "qwen3-4b-q4.gguf",
            displayFileName = "Qwen3-4B-Q4_K_M.gguf",
            repoId = "Qwen/Qwen3-4B-GGUF",
            sizeBytes = 2_400_000_000L,
            isPartial = false
        )
        val thread = ChatThread(
            id = "thread_ui_kv",
            title = "KV Test",
            preview = "Hello",
            modelFileName = file.displayFileName,
            updatedAtMs = 1000L,
            timestampLabel = "Now"
        )
        val cpuVersion = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.0", "arm64-v8a")
        val cpuCaps = EngineCapabilities(
            supportedBackends = setOf(AcceleratorBackendType.CPU),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = false,
            supportsNativeBenchmark = false,
            supportsGpuOffload = false,
            supportsNpuOffload = false
        )
        val snap = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Ready(
                modelId = ModelId(file.diskFileName),
                contextId = 1,
                config = ModelConfig(
                    modelId = ModelId(file.diskFileName),
                    displayName = file.displayFileName,
                    filePath = "/tmp/qwen3.gguf",
                    fileUri = "file:///tmp/qwen3.gguf",
                    contextSize = 4096
                )
            ),
            versionInfo = cpuVersion,
            capabilities = cpuCaps,
            lastContextBudget = ContextBudgetSnapshot(
                promptTokens = 640,
                contextLimit = 4096,
                trimmedTurnsCount = 2,
                keptTurns = emptyList(),
                kvCacheHit = false
            ),
            runtimeCapabilities = RuntimeCapabilities(
                chat = true,
                streaming = true,
                sessionPersistence = true,
                tokenization = true,
                embeddings = false,
                benchmarking = true,
                localHttpServer = false,
                gpuOffload = false,
                npuOffload = false
            ),
            activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT,
            lastSessionInvalidation = SessionInvalidationEvent(
                threadId = thread.id,
                reasonCode = "CONTEXT_WINDOW_CHANGED",
                humanMessage = "Context window changed (2048 -> 4096); cleared stale KV cache and will rebuild."
            )
        )

        composeRule.setContent {
            QuantChatTheme {
                ChatDetailScreen(
                    thread = thread,
                    messages = emptyList(),
                    streamingMessage = null,
                    runtimeState = LocalRuntimeState.Ready(file, contextId = 1, contextSize = 4096, threads = 4),
                    readyLocalFiles = listOf(file),
                    inferenceSettings = InferenceSettings(contextSize = 4096),
                    isGenerating = false,
                    orchestratorSnapshot = snap,
                    onBack = {},
                    onLoadLocalModel = {},
                    onUnloadLocalModel = {},
                    onClearMessages = {},
                    onResetKvCache = { resetClicks++ },
                    onDismissSessionNotice = { dismissClicks++ },
                    onOpenInferenceSettings = {},
                    onGoToModels = {},
                    onSendMessage = {},
                    onStopGeneration = {},
                    onCopiedMessage = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("kv_cache_invalidation_banner").assertIsDisplayed()
        composeRule.onNodeWithText("KV CACHE REBUILT · CONTEXT_WINDOW_CHANGED").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_telemetry_pill").assertTextContains("CTX 640/4096", substring = true)

        composeRule.onNodeWithTag("reset_kv_cache_button").performClick()
        composeRule.onNodeWithTag("dismiss_kv_notice_button").performClick()
        composeRule.waitForIdle()

        assertEquals(1, resetClicks)
        assertEquals(1, dismissClicks)
    }
}
