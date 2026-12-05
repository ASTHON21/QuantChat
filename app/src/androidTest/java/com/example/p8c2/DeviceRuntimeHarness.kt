package com.example.p8c2

import android.content.Context
import com.example.data.AppReleaseInfo
import com.quantchat.diagnostics.DefaultDiagnosticController
import com.quantchat.diagnostics.DefaultMetricsCollector
import com.quantchat.diagnostics.DiagnosticDeviceState
import com.quantchat.diagnostics.NativeLogFileManager
import com.quantchat.diagnostics.SqliteDiagnosticStorage
import com.quantchat.engine.core.InferenceBackend
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.engine.core.VulkanProbeResult
import com.quantchat.engine.llamacpp.LlamaCppBackend
import com.quantchat.engine.vulkan.VulkanLlamaBackend
import com.quantchat.engine.vulkan.VulkanNativeBridge
import com.quantchat.hardware.HardwareCapabilityManager
import com.quantchat.model.LocalModelRegistry
import com.quantchat.resource.RuntimeOrchestrator
import com.quantchat.resource.RuntimeResourceManager
import com.quantchat.session.SessionCacheManager
import kotlinx.coroutines.runBlocking
import java.io.File

class DeviceRuntimeHarness(
    val context: Context,
    testTag: String
) {
    val sandboxDir: File = File(context.cacheDir, "p8c2_${testTag}_${System.nanoTime()}").apply { mkdirs() }
    val modelsDir: File = File(sandboxDir, "models").apply { mkdirs() }
    val sessionsDir: File = File(sandboxDir, "sessions").apply { mkdirs() }
    val nativeLogDir: File = File(sandboxDir, "native_logs").apply { mkdirs() }
    val dbName: String = "p8c2_${testTag}_${System.nanoTime()}.db"

    val storage = SqliteDiagnosticStorage(context, dbName)
    val metricsCollector = DefaultMetricsCollector(storage = storage)
    val nativeLogManager = NativeLogFileManager(logDirectory = nativeLogDir)

    val hardwareManager = HardwareCapabilityManager(
        context = context,
        vulkanNativeProbe = { VulkanNativeBridge.probeVulkanCapabilities() },
        npuNativeProbe = { VulkanNativeBridge.probeNpuRuntime() }
    )
    val resourceManager = RuntimeResourceManager(hardwareManager)
    val modelRegistry = LocalModelRegistry(modelsDir)
    val sessionManager = SessionCacheManager(sessionsDir)

    val controller = DefaultDiagnosticController(
        appVersion = AppReleaseInfo.versionName,
        runtimeVersion = "quantchat-p8c2-instrumented",
        deviceStateProvider = {
            val live = hardwareManager.currentMemoryAndThermalSnapshot()
            DiagnosticDeviceState(
                availableRamMb = live.availableRamMb,
                thermalStatusCode = live.thermalSeverity.statusCode,
                activeBackend = "INSTRUMENTED",
                isAppForeground = true
            )
        },
        storage = storage,
        metrics = metricsCollector,
        nativeLogManager = nativeLogManager
    )

    private val createdOrchestrators = mutableListOf<RuntimeOrchestrator>()
    private val createdBackends = mutableListOf<InferenceBackend>()

    fun createRealCpuBackend(): LlamaCppBackend =
        LlamaCppBackend(context.contentResolver).also {
            it.diagnosticController = controller
            createdBackends += it
        }

    fun createRealVulkanBackend(): VulkanLlamaBackend =
        VulkanLlamaBackend().also {
            it.diagnosticController = controller
            createdBackends += it
        }

    fun createRealOrchestrator(
        cpuBackend: InferenceBackend = createRealCpuBackend(),
        vulkanBackend: InferenceBackend? = createRealVulkanBackend(),
        vulkanProbeProvider: (suspend () -> VulkanProbeResult)? = null
    ): RuntimeOrchestrator {
        val orchestrator = RuntimeOrchestrator(
            primaryBackend = cpuBackend,
            hardwareManager = hardwareManager,
            resourceManager = resourceManager,
            modelRegistry = modelRegistry,
            sessionManager = sessionManager,
            vulkanBackend = vulkanBackend,
            vulkanProbeProvider = vulkanProbeProvider,
            strictArtifactVerification = false
        )
        orchestrator.attachDiagnosticController(controller)
        createdOrchestrators += orchestrator
        return orchestrator
    }

    fun createInvalidDummyGgufFile(name: String = "corrupt_dummy.gguf"): File {
        val file = File(modelsDir, name)
        file.writeBytes("NOT_GGUF_INVALID_HEADER_DATA_".repeat(64).toByteArray())
        return file
    }

    fun close() {
        runBlocking {
            createdOrchestrators.forEach { orch ->
                runCatching { orch.unloadModel() }
            }
            createdBackends.forEach { backend ->
                runCatching { backend.unload() }
            }
            runCatching { controller.flushPendingPersistence() }
        }
        runCatching { controller.shutdown() }
        runCatching { storage.closeStorage() }
        MmapLifecycleRegistry.resetForTests()
        sandboxDir.deleteRecursively()
        runCatching { context.deleteDatabase(dbName) }
    }
}
