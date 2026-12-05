package com.quantchat.diagnostics

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract implemented by each subsystem adapter registered with DiagnosticRegistry.
 * A module must report its real initialization and readiness state; registration never implies PASS.
 */
interface DiagnosticModule {
    val subsystem: DiagnosticSubsystem
    val capabilities: DiagnosticCapabilities

    /**
     * Returns the subsystem's current non-blocking initialization and health snapshot.
     */
    fun currentHealth(): DiagnosticHealth

    /**
     * Performs an explicit diagnostic self-check under the provided operation context.
     * Implementations must remain non-blocking with respect to active inference threads.
     */
    suspend fun runSelfCheck(context: DiagnosticOperationContext): DiagnosticHealth = currentHealth()
}

/**
 * Thread-safe registry maintaining all subsystem diagnostic modules and honest health status.
 */
interface DiagnosticRegistry {
    val healthSnapshotFlow: StateFlow<Map<DiagnosticSubsystem, DiagnosticHealth>>

    fun register(module: DiagnosticModule)
    fun unregister(subsystem: DiagnosticSubsystem)
    fun isRegistered(subsystem: DiagnosticSubsystem): Boolean
    fun getModule(subsystem: DiagnosticSubsystem): DiagnosticModule?
    fun healthOf(subsystem: DiagnosticSubsystem): DiagnosticHealth
    fun snapshotAllHealth(): Map<DiagnosticSubsystem, DiagnosticHealth>
    fun refreshHealth(subsystem: DiagnosticSubsystem? = null)
}

/**
 * Centralized application-wide diagnostic coordinator.
 * Supports non-blocking async event dispatch, operation_id correlation, and backend-independent adapters.
 */
interface DiagnosticController {
    val registry: DiagnosticRegistry
    val events: SharedFlow<DiagnosticEvent>
    val metrics: MetricsCollector?
    val storage: DiagnosticStorage?
    val nativeLogManager: NativeLogFileManager?

    fun beginOperation(
        module: DiagnosticSubsystem,
        operationName: String,
        metadata: Map<String, String> = emptyMap()
    ): DiagnosticOperationContext

    fun createEvent(
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
        operationContext: DiagnosticOperationContext? = null,
        durationMs: Long? = null,
        deviceState: DiagnosticDeviceState = DiagnosticDeviceState(),
        diagnosticDetails: Map<String, String> = emptyMap()
    ): DiagnosticEvent

    /**
     * Non-blocking event submission safe to invoke from latency-sensitive paths.
     * Returns true if accepted into the async dispatch queue.
     */
    fun tryRecord(event: DiagnosticEvent): Boolean

    fun record(
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
        operationContext: DiagnosticOperationContext? = null,
        durationMs: Long? = null,
        deviceState: DiagnosticDeviceState = DiagnosticDeviceState(),
        diagnosticDetails: Map<String, String> = emptyMap()
    ): DiagnosticEvent

    /**
     * Synchronous/urgent path for high-risk lifecycle or thermal shutdown events where async channel
     * buffering might not drain before process interruption.
     */
    fun recordImmediate(
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
        operationContext: DiagnosticOperationContext? = null,
        durationMs: Long? = null,
        deviceState: DiagnosticDeviceState = DiagnosticDeviceState(),
        diagnosticDetails: Map<String, String> = emptyMap()
    ): DiagnosticEvent = record(
        module = module,
        eventType = eventType,
        severity = severity,
        result = result,
        errorCode = errorCode,
        operationContext = operationContext,
        durationMs = durationMs,
        deviceState = deviceState,
        diagnosticDetails = diagnosticDetails
    )

    suspend fun flushPendingPersistence() {}

    fun recentEvents(limit: Int = 100): List<DiagnosticEvent>

    suspend fun queryPersistedEvents(query: DiagnosticEventQuery = DiagnosticEventQuery()): List<DiagnosticEvent>

    suspend fun getOperationTimeline(operationId: String): OperationTimeline

    fun registerSubsystem(module: DiagnosticModule)

    fun refreshSubsystemHealth(subsystem: DiagnosticSubsystem? = null)

    fun registerNativeAdapter(adapter: NativeDiagnosticAdapter)

    fun drainNativeAdapters(operationContext: DiagnosticOperationContext? = null): Int

    fun droppedEventCount(): Long

    fun shutdown()
}

/**
 * Backend-independent raw diagnostic record emitted across JNI/C++ boundaries.
 */
data class NativeDiagnosticRecord(
    val timestampMs: Long,
    val operationId: String?,
    val moduleId: String,
    val eventType: String,
    val severity: DiagnosticSeverity,
    val result: DiagnosticResult,
    val errorCode: DiagnosticErrorCode,
    val durationMs: Long?,
    val details: Map<String, String> = emptyMap()
)

/**
 * Adapter translating JNI/C++ native diagnostic events into unified Kotlin DiagnosticEvents
 * without exposing llama.cpp or backend-specific internals to upper layers.
 */
interface NativeDiagnosticAdapter {
    val adapterId: String
    val targetSubsystem: DiagnosticSubsystem

    fun isNativeBridgeAvailable(): Boolean

    fun drainPendingEvents(
        appVersion: String,
        runtimeVersion: String,
        fallbackOperationId: String? = null
    ): List<DiagnosticEvent>
}
