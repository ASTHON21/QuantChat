package com.quantchat.diagnostics

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Structured SQLite diagnostic persistence backing P8-B.
 *
 * Features:
 * - Batch transaction event & metric insertion on Dispatchers.IO
 * - Multi-criteria filtered & paginated queries (time range, module, severity, result, operation_id)
 * - Schema migration v1 -> v2 preserving existing rows
 * - Retention pruning by age, row caps, and database file size cap
 * - Corrupt database detection & clean recovery without crashing inference
 */
class SqliteDiagnosticStorage(
    context: Context,
    private val dbName: String = DEFAULT_DB_NAME
) : DiagnosticStorage {

    private val appContext = context.applicationContext
    private val dbMutex = Mutex()
    private val recoveryCounter = AtomicInteger(0)

    private val errorHandler = DatabaseErrorHandler { dbObj ->
        recoveryCounter.incrementAndGet()
        val path = runCatching { dbObj.path }.getOrNull()
        if (!path.isNullOrBlank()) {
            deleteDatabaseFiles(File(path))
        }
    }

    @Volatile
    private var helper: DiagnosticDbHelper = DiagnosticDbHelper(appContext, dbName, errorHandler)

    private class DiagnosticDbHelper(
        context: Context,
        name: String,
        errorHandler: DatabaseErrorHandler
    ) : SQLiteOpenHelper(context, name, null, SCHEMA_VERSION, errorHandler) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.enableWriteAheadLogging() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            createV1Schema(db)
            migrate1To2(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            var current = oldVersion
            if (current < 2 && newVersion >= 2) {
                migrate1To2(db)
                current = 2
            }
            if (current != newVersion) {
                recordSchemaMeta(db, newVersion)
            }
        }
    }

    override suspend fun insertEvents(events: List<DiagnosticEvent>) {
        if (events.isEmpty()) return
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                insertEventsInternalLocked(events)
            }
        }
    }

    override fun insertEventsBlocking(events: List<DiagnosticEvent>) {
        if (events.isEmpty()) return
        runCatching {
            runBlocking {
                dbMutex.withLock {
                    insertEventsInternalLocked(events)
                }
            }
        }
    }

    private fun insertEventsInternalLocked(events: List<DiagnosticEvent>) {
        withDbWrite { db ->
            db.beginTransaction()
            try {
                for (rawEvent in events) {
                    val event = DiagnosticPrivacyFilter.sanitizeEvent(rawEvent)
                    val values = ContentValues().apply {
                        put("event_id", event.eventId)
                        put("timestamp_ms", event.timestamp)
                        put("operation_id", event.operationId)
                        put("module", event.module.id)
                        put("event_type", event.eventType)
                        put("severity", event.severity.name)
                        put("severity_rank", event.severity.ordinal)
                        put("result", event.result.name)
                        put("error_code", event.errorCode.code)
                        if (event.durationMs != null) {
                            put("duration_ms", event.durationMs)
                        } else {
                            putNull("duration_ms")
                        }
                        put("app_version", event.appVersion)
                        put("runtime_version", event.runtimeVersion)
                        put("device_state_json", encodeDeviceStateJson(event.deviceState))
                        put("details_json", encodeMapJson(event.diagnosticDetails))
                        if (event.deviceState.thermalStatusCode != null) {
                            put("device_thermal_code", event.deviceState.thermalStatusCode)
                        } else {
                            putNull("device_thermal_code")
                        }
                        if (event.deviceState.availableRamMb != null) {
                            put("available_ram_mb", event.deviceState.availableRamMb)
                        } else {
                            putNull("available_ram_mb")
                        }
                    }
                    db.insertWithOnConflict(
                        TABLE_EVENTS,
                        null,
                        values,
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun insertMetrics(metrics: List<DiagnosticMetricSample>) {
        if (metrics.isEmpty()) return
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbWrite { db ->
                    db.beginTransaction()
                    try {
                        for (sample in metrics) {
                            if (!sample.value.isFinite()) continue
                            val cleanTags = DiagnosticPrivacyFilter.sanitizeMap(sample.tags)
                            val values = ContentValues().apply {
                                put("timestamp_ms", sample.timestampMs)
                                put("metric_name", DiagnosticPrivacyFilter.sanitizeText(sample.metricName, 96))
                                put("metric_type", sample.metricType.name)
                                put("metric_value", sample.value)
                                put("unit", DiagnosticPrivacyFilter.sanitizeText(sample.unit, 24))
                                put("module", sample.module.id)
                                put("operation_id", sample.operationId)
                                put("tags_json", encodeMapJson(cleanTags))
                            }
                            db.insert(TABLE_METRICS, null, values)
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            }
        }
    }

    override suspend fun upsertCounters(counters: List<DiagnosticCounterSnapshot>) {
        if (counters.isEmpty()) return
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbWrite { db ->
                    db.beginTransaction()
                    try {
                        for (c in counters) {
                            val values = ContentValues().apply {
                                put("counter_name", DiagnosticPrivacyFilter.sanitizeText(c.counterName, 96))
                                put("module", c.module.id)
                                put("counter_value", c.value)
                                put("updated_at_ms", c.updatedAtMs)
                            }
                            db.insertWithOnConflict(
                                TABLE_COUNTERS,
                                null,
                                values,
                                SQLiteDatabase.CONFLICT_REPLACE
                            )
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            }
        }
    }

    override suspend fun queryEvents(query: DiagnosticEventQuery): List<DiagnosticEvent> =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbRead(emptyList()) { db ->
                    val (whereSql, args) = buildEventWhere(query)
                    val orderDir = if (query.ascending) "ASC" else "DESC"
                    val safeLimit = query.limit.coerceIn(1, 5_000)
                    val safeOffset = query.offset.coerceAtLeast(0)
                    val sql = buildString {
                        append("SELECT event_id, timestamp_ms, operation_id, module, event_type, severity, result, error_code, duration_ms, app_version, runtime_version, device_state_json, details_json ")
                        append("FROM $TABLE_EVENTS ")
                        if (whereSql.isNotEmpty()) append("WHERE $whereSql ")
                        append("ORDER BY timestamp_ms $orderDir, id $orderDir ")
                        append("LIMIT ? OFFSET ?")
                    }
                    val fullArgs = (args + safeLimit.toString() + safeOffset.toString()).toTypedArray()
                    val result = ArrayList<DiagnosticEvent>()
                    db.rawQuery(sql, fullArgs).use { cursor ->
                        while (cursor.moveToNext()) {
                            val eventId = cursor.getString(0)
                            val ts = cursor.getLong(1)
                            val opId = if (cursor.isNull(2)) null else cursor.getString(2)
                            val mod = DiagnosticSubsystem.fromId(cursor.getString(3))
                                ?: DiagnosticSubsystem.INFERENCE_ENGINE
                            val eventType = cursor.getString(4)
                            val severity = runCatching {
                                DiagnosticSeverity.valueOf(cursor.getString(5))
                            }.getOrDefault(DiagnosticSeverity.INFO)
                            val res = runCatching {
                                DiagnosticResult.valueOf(cursor.getString(6))
                            }.getOrDefault(DiagnosticResult.NOT_TESTED)
                            val errCode = DiagnosticErrorCode.fromCode(cursor.getString(7))
                            val dur = if (cursor.isNull(8)) null else cursor.getLong(8)
                            val appVer = cursor.getString(9).orEmpty()
                            val rtVer = cursor.getString(10).orEmpty()
                            val devState = decodeDeviceStateJson(
                                if (cursor.isNull(11)) "" else cursor.getString(11)
                            )
                            val details = decodeMapJson(
                                if (cursor.isNull(12)) "" else cursor.getString(12)
                            )
                            result.add(
                                DiagnosticEvent(
                                    timestamp = ts,
                                    eventId = eventId,
                                    operationId = opId,
                                    module = mod,
                                    eventType = eventType,
                                    severity = severity,
                                    result = res,
                                    errorCode = errCode,
                                    durationMs = dur,
                                    appVersion = appVer,
                                    runtimeVersion = rtVer,
                                    deviceState = devState,
                                    diagnosticDetails = details
                                )
                            )
                        }
                    }
                    result
                }
            }
        }

    override suspend fun countEvents(query: DiagnosticEventQuery): Long =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbRead(0L) { db ->
                    val (whereSql, args) = buildEventWhere(query)
                    val sql = buildString {
                        append("SELECT COUNT(*) FROM $TABLE_EVENTS ")
                        if (whereSql.isNotEmpty()) append("WHERE $whereSql")
                    }
                    db.rawQuery(sql, args.toTypedArray()).use { c ->
                        if (c.moveToFirst()) c.getLong(0) else 0L
                    }
                }
            }
        }

    override suspend fun queryMetrics(query: DiagnosticMetricQuery): List<DiagnosticMetricSample> =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbRead(emptyList()) { db ->
                    val clauses = ArrayList<String>()
                    val args = ArrayList<String>()
                    if (query.metricName != null) {
                        clauses.add("metric_name = ?")
                        args.add(query.metricName)
                    }
                    if (query.module != null) {
                        clauses.add("module = ?")
                        args.add(query.module.id)
                    }
                    if (query.operationId != null) {
                        clauses.add("operation_id = ?")
                        args.add(query.operationId)
                    }
                    if (query.startTimeMs != null) {
                        clauses.add("timestamp_ms >= ?")
                        args.add(query.startTimeMs.toString())
                    }
                    if (query.endTimeMs != null) {
                        clauses.add("timestamp_ms <= ?")
                        args.add(query.endTimeMs.toString())
                    }
                    val orderDir = if (query.ascending) "ASC" else "DESC"
                    val safeLimit = query.limit.coerceIn(1, 5_000)
                    val safeOffset = query.offset.coerceAtLeast(0)
                    val sql = buildString {
                        append("SELECT timestamp_ms, metric_name, metric_type, metric_value, unit, module, operation_id, tags_json ")
                        append("FROM $TABLE_METRICS ")
                        if (clauses.isNotEmpty()) append("WHERE ${clauses.joinToString(" AND ")} ")
                        append("ORDER BY timestamp_ms $orderDir, id $orderDir ")
                        append("LIMIT ? OFFSET ?")
                    }
                    val fullArgs = (args + safeLimit.toString() + safeOffset.toString()).toTypedArray()
                    val out = ArrayList<DiagnosticMetricSample>()
                    db.rawQuery(sql, fullArgs).use { c ->
                        while (c.moveToNext()) {
                            out.add(
                                DiagnosticMetricSample(
                                    timestampMs = c.getLong(0),
                                    metricName = c.getString(1),
                                    metricType = runCatching {
                                        DiagnosticMetricType.valueOf(c.getString(2))
                                    }.getOrDefault(DiagnosticMetricType.GAUGE),
                                    value = c.getDouble(3),
                                    unit = c.getString(4).orEmpty(),
                                    module = DiagnosticSubsystem.fromId(c.getString(5))
                                        ?: DiagnosticSubsystem.INFERENCE_ENGINE,
                                    operationId = if (c.isNull(6)) null else c.getString(6),
                                    tags = decodeMapJson(if (c.isNull(7)) "" else c.getString(7))
                                )
                            )
                        }
                    }
                    out
                }
            }
        }

    override suspend fun loadCounters(): List<DiagnosticCounterSnapshot> =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbRead(emptyList()) { db ->
                    val out = ArrayList<DiagnosticCounterSnapshot>()
                    db.rawQuery(
                        "SELECT counter_name, module, counter_value, updated_at_ms FROM $TABLE_COUNTERS ORDER BY counter_name ASC",
                        null
                    ).use { c ->
                        while (c.moveToNext()) {
                            out.add(
                                DiagnosticCounterSnapshot(
                                    counterName = c.getString(0),
                                    module = DiagnosticSubsystem.fromId(c.getString(1))
                                        ?: DiagnosticSubsystem.INFERENCE_ENGINE,
                                    value = c.getLong(2),
                                    updatedAtMs = c.getLong(3)
                                )
                            )
                        }
                    }
                    out
                }
            }
        }

    override suspend fun getOperationTimeline(operationId: String): OperationTimeline {
        val events = queryEvents(
            DiagnosticEventQuery(
                operationId = operationId,
                limit = 2_000,
                offset = 0,
                ascending = true
            )
        )
        val metrics = queryMetrics(
            DiagnosticMetricQuery(
                operationId = operationId,
                limit = 2_000,
                offset = 0,
                ascending = true
            )
        )
        val minTs = listOfNotNull(events.firstOrNull()?.timestamp, metrics.firstOrNull()?.timestampMs).minOrNull()
        val maxTs = listOfNotNull(events.lastOrNull()?.timestamp, metrics.lastOrNull()?.timestampMs).maxOrNull()
        val duration = if (minTs != null && maxTs != null) (maxTs - minTs).coerceAtLeast(0L) else null
        return OperationTimeline(
            operationId = operationId,
            rootModule = events.firstOrNull()?.module ?: metrics.firstOrNull()?.module,
            startedAtMs = minTs,
            endedAtMs = maxTs,
            totalDurationMs = duration,
            events = events,
            metrics = metrics
        )
    }

    override suspend fun enforceRetention(
        policy: DiagnosticRetentionPolicy,
        nowMs: Long
    ): RetentionCleanupReport = withContext(Dispatchers.IO) {
        dbMutex.withLock {
            withDbWriteReport(RetentionCleanupReport()) { db ->
                var expiredEvents = 0
                var overflowEvents = 0
                var expiredMetrics = 0
                var overflowMetrics = 0
                var trimmedForSize = 0

                if (policy.maxAgeMs > 0L) {
                    val cutoff = (nowMs - policy.maxAgeMs).coerceAtLeast(0L)
                    expiredEvents = db.delete(TABLE_EVENTS, "timestamp_ms < ?", arrayOf(cutoff.toString()))
                    expiredMetrics = db.delete(TABLE_METRICS, "timestamp_ms < ?", arrayOf(cutoff.toString()))
                }

                if (policy.maxEvents >= 0) {
                    val total = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_EVENTS")
                    val excess = (total - policy.maxEvents).coerceAtLeast(0L)
                    if (excess > 0L) {
                        db.execSQL(
                            "DELETE FROM $TABLE_EVENTS WHERE id IN (SELECT id FROM $TABLE_EVENTS ORDER BY timestamp_ms ASC, id ASC LIMIT ?)",
                            arrayOf(excess)
                        )
                        overflowEvents = excess.toInt()
                    }
                }

                if (policy.maxMetrics >= 0) {
                    val totalM = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_METRICS")
                    val excessM = (totalM - policy.maxMetrics).coerceAtLeast(0L)
                    if (excessM > 0L) {
                        db.execSQL(
                            "DELETE FROM $TABLE_METRICS WHERE id IN (SELECT id FROM $TABLE_METRICS ORDER BY timestamp_ms ASC, id ASC LIMIT ?)",
                            arrayOf(excessM)
                        )
                        overflowMetrics = excessM.toInt()
                    }
                }

                if (policy.maxDatabaseBytes > 0L) {
                    var currentBytes = measureDatabaseBytesLocked()
                    var guard = 0
                    while (currentBytes > policy.maxDatabaseBytes && guard < 10) {
                        guard++
                        val totalE = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_EVENTS")
                        val totalM = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_METRICS")
                        if (totalE == 0L && totalM == 0L) break
                        val trimE = (totalE / 4L).coerceAtLeast(if (totalE > 0L) 1L else 0L)
                        val trimM = (totalM / 4L).coerceAtLeast(if (totalM > 0L) 1L else 0L)
                        if (trimE > 0L) {
                            db.execSQL(
                                "DELETE FROM $TABLE_EVENTS WHERE id IN (SELECT id FROM $TABLE_EVENTS ORDER BY timestamp_ms ASC, id ASC LIMIT ?)",
                                arrayOf(trimE)
                            )
                            trimmedForSize += trimE.toInt()
                        }
                        if (trimM > 0L) {
                            db.execSQL(
                                "DELETE FROM $TABLE_METRICS WHERE id IN (SELECT id FROM $TABLE_METRICS ORDER BY timestamp_ms ASC, id ASC LIMIT ?)",
                                arrayOf(trimM)
                            )
                            trimmedForSize += trimM.toInt()
                        }
                        runCatching { db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).close() }
                        runCatching { db.execSQL("VACUUM") }
                        currentBytes = measureDatabaseBytesLocked()
                    }
                }

                RetentionCleanupReport(
                    deletedExpiredEvents = expiredEvents,
                    deletedOverflowEvents = overflowEvents,
                    deletedExpiredMetrics = expiredMetrics,
                    deletedOverflowMetrics = overflowMetrics,
                    trimmedForSizeBytes = trimmedForSize
                )
            }
        }
    }

    override suspend fun stats(): DiagnosticStorageStats = withContext(Dispatchers.IO) {
        dbMutex.withLock {
            withDbRead(
                DiagnosticStorageStats(
                    eventCount = 0L,
                    metricCount = 0L,
                    counterCount = 0L,
                    databaseBytes = 0L,
                    oldestEventMs = null,
                    newestEventMs = null,
                    schemaVersion = SCHEMA_VERSION,
                    recoveryCount = recoveryCounter.get()
                )
            ) { db ->
                val events = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_EVENTS")
                val metrics = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_METRICS")
                val counters = scalarLong(db, "SELECT COUNT(*) FROM $TABLE_COUNTERS")
                var oldest: Long? = null
                var newest: Long? = null
                db.rawQuery("SELECT MIN(timestamp_ms), MAX(timestamp_ms) FROM $TABLE_EVENTS", null).use { c ->
                    if (c.moveToFirst()) {
                        if (!c.isNull(0)) oldest = c.getLong(0)
                        if (!c.isNull(1)) newest = c.getLong(1)
                    }
                }
                DiagnosticStorageStats(
                    eventCount = events,
                    metricCount = metrics,
                    counterCount = counters,
                    databaseBytes = measureDatabaseBytesLocked(),
                    oldestEventMs = oldest,
                    newestEventMs = newest,
                    schemaVersion = db.version,
                    recoveryCount = recoveryCounter.get()
                )
            }
        }
    }

    override suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                withDbWrite { db ->
                    db.delete(TABLE_EVENTS, null, null)
                    db.delete(TABLE_METRICS, null, null)
                    db.delete(TABLE_COUNTERS, null, null)
                }
            }
        }
    }

    override fun closeStorage() {
        runCatching { helper.close() }
    }

    private fun buildEventWhere(query: DiagnosticEventQuery): Pair<String, List<String>> {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        if (query.startTimeMs != null) {
            clauses.add("timestamp_ms >= ?")
            args.add(query.startTimeMs.toString())
        }
        if (query.endTimeMs != null) {
            clauses.add("timestamp_ms <= ?")
            args.add(query.endTimeMs.toString())
        }
        if (query.module != null) {
            clauses.add("module = ?")
            args.add(query.module.id)
        }
        if (query.severity != null) {
            clauses.add("severity = ?")
            args.add(query.severity.name)
        }
        if (query.minSeverity != null) {
            clauses.add("severity_rank >= ?")
            args.add(query.minSeverity.ordinal.toString())
        }
        if (query.result != null) {
            clauses.add("result = ?")
            args.add(query.result.name)
        }
        if (query.operationId != null) {
            clauses.add("operation_id = ?")
            args.add(query.operationId)
        }
        if (query.eventType != null) {
            clauses.add("event_type = ?")
            args.add(query.eventType)
        }
        return clauses.joinToString(" AND ") to args
    }

    private fun measureDatabaseBytesLocked(): Long {
        val dbFile = appContext.getDatabasePath(dbName)
        val walFile = File("${dbFile.absolutePath}-wal")
        val shmFile = File("${dbFile.absolutePath}-shm")
        return listOf(dbFile, walFile, shmFile).sumOf { f -> if (f.exists()) f.length() else 0L }
    }

    private fun scalarLong(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    private inline fun withDbWrite(block: (SQLiteDatabase) -> Unit) {
        val beforeRecovery = recoveryCounter.get()
        try {
            val db = helper.writableDatabase
            if (!db.isOpen || recoveryCounter.get() > beforeRecovery) {
                reopenFreshHelperLocked(incrementRecovery = false)
                block(helper.writableDatabase)
            } else {
                block(db)
            }
        } catch (e: Exception) {
            if (isCorruptionError(e) || recoveryCounter.get() > beforeRecovery) {
                reopenFreshHelperLocked(incrementRecovery = recoveryCounter.get() == beforeRecovery)
                runCatching { block(helper.writableDatabase) }
            }
            // Do not crash inference callers if storage fails unexpectedly.
        }
    }

    private inline fun <T> withDbWriteReport(default: T, block: (SQLiteDatabase) -> T): T {
        val beforeRecovery = recoveryCounter.get()
        return try {
            val db = helper.writableDatabase
            if (!db.isOpen || recoveryCounter.get() > beforeRecovery) {
                reopenFreshHelperLocked(incrementRecovery = false)
                block(helper.writableDatabase)
            } else {
                block(db)
            }
        } catch (e: Exception) {
            if (isCorruptionError(e) || recoveryCounter.get() > beforeRecovery) {
                reopenFreshHelperLocked(incrementRecovery = recoveryCounter.get() == beforeRecovery)
                runCatching { block(helper.writableDatabase) }.getOrDefault(default)
            } else {
                default
            }
        }
    }

    private inline fun <T> withDbRead(default: T, block: (SQLiteDatabase) -> T): T {
        val beforeRecovery = recoveryCounter.get()
        return try {
            val db = helper.readableDatabase
            if (!db.isOpen || recoveryCounter.get() > beforeRecovery) {
                reopenFreshHelperLocked(incrementRecovery = false)
                block(helper.readableDatabase)
            } else {
                block(db)
            }
        } catch (e: Exception) {
            if (isCorruptionError(e) || recoveryCounter.get() > beforeRecovery) {
                reopenFreshHelperLocked(incrementRecovery = recoveryCounter.get() == beforeRecovery)
                runCatching { block(helper.readableDatabase) }.getOrDefault(default)
            } else {
                default
            }
        }
    }

    private fun isCorruptionError(error: Throwable): Boolean {
        if (error is SQLiteDatabaseCorruptException) return true
        val msg = error.message?.lowercase().orEmpty()
        return msg.contains("corrupt") ||
            msg.contains("not a database") ||
            msg.contains("malformed")
    }

    private fun reopenFreshHelperLocked(incrementRecovery: Boolean) {
        if (incrementRecovery) {
            recoveryCounter.incrementAndGet()
        }
        runCatching { helper.close() }
        deleteDatabaseFiles(appContext.getDatabasePath(dbName))
        helper = DiagnosticDbHelper(appContext, dbName, errorHandler)
    }

    private fun deleteDatabaseFiles(mainFile: File) {
        runCatching { mainFile.delete() }
        runCatching { File("${mainFile.absolutePath}-wal").delete() }
        runCatching { File("${mainFile.absolutePath}-shm").delete() }
        runCatching { File("${mainFile.absolutePath}-journal").delete() }
    }

    private fun encodeMapJson(map: Map<String, String>): String {
        if (map.isEmpty()) return "{}"
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun decodeMapJson(raw: String): Map<String, String> {
        if (raw.isBlank() || raw == "{}") return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                map[key] = obj.optString(key, "")
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun encodeDeviceStateJson(state: DiagnosticDeviceState): String {
        val obj = JSONObject().apply {
            state.availableRamMb?.let { put("availableRamMb", it) }
            state.thermalStatusCode?.let { put("thermalStatusCode", it) }
            state.activeBackend?.let { put("activeBackend", it) }
            state.isAppForeground?.let { put("isAppForeground", it) }
            state.networkAvailable?.let { put("networkAvailable", it) }
            if (state.attributes.isNotEmpty()) {
                val attrObj = JSONObject()
                state.attributes.forEach { (k, v) -> attrObj.put(k, v) }
                put("attributes", attrObj)
            }
        }
        return obj.toString()
    }

    private fun decodeDeviceStateJson(raw: String): DiagnosticDeviceState {
        if (raw.isBlank() || raw == "{}") return DiagnosticDeviceState()
        return runCatching {
            val obj = JSONObject(raw)
            val attrs = if (obj.has("attributes")) {
                val aObj = obj.getJSONObject("attributes")
                val m = LinkedHashMap<String, String>()
                val keys = aObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    m[k] = aObj.optString(k, "")
                }
                m
            } else {
                emptyMap()
            }
            DiagnosticDeviceState(
                availableRamMb = if (obj.has("availableRamMb")) obj.getLong("availableRamMb") else null,
                thermalStatusCode = if (obj.has("thermalStatusCode")) obj.getInt("thermalStatusCode") else null,
                activeBackend = if (obj.has("activeBackend")) obj.optString("activeBackend") else null,
                isAppForeground = if (obj.has("isAppForeground")) obj.getBoolean("isAppForeground") else null,
                networkAvailable = if (obj.has("networkAvailable")) obj.getBoolean("networkAvailable") else null,
                attributes = attrs
            )
        }.getOrDefault(DiagnosticDeviceState())
    }

    companion object {
        const val DEFAULT_DB_NAME = "quantchat_diagnostics.db"
        const val SCHEMA_VERSION = 2

        const val TABLE_EVENTS = "diagnostic_events"
        const val TABLE_METRICS = "diagnostic_metrics"
        const val TABLE_COUNTERS = "diagnostic_counters"
        const val TABLE_SCHEMA_META = "diagnostic_schema_meta"

        fun createV1Schema(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_EVENTS (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_id TEXT NOT NULL UNIQUE,
                    timestamp_ms INTEGER NOT NULL,
                    operation_id TEXT,
                    module TEXT NOT NULL,
                    event_type TEXT NOT NULL,
                    severity TEXT NOT NULL,
                    severity_rank INTEGER NOT NULL,
                    result TEXT NOT NULL,
                    error_code TEXT NOT NULL,
                    duration_ms INTEGER,
                    app_version TEXT NOT NULL,
                    runtime_version TEXT NOT NULL,
                    device_state_json TEXT NOT NULL,
                    details_json TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_time ON $TABLE_EVENTS(timestamp_ms)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_module_time ON $TABLE_EVENTS(module, timestamp_ms)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_severity_time ON $TABLE_EVENTS(severity_rank, timestamp_ms)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_op_id ON $TABLE_EVENTS(operation_id)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_METRICS (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    timestamp_ms INTEGER NOT NULL,
                    metric_name TEXT NOT NULL,
                    metric_type TEXT NOT NULL,
                    metric_value REAL NOT NULL,
                    unit TEXT NOT NULL,
                    module TEXT NOT NULL,
                    operation_id TEXT,
                    tags_json TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_metrics_time ON $TABLE_METRICS(timestamp_ms)")
        }

        fun migrate1To2(db: SQLiteDatabase) {
            runCatching { db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN device_thermal_code INTEGER") }
            runCatching { db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN available_ram_mb INTEGER") }

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_COUNTERS (
                    counter_name TEXT PRIMARY KEY,
                    module TEXT NOT NULL,
                    counter_value INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_SCHEMA_META (
                    meta_key TEXT PRIMARY KEY,
                    meta_value TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_op_time ON $TABLE_EVENTS(operation_id, timestamp_ms)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_metrics_name_time ON $TABLE_METRICS(metric_name, timestamp_ms)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_metrics_op ON $TABLE_METRICS(operation_id)")
            recordSchemaMeta(db, 2)
        }

        private fun recordSchemaMeta(db: SQLiteDatabase, version: Int) {
            val now = System.currentTimeMillis().toString()
            db.execSQL(
                "INSERT OR REPLACE INTO $TABLE_SCHEMA_META(meta_key, meta_value) VALUES('schema_version', ?)",
                arrayOf(version.toString())
            )
            db.execSQL(
                "INSERT OR REPLACE INTO $TABLE_SCHEMA_META(meta_key, meta_value) VALUES('last_migrated_at_ms', ?)",
                arrayOf(now)
            )
        }
    }
}
