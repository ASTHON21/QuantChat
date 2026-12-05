package com.quantchat.diagnostics

import java.util.UUID

/**
 * Consistent diagnostic severity levels across Kotlin, Android lifecycle, and native JNI adapters.
 */
enum class DiagnosticSeverity {
    DEBUG,
    INFO,
    WARNING,
    ERROR,
    CRITICAL
}

/**
 * Consistent execution & readiness states for diagnostic events and subsystem health checks.
 */
enum class DiagnosticResult {
    PASS,
    FAIL,
    WARNING,
    NOT_TESTED,
    NOT_AVAILABLE,
    RECOVERED
}

/**
 * Canonical subsystems tracked by QuantChat's centralized diagnostic registry.
 * Registration alone never implies health; each subsystem must report its true runtime state.
 */
enum class DiagnosticSubsystem(val id: String, val displayName: String) {
    CPU_MANAGER("cpu_manager", "CPU Manager"),
    GPU_VULKAN_BACKEND("gpu_vulkan_backend", "GPU / Vulkan Backend"),
    MEMORY_MANAGER("memory_manager", "Memory Manager"),
    THERMAL_MANAGER("thermal_manager", "Thermal Manager"),
    INFERENCE_ENGINE("inference_engine", "Inference Engine"),
    SESSION_MANAGER("session_manager", "Session Manager"),
    MODEL_MANAGER("model_manager", "Model Manager"),
    DOWNLOAD_MANAGER("download_manager", "Download Manager"),
    LOCAL_HTTP_API("local_http_api", "Local HTTP API"),
    ANDROID_LIFECYCLE("android_lifecycle", "Android Lifecycle"),
    AGENT_MANAGER("agent_manager", "Agent Manager");

    companion object {
        fun fromId(id: String?): DiagnosticSubsystem? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

/**
 * Backend-independent structured error codes mapped by Kotlin subsystems and native adapters.
 */
enum class DiagnosticErrorCode(val code: String) {
    NONE("DIAG_OK"),
    NOT_INITIALIZED("DIAG_NOT_INITIALIZED"),
    SUBSYSTEM_UNAVAILABLE("DIAG_SUBSYSTEM_UNAVAILABLE"),
    UNSUPPORTED_CAPABILITY("DIAG_UNSUPPORTED_CAPABILITY"),
    INVALID_CONFIGURATION("DIAG_INVALID_CONFIGURATION"),
    INVALID_ARTIFACT("DIAG_INVALID_ARTIFACT"),
    VERIFICATION_FAILED("DIAG_VERIFICATION_FAILED"),
    INSUFFICIENT_MEMORY("DIAG_INSUFFICIENT_MEMORY"),
    INSUFFICIENT_STORAGE("DIAG_INSUFFICIENT_STORAGE"),
    FILE_LOCK_CONTENTION("DIAG_FILE_LOCK_CONTENTION"),
    CONTEXT_OVERFLOW("DIAG_CONTEXT_OVERFLOW"),
    THERMAL_THROTTLED("DIAG_THERMAL_THROTTLED"),
    THERMAL_SHUTDOWN("DIAG_THERMAL_SHUTDOWN"),
    GPU_BACKEND_FAILED("DIAG_GPU_BACKEND_FAILED"),
    NPU_BACKEND_FAILED("DIAG_NPU_BACKEND_FAILED"),
    JNI_BRIDGE_ERROR("DIAG_JNI_BRIDGE_ERROR"),
    NATIVE_RUNTIME_FAULT("DIAG_NATIVE_RUNTIME_FAULT"),
    SESSION_CORRUPTED("DIAG_SESSION_CORRUPTED"),
    GENERATION_FAILED("DIAG_GENERATION_FAILED"),
    OPERATION_CANCELLED("DIAG_OPERATION_CANCELLED"),
    NETWORK_ERROR("DIAG_NETWORK_ERROR"),
    HTTP_AUTH_FAILED("DIAG_HTTP_AUTH_FAILED"),
    HTTP_SERVER_BUSY("DIAG_HTTP_SERVER_BUSY"),
    HTTP_BIND_FAILED("DIAG_HTTP_BIND_FAILED"),
    PERMISSION_DENIED("DIAG_PERMISSION_DENIED"),
    LIFECYCLE_BACKGROUND_RESTRICTED("DIAG_LIFECYCLE_BACKGROUND_RESTRICTED"),
    INTERNAL_EXCEPTION("DIAG_INTERNAL_EXCEPTION");

    companion object {
        fun fromCode(raw: String?): DiagnosticErrorCode =
            entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) }
                ?: INTERNAL_EXCEPTION
    }
}

/**
 * Lightweight, backend-independent device snapshot attached to diagnostic events.
 * Captures point-in-time caller metadata without forcing expensive hardware polling.
 */
data class DiagnosticDeviceState(
    val availableRamMb: Long? = null,
    val thermalStatusCode: Int? = null,
    val activeBackend: String? = null,
    val isAppForeground: Boolean? = null,
    val networkAvailable: Boolean? = null,
    val attributes: Map<String, String> = emptyMap()
)

/**
 * Declares what diagnostic introspection features a registered module supports.
 */
data class DiagnosticCapabilities(
    val supportsSelfCheck: Boolean = false,
    val supportsAsyncEvents: Boolean = true,
    val supportsLatencyMetrics: Boolean = false,
    val supportsNativeEvents: Boolean = false,
    val declaredChecks: Set<String> = emptySet()
)

/**
 * Correlation context propagated across subsystems and JNI boundaries via operation_id.
 */
data class DiagnosticOperationContext(
    val operationId: String = "op_${UUID.randomUUID().toString().replace("-", "").take(16)}",
    val rootModule: DiagnosticSubsystem,
    val operationName: String,
    val startedAtMs: Long = System.currentTimeMillis(),
    val metadata: Map<String, String> = emptyMap()
) {
    fun elapsedMs(nowMs: Long = System.currentTimeMillis()): Long =
        (nowMs - startedAtMs).coerceAtLeast(0L)

    fun childContext(
        module: DiagnosticSubsystem,
        stepName: String,
        extraMetadata: Map<String, String> = emptyMap()
    ): DiagnosticOperationContext = copy(
        rootModule = module,
        operationName = stepName,
        metadata = if (extraMetadata.isEmpty()) metadata else metadata + extraMetadata
    )
}

/**
 * Actual health & initialization state reported by a subsystem module.
 * Never inferred solely from registration.
 */
data class DiagnosticHealth(
    val subsystem: DiagnosticSubsystem,
    val registered: Boolean,
    val initialized: Boolean,
    val status: DiagnosticResult,
    val capabilities: DiagnosticCapabilities = DiagnosticCapabilities(),
    val lastErrorCode: DiagnosticErrorCode? = null,
    val summary: String,
    val lastCheckedAtMs: Long? = null,
    val details: Map<String, String> = emptyMap()
)

/**
 * Unified Diagnostic Event schema shared across Android, Kotlin subsystems, and native adapters.
 */
data class DiagnosticEvent(
    val timestamp: Long = System.currentTimeMillis(),
    val eventId: String = "evt_${UUID.randomUUID().toString().replace("-", "").take(16)}",
    val operationId: String? = null,
    val module: DiagnosticSubsystem,
    val eventType: String,
    val severity: DiagnosticSeverity,
    val result: DiagnosticResult,
    val errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
    val durationMs: Long? = null,
    val appVersion: String,
    val runtimeVersion: String,
    val deviceState: DiagnosticDeviceState = DiagnosticDeviceState(),
    val diagnosticDetails: Map<String, String> = emptyMap()
)
