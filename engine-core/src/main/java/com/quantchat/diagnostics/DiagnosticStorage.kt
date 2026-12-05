package com.quantchat.diagnostics

/**
 * Filter & pagination specification for persistent diagnostic event queries.
 */
data class DiagnosticEventQuery(
    val startTimeMs: Long? = null,
    val endTimeMs: Long? = null,
    val module: DiagnosticSubsystem? = null,
    val severity: DiagnosticSeverity? = null,
    val minSeverity: DiagnosticSeverity? = null,
    val result: DiagnosticResult? = null,
    val operationId: String? = null,
    val eventType: String? = null,
    val limit: Int = 100,
    val offset: Int = 0,
    val ascending: Boolean = false
)

/**
 * Configurable retention & storage-cap rules preventing unbounded database growth.
 */
data class DiagnosticRetentionPolicy(
    val maxEvents: Int = 10_000,
    val maxMetrics: Int = 20_000,
    val maxAgeMs: Long = 7L * 24L * 3600L * 1000L,
    val maxDatabaseBytes: Long = 16L * 1024L * 1024L
)

data class DiagnosticStorageStats(
    val eventCount: Long,
    val metricCount: Long,
    val counterCount: Long,
    val databaseBytes: Long,
    val oldestEventMs: Long?,
    val newestEventMs: Long?,
    val schemaVersion: Int,
    val recoveryCount: Int = 0
)

data class RetentionCleanupReport(
    val deletedExpiredEvents: Int = 0,
    val deletedOverflowEvents: Int = 0,
    val deletedExpiredMetrics: Int = 0,
    val deletedOverflowMetrics: Int = 0,
    val trimmedForSizeBytes: Int = 0
)

/**
 * Complete correlated timeline reconstructed for a single operation_id.
 */
data class OperationTimeline(
    val operationId: String,
    val rootModule: DiagnosticSubsystem?,
    val startedAtMs: Long?,
    val endedAtMs: Long?,
    val totalDurationMs: Long?,
    val events: List<DiagnosticEvent>,
    val metrics: List<DiagnosticMetricSample>
)

interface DiagnosticStorage {
    suspend fun insertEvents(events: List<DiagnosticEvent>)
    fun insertEventsBlocking(events: List<DiagnosticEvent>) {}
    suspend fun insertMetrics(metrics: List<DiagnosticMetricSample>)
    suspend fun upsertCounters(counters: List<DiagnosticCounterSnapshot>)
    suspend fun queryEvents(query: DiagnosticEventQuery = DiagnosticEventQuery()): List<DiagnosticEvent>
    suspend fun countEvents(query: DiagnosticEventQuery = DiagnosticEventQuery()): Long
    suspend fun queryMetrics(query: DiagnosticMetricQuery = DiagnosticMetricQuery()): List<DiagnosticMetricSample>
    suspend fun loadCounters(): List<DiagnosticCounterSnapshot>
    suspend fun getOperationTimeline(operationId: String): OperationTimeline
    suspend fun enforceRetention(
        policy: DiagnosticRetentionPolicy = DiagnosticRetentionPolicy(),
        nowMs: Long = System.currentTimeMillis()
    ): RetentionCleanupReport
    suspend fun stats(): DiagnosticStorageStats
    suspend fun clearAll()
    fun closeStorage()
}
