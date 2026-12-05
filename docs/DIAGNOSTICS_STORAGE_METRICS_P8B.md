# QuantChat P8-B — Structured Logging, SQLite Persistence & Metrics Collection

**Version:** `v2.15.2.1` (`Build 19`)  
**Phase:** `P8-B` (Persistent Storage, Native/Kotlin Rotating Logging, Unified Metrics, Operation Correlation, Privacy Redaction & Diagnostic Export)

---

## 1. Persistent SQLite Schema (`SqliteDiagnosticStorage`)

- **Database file:** `quantchat_diagnostics.db` (WAL enabled via `onConfigure`)
- **Current Schema Version:** `2` (`v1 -> v2` incremental migration in `SQLiteOpenHelper.onUpgrade`)

### Tables
1. **`diagnostic_events`**
   - `id` (`INTEGER PRIMARY KEY AUTOINCREMENT`)
   - `event_id` (`TEXT NOT NULL UNIQUE`)
   - `timestamp_ms` (`INTEGER NOT NULL`)
   - `operation_id` (`TEXT`)
   - `module` (`TEXT NOT NULL`)
   - `event_type` (`TEXT NOT NULL`)
   - `severity` (`TEXT NOT NULL`)
   - `severity_rank` (`INTEGER NOT NULL`)
   - `result` (`TEXT NOT NULL`)
   - `error_code` (`TEXT NOT NULL`)
   - `duration_ms` (`INTEGER`)
   - `app_version` (`TEXT NOT NULL`)
   - `runtime_version` (`TEXT NOT NULL`)
   - `device_state_json` (`TEXT NOT NULL`)
   - `details_json` (`TEXT NOT NULL`)
   - Added in `v2`: `device_thermal_code` (`INTEGER`), `available_ram_mb` (`INTEGER`)
2. **`diagnostic_metrics`**
   - `id` (`INTEGER PRIMARY KEY AUTOINCREMENT`)
   - `timestamp_ms` (`INTEGER NOT NULL`)
   - `metric_name` (`TEXT NOT NULL`)
   - `metric_type` (`TEXT NOT NULL` — `GAUGE`, `COUNTER`, `DURATION_MS`)
   - `metric_value` (`REAL NOT NULL`)
   - `unit` (`TEXT NOT NULL`)
   - `module` (`TEXT NOT NULL`)
   - `operation_id` (`TEXT`)
   - `tags_json` (`TEXT NOT NULL`)
3. **`diagnostic_counters`** (added in `v2`)
   - `counter_name` (`TEXT PRIMARY KEY`), `module`, `counter_value`, `updated_at_ms`
4. **`diagnostic_schema_meta`** (added in `v2`)
   - `meta_key` (`TEXT PRIMARY KEY`), `meta_value`

### Query, Retention & Corruption Safety
- **Filtered Queries:** Time range (`startTimeMs`..`endTimeMs`), `module`, exact `severity` or `minSeverity`, `result`, `operationId`, `eventType`, ascending/descending order, and SQL `LIMIT ? OFFSET ?` pagination.
- **Operation Correlation:** `getOperationTimeline(operationId)` returns the merged ordered timeline of events + metric samples sharing that `operation_id`.
- **Bounded Growth (`DiagnosticRetentionPolicy`):** Enforces `maxAgeMs` (default 7 days), `maxEvents` (default 10,000), `maxMetrics` (default 20,000), and `maxDatabaseBytes` (default 16 MiB with WAL checkpoint + `VACUUM`).
- **Corruption Recovery:** Custom `DatabaseErrorHandler` + `SQLiteDatabaseCorruptException` recovery handler closes, cleans corrupted WAL/SHM/DB files, recreates the schema cleanly, and increments `recoveryCount` without crashing inference callers.

---

## 2. Non-Blocking Native & Engine Logging

- **C++ (`:engine-vulkan/src/main/cpp/quantchat_native_diagnostics.h` & `quantchat_vulkan_jni.cpp`)**:
  - Maintains lock-guarded bounded ring `NativeDiagBuffer` (`64` records) drained to Kotlin via `VulkanNativeDiagnosticAdapter`.
  - Runs an asynchronous background `std::thread` file writer (`quantchat_cpp_0.log` .. `quantchat_cpp_N.log`, bounded queue depth `256`) so model loading, JNI calls, and token streaming never block on disk I/O.
  - Captures JNI errors, model load/init failures, context overflow, batch allocation errors, prefill/decode failures, and KV session failures with `timestamp_ms` and propagated `operation_id`.
- **Kotlin (`NativeLogFileManager` in `:engine-core`)**:
  - Non-blocking `Channel(512, BufferOverflow.DROP_OLDEST)` flushed on `Dispatchers.IO` into rotating `quantchat_native_0.log` .. `quantchat_native_N.log` (default `512 KiB` × `3` files).
  - Tolerates invalid UTF-8 / NUL byte log corruption via `CodingErrorAction.REPLACE` and `DiagnosticPrivacyFilter`.

---

## 3. Canonical Metrics Catalog (`DiagnosticMetricId`)

All unavailable telemetry returns `null` and is omitted rather than fabricated:

| Metric Key | Type | Unit | Producer |
| :--- | :--- | :--- | :--- |
| `cpu_utilization_pct` | `GAUGE` | `%` | `CpuUtilizationSampler` via `RuntimeOrchestrator` |
| `memory_used_mb` | `GAUGE` | `MB` | `ProcessMemoryTelemetry` via `RuntimeOrchestrator` |
| `peak_memory_mb` | `GAUGE` | `MB` | `RuntimeOrchestrator` (max observed process memory) |
| `model_load_duration_ms` | `DURATION_MS` | `ms` | `RuntimeOrchestrator.loadModel` |
| `time_to_first_token_ms` | `DURATION_MS` | `ms` | `RuntimeOrchestrator.streamChat` |
| `prompt_processing_tps` | `GAUGE` | `tok/s` | `RuntimeOrchestrator.streamChat` (real prefill elapsed) |
| `generation_tps` | `GAUGE` | `tok/s` | `RuntimeOrchestrator.streamChat` (real generation elapsed) |
| `kv_cache_memory_mb` | `GAUGE` | `MB` | `RuntimeOrchestrator` (`SessionCacheEntry.sessionBytes`) |
| `gpu_backend_status` | `GAUGE` | `code` | `ResilientFailoverBackend` (`1.0` active, `0.0` fallback/off) |
| `thermal_status_code` | `GAUGE` | `level` | `RuntimeOrchestrator` (`PowerManager` status code) |
| `download_throughput_mbps` | `GAUGE` | `MB/s` | `QuantRuntimeHost` active transfer samples |
| `http_request_latency_ms` | `DURATION_MS` | `ms` | `LocalHttpServer` per-request handler |

> **Verification Note**: Kotlin SQLite storage, `NativeLogFileManager`, metrics collection, privacy redaction, and bundle export are verified by JVM/Robolectric tests (`Phase8_BStructuredLoggingAndMetricsTest`). The C++17 `quantchat_cpp_*.log` background writer requires NDK compilation (`enableNativeVulkanBuild=true`) and physical ARM64 runtime verification.

---

## 4. Privacy & Diagnostic Bundle Export

- **`DiagnosticPrivacyFilter`**: Redacts sensitive keys (`token`, `secret`, `password`, `api_key`, `authorization`, `hf_token`, `cookie`), private payload keys (`prompt`, `user_prompt`, `system_prompt`, `assistant_reply`, `chat_text`, `content`, `messages`), and inline `Bearer`, `Basic`, `hf_`, `sk-`, `qc_` tokens before SQLite insertion, native file output, and JSON export.
- **`DiagnosticBundleExporter`**: Exports `manifest.json`, `runtime_info.json` (app version/code, runtime version, Git commit, device ABI/OS/model), `subsystem_health.json`, `events.json`, `metrics.json`, and `native_logs/*` into a directory and optional `.zip` archive (`ZipOutputStream`).
