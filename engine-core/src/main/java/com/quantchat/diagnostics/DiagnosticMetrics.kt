package com.quantchat.diagnostics

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class DiagnosticMetricType {
    GAUGE,
    COUNTER,
    DURATION_MS
}

/**
 * Canonical metrics catalog established in P8-B.
 * Metrics with unavailable hardware/runtime measurements are never fabricated.
 */
enum class DiagnosticMetricId(
    val metricName: String,
    val unit: String,
    val defaultType: DiagnosticMetricType,
    val defaultModule: DiagnosticSubsystem
) {
    CPU_UTILIZATION_PCT("cpu_utilization_pct", "%", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.CPU_MANAGER),
    MEMORY_USED_MB("memory_used_mb", "MB", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.MEMORY_MANAGER),
    PEAK_MEMORY_MB("peak_memory_mb", "MB", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.MEMORY_MANAGER),
    MODEL_LOAD_DURATION_MS("model_load_duration_ms", "ms", DiagnosticMetricType.DURATION_MS, DiagnosticSubsystem.INFERENCE_ENGINE),
    TIME_TO_FIRST_TOKEN_MS("time_to_first_token_ms", "ms", DiagnosticMetricType.DURATION_MS, DiagnosticSubsystem.INFERENCE_ENGINE),
    PROMPT_PROCESSING_TPS("prompt_processing_tps", "tok/s", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.INFERENCE_ENGINE),
    GENERATION_TPS("generation_tps", "tok/s", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.INFERENCE_ENGINE),
    KV_CACHE_MEMORY_MB("kv_cache_memory_mb", "MB", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.SESSION_MANAGER),
    GPU_BACKEND_STATUS("gpu_backend_status", "code", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.GPU_VULKAN_BACKEND),
    THERMAL_STATUS_CODE("thermal_status_code", "level", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.THERMAL_MANAGER),
    DOWNLOAD_THROUGHPUT_MBPS("download_throughput_mbps", "MB/s", DiagnosticMetricType.GAUGE, DiagnosticSubsystem.DOWNLOAD_MANAGER),
    HTTP_REQUEST_LATENCY_MS("http_request_latency_ms", "ms", DiagnosticMetricType.DURATION_MS, DiagnosticSubsystem.LOCAL_HTTP_API);

    companion object {
        fun fromName(name: String): DiagnosticMetricId? =
            entries.firstOrNull { it.metricName.equals(name.trim(), ignoreCase = true) }
    }
}

data class DiagnosticMetricSample(
    val timestampMs: Long = System.currentTimeMillis(),
    val metricName: String,
    val metricType: DiagnosticMetricType,
    val value: Double,
    val unit: String = "",
    val module: DiagnosticSubsystem,
    val operationId: String? = null,
    val tags: Map<String, String> = emptyMap()
)

data class DiagnosticCounterSnapshot(
    val counterName: String,
    val module: DiagnosticSubsystem,
    val value: Long,
    val updatedAtMs: Long
)

data class DiagnosticPerformanceSnapshot(
    val capturedAtMs: Long = 0L,
    val latestMetrics: Map<String, DiagnosticMetricSample> = emptyMap(),
    val counters: Map<String, DiagnosticCounterSnapshot> = emptyMap()
) {
    fun latestValueOf(id: DiagnosticMetricId): Double? = latestMetrics[id.metricName]?.value
}

data class DiagnosticMetricQuery(
    val metricName: String? = null,
    val module: DiagnosticSubsystem? = null,
    val operationId: String? = null,
    val startTimeMs: Long? = null,
    val endTimeMs: Long? = null,
    val limit: Int = 200,
    val offset: Int = 0,
    val ascending: Boolean = false
)

interface MetricsCollector {
    val snapshotFlow: StateFlow<DiagnosticPerformanceSnapshot>

    fun recordGauge(
        metricId: DiagnosticMetricId,
        value: Double,
        operationId: String? = null,
        module: DiagnosticSubsystem = metricId.defaultModule,
        tags: Map<String, String> = emptyMap()
    )

    fun recordGauge(
        metricName: String,
        value: Double,
        unit: String,
        module: DiagnosticSubsystem,
        operationId: String? = null,
        tags: Map<String, String> = emptyMap()
    )

    fun recordDuration(
        metricId: DiagnosticMetricId,
        durationMs: Long,
        operationId: String? = null,
        module: DiagnosticSubsystem = metricId.defaultModule,
        tags: Map<String, String> = emptyMap()
    )

    fun incrementCounter(
        counterName: String,
        delta: Long = 1L,
        module: DiagnosticSubsystem,
        operationId: String? = null,
        tags: Map<String, String> = emptyMap()
    ): Long

    fun performanceSnapshot(): DiagnosticPerformanceSnapshot

    suspend fun queryHistoricalMetrics(query: DiagnosticMetricQuery = DiagnosticMetricQuery()): List<DiagnosticMetricSample>

    suspend fun flushPendingPersistence() {}

    fun droppedSampleCount(): Long

    fun shutdown()
}

class DefaultMetricsCollector(
    private val storage: DiagnosticStorage? = null,
    private val maxInMemorySamples: Int = DEFAULT_MAX_HISTORY,
    channelCapacity: Int = DEFAULT_CHANNEL_CAPACITY,
    workerDispatcher: CoroutineDispatcher = Dispatchers.IO
) : MetricsCollector {

    private sealed interface PendingMetricItem {
        data class SampleItem(val sample: DiagnosticMetricSample) : PendingMetricItem
        data class CounterItem(val counter: DiagnosticCounterSnapshot) : PendingMetricItem
    }

    private val scope = CoroutineScope(workerDispatcher + SupervisorJob())
    private val closed = AtomicBoolean(false)
    private val droppedSamples = AtomicLong(0L)
    private val latestByName = ConcurrentHashMap<String, DiagnosticMetricSample>()
    private val countersMap = ConcurrentHashMap<String, AtomicLong>()
    private val counterMeta = ConcurrentHashMap<String, DiagnosticCounterSnapshot>()

    private val historyLock = Any()
    private val inMemoryHistory = ArrayDeque<DiagnosticMetricSample>(maxInMemorySamples.coerceAtLeast(32))

    private val _snapshotFlow = MutableStateFlow(DiagnosticPerformanceSnapshot())
    override val snapshotFlow: StateFlow<DiagnosticPerformanceSnapshot> = _snapshotFlow.asStateFlow()

    private val submittedCount = AtomicLong(0L)
    private val settledLock = Any()
    private var settledCount = 0L
    private val settledFlow = MutableStateFlow(0L)

    private fun markSettled(delta: Long) {
        if (delta <= 0L) return
        synchronized(settledLock) {
            settledCount += delta
            settledFlow.value = settledCount
        }
    }

    private val channel = Channel<PendingMetricItem>(
        capacity = channelCapacity.coerceAtLeast(64),
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    ) {
        droppedSamples.incrementAndGet()
        markSettled(1L)
    }

    init {
        scope.launch {
            val sampleBatch = ArrayList<DiagnosticMetricSample>(32)
            val counterBatch = LinkedHashMap<String, DiagnosticCounterSnapshot>()
            for (first in channel) {
                sampleBatch.clear()
                counterBatch.clear()
                var batchCount = 0L
                collectItem(first, sampleBatch, counterBatch)
                batchCount++
                while (sampleBatch.size < 32) {
                    val next = channel.tryReceive().getOrNull() ?: break
                    collectItem(next, sampleBatch, counterBatch)
                    batchCount++
                }
                try {
                    if (storage != null) {
                        if (sampleBatch.isNotEmpty()) {
                            runCatching { storage.insertMetrics(sampleBatch) }
                        }
                        if (counterBatch.isNotEmpty()) {
                            runCatching { storage.upsertCounters(counterBatch.values.toList()) }
                        }
                    }
                } finally {
                    markSettled(batchCount)
                }
            }
        }
    }

    private fun collectItem(
        item: PendingMetricItem,
        sampleBatch: MutableList<DiagnosticMetricSample>,
        counterBatch: MutableMap<String, DiagnosticCounterSnapshot>
    ) {
        when (item) {
            is PendingMetricItem.SampleItem -> sampleBatch.add(item.sample)
            is PendingMetricItem.CounterItem -> counterBatch[item.counter.counterName] = item.counter
        }
    }

    override fun recordGauge(
        metricId: DiagnosticMetricId,
        value: Double,
        operationId: String?,
        module: DiagnosticSubsystem,
        tags: Map<String, String>
    ) {
        if (!value.isFinite()) return
        submitSample(
            DiagnosticMetricSample(
                metricName = metricId.metricName,
                metricType = metricId.defaultType,
                value = value,
                unit = metricId.unit,
                module = module,
                operationId = operationId,
                tags = DiagnosticPrivacyFilter.sanitizeMap(tags)
            )
        )
    }

    override fun recordGauge(
        metricName: String,
        value: Double,
        unit: String,
        module: DiagnosticSubsystem,
        operationId: String?,
        tags: Map<String, String>
    ) {
        if (!value.isFinite() || metricName.isBlank()) return
        submitSample(
            DiagnosticMetricSample(
                metricName = DiagnosticPrivacyFilter.sanitizeText(metricName, 96),
                metricType = DiagnosticMetricType.GAUGE,
                value = value,
                unit = DiagnosticPrivacyFilter.sanitizeText(unit, 24),
                module = module,
                operationId = operationId,
                tags = DiagnosticPrivacyFilter.sanitizeMap(tags)
            )
        )
    }

    override fun recordDuration(
        metricId: DiagnosticMetricId,
        durationMs: Long,
        operationId: String?,
        module: DiagnosticSubsystem,
        tags: Map<String, String>
    ) {
        if (durationMs < 0L) return
        submitSample(
            DiagnosticMetricSample(
                metricName = metricId.metricName,
                metricType = DiagnosticMetricType.DURATION_MS,
                value = durationMs.toDouble(),
                unit = metricId.unit,
                module = module,
                operationId = operationId,
                tags = DiagnosticPrivacyFilter.sanitizeMap(tags)
            )
        )
    }

    override fun incrementCounter(
        counterName: String,
        delta: Long,
        module: DiagnosticSubsystem,
        operationId: String?,
        tags: Map<String, String>
    ): Long {
        val cleanName = DiagnosticPrivacyFilter.sanitizeText(counterName, 96)
        if (cleanName.isBlank()) return 0L
        val now = System.currentTimeMillis()
        val counter = countersMap.computeIfAbsent(cleanName) { AtomicLong(0L) }
        val newVal = counter.addAndGet(delta)
        val snapshot = DiagnosticCounterSnapshot(
            counterName = cleanName,
            module = module,
            value = newVal,
            updatedAtMs = now
        )
        counterMeta[cleanName] = snapshot
        submitSample(
            DiagnosticMetricSample(
                timestampMs = now,
                metricName = cleanName,
                metricType = DiagnosticMetricType.COUNTER,
                value = newVal.toDouble(),
                unit = "count",
                module = module,
                operationId = operationId,
                tags = DiagnosticPrivacyFilter.sanitizeMap(tags)
            )
        )
        if (!closed.get()) {
            submittedCount.incrementAndGet()
            val counterSent = channel.trySend(PendingMetricItem.CounterItem(snapshot))
            if (!counterSent.isSuccess) {
                markSettled(1L)
            }
        }
        publishSnapshot(now)
        return newVal
    }

    private fun submitSample(sample: DiagnosticMetricSample) {
        latestByName[sample.metricName] = sample
        synchronized(historyLock) {
            if (inMemoryHistory.size >= maxInMemorySamples.coerceAtLeast(32)) {
                inMemoryHistory.removeFirst()
            }
            inMemoryHistory.addLast(sample)
        }
        if (!closed.get()) {
            submittedCount.incrementAndGet()
            val sent = channel.trySend(PendingMetricItem.SampleItem(sample))
            if (!sent.isSuccess) {
                droppedSamples.incrementAndGet()
                markSettled(1L)
            }
        }
        publishSnapshot(sample.timestampMs)
    }

    private fun publishSnapshot(nowMs: Long) {
        _snapshotFlow.value = DiagnosticPerformanceSnapshot(
            capturedAtMs = nowMs,
            latestMetrics = latestByName.toMap(),
            counters = counterMeta.toMap()
        )
    }

    override fun performanceSnapshot(): DiagnosticPerformanceSnapshot = _snapshotFlow.value

    override suspend fun queryHistoricalMetrics(query: DiagnosticMetricQuery): List<DiagnosticMetricSample> {
        if (storage != null) {
            return storage.queryMetrics(query)
        }
        val filtered = synchronized(historyLock) {
            inMemoryHistory.filter { sample ->
                (query.metricName == null || sample.metricName == query.metricName) &&
                    (query.module == null || sample.module == query.module) &&
                    (query.operationId == null || sample.operationId == query.operationId) &&
                    (query.startTimeMs == null || sample.timestampMs >= query.startTimeMs) &&
                    (query.endTimeMs == null || sample.timestampMs <= query.endTimeMs)
            }
        }
        val ordered = if (query.ascending) {
            filtered.sortedBy { it.timestampMs }
        } else {
            filtered.sortedByDescending { it.timestampMs }
        }
        val safeOffset = query.offset.coerceAtLeast(0)
        val safeLimit = query.limit.coerceIn(1, 5_000)
        return ordered.drop(safeOffset).take(safeLimit)
    }

    override suspend fun flushPendingPersistence() {
        val targetSeq = submittedCount.get()
        val sampleBatch = ArrayList<DiagnosticMetricSample>()
        val counterBatch = LinkedHashMap<String, DiagnosticCounterSnapshot>()
        var drainedCount = 0L
        while (true) {
            val next = channel.tryReceive().getOrNull() ?: break
            collectItem(next, sampleBatch, counterBatch)
            drainedCount++
        }
        if (drainedCount > 0L) {
            try {
                val activeStorage = storage
                if (activeStorage != null) {
                    if (sampleBatch.isNotEmpty()) {
                        runCatching { activeStorage.insertMetrics(sampleBatch) }
                    }
                    if (counterBatch.isNotEmpty()) {
                        runCatching { activeStorage.upsertCounters(counterBatch.values.toList()) }
                    }
                }
            } finally {
                markSettled(drainedCount)
            }
        }
        if (!closed.get()) {
            val currentSettled = synchronized(settledLock) { settledCount }
            if (currentSettled < targetSeq) {
                withTimeoutOrNull(10_000L) {
                    settledFlow.first { it >= targetSeq || closed.get() }
                }
            }
        }
    }

    override fun droppedSampleCount(): Long = droppedSamples.get()

    override fun shutdown() {
        if (closed.compareAndSet(false, true)) {
            channel.close()
            synchronized(settledLock) {
                settledFlow.value = Long.MAX_VALUE
            }
            scope.cancel()
        }
    }

    companion object {
        const val DEFAULT_MAX_HISTORY = 512
        const val DEFAULT_CHANNEL_CAPACITY = 512
    }
}
