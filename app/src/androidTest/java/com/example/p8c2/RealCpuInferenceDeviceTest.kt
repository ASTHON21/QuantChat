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
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelId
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
 * TASK 3: Real CPU Inference Tests.
 * Tests actual CPU backend selection via RuntimeOrchestrator, prompt processing,
 * real token generation, cancellation, resource release, repeated requests,
 * repeated load/unload cycles, and SQLite duration + memory recording.
 */
@RunWith(AndroidJUnit4::class)
class RealCpuInferenceDeviceTest {

    private lateinit var context: Context
    private lateinit var harness: DeviceRuntimeHarness

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        harness = DeviceRuntimeHarness(context, "task3_cpu")
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun cpuOnlyConfigurationInitializesCleanlyWithRealHardwareDiagnostics() = runBlocking {
        val orchestrator = harness.createRealOrchestrator(vulkanBackend = null)
        orchestrator.initialize()
        orchestrator.updateAcceleratorConfig(
            preference = AcceleratorPreference.CPU_ONLY,
            autoGpuLayerOffload = false,
            manualGpuLayers = 0
        )

        val snap = orchestrator.snapshot.value
        assertEquals(AcceleratorBackendType.CPU, snap.backendRuntimeStatus.activeBackend)
        assertEquals(AcceleratorPreference.CPU_ONLY, snap.acceleratorPreference)
        assertTrue(snap.lifecycleState is EngineLifecycleState.Initialized)
        assertNotNull(snap.hardwareProfile)
        assertTrue((snap.hardwareProfile?.cpuClusters?.totalCores ?: 0) >= 1)

        harness.controller.flushPendingPersistence()
        val cpuEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.CPU_MANAGER, limit = 50)
        )
        assertTrue(cpuEvents.any { it.eventType == "cpu_topology_probed" })
    }

    @Test
    fun realCpuEndToEndInferenceMultipleRequestsCancellationAndRepeatedLoadUnloadCycles() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        val orchestrator = harness.createRealOrchestrator()
        orchestrator.initialize()
        orchestrator.updateAcceleratorConfig(
            preference = AcceleratorPreference.CPU_ONLY,
            autoGpuLayerOffload = false,
            manualGpuLayers = 0
        )

        val modelId = ModelId(modelFile.name)
        val nCtx = DeviceTestConfig.contextSize()
        val maxTokens = DeviceTestConfig.maxTokens()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)

        // 1. Load model via RuntimeOrchestrator and verify CPU selection + prompt processing
        val outcome = orchestrator.loadModel(
            modelId = modelId,
            displayName = modelFile.name,
            diskFile = modelFile,
            contextSize = nCtx,
            threads = threads
        )
        assertTrue(outcome.readyState is EngineLifecycleState.Ready)
        assertEquals(
            AcceleratorBackendType.CPU,
            orchestrator.snapshot.value.backendRuntimeStatus.activeBackend
        )
        assertEquals(0, orchestrator.snapshot.value.backendRuntimeStatus.appliedGpuLayers)
        assertTrue(MmapLifecycleRegistry.hasActiveMappings(modelFile))

        // Tokenizer & prompt processing check against live native CPU model
        val roundTrip = orchestrator.runTokenizeRoundTrip("Hello CPU runtime diagnostics.")
        assertTrue("Expected tokenCount > 0 from native tokenizer", roundTrip.tokenCount > 0)
        assertTrue(roundTrip.decodedText.isNotBlank())

        // 2. Execute 3 sequential inference requests and verify real non-empty token output
        val prompts = listOf(
            "Reply with two words: hello world.",
            "What is 2 + 2? Answer concisely.",
            "Name one color."
        )
        val history = mutableListOf<ChatTurn>()
        for ((idx, prompt) in prompts.withIndex()) {
            var completed: GenerationEvent.Completed? = null
            var deltaChunks = 0
            withTimeout(120_000L) {
                orchestrator.streamChat(
                    threadId = "p8c2_cpu_thread",
                    modelId = modelId,
                    systemPrompt = "Answer very briefly in plain text.",
                    history = history.toList(),
                    userPrompt = prompt,
                    modelFamilyHint = "auto",
                    contextSize = nCtx,
                    maxTokens = maxTokens,
                    temperature = 0.2f
                ).collect { event ->
                    when (event) {
                        is GenerationEvent.TokenDelta -> deltaChunks++
                        is GenerationEvent.Completed -> completed = event
                    }
                }
            }
            val done = completed
            assertNotNull("Turn $idx did not emit GenerationEvent.Completed", done)
            assertTrue("Turn $idx expected tokenCount > 0", done!!.tokenCount > 0)
            assertTrue(
                "Turn $idx produced blank or placeholder output: '${done.finalText}'",
                done.finalText.isNotBlank() && !done.finalText.startsWith("(Empty response")
            )
            history += ChatTurn("user", prompt)
            history += ChatTurn("assistant", done.finalText)
            Log.i(
                DeviceTestConfig.TAG,
                "CPU Turn $idx: tokens=${done.tokenCount}, deltas=$deltaChunks, elapsed=${done.elapsedMs}ms, tps=${done.tokensPerSecond}"
            )
        }

        // 3. Real mid-stream cancellation test
        val cancelJob = launch {
            try {
                orchestrator.streamChat(
                    threadId = "p8c2_cpu_cancel",
                    modelId = modelId,
                    systemPrompt = "Write long detailed prose.",
                    history = emptyList(),
                    userPrompt = "Write a long 15-paragraph explanation of operating systems.",
                    modelFamilyHint = "auto",
                    contextSize = nCtx,
                    maxTokens = 96,
                    temperature = 0.6f
                ).collect()
            } catch (_: CancellationException) {
                // Expected on cancel
            } catch (_: EngineError.Cancelled) {
                // Expected on cancel
            }
        }
        delay(250L)
        orchestrator.stopGeneration()
        cancelJob.cancel()
        cancelJob.join()
        assertTrue(
            "After cancellation orchestrator must recover cleanly to Ready",
            orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Ready
        )

        // Unload cleanly
        orchestrator.unloadModel()
        assertTrue(orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Initialized)
        assertFalse(MmapLifecycleRegistry.hasActiveMappings(modelFile))

        // 4. Repeated load -> inference -> unload cycles (3 cycles total)
        repeat(3) { cycle ->
            orchestrator.loadModel(
                modelId = modelId,
                displayName = modelFile.name,
                diskFile = modelFile,
                contextSize = nCtx,
                threads = threads
            )
            assertTrue("Cycle $cycle should map file", MmapLifecycleRegistry.hasActiveMappings(modelFile))

            var cycleDone: GenerationEvent.Completed? = null
            withTimeout(120_000L) {
                orchestrator.streamChat(
                    threadId = "p8c2_cpu_cycle_$cycle",
                    modelId = modelId,
                    systemPrompt = "Answer in 3 words.",
                    history = emptyList(),
                    userPrompt = "Say ready cycle $cycle.",
                    modelFamilyHint = "auto",
                    contextSize = nCtx,
                    maxTokens = 16,
                    temperature = 0.2f
                ).collect { ev ->
                    if (ev is GenerationEvent.Completed) cycleDone = ev
                }
            }
            assertNotNull(cycleDone)
            assertTrue(cycleDone!!.tokenCount > 0)

            orchestrator.unloadModel()
            assertFalse(
                "Cycle $cycle must release mmap lease on unload",
                MmapLifecycleRegistry.hasActiveMappings(modelFile)
            )
        }

        // 5. Verify actual duration & memory metrics/events recorded in SQLite
        harness.controller.flushPendingPersistence()
        val engineEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.INFERENCE_ENGINE, limit = 200)
        )
        assertTrue(engineEvents.any { it.eventType == "model_load_completed" && (it.durationMs ?: -1L) >= 0L })
        assertTrue(engineEvents.any { it.eventType == "prompt_processed" })
        assertTrue(
            engineEvents.any {
                it.eventType == "inference_completed" && it.diagnosticDetails["actual_backend"] == "CPU"
            }
        )
        assertTrue(engineEvents.any { it.eventType == "model_unload_completed" })

        val memEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.MEMORY_MANAGER, limit = 200)
        )
        assertTrue(memEvents.any { it.eventType == "memory_snapshot_before" })
        assertTrue(memEvents.any { it.eventType == "memory_snapshot_after" })

        val loadDurations = harness.storage.queryMetrics(
            DiagnosticMetricQuery(metricName = DiagnosticMetricId.MODEL_LOAD_DURATION_MS.metricName, limit = 50)
        )
        val ttftMetrics = harness.storage.queryMetrics(
            DiagnosticMetricQuery(metricName = DiagnosticMetricId.TIME_TO_FIRST_TOKEN_MS.metricName, limit = 50)
        )
        val memoryMetrics = harness.storage.queryMetrics(
            DiagnosticMetricQuery(metricName = DiagnosticMetricId.MEMORY_USED_MB.metricName, limit = 50)
        )
        val peakMetrics = harness.storage.queryMetrics(
            DiagnosticMetricQuery(metricName = DiagnosticMetricId.PEAK_MEMORY_MB.metricName, limit = 50)
        )
        assertTrue("Expected MODEL_LOAD_DURATION_MS samples", loadDurations.isNotEmpty())
        assertTrue("Expected TIME_TO_FIRST_TOKEN_MS samples", ttftMetrics.isNotEmpty())
        assertTrue("Expected MEMORY_USED_MB samples", memoryMetrics.isNotEmpty())
        assertTrue("Expected PEAK_MEMORY_MB samples", peakMetrics.isNotEmpty())
    }
}
