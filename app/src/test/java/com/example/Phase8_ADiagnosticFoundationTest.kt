package com.example

import com.example.data.ActiveDownloadState
import com.example.data.LocalRuntimeState
import com.example.data.QuantDiagnosticCoordinator
import com.quantchat.diagnostics.DefaultDiagnosticController
import com.quantchat.diagnostics.DiagnosticCapabilities
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticHealth
import com.quantchat.diagnostics.DiagnosticModule
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.vulkan.VulkanNativeBridge
import com.quantchat.engine.vulkan.VulkanNativeDiagnosticAdapter
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.model.StorageSpaceSnapshot
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.server.LocalServerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase8_ADiagnosticFoundationTest {

    @Test
    fun `diagnostic controller creates dispatches and correlates events asynchronously`() = runBlocking {
        val controller = DefaultDiagnosticController(appVersion = "2.15.1.1", runtimeVersion = "test-rt")
        try {
            val opCtx = controller.beginOperation(
                module = DiagnosticSubsystem.INFERENCE_ENGINE,
                operationName = "unit_test_correlation",
                metadata = mapOf("model_role" to "GENERATIVE_CHAT")
            )

            val recorded = controller.record(
                module = DiagnosticSubsystem.INFERENCE_ENGINE,
                eventType = "context_budget_checked",
                severity = DiagnosticSeverity.INFO,
                result = DiagnosticResult.PASS,
                errorCode = DiagnosticErrorCode.NONE,
                operationContext = opCtx,
                diagnosticDetails = mapOf("n_ctx" to "2048")
            )

            assertEquals(opCtx.operationId, recorded.operationId)
            assertEquals("2.15.1.1", recorded.appVersion)
            assertEquals("GENERATIVE_CHAT", recorded.diagnosticDetails["model_role"])
            assertEquals("2048", recorded.diagnosticDetails["n_ctx"])

            // Allow async background Channel consumer to drain into history
            var captured = controller.recentEvents(10)
            var attempts = 0
            while (captured.isEmpty() && attempts < 20) {
                delay(15L)
                captured = controller.recentEvents(10)
                attempts++
            }
            assertTrue(captured.any { it.eventId == recorded.eventId && it.operationId == opCtx.operationId })
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `registering a subsystem never marks it healthy automatically`() {
        val controller = DefaultDiagnosticController(appVersion = "2.15.1.1")
        try {
            val uninitializedModule = object : DiagnosticModule {
                override val subsystem = DiagnosticSubsystem.AGENT_MANAGER
                override val capabilities = DiagnosticCapabilities(supportsSelfCheck = false)
                override fun currentHealth(): DiagnosticHealth = DiagnosticHealth(
                    subsystem = subsystem,
                    registered = true,
                    initialized = false,
                    status = DiagnosticResult.NOT_AVAILABLE,
                    lastErrorCode = DiagnosticErrorCode.SUBSYSTEM_UNAVAILABLE,
                    summary = "Not implemented"
                )
            }

            controller.registerSubsystem(uninitializedModule)

            val health = controller.registry.healthOf(DiagnosticSubsystem.AGENT_MANAGER)
            assertTrue(health.registered)
            assertFalse(health.initialized)
            assertEquals(DiagnosticResult.NOT_AVAILABLE, health.status)

            // Unregistered subsystems must also report NOT_AVAILABLE / registered=false
            val cpuHealth = controller.registry.healthOf(DiagnosticSubsystem.CPU_MANAGER)
            assertFalse(cpuHealth.registered)
            assertEquals(DiagnosticResult.NOT_AVAILABLE, cpuHealth.status)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `coordinator registers all 11 canonical subsystems with truthful uninitialized states`() {
        val emptySnapshot = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Uninitialized,
            versionInfo = EngineVersionInfo("cpu", "llama.cpp", "0.4.0", "jvm"),
            capabilities = EngineCapabilities(
                supportedBackends = emptySet(),
                supportsStreaming = false,
                supportsKvSession = false,
                supportsTokenize = false,
                supportsEmbedding = false,
                supportsNativeBenchmark = false,
                supportsGpuOffload = false,
                supportsNpuOffload = false
            )
        )
        val coordinator = QuantDiagnosticCoordinator(
            orchestratorSnapshotProvider = { emptySnapshot },
            runtimeStateProvider = { LocalRuntimeState.Unloaded() },
            localWeightsProvider = { emptyList() },
            storageSnapshotProvider = {
                StorageSpaceSnapshot(
                    totalBytes = 32L * 1024 * 1024 * 1024,
                    availableBytes = 16L * 1024 * 1024 * 1024,
                    modelsUsedBytes = 0L,
                    partialUsedBytes = 0L
                )
            },
            activeDownloadProvider = { ActiveDownloadState() },
            localServerStateProvider = { LocalServerState.Stopped },
            backgroundStatusProvider = { BackgroundServicesStatus() }
        )
        try {
            val all = coordinator.controller.registry.snapshotAllHealth()
            assertEquals(11, all.size)
            DiagnosticSubsystem.entries.forEach { subsystem ->
                assertNotNull(all[subsystem])
                assertTrue(all[subsystem]!!.registered)
            }
            assertEquals(DiagnosticResult.NOT_TESTED, all[DiagnosticSubsystem.CPU_MANAGER]?.status)
            assertEquals(DiagnosticResult.NOT_TESTED, all[DiagnosticSubsystem.INFERENCE_ENGINE]?.status)
            assertEquals(DiagnosticResult.NOT_TESTED, all[DiagnosticSubsystem.LOCAL_HTTP_API]?.status)
            assertEquals(DiagnosticResult.NOT_AVAILABLE, all[DiagnosticSubsystem.AGENT_MANAGER]?.status)
            assertFalse(all[DiagnosticSubsystem.AGENT_MANAGER]!!.initialized)
        } finally {
            coordinator.shutdown()
        }
    }

    @Test
    fun `native diagnostic bridge parser and adapter translate JNI records cleanly`() = runBlocking {
        val rawNativePayload =
            "ts=1732920000000\top=op_jni_123\tmod=gpu_vulkan_backend\tevt=native_vulkan_probe\tsev=WARNING\tres=NOT_AVAILABLE\terr=DIAG_GPU_BACKEND_FAILED\tdur=12\tdet=device=Adreno;status=DRIVER_CAPABILITY_MISSING\n"

        val parsed = VulkanNativeBridge.parseNativeDiagnosticLines(rawNativePayload)
        assertEquals(1, parsed.size)
        assertEquals("op_jni_123", parsed[0].operationId)
        assertEquals(DiagnosticErrorCode.GPU_BACKEND_FAILED, parsed[0].errorCode)

        val adapter = VulkanNativeDiagnosticAdapter(
            recordSupplier = { parsed },
            bridgeAvailabilityCheck = { true }
        )
        val controller = DefaultDiagnosticController(appVersion = "2.15.1.1")
        try {
            controller.registerNativeAdapter(adapter)
            val drainedCount = controller.drainNativeAdapters()
            assertEquals(1, drainedCount)

            var history = controller.recentEvents(10)
            var tries = 0
            while (history.isEmpty() && tries < 20) {
                delay(15L)
                history = controller.recentEvents(10)
                tries++
            }
            assertEquals(1, history.size)
            assertEquals(DiagnosticSubsystem.GPU_VULKAN_BACKEND, history[0].module)
            assertEquals("Adreno", history[0].diagnosticDetails["device"])
        } finally {
            controller.shutdown()
        }
    }
}
