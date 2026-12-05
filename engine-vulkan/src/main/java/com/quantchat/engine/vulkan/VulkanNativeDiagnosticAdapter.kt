package com.quantchat.engine.vulkan

import com.quantchat.diagnostics.DiagnosticEvent
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.diagnostics.NativeDiagnosticAdapter
import com.quantchat.diagnostics.NativeDiagnosticRecord

/**
 * Translates JNI/C++ native diagnostic records from VulkanNativeBridge into backend-independent
 * DiagnosticEvents without exposing llama.cpp internals to upper application layers.
 */
class VulkanNativeDiagnosticAdapter(
    private val recordSupplier: () -> List<NativeDiagnosticRecord> = {
        VulkanNativeBridge.drainDiagnosticRecords()
    },
    private val bridgeAvailabilityCheck: () -> Boolean = {
        VulkanNativeBridge.isLibraryAvailable()
    }
) : NativeDiagnosticAdapter {

    override val adapterId: String = "vulkan_jni_native_adapter"
    override val targetSubsystem: DiagnosticSubsystem = DiagnosticSubsystem.GPU_VULKAN_BACKEND

    override fun isNativeBridgeAvailable(): Boolean = bridgeAvailabilityCheck()

    override fun drainPendingEvents(
        appVersion: String,
        runtimeVersion: String,
        fallbackOperationId: String?
    ): List<DiagnosticEvent> {
        val records = recordSupplier()
        if (records.isEmpty()) return emptyList()
        return records.map { rec ->
            com.quantchat.diagnostics.DiagnosticPrivacyFilter.sanitizeEvent(
                DiagnosticEvent(
                    timestamp = rec.timestampMs,
                    operationId = rec.operationId ?: fallbackOperationId,
                    module = DiagnosticSubsystem.fromId(rec.moduleId) ?: targetSubsystem,
                    eventType = rec.eventType,
                    severity = rec.severity,
                    result = rec.result,
                    errorCode = rec.errorCode,
                    durationMs = rec.durationMs,
                    appVersion = appVersion,
                    runtimeVersion = runtimeVersion,
                    diagnosticDetails = rec.details
                )
            )
        }
    }
}
