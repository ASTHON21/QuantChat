package com.quantchat.integration

import com.quantchat.diagnostics.DiagnosticController
import com.quantchat.diagnostics.DiagnosticDeviceState
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticOperationContext
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticSubsystem

/**
 * Lightweight diagnostic bridge for Application, Activity, Service, Launcher, and WorkManager
 * components so lifecycle transitions, background FGS restrictions, OS timeouts, process restarts,
 * and task removals are captured even before [QuantRuntimeHost] initializes [DiagnosticController].
 */
object LifecycleDiagnosticBridge {

    private data class PendingLifecycleEvent(
        val eventType: String,
        val severity: DiagnosticSeverity,
        val result: DiagnosticResult,
        val errorCode: DiagnosticErrorCode,
        val operationContext: DiagnosticOperationContext?,
        val immediate: Boolean,
        val details: Map<String, String>
    )

    private val lock = Any()
    private val pendingQueue = ArrayDeque<PendingLifecycleEvent>(32)

    @Volatile
    private var _controller: DiagnosticController? = null

    var controller: DiagnosticController?
        get() = _controller
        set(value) {
            val drained: List<PendingLifecycleEvent>
            synchronized(lock) {
                _controller = value
                drained = if (value != null && pendingQueue.isNotEmpty()) {
                    pendingQueue.toList().also { pendingQueue.clear() }
                } else {
                    emptyList()
                }
            }
            if (value != null) {
                drained.forEach { emitToController(value, it) }
            }
        }

    fun record(
        eventType: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        result: DiagnosticResult = DiagnosticResult.PASS,
        errorCode: DiagnosticErrorCode = DiagnosticErrorCode.NONE,
        operationContext: DiagnosticOperationContext? = null,
        immediate: Boolean = false,
        details: Map<String, String> = emptyMap()
    ) {
        val pending = PendingLifecycleEvent(
            eventType = eventType,
            severity = severity,
            result = result,
            errorCode = errorCode,
            operationContext = operationContext,
            immediate = immediate,
            details = details
        )
        val ctrl = synchronized(lock) {
            val current = _controller
            if (current == null) {
                if (pendingQueue.size >= 64) {
                    pendingQueue.removeFirst()
                }
                pendingQueue.addLast(pending)
            }
            current
        }
        if (ctrl != null) {
            emitToController(ctrl, pending)
        }
    }

    fun beginOperation(
        operationName: String,
        metadata: Map<String, String> = emptyMap()
    ): DiagnosticOperationContext? = _controller?.beginOperation(
        module = DiagnosticSubsystem.ANDROID_LIFECYCLE,
        operationName = operationName,
        metadata = metadata
    )

    private fun emitToController(ctrl: DiagnosticController, item: PendingLifecycleEvent) {
        if (item.immediate) {
            ctrl.recordImmediate(
                module = DiagnosticSubsystem.ANDROID_LIFECYCLE,
                eventType = item.eventType,
                severity = item.severity,
                result = item.result,
                errorCode = item.errorCode,
                operationContext = item.operationContext,
                deviceState = DiagnosticDeviceState(),
                diagnosticDetails = item.details
            )
        } else {
            ctrl.record(
                module = DiagnosticSubsystem.ANDROID_LIFECYCLE,
                eventType = item.eventType,
                severity = item.severity,
                result = item.result,
                errorCode = item.errorCode,
                operationContext = item.operationContext,
                deviceState = DiagnosticDeviceState(),
                diagnosticDetails = item.details
            )
        }
    }
}
