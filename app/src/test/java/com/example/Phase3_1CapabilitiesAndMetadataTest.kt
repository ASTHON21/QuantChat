package com.example

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.ui.components.UnifiedCapabilitiesCard
import com.example.ui.theme.QuantChatTheme
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.BackendRuntimeStatus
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
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.engine.vulkan.VulkanLlamaBackend
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.model.GgufHeaderParser
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.session.SessionCacheManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3_1CapabilitiesAndMetadataTest {

    @get:Rule
    val composeRule = createComposeRule()

    private sealed interface SyntheticKvValue {
        data class Str(val value: String) : SyntheticKvValue
        data class UInt32(val value: Int) : SyntheticKvValue
        data class Int32(val value: Int) : SyntheticKvValue
        data class StringArray(val items: List<String>) : SyntheticKvValue
    }

    private fun writeSyntheticGguf(
        file: File,
        entries: List<Pair<String, SyntheticKvValue>>,
        version: Int = 3,
        tensorCount: Long = 12L
    ) {
        val out = ByteArrayOutputStream()
        fun writeIntLe(v: Int) {
            val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v)
            out.write(buf.array())
        }
        fun writeLongLe(v: Long) {
            val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v)
            out.write(buf.array())
        }
        fun writeGgufStr(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeLongLe(bytes.size.toLong())
            out.write(bytes)
        }

        // Magic "GGUF" little-endian (0x46554747)
        writeIntLe(0x46554747)
        writeIntLe(version)
        writeLongLe(tensorCount)
        writeLongLe(entries.size.toLong())

        for ((key, value) in entries) {
            writeGgufStr(key)
            when (value) {
                is SyntheticKvValue.UInt32 -> {
                    writeIntLe(4) // UINT32
                    writeIntLe(value.value)
                }
                is SyntheticKvValue.Int32 -> {
                    writeIntLe(5) // INT32
                    writeIntLe(value.value)
                }
                is SyntheticKvValue.Str -> {
                    writeIntLe(8) // STRING
                    writeGgufStr(value.value)
                }
                is SyntheticKvValue.StringArray -> {
                    writeIntLe(9) // ARRAY
                    writeIntLe(8) // element type STRING
                    writeLongLe(value.items.size.toLong())
                    value.items.forEach { writeGgufStr(it) }
                }
            }
        }
        file.writeBytes(out.toByteArray())
    }

    private class FakeCapAwareCpuBackend : InferenceBackend {
        override val versionInfo = EngineVersionInfo(
            backendId = "llamacpp-cpu",
            engineName = "FakeLlamaCpu",
            engineVersion = "0.4.0",
            abi = "arm64-v8a"
        )
        override val capabilities = EngineCapabilities(
            supportedBackends = setOf(AcceleratorBackendType.CPU),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = true,
            supportsNativeBenchmark = true,
            supportsGpuOffload = false,
            supportsNpuOffload = false
        )
        private val _state = MutableStateFlow<EngineLifecycleState>(
            EngineLifecycleState.Initialized(versionInfo, capabilities)
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = _state

        var lastLoadedConfig: ModelConfig? = null

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String) = true
        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            lastLoadedConfig = model
            val ready = EngineLifecycleState.Ready(
                modelId = model.modelId,
                contextId = 1,
                config = model,
                modelDetails = EngineModelDetails(
                    architecture = "qwen3",
                    modelRole = model.modelRole,
                    roleReason = "Loaded as ${model.modelRole.label}"
                )
            )
            _state.value = ready
            return ready
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> =
            flowOf(GenerationEvent.Completed("ok", 5L, 1, 100f, false))

        override suspend fun cancel() {}
        override suspend fun unload() {
            lastLoadedConfig = null
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int) =
            BenchmarkResult(100f, 30f, prefillTokens, decodeTokens, 10L, false, "CPU")

        override suspend fun tokenize(text: String) = intArrayOf(1, 2, 3)
        override suspend fun detokenize(tokens: IntArray) = "abc"
        override suspend fun embed(text: String) = floatArrayOf(0.1f, 0.2f)
        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int) =
            SessionSaveResult(sessionId, path, maxTokens)

        override suspend fun loadSession(sessionId: SessionId, path: String) = 0
        override suspend fun formatChat(turns: List<ChatTurn>, template: String) = null
    }

    @Test
    fun `gguf parser classifies generative chat vs dedicated embedding without relying on embedding_length or filename`() = runBlocking {
        val dir = createTempDirectory("phase31_gguf").toFile()
        try {
            // 1. Generative chat model that has embedding_length AND misleading filename containing "embed"
            val chatFile = File(dir, "totally-embed-looking-chat-model.gguf")
            writeSyntheticGguf(
                chatFile,
                listOf(
                    "general.architecture" to SyntheticKvValue.Str("qwen3"),
                    "general.name" to SyntheticKvValue.Str("Qwen3-4B-Instruct"),
                    "general.file_type" to SyntheticKvValue.UInt32(15), // MOSTLY_Q4_K_M
                    "qwen3.context_length" to SyntheticKvValue.UInt32(32768),
                    "qwen3.embedding_length" to SyntheticKvValue.UInt32(2560),
                    "qwen3.block_count" to SyntheticKvValue.UInt32(36),
                    "qwen3.attention.head_count_kv" to SyntheticKvValue.UInt32(8),
                    "tokenizer.ggml.model" to SyntheticKvValue.Str("gpt2"),
                    "tokenizer.ggml.pre" to SyntheticKvValue.Str("qwen2"),
                    "tokenizer.ggml.tokens" to SyntheticKvValue.StringArray(listOf("<pad>", "hello", "world", "<|im_end|>")),
                    "tokenizer.ggml.bos_token_id" to SyntheticKvValue.UInt32(1),
                    "tokenizer.ggml.eos_token_id" to SyntheticKvValue.UInt32(3),
                    "tokenizer.chat_template" to SyntheticKvValue.Str("{% for m in messages %}{{ m.content }}{% endfor %}")
                )
            )
            val chatMeta = GgufHeaderParser.parseHeader(chatFile)
            assertNotNull(chatMeta)
            assertEquals(ModelCapabilityRole.GENERATIVE_CHAT, chatMeta!!.modelRole)
            assertEquals("MOSTLY_Q4_K_M", chatMeta.fileTypeLabel)
            assertEquals(4, chatMeta.vocabSize)
            assertEquals("qwen2", chatMeta.tokenizerPre)
            assertEquals(1, chatMeta.bosTokenId)
            assertEquals(3, chatMeta.eosTokenId)
            assertTrue(chatMeta.hasChatTemplate)
            assertNotNull(chatMeta.chatTemplateSha256)
            assertEquals(2560, chatMeta.embeddingLength)

            // 2. Dedicated embedding model sharing qwen3 architecture, identified by pooling_type=3 (Last) & no chat template
            val qwenEmbedFile = File(dir, "qwen3-model-a.gguf")
            writeSyntheticGguf(
                qwenEmbedFile,
                listOf(
                    "general.architecture" to SyntheticKvValue.Str("qwen3"),
                    "general.name" to SyntheticKvValue.Str("Qwen3-Embedding-0.6B"),
                    "general.file_type" to SyntheticKvValue.UInt32(7), // MOSTLY_Q8_0
                    "qwen3.context_length" to SyntheticKvValue.UInt32(8192),
                    "qwen3.embedding_length" to SyntheticKvValue.UInt32(1024),
                    "qwen3.pooling_type" to SyntheticKvValue.UInt32(3), // Last
                    "tokenizer.ggml.tokens" to SyntheticKvValue.StringArray(listOf("<s>", "a", "b"))
                )
            )
            val qwenEmbedMeta = GgufHeaderParser.parseHeader(qwenEmbedFile)
            assertNotNull(qwenEmbedMeta)
            assertEquals(ModelCapabilityRole.DEDICATED_EMBEDDING, qwenEmbedMeta!!.modelRole)
            assertEquals(3, qwenEmbedMeta.poolingType)
            assertEquals("Last", qwenEmbedMeta.poolingTypeLabel)
            assertEquals("MOSTLY_Q8_0", qwenEmbedMeta.fileTypeLabel)
            assertEquals(3, qwenEmbedMeta.vocabSize)
            assertFalse(qwenEmbedMeta.hasChatTemplate)

            // 3. Dedicated encoder model (nomic-bert + general.type=embedding)
            val bertFile = File(dir, "chat-named-encoder.gguf")
            writeSyntheticGguf(
                bertFile,
                listOf(
                    "general.architecture" to SyntheticKvValue.Str("nomic-bert"),
                    "general.type" to SyntheticKvValue.Str("embedding"),
                    "nomic-bert.context_length" to SyntheticKvValue.UInt32(2048),
                    "nomic-bert.embedding_length" to SyntheticKvValue.UInt32(768)
                )
            )
            val bertMeta = GgufHeaderParser.parseHeader(bertFile)
            assertNotNull(bertMeta)
            assertEquals(ModelCapabilityRole.DEDICATED_EMBEDDING, bertMeta!!.modelRole)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `orchestrator syncs RuntimeCapabilities across model roles, blocks chat on embedding model, and tracks http server`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelsDir = createTempDirectory("phase31_models").toFile()
        val sessionsDir = createTempDirectory("phase31_sessions").toFile()
        try {
            val chatFile = File(modelsDir, "embed-word-in-filename-chat.gguf")
            writeSyntheticGguf(
                chatFile,
                listOf(
                    "general.architecture" to SyntheticKvValue.Str("qwen3"),
                    "general.file_type" to SyntheticKvValue.UInt32(15),
                    "qwen3.context_length" to SyntheticKvValue.UInt32(4096),
                    "qwen3.embedding_length" to SyntheticKvValue.UInt32(1024),
                    "qwen3.block_count" to SyntheticKvValue.UInt32(16),
                    "qwen3.attention.head_count_kv" to SyntheticKvValue.UInt32(4),
                    "tokenizer.chat_template" to SyntheticKvValue.Str("{{ prompt }}")
                )
            )
            val embedFile = File(modelsDir, "chat-word-in-filename-encoder.gguf")
            writeSyntheticGguf(
                embedFile,
                listOf(
                    "general.architecture" to SyntheticKvValue.Str("nomic-bert"),
                    "general.type" to SyntheticKvValue.Str("embedding"),
                    "nomic-bert.context_length" to SyntheticKvValue.UInt32(2048),
                    "nomic-bert.embedding_length" to SyntheticKvValue.UInt32(768),
                    "nomic-bert.block_count" to SyntheticKvValue.UInt32(12),
                    "nomic-bert.attention.head_count_kv" to SyntheticKvValue.UInt32(6)
                )
            )

            val cpuBackend = FakeCapAwareCpuBackend()
            val hw = HardwareCapabilityManager(
                context = context,
                vulkanNativeProbe = {
                    VulkanProbeResult(
                        status = VulkanProbeStatus.UNSUPPORTED_DEVICE,
                        reason = "No Vulkan in test"
                    )
                }
            )
            val orchestrator = RuntimeOrchestrator(
                primaryBackend = cpuBackend,
                hardwareManager = hw,
                resourceManager = RuntimeResourceManager(hw),
                modelRegistry = LocalModelRegistry(modelsDir),
                sessionManager = SessionCacheManager(sessionsDir)
            )
            orchestrator.initialize()

            // Initial unloaded state
            val initialCaps = orchestrator.snapshot.value.runtimeCapabilities
            assertFalse(initialCaps.chat)
            assertFalse(initialCaps.embeddings)
            assertFalse(initialCaps.localHttpServer)
            assertEquals(ModelCapabilityRole.UNKNOWN, orchestrator.snapshot.value.activeModelRole)

            // Sync local HTTP server state
            orchestrator.updateLocalHttpServerState(true)
            assertTrue(orchestrator.snapshot.value.runtimeCapabilities.localHttpServer)

            // Load generative chat model
            orchestrator.loadModel(
                modelId = ModelId(chatFile.name),
                displayName = "Qwen3 Chat",
                diskFile = chatFile,
                contextSize = 2048,
                threads = 4
            )
            val chatSnap = orchestrator.snapshot.value
            assertEquals(ModelCapabilityRole.GENERATIVE_CHAT, chatSnap.activeModelRole)
            assertFalse(cpuBackend.lastLoadedConfig!!.enableEmbedding)
            assertTrue(chatSnap.runtimeCapabilities.chat)
            assertTrue(chatSnap.runtimeCapabilities.streaming)
            assertTrue(chatSnap.runtimeCapabilities.sessionPersistence)
            assertTrue(chatSnap.runtimeCapabilities.tokenization)
            assertFalse(chatSnap.runtimeCapabilities.embeddings)
            assertTrue(chatSnap.runtimeCapabilities.benchmarking)
            assertTrue(chatSnap.runtimeCapabilities.localHttpServer)

            // Load dedicated embedding model
            orchestrator.loadModel(
                modelId = ModelId(embedFile.name),
                displayName = "Nomic Embed",
                diskFile = embedFile,
                contextSize = 2048,
                threads = 4
            )
            val embedSnap = orchestrator.snapshot.value
            assertEquals(ModelCapabilityRole.DEDICATED_EMBEDDING, embedSnap.activeModelRole)
            assertTrue(cpuBackend.lastLoadedConfig!!.enableEmbedding)
            assertFalse(embedSnap.runtimeCapabilities.chat)
            assertFalse(embedSnap.runtimeCapabilities.streaming)
            assertFalse(embedSnap.runtimeCapabilities.sessionPersistence)
            assertTrue(embedSnap.runtimeCapabilities.tokenization)
            assertTrue(embedSnap.runtimeCapabilities.embeddings)
            assertFalse(embedSnap.runtimeCapabilities.benchmarking)

            // Calling streamChat while dedicated embedding model is loaded is rejected
            var unsupportedThrown = false
            try {
                orchestrator.streamChat(
                    threadId = "t1",
                    modelId = ModelId(embedFile.name),
                    systemPrompt = "",
                    history = emptyList(),
                    userPrompt = "hi",
                    modelFamilyHint = "nomic",
                    contextSize = 2048,
                    maxTokens = 64,
                    temperature = 0.2f
                )
            } catch (_: EngineError.UnsupportedCapability) {
                unsupportedThrown = true
            }
            assertTrue(unsupportedThrown)

            // Unload resets runtime capabilities and keeps localHttpServer state accurate
            orchestrator.updateLocalHttpServerState(false)
            orchestrator.unloadModel()
            val unloadedSnap = orchestrator.snapshot.value
            assertEquals(ModelCapabilityRole.UNKNOWN, unloadedSnap.activeModelRole)
            assertFalse(unloadedSnap.runtimeCapabilities.chat)
            assertFalse(unloadedSnap.runtimeCapabilities.embeddings)
            assertFalse(unloadedSnap.runtimeCapabilities.localHttpServer)

            orchestrator.shutdown()
        } finally {
            modelsDir.deleteRecursively()
            sessionsDir.deleteRecursively()
        }
    }

    @Test
    fun `vulkan backend truthfully reports embeddings unsupported in capabilities`() {
        val vulkanBackend = VulkanLlamaBackend()
        assertFalse(vulkanBackend.capabilities.supportsEmbedding)
        assertFalse(vulkanBackend.runtimeCapabilities.embeddings)
        assertFalse(vulkanBackend.runtimeCapabilities.chat)
    }

    @Test
    fun `unified capabilities card renders all 9 live RuntimeCapabilities flags and active role`() {
        val runtimeCaps = RuntimeCapabilities(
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
        composeRule.setContent {
            QuantChatTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    UnifiedCapabilitiesCard(
                        deviceCapabilities = DeviceCapabilities(
                            cpuCores = 8,
                            cpuFeatures = setOf("NEON", "DOTPROD"),
                            gpuBackends = emptySet(),
                            npuAvailable = false,
                            availableMemoryBytes = 4096L * 1024L * 1024L,
                            thermalStatus = DeviceCapabilities.THERMAL_STATUS_NOMINAL
                        ),
                        backendStatus = BackendRuntimeStatus(),
                        acceleratorPreference = AcceleratorPreference.AUTO,
                        runtimeCapabilities = runtimeCaps,
                        activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT,
                        onRefreshCapabilities = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("runtime_capabilities_section").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("runtime_cap_role").performScrollTo().assertTextContains("Generative Chat")
        composeRule.onNodeWithTag("runtime_cap_chat").performScrollTo().assertTextContains("true")
        composeRule.onNodeWithTag("runtime_cap_streaming").performScrollTo().assertTextContains("true")
        composeRule.onNodeWithTag("runtime_cap_sessionPersistence").performScrollTo().assertTextContains("true")
        composeRule.onNodeWithTag("runtime_cap_tokenization").performScrollTo().assertTextContains("true")
        composeRule.onNodeWithTag("runtime_cap_embeddings").performScrollTo().assertTextContains("false")
        composeRule.onNodeWithTag("runtime_cap_benchmarking").performScrollTo().assertTextContains("true")
        composeRule.onNodeWithTag("runtime_cap_localHttpServer").performScrollTo().assertTextContains("true")
        composeRule.onNodeWithTag("runtime_cap_gpuOffload").performScrollTo().assertTextContains("false")
        composeRule.onNodeWithTag("runtime_cap_npuOffload").performScrollTo().assertTextContains("false")
    }
}
