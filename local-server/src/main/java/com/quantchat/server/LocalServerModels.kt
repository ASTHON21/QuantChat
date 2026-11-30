package com.quantchat.server

sealed interface LocalServerState {
    data object Stopped : LocalServerState
    data class Running(
        val host: String,
        val port: Int,
        val requestsServed: Long = 0L,
        val lanAccessEnabled: Boolean = false,
        val authRequired: Boolean = false,
        val lastActivityAtMs: Long = System.currentTimeMillis(),
        val idleTimeoutMinutes: Int = 0,
        val hostMode: LocalServerHostMode = LocalServerHostMode.LOOPBACK_ONLY,
        val advertisedHost: String = host
    ) : LocalServerState {
        val baseUrl: String get() = "http://${advertisedHost.ifBlank { host }}:$port/v1"
    }
    data class Error(val message: String) : LocalServerState
}

data class RuntimeStatusReport(
    val modelLoaded: Boolean,
    val activeModelId: String?,
    val activeModelName: String?,
    val activeModelRole: String,
    val loadState: String,
    val activeBackend: String,
    val cpuThreads: Int,
    val gpuOffloadLayers: Int,
    val totalModelLayers: Int,
    val memoryUsedMb: Long,
    val memoryAvailableMb: Long,
    val memoryTotalMb: Long,
    val thermalSeverity: String,
    val thermalStatusCode: Int,
    val activeTask: String
)

sealed interface RuntimeUnloadOutcome {
    data class Unloaded(val previousModelId: String?) : RuntimeUnloadOutcome
    data object NoModelLoaded : RuntimeUnloadOutcome
    data class Busy(val reason: String) : RuntimeUnloadOutcome
}

interface SseEventWriter {
    suspend fun sendData(jsonPayload: String): Boolean
    suspend fun sendDone(): Boolean
}

data class HttpRouteResult(
    val statusCode: Int,
    val statusText: String,
    val contentType: String = "application/json; charset=utf-8",
    val body: String = "",
    val sseStream: (suspend (SseEventWriter) -> Unit)? = null,
    val onClientDisconnect: (suspend () -> Unit)? = null
)
