package com.example

import android.app.ActivityManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import com.quantchat.engine.core.ResilientFailoverBackend
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.IdleUnloadResult
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerState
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
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4_1LocalApiRoutesAndSseTest {

    private class Phase4FakeBackend : InferenceBackend {
        override val versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.1", "arm64-v8a")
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
        var perTokenDelayMs: Long = 0L

        @Volatile
        var cancelCallCount: Int = 0

        @Volatile
        var lastRequest: GenerationRequest? = null

        @Volatile
        var streamedTokens: List<String> = listOf("Alpha ", "Beta ", "STOP_HERE ", "Gamma")

        var cancelSignal = CompletableDeferred<Unit>()

        private var activeModel: ModelConfig? = null
        private var activeDetails: EngineModelDetails? = null

        override suspend fun initialize(config: EngineConfig) {}
        override suspend fun validateModelFile(fileUri: String): Boolean = true

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            activeModel = model
            val details = EngineModelDetails(
                architecture = if (model.modelRole == ModelCapabilityRole.DEDICATED_EMBEDDING) "nomic-bert" else "qwen3",
                contextLength = model.contextSize,
                modelRole = model.modelRole
            )
            activeDetails = details
            val ready = EngineLifecycleState.Ready(model.modelId, 1, model, null, details)
            _state.value = ready
            return ready
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            val model = activeModel ?: error("Not loaded")
            lastRequest = request
            cancelCallCount = 0
            cancelSignal = CompletableDeferred()
            _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, 0)
            val sb = StringBuilder()
            try {
                for ((idx, chunk) in streamedTokens.withIndex()) {
                    if (perTokenDelayMs > 0L) {
                        kotlinx.coroutines.withTimeoutOrNull(perTokenDelayMs) { cancelSignal.await() }
                    }
                    if (cancelSignal.isCompleted) {
                        emit(GenerationEvent.Completed(sb.toString(), 40L, idx, 15f, wasStopped = true))
                        return@flow
                    }
                    sb.append(chunk)
                    _state.value = EngineLifecycleState.Generating(model.modelId, request.sessionId, idx + 1)
                    emit(GenerationEvent.TokenDelta(sb.toString(), idx + 1))
                }
                emit(GenerationEvent.Completed(sb.toString(), 120L, streamedTokens.size, 32f, wasStopped = false))
            } finally {
                _state.value = EngineLifecycleState.Ready(model.modelId, 1, model, null, activeDetails)
            }
        }

        override suspend fun cancel() {
            cancelCallCount++
            cancelSignal.complete(Unit)
        }

        override suspend fun unload() {
            activeModel = null
            activeDetails = null
            _state.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int) = BenchmarkResult(
            prefillTokensPerSec = 100f,
            decodeTokensPerSec = 20f,
            prefillTokens = prefillTokens,
            decodeTokens = decodeTokens,
            elapsedMs = 100L,
            isNativeBench = false,
            notes = "test",
            measurementMode = BenchmarkMeasurementMode.SEGMENTED_INFERENCE
        )

        override suspend fun tokenize(text: String): IntArray =
            text.encodeToByteArray().map { it.toInt() and 0xFF }.toIntArray()

        override suspend fun detokenize(tokens: IntArray): String =
            ByteArray(tokens.size) { tokens[it].toByte() }.toString(Charsets.UTF_8)

        override suspend fun embed(text: String): FloatArray =
            floatArrayOf(text.length.toFloat(), 1.0f, 0.5f)

        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int) =
            SessionSaveResult(sessionId, path, 0)

        override suspend fun loadSession(sessionId: SessionId, path: String) = 0
        override suspend fun formatChat(turns: List<ChatTurn>, template: String) = ""
    }

    private fun writeSyntheticGguf(file: File, architecture: String, generalType: String? = null, poolingType: Int? = null) {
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
        entries += "$architecture.block_count" to (4 to 24)
        if (generalType != null) entries += "general.type" to (8 to generalType)
        if (poolingType != null) entries += "$architecture.pooling_type" to (5 to poolingType)
        if (generalType == null) entries += "tokenizer.chat_template" to (8 to "{{ messages }}")

        out.add('G'.code.toByte()); out.add('G'.code.toByte()); out.add('U'.code.toByte()); out.add('F'.code.toByte())
        putIntLE(3)
        putLongLE(10L)
        putLongLE(entries.size.toLong())
        entries.forEach { (key, tv) ->
            putGgufString(key)
            putIntLE(tv.first)
            when (tv.first) {
                8 -> putGgufString(tv.second as String)
                4, 5 -> putIntLE(tv.second as Int)
            }
        }
        while (out.size < 1024) out.add(0)
        file.writeBytes(out.toByteArray())
    }

    private fun buildOrchestrator(
        context: Context,
        modelsDir: File,
        sessionsDir: File,
        backend: Phase4FakeBackend
    ): RuntimeOrchestrator {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 8L * 1024L * 1024L * 1024L
            availMem = 4L * 1024L * 1024L * 1024L
            lowMemory = false
        })
        val probe = VulkanProbeResult(VulkanProbeStatus.UNSUPPORTED_DEVICE, nativeLibraryLoaded = false)
        val hw = HardwareCapabilityManager(context, vulkanNativeProbe = { probe })
        return RuntimeOrchestrator(
            primaryBackend = backend,
            hardwareManager = hw,
            resourceManager = RuntimeResourceManager(hw),
            modelRegistry = LocalModelRegistry(modelsDir),
            sessionManager = SessionCacheManager(sessionsDir),
            vulkanProbeProvider = { probe }
        )
    }

    @Test
    fun `health, runtime status, completions, sampling params, sse streaming, client disconnect cancel, and safe unload work end-to-end`() = runBlocking {
        assertEquals(8080, LocalHttpServer.DEFAULT_PORT)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = createTempDirectory("phase41_http").toFile()
        val modelsDir = File(tempRoot, "models").apply { mkdirs() }
        val sessionsDir = File(tempRoot, "sessions").apply { mkdirs() }
        val backend = Phase4FakeBackend()
        val orchestrator = buildOrchestrator(context, modelsDir, sessionsDir, backend)
        orchestrator.initialize()

        val router = LocalOpenAiRouter(
            backend = orchestrator.backend,
            capabilitiesProvider = { orchestrator.snapshot.value.runtimeCapabilities },
            activeModelRoleProvider = { orchestrator.snapshot.value.activeModelRole },
            embedProvider = { text -> orchestrator.generateEmbedding(text) },
            runtimeStatusProvider = {
                val snap = orchestrator.snapshot.value
                val ready = snap.lifecycleState as? EngineLifecycleState.Ready
                RuntimeStatusReport(
                    modelLoaded = ready != null,
                    activeModelId = ready?.modelId?.value,
                    activeModelName = ready?.config?.displayName,
                    activeModelRole = snap.activeModelRole.name,
                    loadState = if (ready != null) "READY" else "IDLE",
                    activeBackend = snap.backendRuntimeStatus.activeBackend.name,
                    cpuThreads = snap.schedulingDecision?.effectiveThreads ?: 4,
                    gpuOffloadLayers = snap.backendRuntimeStatus.appliedGpuLayers,
                    totalModelLayers = snap.backendRuntimeStatus.totalModelLayers,
                    memoryUsedMb = 2048L,
                    memoryAvailableMb = 4096L,
                    memoryTotalMb = 8192L,
                    thermalSeverity = snap.thermalState.severity.name,
                    thermalStatusCode = snap.thermalState.severity.statusCode,
                    activeTask = if (snap.lifecycleState is EngineLifecycleState.Generating) "GENERATING" else "IDLE"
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

        try {
            val running = server.startAndAwait(port = 0) as LocalServerState.Running
            val rootUrl = "http://${running.host}:${running.port}"

            // 1. GET /health before model load
            val healthConn = (URL("$rootUrl/health").openConnection() as HttpURLConnection)
            assertEquals(200, healthConn.responseCode)
            val healthJson = JSONObject(healthConn.inputStream.bufferedReader().readText())
            assertEquals("ok", healthJson.getString("status"))
            assertFalse(healthJson.getBoolean("model_loaded"))

            // 2. Load chat GGUF and verify GET /v1/runtime & GET /v1/runtime/status
            val chatFile = File(modelsDir, "qwen3-4b.gguf")
            writeSyntheticGguf(chatFile, architecture = "qwen3")
            orchestrator.loadModel(ModelId(chatFile.name), "Qwen3-4B", chatFile, 2048, 4)

            val runtimeRes = router.handleHttpRequest("GET", "/v1/runtime", "")
            assertEquals(200, runtimeRes.statusCode)
            assertTrue(JSONObject(runtimeRes.body).getJSONObject("endpoints").getBoolean("/v1/completions"))

            val statusConn = (URL("$rootUrl/v1/runtime/status").openConnection() as HttpURLConnection)
            assertEquals(200, statusConn.responseCode)
            val statusJson = JSONObject(statusConn.inputStream.bufferedReader().readText())
            assertTrue(statusJson.getBoolean("model_loaded"))
            assertEquals("Qwen3-4B", statusJson.getString("active_model_name"))
            assertEquals("READY", statusJson.getString("load_state"))
            assertTrue(statusJson.getInt("cpu_threads") > 0)
            assertEquals(8192L, statusJson.getLong("memory_total_mb"))
            assertEquals("IDLE", statusJson.getString("active_task"))

            // 3. POST /v1/completions with top_p, temperature, max_tokens, and custom stop sequence
            val compRes = router.handleHttpRequest(
                "POST",
                "/v1/completions",
                """{"prompt":"Count:","temperature":0.7,"top_p":0.85,"max_tokens":128,"stop":["STOP_HERE"]}"""
            )
            assertEquals(200, compRes.statusCode)
            val compJson = JSONObject(compRes.body)
            assertEquals("text_completion", compJson.getString("object"))
            val compText = compJson.getJSONArray("choices").getJSONObject(0).getString("text")
            assertEquals("Alpha Beta ", compText)
            assertEquals(true, backend.lastRequest?.useRawPrompt)
            assertEquals(0.85f, backend.lastRequest?.topP ?: 0f, 0.01f)
            assertTrue(backend.lastRequest?.stopTokens?.contains("STOP_HERE") == true)

            // 4. Real TCP SSE Streaming over POST /v1/chat/completions
            backend.streamedTokens = listOf("Hello ", "SSE ", "World!")
            val sseConn = (URL("$rootUrl/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 3000
                readTimeout = 3000
            }
            val ssePayload = """{"messages":[{"role":"user","content":"Stream please"}],"stream":true}""".toByteArray(Charsets.UTF_8)
            sseConn.setFixedLengthStreamingMode(ssePayload.size)
            sseConn.outputStream.use { it.write(ssePayload) }
            assertEquals(200, sseConn.responseCode)
            assertTrue(sseConn.contentType.orEmpty().contains("text/event-stream"))

            val sseLines = mutableListOf<String>()
            BufferedReader(InputStreamReader(sseConn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data: ")) sseLines += line.removePrefix("data: ")
                }
            }
            assertTrue("Expected SSE data chunks + [DONE], got $sseLines", sseLines.size >= 4)
            assertEquals("[DONE]", sseLines.last())
            val joinedDelta = sseLines.dropLast(1).mapNotNull { raw ->
                JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                    .optJSONObject("delta")?.optString("content", "")
            }.joinToString("")
            assertEquals("Hello SSE World!", joinedDelta)

            // 5. Mid-stream client abort triggers cancel() AND POST /v1/runtime/unload rejects busy with 503
            backend.perTokenDelayMs = 250L
            backend.streamedTokens = listOf("One ", "Two ", "Three ", "Four ", "Five")
            val abortConn = (URL("$rootUrl/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 3000
                readTimeout = 3000
            }
            abortConn.setFixedLengthStreamingMode(ssePayload.size)
            abortConn.outputStream.use { it.write(ssePayload) }
            assertEquals(200, abortConn.responseCode)

            val abortReader = BufferedReader(InputStreamReader(abortConn.inputStream, Charsets.UTF_8))
            var firstDataSeen = false
            while (!firstDataSeen) {
                val l = abortReader.readLine() ?: break
                if (l.startsWith("data: ")) firstDataSeen = true
            }
            assertTrue(firstDataSeen)

            // While slow generation is active, POST /v1/runtime/unload must reject with 503 engine_busy
            val busyUnloadConn = (URL("$rootUrl/v1/runtime/unload").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
            assertEquals(503, busyUnloadConn.responseCode)
            val busyUnloadErr = busyUnloadConn.errorStream.bufferedReader().readText()
            assertTrue(busyUnloadErr.contains("engine_busy"))

            // Disconnect client socket mid-stream -> backend.cancel() fires promptly
            abortReader.close()
            abortConn.disconnect()
            withTimeout(3000L) {
                backend.cancelSignal.await()
            }
            assertTrue(backend.cancelCallCount >= 1)
            withTimeout(2000L) {
                while (orchestrator.snapshot.value.lifecycleState !is EngineLifecycleState.Ready) {
                    delay(20L)
                }
            }
            delay(50L)
            backend.perTokenDelayMs = 0L

            // 6. When idle, POST /v1/runtime/unload succeeds and clears loaded model
            val idleUnloadConn = (URL("$rootUrl/v1/runtime/unload").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
            assertEquals(200, idleUnloadConn.responseCode)
            val unloadJson = JSONObject(idleUnloadConn.inputStream.bufferedReader().readText())
            assertTrue(unloadJson.getBoolean("unloaded"))
            assertNotNull(unloadJson.optString("previous_model_id"))
            assertFalse(orchestrator.snapshot.value.runtimeCapabilities.chat)

            // 7. Batch embeddings array support on /v1/embeddings
            val embFile = File(modelsDir, "nomic-emb.gguf")
            writeSyntheticGguf(embFile, architecture = "nomic-bert", generalType = "embedding", poolingType = 1)
            orchestrator.loadModel(ModelId(embFile.name), "Nomic", embFile, 512, 4)

            val batchEmbRes = router.handleHttpRequest(
                "POST",
                "/v1/embeddings",
                """{"input":["alpha","longer text"]}"""
            )
            assertEquals(200, batchEmbRes.statusCode)
            val batchData = JSONObject(batchEmbRes.body).getJSONArray("data")
            assertEquals(2, batchData.length())
            assertEquals(0, batchData.getJSONObject(0).getInt("index"))
            assertEquals(1, batchData.getJSONObject(1).getInt("index"))
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `resilient backend enters Generating during prefill, externalBusyProvider gates 503, trailing slash and 100-continue work`() = runBlocking {
        val prefillEntered = CompletableDeferred<Unit>()
        val releasePrefill = CompletableDeferred<Unit>()
        val baseBackend = Phase4FakeBackend()
        val prefillBackend = object : InferenceBackend by baseBackend {
            override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
                prefillEntered.complete(Unit)
                releasePrefill.await()
                baseBackend.generate(request).collect { emit(it) }
            }
        }
        val resilient = ResilientFailoverBackend(fallbackCpuBackend = prefillBackend)
        resilient.initialize(EngineConfig())
        resilient.loadModel(ModelConfig(ModelId("m.gguf"), "M", "/tmp/m.gguf", "file:///tmp/m.gguf", 2048))

        val busyFlag = AtomicBoolean(false)
        val router = LocalOpenAiRouter(
            backend = resilient,
            externalBusyProvider = { busyFlag.get() },
            unloadProvider = {
                if (busyFlag.get() || resilient.lifecycleState.value is EngineLifecycleState.Generating) {
                    RuntimeUnloadOutcome.Busy("busy")
                } else {
                    RuntimeUnloadOutcome.Unloaded("m.gguf")
                }
            }
        )
        val server = LocalHttpServer(router)
        try {
            val running = server.startAndAwait(
                com.quantchat.server.LocalServerConfig(
                    port = 0,
                    requireTokenOnLoopback = true,
                    bearerToken = "qc_audit_secret_token",
                    idleTimeoutMinutes = 0
                )
            ) as LocalServerState.Running

            // 1. Trailing slash normalized on /health/
            val slashConn = (URL("http://127.0.0.1:${running.port}/health/").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer qc_audit_secret_token")
            }
            assertEquals(200, slashConn.responseCode)

            // 2. Empty messages rejected with 400 invalid_request_error
            val emptyMsgRes = router.handleHttpRequest("POST", "/v1/chat/completions", """{"messages":[]}""")
            assertEquals(400, emptyMsgRes.statusCode)
            assertTrue(emptyMsgRes.body.contains("invalid_request_error"))

            // 3. externalBusyProvider rejects chat/completions & unload with 503 engine_busy
            busyFlag.set(true)
            val externalBusyRes = router.handleHttpRequest(
                "POST",
                "/v1/chat/completions",
                """{"messages":[{"role":"user","content":"hi"}]}"""
            )
            assertEquals(503, externalBusyRes.statusCode)
            assertTrue(externalBusyRes.body.contains("engine_busy"))
            busyFlag.set(false)

            // 4. ResilientFailoverBackend transitions to Generating BEFORE first token arrives
            val genFlow = resilient.generate(
                GenerationRequest(
                    modelId = ModelId("m.gguf"),
                    sessionId = SessionId("s1"),
                    systemPrompt = "",
                    history = emptyList(),
                    userPrompt = "hi",
                    modelFamilyHint = "qwen3"
                )
            )
            val runner = async(Dispatchers.Default) {
                val events = mutableListOf<GenerationEvent>()
                genFlow.collect { events += it }
                events
            }
            withTimeout(2_000L) { prefillEntered.await() }
            assertTrue(
                "Expected ResilientFailoverBackend to be Generating during prefill",
                resilient.lifecycleState.value is EngineLifecycleState.Generating
            )
            val prefillUnload = router.handleHttpRequest("POST", "/v1/runtime/unload", "{}")
            assertEquals(503, prefillUnload.statusCode)
            releasePrefill.complete(Unit)
            assertTrue(runner.await().isNotEmpty())
            assertTrue(resilient.lifecycleState.value is EngineLifecycleState.Ready)

            // 5. Expect: 100-continue succeeds when authorized and rejects 401 before 100 Continue when unauthorized
            Socket("127.0.0.1", running.port).use { sock ->
                sock.soTimeout = 3000
                val unauthBody = """{"messages":[{"role":"user","content":"ping"}]}"""
                val out = sock.getOutputStream()
                out.write(
                    ("POST /v1/chat/completions HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${running.port}\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${unauthBody.length}\r\n" +
                        "Expect: 100-continue\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                out.flush()
                val firstLine = sock.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue("Unauthorized request should get 401 directly, got: $firstLine", firstLine.contains("401"))
            }

            Socket("127.0.0.1", running.port).use { sock ->
                sock.soTimeout = 3000
                val authBody = """{"messages":[{"role":"user","content":"ping"}]}"""
                val out = sock.getOutputStream()
                out.write(
                    ("POST /v1/chat/completions HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${running.port}\r\n" +
                        "Authorization: Bearer qc_audit_secret_token\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${authBody.length}\r\n" +
                        "Expect: 100-continue\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                out.flush()
                val reader = sock.getInputStream().bufferedReader()
                val contLine = reader.readLine().orEmpty()
                assertTrue("Expected HTTP/1.1 100 Continue, got: $contLine", contLine.contains("100 Continue"))
                reader.readLine() // blank line after 100 Continue
                out.write(authBody.toByteArray())
                out.flush()
                val finalStatus = reader.readLine().orEmpty()
                assertTrue("Expected HTTP/1.1 200 OK after body, got: $finalStatus", finalStatus.contains("200"))
            }
        } finally {
            server.stop()
        }
    }
}
