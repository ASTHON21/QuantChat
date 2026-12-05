package com.example.p8c2

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticMetricId
import com.quantchat.diagnostics.DiagnosticMetricQuery
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.engine.vulkan.VulkanNativeBridge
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
 * TASK 4: Real Vulkan Backend Tests.
 * Uses only real VulkanNativeBridge, real VulkanLlamaBackend, and real hardware probes.
 * Never uses ScriptedBackend or fake GPU responses.
 */
@RunWith(AndroidJUnit4::class)
class RealVulkanBackendDeviceTest {

    private lateinit var context: Context
    private lateinit var harness: DeviceRuntimeHarness

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        harness = DeviceRuntimeHarness(context, "task4_vulkan")
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun vulkanCapabilityProbeReportsHonestDeviceHeapsExtensionsAndAvailability() = runBlocking {
        val orchestrator = harness.createRealOrchestrator()
        orchestrator.initialize()

        val probe = orchestrator.runVulkanSelfTest()
        val bridgeLoaded = VulkanNativeBridge.isLibraryAvailable()

        Log.i(
            DeviceTestConfig.TAG,
            "Vulkan probe: status=${probe.status}, libLoaded=$bridgeLoaded, device=${probe.deviceName}, " +
                "driver=${probe.driverVersionLabel}, api=${probe.vulkanApiVersionLabel}, " +
                "heaps=${probe.memoryHeaps.size}, devLocalMb=${probe.deviceLocalHeapMb}, " +
                "hostVisMb=${probe.hostVisibleHeapMb}, bufTest=${probe.bufferTransferSelfTestPassed}, opTest=${probe.operatorSelfTestPassed}"
        )

        if (bridgeLoaded) {
            assertTrue(probe.nativeLibraryLoaded)
            assertFalse(probe.systemVulkanVersion.isBlank())
            if (probe.status == VulkanProbeStatus.AVAILABLE) {
                assertFalse("Vulkan deviceName must not be blank when AVAILABLE", probe.deviceName.isNullOrBlank())
                assertTrue("Vulkan buffer self-test must pass when AVAILABLE", probe.bufferTransferSelfTestPassed)
                assertTrue("Vulkan operator self-test must pass when AVAILABLE", probe.operatorSelfTestPassed)
                assertTrue("Real vkGetPhysicalDeviceMemoryProperties must return >=1 heap", probe.memoryHeaps.isNotEmpty())
                assertTrue(probe.memoryHeaps.all { it.sizeMb >= 0L })
            } else {
                assertFalse(probe.isUsableForInference)
            }
        } else {
            assertEquals(VulkanProbeStatus.NATIVE_LIBRARY_MISSING, probe.status)
            assertFalse(probe.nativeLibraryLoaded)
            assertFalse(probe.isUsableForInference)
        }

        harness.controller.flushPendingPersistence()
        val gpuEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.GPU_VULKAN_BACKEND, limit = 50)
        )
        assertTrue(gpuEvents.any { it.eventType == "vulkan_probe_completed" })
        assertTrue(gpuEvents.any { it.eventType == "gpu_buffer_allocation_test" })
    }

    @Test
    fun realVulkanGpuModelLoadInferenceAndUnloadWithoutMocks() = runBlocking {
        val probe = VulkanNativeBridge.probeVulkanCapabilities()
        DeviceTestConfig.requireUsableVulkanOrAssume(probe)
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)

        val orchestrator = harness.createRealOrchestrator()
        orchestrator.initialize()
        orchestrator.updateAcceleratorConfig(
            preference = AcceleratorPreference.PREFER_VULKAN,
            autoGpuLayerOffload = true,
            manualGpuLayers = 0
        )

        val modelId = ModelId("vk_${modelFile.name}")
        val nCtx = DeviceTestConfig.contextSize()
        val maxTokens = DeviceTestConfig.maxTokens()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)

        val outcome = orchestrator.loadModel(
            modelId = modelId,
            displayName = modelFile.name,
            diskFile = modelFile,
            contextSize = nCtx,
            threads = threads
        )
        assertTrue(outcome.readyState is EngineLifecycleState.Ready)

        val runtimeStatus = orchestrator.snapshot.value.backendRuntimeStatus
        assertEquals(
            "Expected real Vulkan GPU backend active after load",
            AcceleratorBackendType.VULKAN_GPU,
            runtimeStatus.activeBackend
        )
        assertTrue(
            "Expected appliedGpuLayers > 0 for Vulkan offload, got ${runtimeStatus.appliedGpuLayers}",
            runtimeStatus.appliedGpuLayers > 0
        )
        assertFalse(runtimeStatus.fallbackOccurred)

        var completed: GenerationEvent.Completed? = null
        var deltaChunks = 0
        withTimeout(120_000L) {
            orchestrator.streamChat(
                threadId = "p8c2_vulkan_thread",
                modelId = modelId,
                systemPrompt = "Answer concisely in plain text.",
                history = emptyList(),
                userPrompt = "Say hello from Vulkan GPU in five words or fewer.",
                modelFamilyHint = "auto",
                contextSize = nCtx,
                maxTokens = maxTokens,
                temperature = 0.2f
            ).collect { ev ->
                when (ev) {
                    is GenerationEvent.TokenDelta -> deltaChunks++
                    is GenerationEvent.Completed -> completed = ev
                }
            }
        }

        val done = completed
        assertNotNull("Expected GenerationEvent.Completed from real Vulkan GPU inference", done)
        assertTrue("Expected tokenCount > 0 from real Vulkan GPU inference", done!!.tokenCount > 0)
        assertTrue(
            "Expected real non-placeholder Vulkan output, got: '${done.finalText}'",
            done.finalText.isNotBlank() && !done.finalText.startsWith("(Empty response")
        )
        Log.i(
            DeviceTestConfig.TAG,
            "Real Vulkan inference succeeded: device=${probe.deviceName}, layers=${runtimeStatus.appliedGpuLayers}/${runtimeStatus.totalModelLayers}, " +
                "tokens=${done.tokenCount}, deltas=$deltaChunks, tps=${done.tokensPerSecond}"
        )

        orchestrator.unloadModel()
        assertTrue(orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Initialized)
        assertFalse(MmapLifecycleRegistry.hasActiveMappings(modelFile))

        harness.controller.flushPendingPersistence()
        val gpuEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.GPU_VULKAN_BACKEND, limit = 100)
        )
        assertTrue(gpuEvents.any { it.eventType == "gpu_offload_configured" })
        assertTrue(gpuEvents.any { it.eventType == "gpu_context_created" })
        assertTrue(gpuEvents.any { it.eventType == "gpu_resources_released" })

        val infEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.INFERENCE_ENGINE, limit = 100)
        )
        assertTrue(
            infEvents.any {
                it.eventType == "inference_completed" && it.diagnosticDetails["actual_backend"] == "VULKAN_GPU"
            }
        )

        val gpuMetrics = harness.storage.queryMetrics(
            DiagnosticMetricQuery(metricName = DiagnosticMetricId.GPU_BACKEND_STATUS.metricName, limit = 50)
        )
        assertTrue(gpuMetrics.any { it.value == 1.0 })
    }
}
