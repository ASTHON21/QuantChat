package com.example.p8c2

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.quantchat.diagnostics.DiagnosticController
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticOperationContext
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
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
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.engine.core.SessionId
import com.quantchat.engine.core.SessionSaveResult
import com.quantchat.engine.core.VulkanMemoryHeapInfo
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.core.VulkanProbeStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * TASK 5: Real GPU-to-CPU Fallback Verification Tests.
 *
 * Uses controlled failure injection strictly at the test GPU backend adapter boundary
 * ([FaultInjectingGpuBackendAdapter]) while executing actual CPU inference via real [LlamaCppBackend].
 * Kept isolated from [RealVulkanBackendDeviceTest].
 */
@RunWith(AndroidJUnit4::class)
class GpuToCpuFallbackDeviceTest {

    private enum class FaultStage {
        NONE,
        FAIL_INIT,
        FAIL_MEMORY_ALLOC,
        FAIL_MODEL_LOAD,
        FAIL_INFERENCE_PRE_TOKEN
    }

    /**
     * Test-only fault injection wrapper around the real Vulkan backend boundary.
     * Exposes `setDiagnosticController` and `setActiveOperationContext` so
     * [com.quantchat.engine.core.ResilientFailoverBackend] binds diagnostics via reflection.
     */
    private class FaultInjectingGpuBackendAdapter(
        private val delegate: InferenceBackend,
        private val stage: FaultStage
    ) : InferenceBackend {

        private val _lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Uninitialized)
        override val lifecycleState: StateFlow<EngineLifecycleState> = _lifecycleState.asStateFlow()

        override val versionInfo: EngineVersionInfo = EngineVersionInfo(
            backendId = "fault-injected-vulkan-adapter",
            engineName = "llama.cpp (fault-injected vulkan boundary)",
            engineVersion = "test-fault-${stage.name.lowercase()}",
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        )

        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportedBackends = setOf(AcceleratorBackendType.VULKAN_GPU, AcceleratorBackendType.CPU),
            supportsStreaming = true,
            supportsKvSession = true,
            supportsTokenize = true,
            supportsEmbedding = false,
            supportsNativeBenchmark = false,
            supportsGpuOffload = true,
            supportsNpuOffload = false
        )

        override val runtimeCapabilities: RuntimeCapabilities
            get() {
                val ready = _lifecycleState.value as? EngineLifecycleState.Ready
                return if (ready == null) {
                    RuntimeCapabilities.UNLOADED_DEFAULT.copy(gpuOffload = true)
                } else {
                    RuntimeCapabilities(
                        chat = true,
                        streaming = true,
                        sessionPersistence = true,
                        tokenization = true,
                        embeddings = false,
                        benchmarking = true,
                        localHttpServer = false,
                        gpuOffload = true,
                        npuOffload = false
                    )
                }
            }

        @Volatile
        var unloadCalls: Int = 0
            private set

        @Volatile
        var loadCalls: Int = 0
            private set

        @Volatile
        var generateCalls: Int = 0
            private set

        @Suppress("unused")
        fun setDiagnosticController(ctrl: DiagnosticController?) {
            runCatching {
                delegate.javaClass.getMethod("setDiagnosticController", DiagnosticController::class.java)
                    .invoke(delegate, ctrl)
            }
        }

        @Suppress("unused")
        fun setActiveOperationContext(opCtx: DiagnosticOperationContext?) {
            runCatching {
                delegate.javaClass.getMethod("setActiveOperationContext", DiagnosticOperationContext::class.java)
                    .invoke(delegate, opCtx)
            }
        }

        override suspend fun initialize(config: EngineConfig) {
            if (stage == FaultStage.FAIL_INIT) {
                val err = EngineError.BackendInitFailed("Injected Vulkan backend initialization failure")
                _lifecycleState.value = EngineLifecycleState.Faulted(null, err)
                throw err
            }
            _lifecycleState.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun validateModelFile(fileUri: String): Boolean =
            delegate.validateModelFile(fileUri)

        override suspend fun loadModel(model: ModelConfig): EngineLifecycleState.Ready {
            loadCalls++
            when (stage) {
                FaultStage.FAIL_MEMORY_ALLOC -> {
                    val err = EngineError.InsufficientMemory(
                        requiredMb = 4096L,
                        availableMb = 256L,
                        reason = "Injected GPU vkAllocateMemory allocation failure"
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }
                FaultStage.FAIL_MODEL_LOAD -> {
                    val err = EngineError.GpuBackendError(
                        reason = "Injected ggml-vulkan GGUF model tensor mapping failure",
                        fallbackEligible = true
                    )
                    _lifecycleState.value = EngineLifecycleState.Faulted(model.modelId, err)
                    throw err
                }
                FaultStage.FAIL_INFERENCE_PRE_TOKEN -> {
                    val ready = EngineLifecycleState.Ready(
                        modelId = model.modelId,
                        contextId = 9001,
                        config = model,
                        modelDetails = EngineModelDetails(
                            description = model.displayName,
                            contextLength = model.contextSize,
                            gpuActive = true,
                            modelRole = ModelCapabilityRole.GENERATIVE_CHAT
                        )
                    )
                    _lifecycleState.value = ready
                    return ready
                }
                else -> {
                    return delegate.loadModel(model).also {
                        _lifecycleState.value = it
                    }
                }
            }
        }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            generateCalls++
            if (stage == FaultStage.FAIL_INFERENCE_PRE_TOKEN) {
                throw EngineError.GpuBackendError(
                    reason = "Injected GPU VK_ERROR_DEVICE_LOST before first token",
                    fallbackEligible = true
                )
            }
            delegate.generate(request).collect { emit(it) }
        }

        override suspend fun cancel() {
            runCatching { delegate.cancel() }
        }

        override suspend fun unload() {
            unloadCalls++
            runCatching { delegate.unload() }
            _lifecycleState.value = EngineLifecycleState.Initialized(versionInfo, capabilities)
        }

        override suspend fun benchmark(prefillTokens: Int, decodeTokens: Int): BenchmarkResult =
            throw EngineError.GpuBackendError("Injected GPU benchmark failure", fallbackEligible = true)

        override suspend fun tokenize(text: String): IntArray {
            if (stage == FaultStage.FAIL_INFERENCE_PRE_TOKEN) {
                val approxCount = (text.length / 4).coerceAtLeast(1)
                return IntArray(approxCount) { idx -> idx + 1 }
            }
            return delegate.tokenize(text)
        }

        override suspend fun detokenize(tokens: IntArray): String =
            if (stage == FaultStage.FAIL_INFERENCE_PRE_TOKEN) "stub" else delegate.detokenize(tokens)

        override suspend fun embed(text: String): FloatArray = delegate.embed(text)

        override suspend fun saveSession(sessionId: SessionId, path: String, maxTokens: Int): SessionSaveResult =
            SessionSaveResult(sessionId = sessionId, path = path, tokensSaved = 0)

        override suspend fun loadSession(sessionId: SessionId, path: String): Int = -1

        override suspend fun formatChat(turns: List<ChatTurn>, template: String): String? = null
    }

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        MmapLifecycleRegistry.resetForTests()
    }

    private fun controlledUsableVulkanProbe(): VulkanProbeResult = VulkanProbeResult(
        status = VulkanProbeStatus.AVAILABLE,
        nativeLibraryLoaded = true,
        systemVulkanSupported = true,
        systemVulkanVersion = "1.3.0",
        deviceName = "Injected-Test-GPU-Boundary",
        vendorLabel = "TestBoundary",
        driverVersionLabel = "test-driver",
        vulkanApiVersionLabel = "1.3.0",
        supports16BitStorage = true,
        supportsFp16Compute = true,
        deviceLocalHeapMb = 4096L,
        hostVisibleHeapMb = 4096L,
        recommendedMaxOffloadMb = 3072L,
        bufferTransferSelfTestPassed = true,
        operatorSelfTestPassed = true,
        selfTestSummary = "Controlled fault-injection boundary",
        memoryHeaps = listOf(VulkanMemoryHeapInfo(0, 4096L, isDeviceLocal = true))
    )

    @Test
    fun vulkanInitFailureRecordsDiagnosticsCleanlyEvenWithoutModel() = runBlocking {
        val harness = DeviceRuntimeHarness(context, "task5_init_nomodel")
        try {
            val gpuAdapter = FaultInjectingGpuBackendAdapter(
                delegate = harness.createRealVulkanBackend(),
                stage = FaultStage.FAIL_INIT
            )
            val orchestrator = harness.createRealOrchestrator(
                vulkanBackend = gpuAdapter,
                vulkanProbeProvider = ::controlledUsableVulkanProbe
            )
            orchestrator.initialize()

            val status = orchestrator.snapshot.value.backendRuntimeStatus
            assertEquals(AcceleratorBackendType.CPU, status.activeBackend)
            assertTrue(status.fallbackOccurred)
            assertTrue(status.fallbackReason?.contains("initialization failed", ignoreCase = true) == true)

            harness.controller.flushPendingPersistence()
            val gpuEvents = harness.storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.GPU_VULKAN_BACKEND, limit = 50)
            )
            assertTrue(gpuEvents.any { it.eventType == "gpu_backend_init_failed" })
        } finally {
            harness.close()
        }
    }

    @Test
    fun vulkanInitializationFailureFallsBackAndRunsRealCpuInference() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        verifyFallbackAndRealCpuExecution(
            testTag = "task5_fail_init",
            stage = FaultStage.FAIL_INIT,
            modelFile = modelFile,
            expectedReasonSubstring = "initialization failed",
            expectGpuLoadAttempt = false
        )
    }

    @Test
    fun gpuMemoryAllocationFailureFallsBackAndRunsRealCpuInference() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        verifyFallbackAndRealCpuExecution(
            testTag = "task5_fail_oom",
            stage = FaultStage.FAIL_MEMORY_ALLOC,
            modelFile = modelFile,
            expectedReasonSubstring = "allocation failure",
            expectGpuLoadAttempt = true
        )
    }

    @Test
    fun gpuModelLoadFailureFallsBackAndRunsRealCpuInference() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        verifyFallbackAndRealCpuExecution(
            testTag = "task5_fail_load",
            stage = FaultStage.FAIL_MODEL_LOAD,
            modelFile = modelFile,
            expectedReasonSubstring = "tensor mapping failure",
            expectGpuLoadAttempt = true
        )
    }

    @Test
    fun gpuInferenceFailureFallsBackAndExecutesActualCpuTokens() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        verifyFallbackAndRealCpuExecution(
            testTag = "task5_fail_inf",
            stage = FaultStage.FAIL_INFERENCE_PRE_TOKEN,
            modelFile = modelFile,
            expectedReasonSubstring = "VK_ERROR_DEVICE_LOST",
            expectGpuLoadAttempt = true,
            expectGpuGenerateAttempt = true
        )
    }

    private suspend fun verifyFallbackAndRealCpuExecution(
        testTag: String,
        stage: FaultStage,
        modelFile: File,
        expectedReasonSubstring: String,
        expectGpuLoadAttempt: Boolean,
        expectGpuGenerateAttempt: Boolean = false
    ) {
        val harness = DeviceRuntimeHarness(context, testTag)
        try {
            val gpuAdapter = FaultInjectingGpuBackendAdapter(
                delegate = harness.createRealVulkanBackend(),
                stage = stage
            )
            val orchestrator = harness.createRealOrchestrator(
                vulkanBackend = gpuAdapter,
                vulkanProbeProvider = ::controlledUsableVulkanProbe
            )
            orchestrator.initialize()
            orchestrator.updateAcceleratorConfig(
                preference = AcceleratorPreference.PREFER_VULKAN,
                autoGpuLayerOffload = false,
                manualGpuLayers = 8
            )

            val modelId = ModelId("fb_${stage.name}_${modelFile.name}")
            val nCtx = DeviceTestConfig.contextSize()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)

            val outcome = orchestrator.loadModel(
                modelId = modelId,
                displayName = modelFile.name,
                diskFile = modelFile,
                contextSize = nCtx,
                threads = threads
            )
            assertTrue(outcome.readyState is EngineLifecycleState.Ready)
            if (expectGpuLoadAttempt) {
                assertTrue("Expected injected GPU load attempt", gpuAdapter.loadCalls >= 1)
            } else {
                assertEquals(0, gpuAdapter.loadCalls)
            }

            var completed: GenerationEvent.Completed? = null
            withTimeout(120_000L) {
                orchestrator.streamChat(
                    threadId = "p8c2_fallback_${stage.name}",
                    modelId = modelId,
                    systemPrompt = "Answer in one short sentence.",
                    history = emptyList(),
                    userPrompt = "Confirm CPU fallback response with two words.",
                    modelFamilyHint = "auto",
                    contextSize = nCtx,
                    maxTokens = DeviceTestConfig.maxTokens(),
                    temperature = 0.2f
                ).collect { ev ->
                    if (ev is GenerationEvent.Completed) completed = ev
                }
            }

            val done = completed
            assertNotNull("Real CPU fallback must complete generation", done)
            assertTrue("Expected real CPU fallback tokenCount > 0", done!!.tokenCount > 0)
            assertTrue(
                "Expected non-empty real CPU fallback output, got: '${done.finalText}'",
                done.finalText.isNotBlank() && !done.finalText.startsWith("(Empty response")
            )

            if (expectGpuGenerateAttempt) {
                assertTrue("Expected GPU generate attempt prior to fallback", gpuAdapter.generateCalls >= 1)
            }

            val finalStatus = orchestrator.snapshot.value.backendRuntimeStatus
            assertEquals(AcceleratorBackendType.CPU, finalStatus.activeBackend)
            assertEquals(0, finalStatus.appliedGpuLayers)
            assertTrue("Fallback flag must be recorded", finalStatus.fallbackOccurred)
            assertTrue(
                "Fallback reason '${finalStatus.fallbackReason}' did not contain '$expectedReasonSubstring'",
                finalStatus.fallbackReason?.contains(expectedReasonSubstring, ignoreCase = true) == true
            )
            assertTrue("GPU adapter unload() must be called on fallback", gpuAdapter.unloadCalls >= 1)

            orchestrator.unloadModel()
            assertFalse(MmapLifecycleRegistry.hasActiveMappings(modelFile))

            harness.controller.flushPendingPersistence()
            val gpuEvents = harness.storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.GPU_VULKAN_BACKEND, limit = 100)
            )
            assertTrue(
                "Expected cpu_fallback_triggered diagnostic event for stage=$stage",
                gpuEvents.any { it.eventType == "cpu_fallback_triggered" }
            )

            val infEvents = harness.storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.INFERENCE_ENGINE, limit = 100)
            )
            assertTrue(
                "Expected real inference_completed event on CPU backend after fallback",
                infEvents.any {
                    it.eventType == "inference_completed" && it.diagnosticDetails["actual_backend"] == "CPU"
                }
            )
            Log.i(
                DeviceTestConfig.TAG,
                "Fallback stage=${stage.name} verified -> active=CPU, tokens=${done.tokenCount}, reason=${finalStatus.fallbackReason}"
            )
        } finally {
            harness.close()
        }
    }
}
