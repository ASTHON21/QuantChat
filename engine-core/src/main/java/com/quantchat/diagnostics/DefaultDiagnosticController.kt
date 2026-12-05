package com.quantchat.diagnostics

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe registry that preserves honest subsystem readiness:
 * registering a module never upgrades its state to PASS automatically.
 */
class DefaultDiagnosticRegistry : DiagnosticRegistry {

    private val modules = ConcurrentHashMap<DiagnosticSubsystem, DiagnosticModule>()
    private val _healthSnapshotFlow = MutableStateFlow(buildSnapshotMap())
    override val healthSnapshotFlow: StateFlow<Map<DiagnosticSubsystem, DiagnosticHealth>> =
        _healthSnapshotFlow.asStateFlow()

    override fun register(module: DiagnosticModule) {
        modules[module.subsystem] = module
        refreshHealth(module.subsystem)
    }

    override fun unregister(subsystem: DiagnosticSubsystem) {
        modules.remove(subsystem)
        refreshHealth(subsystem)
    }

    override fun isRegistered(subsystem: DiagnosticSubsystem): Boolean =
        modules.containsKey(subsystem)

    override fun getModule(subsystem: DiagnosticSubsystem): DiagnosticModule? =
        modules[subsystem]

    override fun healthOf(subsystem: DiagnosticSubsystem): DiagnosticHealth {
        val module = modules[subsystem]
            ?: return unregisteredHealth(subsystem)
        return runCatching {
            val reported = module.currentHealth()
            reported.copy(registered = true)
        }.getOrElse { err ->
            DiagnosticHealth(
                subsystem = subsystem,
                registered = true,
                initialized = false,
                status = DiagnosticResult.FAIL,
                capabilities = module.capabilities,
                lastErrorCode = DiagnosticErrorCode.INTERNAL_EXCEPTION,
                summary = "Health probe threw ${err::class.simpleName}: ${DiagnosticPrivacyFilter.sanitizeText(err.message ?: "unknown", 180)}",
                lastCheckedAtMs = System.currentTimeMillis()
            )
        }
    }

    override fun snapshotAllHealth(): Map<DiagnosticSubsystem, DiagnosticHealth> =
        buildSnapshotMap()

    override fun refreshHealth(subsystem: DiagnosticSubsystem?) {
        if (subsystem == null) {
            _healthSnapshotFlow.value = buildSnapshotMap()
            return
        }
        val current = _healthSnapshotFlow.value.toMutableMap()
        current[subsystem] = healthOf(subsystem)
        _healthSnapshotFlow.value = current
    }

    private fun buildSnapshotMap(): Map<DiagnosticSubsystem, DiagnosticHealth> =
        DiagnosticSubsystem.entries.associateWith { healthOf(it) }

    private fun unregisteredHealth(subsystem: DiagnosticSubsystem): DiagnosticHealth =
        DiagnosticHealth(
            subsystem = subsystem,
            registered = false,
            initialized = false,
            status = DiagnosticResult.NOT_AVAILABLE,
            capabilities = DiagnosticCapabilities(supportsSelfCheck = false, supportsAsyncEvents = false),
            lastErrorCode = DiagnosticErrorCode.NOT_INITIALIZED,
            summary = "${subsystem.displayName} is not registered"
        )
}

/**
 * Non-blocking, thread-safe coordinator collecting events asynchronously via a bounded Channel.
 * Inference and UI threads submit events via Channel.trySend without acquiring disk or lock bottlenecks.
 *
 * In P8-B, the background consumer additionally:
 * - Applies DiagnosticPrivacyFilter redaction to every event
 * - Persists event batches asynchronously to optional DiagnosticStorage (SQLite)
 * - Routes native/JNI/engine errors into optional rotating NativeLogFileManager
 * - Enforces retention bounds periodically off the caller thread
 */
class DefaultDiagnosticController(
    private val appVersion: String,
    private val runtimeVersion: String = "quantchat-runtime-1",
    private val deviceStateProvider: () -> DiagnosticDeviceState = { DiagnosticDeviceState() },
    override val registry: DiagnosticRegistry = DefaultDiagnosticRegistry(),
    override val storage: DiagnosticStorage? = null,
    override val metrics: MetricsCollector? = null,
    override val nativeLogManager: NativeLogFileManager? = null,
    private val retentionPolicy: DiagnosticRetentionPolicy = DiagnosticRetentionPolicy(),
    private val retentionCheckEveryEvents: Int = 200,
    private val maxInMemoryEvents: Int = DEFAULT_MAX_HISTORY,
    channelCapacity: Int = DEFAULT_CHANNEL_CAPACITY,
    consumerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : DiagnosticController {

    private val scope = CoroutineScope(consumerDispatcher + SupervisorJob())
    private val closed = AtomicBoolean(false)
    private val droppedCount = AtomicLong(0L)
    private val persistedSinceRetention = AtomicLong(0L)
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

    private val eventChannel = Channel<DiagnosticEvent>(
        capacity = channelCapacity.coerceAtLeast(32),
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    ) {
        droppedCount.incrementAndGet()
        markSettled(1L)
    }

    private val _events = MutableSharedFlow<DiagnosticEvent>(
        replay = 0,
        extraBufferCapacity = channelCapacity.coerceAtLeast(64),
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: SharedFlow<DiagnosticEvent> = _events.asSharedFlow()

    private val historyLock = Any()
    private val recentHistory = ArrayDeque<DiagnosticEvent>(maxInMemoryEvents.coerceAtLeast(16))
    private val nativeAdapters = CopyOnWriteArrayList<NativeDiagnosticAdapter>()

    init {
        scope.launch {
            val batch = ArrayList<DiagnosticEvent>(32)
            for (first in eventChannel) {
                batch.clear()
                batch.add(first)
                while (batch.size < 32) {
                    val next = eventChannel.tryReceive().getOrNull() ?: break
                    batch.add(next)
                }

                try {
                    synchronized(historyLock) {
                        val cap = maxInMemoryEvents.coerceAtLeast(16)
                        for (event in batch) {
                            if (recentHistory.size >= cap) {
                                recentHistory.removeFirst()
                            }
                            recentHistory.addLast(event)
                        }
                    }
                    for (event in batch) {
                        _events.tryEmit(event)
                    }

                    if (storage != null) {
                        val persistList = batch.toList()
                        withContext(ioDispatcher) {
                            runCatching { storage.insertEvents(persistList) }
                            val since = persistedSinceRetention.addAndGet(persistList.size.toLong())
                            if (retentionCheckEveryEvents > 0 && since >= retentionCheckEveryEvents) {
                                persistedSinceRetention.set(0L)
                                runCatching { storage.enforceRetention(retentionPolicy) }
                            }
                        }
                    }
                } finally {
                    markSettled(batch.size.toLong())
                }
            }
        }
    }

    override fun beginOperation(
        module: DiagnosticSubsystem,
        operationName: String,
        metadata: Map<String, String>
    ): DiagnosticOperationContext = DiagnosticOperationContext(
        rootModule = module,
        operationName = DiagnosticPrivacyFilter.sanitizeText(operationName, 96),
        metadata = DiagnosticPrivacyFilter.sanitizeMap(metadata)
    )

    override fun createEvent(
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode,
        operationContext: DiagnosticOperationContext?,
        durationMs: Long?,
        deviceState: DiagnosticDeviceState,
        diagnosticDetails: Map<String, String>
    ): DiagnosticEvent {
        val resolvedDeviceState = if (deviceState == DiagnosticDeviceState()) {
            runCatching { deviceStateProvider() }.getOrDefault(deviceState)
        } else {
            deviceState
        }
        val mergedDetails = if (operationContext == null || operationContext.metadata.isEmpty()) {
            diagnosticDetails
        } else {
            operationContext.metadata + diagnosticDetails
        }
        return DiagnosticPrivacyFilter.sanitizeEvent(
            DiagnosticEvent(
                operationId = operationContext?.operationId,
                module = module,
                eventType = eventType,
                severity = severity,
                result = result,
                errorCode = errorCode,
                durationMs = durationMs ?: operationContext?.elapsedMs(),
                appVersion = appVersion,
                runtimeVersion = runtimeVersion,
                deviceState = resolvedDeviceState,
                diagnosticDetails = mergedDetails
            )
        )
    }

    override fun tryRecord(event: DiagnosticEvent): Boolean {
        if (closed.get()) return false
        val clean = DiagnosticPrivacyFilter.sanitizeEvent(event)
        submittedCount.incrementAndGet()
        val sendResult = eventChannel.trySend(clean)
        if (!sendResult.isSuccess) {
            droppedCount.incrementAndGet()
            markSettled(1L)
            return false
        }
        if (shouldMirrorToNativeLog(clean)) {
            nativeLogManager?.tryLogNativeEvent(
                timestampMs = clean.timestamp,
                operationId = clean.operationId,
                module = clean.module,
                eventType = clean.eventType,
                severity = clean.severity,
                result = clean.result,
                errorCode = clean.errorCode,
                details = clean.diagnosticDetails
            )
        }
        return true
    }

    private fun shouldMirrorToNativeLog(event: DiagnosticEvent): Boolean {
        if (nativeLogManager == null) return false
        return event.module == DiagnosticSubsystem.GPU_VULKAN_BACKEND ||
            event.module == DiagnosticSubsystem.INFERENCE_ENGINE ||
            event.severity.ordinal >= DiagnosticSeverity.WARNING.ordinal ||
            event.errorCode != DiagnosticErrorCode.NONE
    }

    override fun record(
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode,
        operationContext: DiagnosticOperationContext?,
        durationMs: Long?,
        deviceState: DiagnosticDeviceState,
        diagnosticDetails: Map<String, String>
    ): DiagnosticEvent {
        val event = createEvent(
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
        tryRecord(event)
        return event
    }

    override fun recordImmediate(
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode,
        operationContext: DiagnosticOperationContext?,
        durationMs: Long?,
        deviceState: DiagnosticDeviceState,
        diagnosticDetails: Map<String, String>
    ): DiagnosticEvent {
        val clean = createEvent(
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
        if (!closed.get()) {
            synchronized(historyLock) {
                val cap = maxInMemoryEvents.coerceAtLeast(16)
                if (recentHistory.size >= cap) {
                    recentHistory.removeFirst()
                }
                recentHistory.addLast(clean)
            }
            _events.tryEmit(clean)
            if (shouldMirrorToNativeLog(clean)) {
                nativeLogManager?.tryLogNativeEvent(
                    timestampMs = clean.timestamp,
                    operationId = clean.operationId,
                    module = clean.module,
                    eventType = clean.eventType,
                    severity = clean.severity,
                    result = clean.result,
                    errorCode = clean.errorCode,
                    details = clean.diagnosticDetails
                )
            }
            storage?.insertEventsBlocking(listOf(clean))
        }
        return clean
    }

    override suspend fun flushPendingPersistence() {
        val targetSeq = submittedCount.get()
        val drained = ArrayList<DiagnosticEvent>()
        while (true) {
            val next = eventChannel.tryReceive().getOrNull() ?: break
            drained.add(next)
        }
        if (drained.isNotEmpty()) {
            try {
                synchronized(historyLock) {
                    val cap = maxInMemoryEvents.coerceAtLeast(16)
                    for (event in drained) {
                        if (recentHistory.size >= cap) {
                            recentHistory.removeFirst()
                        }
                        recentHistory.addLast(event)
                    }
                }
                for (event in drained) {
                    _events.tryEmit(event)
                }
                if (storage != null) {
                    withContext(ioDispatcher) {
                        runCatching { storage.insertEvents(drained) }
                    }
                }
            } finally {
                markSettled(drained.size.toLong())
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
        metrics?.flushPendingPersistence()
    }

    override fun recentEvents(limit: Int): List<DiagnosticEvent> {
        val clamped = limit.coerceAtLeast(0)
        if (clamped == 0) return emptyList()
        return synchronized(historyLock) {
            if (recentHistory.size <= clamped) {
                recentHistory.toList()
            } else {
                recentHistory.takeLast(clamped)
            }
        }
    }

    override suspend fun queryPersistedEvents(query: DiagnosticEventQuery): List<DiagnosticEvent> {
        if (storage != null) {
            return storage.queryEvents(query)
        }
        val ordered = synchronized(historyLock) {
            recentHistory.filter { e ->
                (query.startTimeMs == null || e.timestamp >= query.startTimeMs) &&
                    (query.endTimeMs == null || e.timestamp <= query.endTimeMs) &&
                    (query.module == null || e.module == query.module) &&
                    (query.severity == null || e.severity == query.severity) &&
                    (query.minSeverity == null || e.severity.ordinal >= query.minSeverity.ordinal) &&
                    (query.result == null || e.result == query.result) &&
                    (query.operationId == null || e.operationId == query.operationId) &&
                    (query.eventType == null || e.eventType == query.eventType)
            }
        }.let { list ->
            if (query.ascending) list.sortedBy { it.timestamp } else list.sortedByDescending { it.timestamp }
        }
        return ordered.drop(query.offset.coerceAtLeast(0)).take(query.limit.coerceIn(1, 5_000))
    }

    override suspend fun getOperationTimeline(operationId: String): OperationTimeline {
        if (storage != null) {
            return storage.getOperationTimeline(operationId)
        }
        val evts = queryPersistedEvents(DiagnosticEventQuery(operationId = operationId, ascending = true, limit = 2_000))
        val mets = metrics?.queryHistoricalMetrics(DiagnosticMetricQuery(operationId = operationId, ascending = true, limit = 2_000)).orEmpty()
        val minTs = listOfNotNull(evts.firstOrNull()?.timestamp, mets.firstOrNull()?.timestampMs).minOrNull()
        val maxTs = listOfNotNull(evts.lastOrNull()?.timestamp, mets.lastOrNull()?.timestampMs).maxOrNull()
        return OperationTimeline(
            operationId = operationId,
            rootModule = evts.firstOrNull()?.module ?: mets.firstOrNull()?.module,
            startedAtMs = minTs,
            endedAtMs = maxTs,
            totalDurationMs = if (minTs != null && maxTs != null) (maxTs - minTs).coerceAtLeast(0L) else null,
            events = evts,
            metrics = mets
        )
    }

    override fun registerSubsystem(module: DiagnosticModule) {
        registry.register(module)
        val current = module.currentHealth()
        record(
            module = module.subsystem,
            eventType = "subsystem_registered",
            severity = DiagnosticSeverity.INFO,
            result = current.status,
            errorCode = current.lastErrorCode ?: DiagnosticErrorCode.NONE,
            diagnosticDetails = mapOf(
                "initialized" to current.initialized.toString(),
                "summary" to current.summary
            )
        )
    }

    override fun refreshSubsystemHealth(subsystem: DiagnosticSubsystem?) {
        registry.refreshHealth(subsystem)
    }

    override fun registerNativeAdapter(adapter: NativeDiagnosticAdapter) {
        if (nativeAdapters.none { it.adapterId == adapter.adapterId }) {
            nativeAdapters.add(adapter)
        }
    }

    override fun drainNativeAdapters(operationContext: DiagnosticOperationContext?): Int {
        var total = 0
        for (adapter in nativeAdapters) {
            val drained = runCatching {
                adapter.drainPendingEvents(
                    appVersion = appVersion,
                    runtimeVersion = runtimeVersion,
                    fallbackOperationId = operationContext?.operationId
                )
            }.getOrDefault(emptyList())
            for (event in drained) {
                if (tryRecord(event)) total++
            }
        }
        return total
    }

    override fun droppedEventCount(): Long = droppedCount.get()

    override fun shutdown() {
        if (closed.compareAndSet(false, true)) {
            eventChannel.close()
            synchronized(settledLock) {
                settledFlow.value = Long.MAX_VALUE
            }
            scope.cancel()
            metrics?.shutdown()
            nativeLogManager?.shutdown()
            storage?.closeStorage()
        }
    }

    companion object {
        const val DEFAULT_MAX_HISTORY = 256
        const val DEFAULT_CHANNEL_CAPACITY = 512
    }
}
