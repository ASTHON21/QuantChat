package com.example.p8c2

import android.content.Context
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.MainActivity
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticMetricId
import com.quantchat.diagnostics.DiagnosticMetricQuery
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.ChatTurn
import com.quantchat.engine.core.EngineError
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.GenerationEvent
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.ModelId
import com.quantchat.hardware.ProcessMemoryProbe
import com.quantchat.integration.LifecycleDiagnosticBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * TASK 7: Long-Running Device Smoke & Endurance Tests.
 *
 * Strictly executes inside androidTest (never auto-runs on normal app startup).
 * Exercises continuous inference, repeated model load/unload & context create/release,
 * memory pressure tracking, mid-stream cancellation, KV session save/restore, and
 * real Activity foreground/background lifecycle transitions.
 */
@RunWith(AndroidJUnit4::class)
class LongRunningDeviceEnduranceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        MmapLifecycleRegistry.resetForTests()
    }

    @Test
    fun smokeTest_5MinConfigurable() = runBlocking {
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        val durationMs = DeviceTestConfig.smokeDurationMs()
        Log.i(DeviceTestConfig.TAG, "Starting configurable smoke endurance run (${durationMs / 1000}s)")
        executeEnduranceLoop(
            testTag = "task7_smoke",
            modelFile = modelFile,
            targetDurationMs = durationMs
        )
    }

    @Test
    fun enduranceTest_30MinOptional() = runBlocking {
        Assume.assumeTrue(
            "30-minute endurance suite is opt-in. Pass -e run_endurance true (optionally -e endurance_duration_sec 1800).",
            DeviceTestConfig.enduranceEnabled()
        )
        val modelFile = DeviceTestConfig.requireTestModelOrAssume(context)
        val durationMs = DeviceTestConfig.enduranceDurationMs()
        Log.i(DeviceTestConfig.TAG, "Starting opt-in 30-min endurance run (${durationMs / 1000}s)")
        executeEnduranceLoop(
            testTag = "task7_endurance",
            modelFile = modelFile,
            targetDurationMs = durationMs
        )
    }

    private suspend fun executeEnduranceLoop(
        testTag: String,
        modelFile: File,
        targetDurationMs: Long
    ) {
        val harness = DeviceRuntimeHarness(context, testTag)
        val previousLifecycleController = LifecycleDiagnosticBridge.controller
        LifecycleDiagnosticBridge.controller = harness.controller
        var scenario: ActivityScenario<MainActivity>? = null

        try {
            val orchestrator = harness.createRealOrchestrator()
            orchestrator.initialize()
            orchestrator.updateAcceleratorConfig(
                preference = AcceleratorPreference.AUTO,
                autoGpuLayerOffload = true,
                manualGpuLayers = 0
            )

            // Launch MainActivity to exercise real OS lifecycle foreground/background transitions
            scenario = ActivityScenario.launch(MainActivity::class.java)
            scenario.moveToState(Lifecycle.State.RESUMED)

            val modelId = ModelId("endurance_${modelFile.name}")
            val nCtx = DeviceTestConfig.contextSize()
            val maxTokens = DeviceTestConfig.maxTokens().coerceAtMost(24)
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)
            val persistentThreadId = "p8c2_endurance_kv_thread"

            val baselineFootprintMb = ProcessMemoryProbe.sample(context).effectiveProcessFootprintMb
            val startMs = System.currentTimeMillis()
            var cycleCount = 0
            var totalCompletedInferences = 0
            var totalCancellations = 0
            var observedKvRestore = false
            var observedBackgroundTransition = false

            while (cycleCount == 0 || (System.currentTimeMillis() - startMs) < targetDurationMs) {
                cycleCount++

                // 1. Load model + create context (checks admission, Vulkan probe/offload, mmap lease)
                orchestrator.loadModel(
                    modelId = modelId,
                    displayName = modelFile.name,
                    diskFile = modelFile,
                    contextSize = nCtx,
                    threads = threads
                )
                assertTrue(orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Ready)
                assertTrue(
                    "Cycle $cycleCount must register active mmap lease",
                    MmapLifecycleRegistry.hasActiveMappings(modelFile)
                )

                // 2. Continuous inference turns (turn 1 creates KV snapshot; turn 2+ restores & continues)
                val history = mutableListOf<ChatTurn>()
                val turnPrompts = listOf(
                    "Cycle $cycleCount step A: reply with the single word alpha.",
                    "Cycle $cycleCount step B: reply with the single word beta."
                )
                for ((turnIdx, prompt) in turnPrompts.withIndex()) {
                    var completed: GenerationEvent.Completed? = null
                    withTimeout(120_000L) {
                        orchestrator.streamChat(
                            threadId = persistentThreadId,
                            modelId = modelId,
                            systemPrompt = "You are deterministic and ultra-brief.",
                            history = history.toList(),
                            userPrompt = prompt,
                            modelFamilyHint = "auto",
                            contextSize = nCtx,
                            maxTokens = maxTokens,
                            temperature = 0.2f
                        ).collect { ev ->
                            if (ev is GenerationEvent.Completed) completed = ev
                        }
                    }
                    val done = completed
                    assertNotNull("Cycle $cycleCount turn $turnIdx must complete", done)
                    assertTrue(
                        "Cycle $cycleCount turn $turnIdx generated 0 tokens",
                        done!!.tokenCount > 0
                    )
                    totalCompletedInferences++
                    history += ChatTurn("user", prompt)
                    history += ChatTurn("assistant", done.finalText)
                }

                // Trigger a KV restore turn on a loaded session on cycles >= 2
                if (cycleCount >= 2) {
                    var restoreCompleted: GenerationEvent.Completed? = null
                    withTimeout(120_000L) {
                        orchestrator.streamChat(
                            threadId = persistentThreadId,
                            modelId = modelId,
                            systemPrompt = "You are deterministic and ultra-brief.",
                            history = history.toList(),
                            userPrompt = "Reply with gamma.",
                            modelFamilyHint = "auto",
                            contextSize = nCtx,
                            maxTokens = 16,
                            temperature = 0.2f
                        ).collect { ev ->
                            if (ev is GenerationEvent.Completed) restoreCompleted = ev
                        }
                    }
                    assertNotNull(restoreCompleted)
                    assertTrue(restoreCompleted!!.tokenCount > 0)
                    totalCompletedInferences++
                    observedKvRestore = true
                }

                // 3. Cancellation under load
                coroutineScope {
                    val cancelJob = launch {
                        try {
                            orchestrator.streamChat(
                                threadId = "p8c2_endurance_cancel_$cycleCount",
                                modelId = modelId,
                                systemPrompt = "Write long paragraphs.",
                                history = emptyList(),
                                userPrompt = "Explain distributed consensus in detail.",
                                modelFamilyHint = "auto",
                                contextSize = nCtx,
                                maxTokens = 96,
                                temperature = 0.5f
                            ).collect()
                        } catch (_: CancellationException) {
                            // Expected
                        } catch (_: EngineError.Cancelled) {
                            // Expected
                        }
                    }
                    delay(200L)
                    orchestrator.stopGeneration()
                    cancelJob.cancel()
                    cancelJob.join()
                }
                totalCancellations++
                assertTrue(
                    "Orchestrator must stay Ready after cancel",
                    orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Ready
                )

                // 4. Activity background -> foreground lifecycle transition
                scenario.moveToState(Lifecycle.State.CREATED)
                delay(150L)
                scenario.moveToState(Lifecycle.State.RESUMED)
                delay(100L)
                observedBackgroundTransition = true

                // 5. Release context & unload model completely + inspect memory headroom
                orchestrator.unloadModel()
                assertTrue(orchestrator.snapshot.value.lifecycleState is EngineLifecycleState.Initialized)
                assertFalse(
                    "Cycle $cycleCount must release mmap lease on unload",
                    MmapLifecycleRegistry.hasActiveMappings(modelFile)
                )

                val memAfterUnload = ProcessMemoryProbe.sample(context)
                Log.i(
                    DeviceTestConfig.TAG,
                    "Endurance cycle=$cycleCount elapsed=${(System.currentTimeMillis() - startMs) / 1000}s/${targetDurationMs / 1000}s " +
                        "inferences=$totalCompletedInferences cancels=$totalCancellations " +
                        "footprintMb=${memAfterUnload.effectiveProcessFootprintMb} (baseline=${baselineFootprintMb}MB) " +
                        "availRamMb=${memAfterUnload.systemAvailMemMb}"
                )

                // Break cleanly once elapsed time hits targetDurationMs
                if ((System.currentTimeMillis() - startMs) >= targetDurationMs) {
                    break
                }
            }

            assertTrue("Expected at least 1 full endurance cycle", cycleCount >= 1)
            assertTrue("Expected at least 2 completed inferences", totalCompletedInferences >= 2)
            assertTrue("Expected at least 1 cancellation cycle", totalCancellations >= 1)
            assertTrue("Expected foreground/background lifecycle transitions", observedBackgroundTransition)

            // Persist & query SQLite diagnostics to validate observability across endurance cycles
            harness.controller.flushPendingPersistence()
            val sessionEvents = harness.storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.SESSION_MANAGER, limit = 200)
            )
            assertTrue(sessionEvents.any { it.eventType == "session_save_completed" })
            if (observedKvRestore) {
                assertTrue(sessionEvents.any { it.eventType == "session_restored_verified" })
            }

            val lifecycleEvents = harness.storage.queryEvents(
                DiagnosticEventQuery(module = DiagnosticSubsystem.ANDROID_LIFECYCLE, limit = 200)
            )
            assertTrue(lifecycleEvents.any { it.eventType == "app_background_entered" })
            assertTrue(lifecycleEvents.any { it.eventType == "app_foreground_entered" })

            val memMetrics = harness.storage.queryMetrics(
                DiagnosticMetricQuery(metricName = DiagnosticMetricId.PEAK_MEMORY_MB.metricName, limit = 200)
            )
            assertTrue("Expected PEAK_MEMORY_MB samples across endurance run", memMetrics.isNotEmpty())
        } finally {
            runCatching { scenario?.close() }
            LifecycleDiagnosticBridge.controller = previousLifecycleController
            harness.close()
        }
    }
}
