package com.example.p8c2

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.EngineConfig
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.GenerationRequest
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.vulkan.VulkanNativeBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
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

/**
 * TASK 2: Real JNI & Native Engine Smoke Tests.
 * Exercises actual native libraries, JNI symbols, capability detection, GGUF verification,
 * context creation, real token generation, cancellation, context release, and model unload.
 */
@RunWith(AndroidJUnit4::class)
class NativeJniAndEngineSmokeTest {

    private lateinit var context: Context
    private lateinit var harness: DeviceRuntimeHarness

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        harness = DeviceRuntimeHarness(context, "task2_jni")
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun nativeLibraryJniSymbolsRuntimeInitAndCpuCapabilitiesWorkWithoutMocks() = runBlocking {
        // 1 & 2. JNI symbol check + real native library validation call
        val cpuBackend = harness.createRealCpuBackend()
        cpuBackend.initialize(EngineConfig())
        assertTrue(cpuBackend.lifecycleState.value is EngineLifecycleState.Initialized)

        // Verify llamacpp-kotlin native JNI responds on invalid file without UnsatisfiedLinkError
        val invalidGguf = harness.createInvalidDummyGgufFile("bad_header.gguf")
        val invalidResult = cpuBackend.validateModelFile("file://${invalidGguf.absolutePath}")
        assertFalse("Corrupt file must fail native GGUF verification", invalidResult)

        // Check declared JNI methods on VulkanNativeBridge (and runtime load status)
        val jniMethods = VulkanNativeBridge::class.java.declaredMethods.map { it.name }.toSet()
        assertTrue(jniMethods.contains("nativeProbeVulkan"))
        assertTrue(jniMethods.contains("nativeLoadModelFd"))
        assertTrue(jniMethods.contains("nativeLaunchCompletion"))
        assertTrue(jniMethods.contains("nativeCancel"))
        assertTrue(jniMethods.contains("nativeUnload"))

        val vkAvailable = VulkanNativeBridge.isLibraryAvailable()
        Log.i(DeviceTestConfig.TAG, "VulkanNativeBridge.isLibraryAvailable=$vkAvailable error=${VulkanNativeBridge.lastLoadError()}")
        if (vkAvailable) {
            val probe = VulkanNativeBridge.probeVulkanCapabilities()
            assertTrue(probe.nativeLibraryLoaded)
        }

        // 3 & 4. Native runtime init + real CPU capability detection
        val hwProfile = harness.hardwareManager.probeHardware(cpuBackend.capabilities)
        assertTrue(hwProfile.cpuClusters.totalCores >= 1)
        assertTrue(hwProfile.supportedAbis.isNotEmpty())
        Log.i(
            DeviceTestConfig.TAG,
            "CPU probed: model=${hwProfile.deviceModel}, abi=${hwProfile.primaryAbi}, cores=${hwProfile.cpuClusters.totalCores}, flags=${hwProfile.cpuFeatures}"
        )

        harness.controller.flushPendingPersistence()
        val initEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.INFERENCE_ENGINE, limit = 50)
        )
        assertTrue(initEvents.any { it.eventType == "cpu_engine_initialized" })
    }

    @Test
    fun realNativeLoadGenerateCancelAndUnloadCycleWithConfiguredGguf() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        val cpuBackend = harness.createRealCpuBackend()
        cpuBackend.initialize(EngineConfig(enableMmap = true))

        // 5. GGUF validation (both negative and positive)
        val corruptFile = harness.createInvalidDummyGgufFile("not_a_model.gguf")
        assertFalse(cpuBackend.validateModelFile("file://${corruptFile.absolutePath}"))
        assertTrue(
            "Valid GGUF model must pass native isGGUF",
            cpuBackend.validateModelFile("file://${modelFile.absolutePath}")
        )

        // 6 & 7. Model loading & Context initialization
        val modelId = ModelId(modelFile.name)
        val nCtx = DeviceTestConfig.contextSize()
        val ready = cpuBackend.loadModel(
            ModelConfig(
                modelId = modelId,
                displayName = modelFile.name,
                filePath = modelFile.absolutePath,
                fileUri = "file://${modelFile.absolutePath}",
                contextSize = nCtx,
                batchSize = 256,
                threads = 4.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceAtLeast(1)),
                gpuLayers = 0,
                useMmap = true
            )
        )
        assertTrue(cpuBackend.lifecycleState.value is EngineLifecycleState.Ready)
        assertTrue(ready.contextId >= 0)
        assertTrue(
            "Active mmap lease must be tracked while model is loaded",
            MmapLifecycleRegistry.hasActiveMappings(modelFile)
        )

        // 8. Real token generation (verify non-empty real tokens, not just JNI status)
        var deltaCount = 0
        var completed: GenerationEvent.Completed? = null
        withTimeout(120_000L) {
            cpuBackend.generate(
                GenerationRequest(
                    modelId = modelId,
                    systemPrompt = "You are concise.",
                    history = emptyList(),
                    userPrompt = "Reply with exactly one short greeting sentence.",
                    modelFamilyHint = "auto",
                    maxTokens = DeviceTestConfig.maxTokens(),
                    temperature = 0.2f
                )
            ).collect { ev ->
                when (ev) {
                    is GenerationEvent.TokenDelta -> deltaCount++
                    is GenerationEvent.Completed -> completed = ev
                }
            }
        }
        assertNotNull("Expected GenerationEvent.Completed from real native inference", completed)
        assertTrue("Expected tokenCount > 0, got ${completed!!.tokenCount}", completed!!.tokenCount > 0)
        assertTrue(
            "Generated text must be real non-placeholder text, got: '${completed!!.finalText}'",
            completed!!.finalText.isNotBlank() && !completed!!.finalText.startsWith("(Empty response")
        )
        Log.i(
            DeviceTestConfig.TAG,
            "Native smoke inference complete: tokens=${completed!!.tokenCount}, deltas=$deltaCount, tps=${completed!!.tokensPerSecond}"
        )

        // 9. Mid-stream inference cancellation + clean state recovery
        val cancelJob = launch {
            try {
                cpuBackend.generate(
                    GenerationRequest(
                        modelId = modelId,
                        systemPrompt = "You are detailed.",
                        history = emptyList(),
                        userPrompt = "Write a detailed ten paragraph essay about computer architecture.",
                        modelFamilyHint = "auto",
                        maxTokens = 64,
                        temperature = 0.7f
                    )
                ).collect()
            } catch (_: CancellationException) {
                // Expected cancellation path
            } catch (_: EngineError.Cancelled) {
                // Expected cancellation path
            }
        }
        delay(250L)
        cpuBackend.cancel()
        cancelJob.cancel()
        cancelJob.join()
        assertTrue(
            "State after cancellation must remain Ready cleanly",
            cpuBackend.lifecycleState.value is EngineLifecycleState.Ready
        )

        // 10 & 11. Context release & model unloading
        cpuBackend.unload()
        assertTrue(cpuBackend.lifecycleState.value is EngineLifecycleState.Initialized)
        assertFalse(
            "Active mmap lease must be released on unload",
            MmapLifecycleRegistry.hasActiveMappings(modelFile)
        )

        harness.controller.flushPendingPersistence()
        val events = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.INFERENCE_ENGINE, limit = 100)
        )
        assertTrue(events.any { it.eventType == "context_created" })
        assertTrue(events.any { it.eventType == "resources_released" })
    }
}
