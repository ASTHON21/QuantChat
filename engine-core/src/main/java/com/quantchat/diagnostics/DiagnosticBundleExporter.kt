package com.quantchat.diagnostics

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DiagnosticRuntimeInfo(
    val appVersion: String,
    val appVersionCode: Int,
    val runtimeVersion: String,
    val gitCommit: String?,
    val deviceManufacturer: String = Build.MANUFACTURER.orEmpty(),
    val deviceModel: String = Build.MODEL.orEmpty(),
    val androidRelease: String = Build.VERSION.RELEASE.orEmpty(),
    val androidSdkInt: Int = Build.VERSION.SDK_INT,
    val supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty(),
    val activeBackend: String = "unknown",
    val activeModelName: String? = null,
    val activeModelRole: String? = null
)

data class DiagnosticExportResult(
    val bundleDirectory: File,
    val zipFile: File?,
    val manifestFile: File,
    val eventCount: Int,
    val metricCount: Int,
    val nativeLogFileCount: Int,
    val totalBytes: Long
)

/**
 * Produces structured, privacy-sanitized JSON + native log diagnostic bundles
 * packaged cleanly for direct inspection or ZIP export.
 */
class DiagnosticBundleExporter(
    private val controller: DiagnosticController,
    private val storage: DiagnosticStorage?,
    private val metricsCollector: MetricsCollector?,
    private val nativeLogManager: NativeLogFileManager?
) {

    suspend fun exportBundle(
        outputDirectory: File,
        runtimeInfo: DiagnosticRuntimeInfo,
        eventQuery: DiagnosticEventQuery = DiagnosticEventQuery(limit = 1_000),
        metricQuery: DiagnosticMetricQuery = DiagnosticMetricQuery(limit = 1_000),
        zipOutputFile: File? = null
    ): DiagnosticExportResult = withContext(Dispatchers.IO) {
        if (!outputDirectory.exists()) {
            outputDirectory.mkdirs()
        }
        val exportedAtMs = System.currentTimeMillis()
        val rawEvents = storage?.queryEvents(eventQuery) ?: controller.recentEvents(eventQuery.limit)
        val sanitizedEvents = rawEvents.map { DiagnosticPrivacyFilter.sanitizeEvent(it) }
        val metrics = metricsCollector?.queryHistoricalMetrics(metricQuery).orEmpty()
        val perfSnapshot = metricsCollector?.performanceSnapshot() ?: DiagnosticPerformanceSnapshot()
        val subsystemHealth = controller.registry.snapshotAllHealth()
        val nativeLogFiles = nativeLogManager?.flushNowForExport().orEmpty()
        val sanitizedLogContents = nativeLogManager?.readSanitizedLines().orEmpty()

        val eventsFile = File(outputDirectory, "events.json")
        eventsFile.writeText(buildEventsJson(sanitizedEvents), Charsets.UTF_8)

        val metricsFile = File(outputDirectory, "metrics.json")
        metricsFile.writeText(buildMetricsJson(perfSnapshot, metrics), Charsets.UTF_8)

        val healthFile = File(outputDirectory, "subsystem_health.json")
        healthFile.writeText(buildHealthJson(subsystemHealth), Charsets.UTF_8)

        val runtimeFile = File(outputDirectory, "runtime_info.json")
        runtimeFile.writeText(buildRuntimeInfoJson(runtimeInfo, exportedAtMs), Charsets.UTF_8)

        val nativeLogsOutDir = File(outputDirectory, "native_logs").apply { mkdirs() }
        val exportedNativeNames = ArrayList<String>()
        for ((name, lines) in sanitizedLogContents) {
            val target = File(nativeLogsOutDir, name)
            target.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"), Charsets.UTF_8)
            exportedNativeNames.add(name)
        }
        // Also copy any native log files not already covered by sanitizedLogContents map safely
        for (src in nativeLogFiles) {
            if (src.name !in sanitizedLogContents && src.exists()) {
                val safeText = runCatching {
                    src.readLines(Charsets.UTF_8).joinToString("\n") {
                        DiagnosticPrivacyFilter.sanitizeText(it, 768)
                    }
                }.getOrDefault("")
                File(nativeLogsOutDir, src.name).writeText(safeText, Charsets.UTF_8)
                exportedNativeNames.add(src.name)
            }
        }

        val manifestFile = File(outputDirectory, "manifest.json")
        manifestFile.writeText(
            buildManifestJson(
                runtimeInfo = runtimeInfo,
                exportedAtMs = exportedAtMs,
                eventCount = sanitizedEvents.size,
                metricCount = metrics.size,
                nativeLogFiles = exportedNativeNames
            ),
            Charsets.UTF_8
        )

        if (zipOutputFile != null) {
            zipOutputFile.parentFile?.mkdirs()
            writeZipArchive(outputDirectory, zipOutputFile)
        }

        val totalBytes = listOf(eventsFile, metricsFile, healthFile, runtimeFile, manifestFile)
            .sumOf { it.length() } +
            (nativeLogsOutDir.listFiles()?.sumOf { it.length() } ?: 0L)

        DiagnosticExportResult(
            bundleDirectory = outputDirectory,
            zipFile = zipOutputFile,
            manifestFile = manifestFile,
            eventCount = sanitizedEvents.size,
            metricCount = metrics.size,
            nativeLogFileCount = exportedNativeNames.size,
            totalBytes = totalBytes
        )
    }

    private fun buildManifestJson(
        runtimeInfo: DiagnosticRuntimeInfo,
        exportedAtMs: Long,
        eventCount: Int,
        metricCount: Int,
        nativeLogFiles: List<String>
    ): String {
        val root = JSONObject().apply {
            put("bundle_schema_version", BUNDLE_SCHEMA_VERSION)
            put("exported_at_ms", exportedAtMs)
            put("app_version", runtimeInfo.appVersion)
            put("app_version_code", runtimeInfo.appVersionCode)
            put("runtime_version", runtimeInfo.runtimeVersion)
            put("git_commit", runtimeInfo.gitCommit ?: JSONObject.NULL)
            put("privacy_redaction_applied", true)
            put("event_count", eventCount)
            put("metric_count", metricCount)
            put("native_log_files", JSONArray(nativeLogFiles))
            put("bundle_files", JSONArray(listOf("manifest.json", "runtime_info.json", "subsystem_health.json", "events.json", "metrics.json")))
        }
        return root.toString(2)
    }

    private fun buildRuntimeInfoJson(info: DiagnosticRuntimeInfo, exportedAtMs: Long): String {
        val root = JSONObject().apply {
            put("captured_at_ms", exportedAtMs)
            put("app_version", info.appVersion)
            put("app_version_code", info.appVersionCode)
            put("runtime_version", info.runtimeVersion)
            put("git_commit", info.gitCommit ?: JSONObject.NULL)
            put("device", JSONObject().apply {
                put("manufacturer", info.deviceManufacturer)
                put("model", info.deviceModel)
                put("android_release", info.androidRelease)
                put("sdk_int", info.androidSdkInt)
                put("supported_abis", JSONArray(info.supportedAbis))
            })
            put("active_backend", info.activeBackend)
            put("active_model_name", info.activeModelName?.let { DiagnosticPrivacyFilter.sanitizeText(it, 128) } ?: JSONObject.NULL)
            put("active_model_role", info.activeModelRole ?: JSONObject.NULL)
        }
        return root.toString(2)
    }

    private fun buildHealthJson(healthMap: Map<DiagnosticSubsystem, DiagnosticHealth>): String {
        val arr = JSONArray()
        for (subsystem in DiagnosticSubsystem.entries) {
            val h = healthMap[subsystem] ?: continue
            arr.put(JSONObject().apply {
                put("subsystem", subsystem.id)
                put("display_name", subsystem.displayName)
                put("registered", h.registered)
                put("initialized", h.initialized)
                put("status", h.status.name)
                put("last_error_code", h.lastErrorCode?.code ?: JSONObject.NULL)
                put("summary", DiagnosticPrivacyFilter.sanitizeText(h.summary, 256))
                put("last_checked_at_ms", h.lastCheckedAtMs ?: JSONObject.NULL)
            })
        }
        return JSONObject().put("subsystems", arr).toString(2)
    }

    private fun buildEventsJson(events: List<DiagnosticEvent>): String {
        val arr = JSONArray()
        for (e in events) {
            val clean = DiagnosticPrivacyFilter.sanitizeEvent(e)
            arr.put(JSONObject().apply {
                put("timestamp", clean.timestamp)
                put("event_id", clean.eventId)
                put("operation_id", clean.operationId ?: JSONObject.NULL)
                put("module", clean.module.id)
                put("event_type", clean.eventType)
                put("severity", clean.severity.name)
                put("result", clean.result.name)
                put("error_code", clean.errorCode.code)
                put("duration_ms", clean.durationMs ?: JSONObject.NULL)
                put("app_version", clean.appVersion)
                put("runtime_version", clean.runtimeVersion)
                put("device_state", JSONObject().apply {
                    put("available_ram_mb", clean.deviceState.availableRamMb ?: JSONObject.NULL)
                    put("thermal_status_code", clean.deviceState.thermalStatusCode ?: JSONObject.NULL)
                    put("active_backend", clean.deviceState.activeBackend ?: JSONObject.NULL)
                    put("is_app_foreground", clean.deviceState.isAppForeground ?: JSONObject.NULL)
                })
                put("diagnostic_details", JSONObject().apply {
                    clean.diagnosticDetails.forEach { (k, v) -> put(k, v) }
                })
            })
        }
        return JSONObject().put("events", arr).toString(2)
    }

    private fun buildMetricsJson(
        snapshot: DiagnosticPerformanceSnapshot,
        history: List<DiagnosticMetricSample>
    ): String {
        val latestObj = JSONObject()
        snapshot.latestMetrics.forEach { (name, s) ->
            latestObj.put(name, JSONObject().apply {
                put("value", s.value)
                put("unit", s.unit)
                put("type", s.metricType.name)
                put("timestamp_ms", s.timestampMs)
                put("module", s.module.id)
            })
        }
        val countersObj = JSONObject()
        snapshot.counters.forEach { (name, c) ->
            countersObj.put(name, JSONObject().apply {
                put("value", c.value)
                put("module", c.module.id)
                put("updated_at_ms", c.updatedAtMs)
            })
        }
        val histArr = JSONArray()
        for (s in history) {
            histArr.put(JSONObject().apply {
                put("timestamp_ms", s.timestampMs)
                put("metric_name", s.metricName)
                put("metric_type", s.metricType.name)
                put("value", s.value)
                put("unit", s.unit)
                put("module", s.module.id)
                put("operation_id", s.operationId ?: JSONObject.NULL)
                put("tags", JSONObject().apply {
                    DiagnosticPrivacyFilter.sanitizeMap(s.tags).forEach { (k, v) -> put(k, v) }
                })
            })
        }
        return JSONObject().apply {
            put("snapshot_captured_at_ms", snapshot.capturedAtMs)
            put("latest", latestObj)
            put("counters", countersObj)
            put("samples", histArr)
        }.toString(2)
    }

    private fun writeZipArchive(sourceDir: File, zipFile: File) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            val files = sourceDir.walkTopDown().filter { it.isFile }.toList()
            val buf = ByteArray(8192)
            for (file in files) {
                if (file.canonicalPath == zipFile.canonicalPath) continue
                val rel = file.relativeTo(sourceDir).invariantSeparatorsPath
                zos.putNextEntry(ZipEntry(rel))
                FileInputStream(file).use { fis ->
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        zos.write(buf, 0, read)
                    }
                }
                zos.closeEntry()
            }
        }
    }

    companion object {
        const val BUNDLE_SCHEMA_VERSION = 1
    }
}
