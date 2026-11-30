package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.HuggingFaceModelRepository
import com.example.data.InferenceSettings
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
import com.quantchat.server.LanNetworkPreflight
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalOpenAiRouter
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerHostMode
import com.quantchat.server.LocalServerState
import com.quantchat.server.LocalServerTokenGenerator
import com.quantchat.server.RequestAuthOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4_2SecurityAndWatchdogTest {

    private class MinimalReadyBackend : InferenceBackend {
        override val versionInfo = EngineVersionInfo(
            backendId = "llamacpp-cpu",
            engineName = "llama.cpp",
            engineVersion = "0.4.2",
            abi = "arm64-v8a"
        )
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
        private val readyModel = ModelConfig(
            modelId = ModelId("qwen-security-test"),
            displayName = "Qwen-Security-Test",
            filePath = "/tmp/qwen.gguf",
            fileUri = "file:///tmp/qwen.gguf",
            contextSize = 2048,
            threads = 4,
            modelRole = ModelCapabilityRole.GENERATIVE_CHAT
        )
        override val lifecycleState: StateFlow<EngineLifecycleState> = MutableStateFlow(
            EngineLifecycleState.Ready(
                modelId = readyModel.modelId,
                contextId = 1,
                config = readyModel,
                modelDetails = EngineModelDetails(modelRole = ModelCapabilityRole.GENERATIVE_CHAT)
            )
        )

        override suspend fun initialize(config: EngineConfig) = Unit
        override suspend fun validateModelFile(fileUri: String) = true
        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready =
            lifecycleState.value as EngineLifecycleState.Ready
        override suspend fun unload() = Unit
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            emit(GenerationEvent.Completed("ok", 10L, 1, 100f, false))
        }
        override suspend fun cancel() = Unit
        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int) =
            SessionSaveResult(sessionId, path, 0)
        override suspend fun loadSession(sessionId: SessionId, path: String) = 0
        override suspend fun formatChat(turns: List<ChatTurn>, template: String): String? = null
        override suspend fun tokenize(text: String) = intArrayOf(1)
        override suspend fun detokenize(tokens: IntArray) = "a"
        override suspend fun embed(text: String) = floatArrayOf()
        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int) =
            BenchmarkResult(0f, 0f, prefillTokens, decodeTokens, 10L, false, "test", BenchmarkMeasurementMode.SEGMENTED_INFERENCE)
    }

    @Test
    fun lanOptIn_rejectsMissingTokenAndOfflinePreflight_beforeBindingSocket() = runBlocking {
        val server = LocalHttpServer(LocalOpenAiRouter(MinimalReadyBackend()))

        val invalidPort = server.startAndAwait(LocalServerConfig(port = 80))
        assertTrue(invalidPort is LocalServerState.Error)

        val missingToken = server.startAndAwait(
            config = LocalServerConfig(
                hostMode = LocalServerHostMode.LAN_OPT_IN,
                port = 0,
                bearerToken = ""
            )
        )
        assertTrue(missingToken is LocalServerState.Error)
        assertTrue((missingToken as LocalServerState.Error).message.contains("Bearer", ignoreCase = true))

        val offlineLan = server.startAndAwait(
            config = LocalServerConfig(
                hostMode = LocalServerHostMode.LAN_OPT_IN,
                port = 0,
                bearerToken = "qc_valid_secret_token_123456"
            ),
            lanPreflightProvider = {
                LanNetworkPreflight(
                    lanAvailable = false,
                    lanIpAddress = null,
                    reason = "LAN access requires Wi-Fi or Ethernet."
                )
            }
        )
        assertTrue(offlineLan is LocalServerState.Error)
        assertTrue((offlineLan as LocalServerState.Error).message.contains("Wi-Fi", ignoreCase = true))
    }

    @Test
    fun bearerAuth_enforcesConstantTimeToken_recordsSanitizedLogs_andSupportsLiveRotation() = runBlocking {
        val router = LocalOpenAiRouter(MinimalReadyBackend())
        val server = LocalHttpServer(router)
        val initialToken = LocalServerTokenGenerator.generateToken()
        assertTrue(initialToken.startsWith("qc_"))
        assertTrue(initialToken.length >= 30)

        val running = server.startAndAwait(
            config = LocalServerConfig(
                hostMode = LocalServerHostMode.LAN_OPT_IN,
                port = 0,
                bearerToken = initialToken,
                idleTimeoutMinutes = 0
            ),
            lanPreflightProvider = {
                LanNetworkPreflight(lanAvailable = true, lanIpAddress = "192.168.1.77")
            }
        ) as LocalServerState.Running

        try {
            assertEquals("0.0.0.0", running.host)
            assertEquals("http://192.168.1.77:${running.port}/v1", running.baseUrl)
            assertTrue(running.lanAccessEnabled)
            assertTrue(running.authRequired)

            val localUrl = "http://127.0.0.1:${running.port}"

            // 1. Missing Authorization -> 401 + WWW-Authenticate
            val missingResp = httpGet("$localUrl/health?token=should_strip", authHeader = null)
            assertEquals(401, missingResp.status)
            assertTrue(missingResp.wwwAuth?.contains("Bearer") == true)
            assertEquals("invalid_api_key", JSONObject(missingResp.body).getJSONObject("error").getString("code"))

            // 2. Wrong Bearer token -> 401
            val wrongResp = httpGet("$localUrl/v1/models", authHeader = "Bearer qc_wrong_token")
            assertEquals(401, wrongResp.status)
            assertEquals("invalid_api_key", JSONObject(wrongResp.body).getJSONObject("error").getString("code"))

            // 3. Correct Bearer token -> 200
            val okResp = httpGet("$localUrl/v1/models", authHeader = "Bearer $initialToken")
            assertEquals(200, okResp.status)
            assertEquals("Qwen-Security-Test", JSONObject(okResp.body).getJSONArray("data").getJSONObject(0).getString("id"))

            // 4. Live token rotation invalidates old token immediately and accepts new token
            val rotatedToken = LocalServerTokenGenerator.generateToken()
            assertNotEquals(initialToken, rotatedToken)
            server.updateLiveTokenIfSameBinding(
                LocalServerConfig(
                    hostMode = LocalServerHostMode.LAN_OPT_IN,
                    port = running.port,
                    bearerToken = rotatedToken,
                    idleTimeoutMinutes = 0
                )
            )
            assertEquals(401, httpGet("$localUrl/health", authHeader = "Bearer $initialToken").status)
            assertEquals(200, httpGet("$localUrl/health", authHeader = "Bearer $rotatedToken").status)

            // 5. Verify sanitized access logs (newest first, strips query string, zero token leaks)
            val logs = server.accessLogs.value
            assertEquals(5, logs.size)
            assertEquals(RequestAuthOutcome.ALLOWED_TOKEN, logs[0].authOutcome)
            assertEquals(200, logs[0].statusCode)
            assertEquals("/health", logs[0].path)
            assertEquals(RequestAuthOutcome.REJECTED_MISSING_TOKEN, logs[4].authOutcome)
            assertEquals("/health", logs[4].path)
            val serializedLogs = logs.joinToString("\n")
            assertFalse(serializedLogs.contains(initialToken))
            assertFalse(serializedLogs.contains(rotatedToken))
            assertFalse(serializedLogs.contains("should_strip"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun idleWatchdog_autoStopsAfterTimeout_andInvokesCallback() = runBlocking {
        val server = LocalHttpServer(LocalOpenAiRouter(MinimalReadyBackend()))
        val fakeClock = AtomicLong(1_000_000L)
        var autoStopReason: String? = null

        val running = server.startAndAwait(
            config = LocalServerConfig(
                hostMode = LocalServerHostMode.LOOPBACK_ONLY,
                port = 0,
                requireTokenOnLoopback = false,
                idleTimeoutMinutes = 5
            ),
            watchdogCheckIntervalMs = 20L,
            clockMs = { fakeClock.get() },
            onAutoStopped = { reason -> autoStopReason = reason }
        ) as LocalServerState.Running

        assertEquals(5, running.idleTimeoutMinutes)
        assertEquals(200, httpGet("http://127.0.0.1:${running.port}/health", null).status)

        // Advance clock by 4m59s -> still alive
        fakeClock.addAndGet(4L * 60_000L + 59_000L)
        delay(60L)
        assertTrue(server.state.value is LocalServerState.Running)

        // Cross 5m threshold -> watchdog shuts down socket cleanly
        fakeClock.addAndGet(2_000L)
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline && server.state.value !is LocalServerState.Stopped) {
            delay(20L)
        }
        assertTrue(server.state.value is LocalServerState.Stopped)
        assertTrue(autoStopReason?.contains("5m") == true)
    }

    @Test
    fun datastore_persistsLocalServerConfigFields() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = HuggingFaceModelRepository(context)
        val token = LocalServerTokenGenerator.generateToken()
        val custom = InferenceSettings(
            localServerPort = 9091,
            localServerLanEnabled = true,
            localServerRequireTokenOnLoopback = true,
            localServerBearerToken = token,
            localServerIdleTimeoutMinutes = 30
        )
        repo.saveInferenceSettings(custom)
        val restored = repo.inferenceSettingsFlow.first()
        assertEquals(9091, restored.localServerPort)
        assertTrue(restored.localServerLanEnabled)
        assertTrue(restored.localServerRequireTokenOnLoopback)
        assertEquals(token, restored.localServerBearerToken)
        assertEquals(30, restored.localServerIdleTimeoutMinutes)
    }

    private data class RawResponse(
        val status: Int,
        val body: String,
        val wwwAuth: String?
    )

    private fun httpGet(url: String, authHeader: String?): RawResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2000
            readTimeout = 2000
            if (authHeader != null) {
                setRequestProperty("Authorization", authHeader)
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            RawResponse(code, text, conn.getHeaderField("WWW-Authenticate"))
        } finally {
            conn.disconnect()
        }
    }
}
