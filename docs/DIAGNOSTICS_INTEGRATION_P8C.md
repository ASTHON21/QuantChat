# QuantChat P8-C — Application-Wide Automated Diagnostics Integration

**Release Alignment**: `v2.15.3.1` (Build `20`) — Diagnostics Axis `2 -> 3`  
**Scope**: Automatic instrumentation of runtime subsystems, `operation_id` + multi-agent `workflow_id` correlation, immediate high-risk crash/thermal/FGS persistence (`recordImmediate`), and strict privacy filtering.  
**Out of Scope (Stopped at P8-C)**: P8-D UI diagnostic dashboard/screens and automated self-healing loops.

---

## 1. Instrumented Subsystems & Coverage

| # | Subsystem (`DiagnosticSubsystem`) | Primary Files Instrumented | Key Events & Metrics Recorded | Notes & Limitations |
|---|---|---|---|---|
| 1 | `CPU_MANAGER` | `HardwareCapabilityManager.kt`, `RuntimeOrchestrator.kt` | `cpu_topology_probed` (`affinity_control_supported=false`, `frequency_control_supported=false`), `schedule_config_updated`, `CPU_UTILIZATION_PCT` | Non-root Android prohibits CPU core affinity pinning & clock frequency scaling; cleanly flagged `false`. |
| 2 | `GPU_VULKAN_BACKEND` | `ResilientFailoverBackend.kt`, `VulkanLlamaBackend.kt`, `RuntimeOrchestrator.kt` | `vulkan_probe_completed` (driver/vendor/API/heap), `gpu_buffer_allocation_test`, `gpu_offload_configured`, `gpu_backend_initialized`, `gpu_backend_load_failed`, `gpu_context_created`, `gpu_inference_failed`, `gpu_resources_released`, `cpu_fallback_triggered`, `GPU_BACKEND_STATUS` | Actual inference backend (`VULKAN_GPU` vs `CPU`) stamped as `actual_backend` on every inference event. Native C++ NDK Vulkan build requires `enableNativeVulkanBuild=true` and physical Vulkan hardware for runtime verification. |
| 3 | `MEMORY_MANAGER` | `RuntimeOrchestrator.kt`, `LlamaCppBackend.kt` | `memory_snapshot_before`, `memory_snapshot_after`, `memory_pressure_detected`, `model_load_blocked_admission` (`INSUFFICIENT_MEMORY`), `memory_allocation_failed` (`OutOfMemoryError` via `recordImmediate`), `MEMORY_USED_MB`, `PEAK_MEMORY_MB` | `PEAK_MEMORY_MB` tracks max observed process footprint across load/inference/unload lifecycles. |
| 4 | `THERMAL_MANAGER` | `HardwareCapabilityManager.kt`, `RuntimeOrchestrator.kt`, `ModelMaintenanceWorker.kt` | `thermal_monitoring_started` (`NOT_AVAILABLE` when `PowerManager` thermal API is unsupported vs `PASS` when supported), `thermal_status_changed` (`CRITICAL` uses `recordImmediate`), `thermal_thread_downshift`, `thermal_protection_action` (`recordImmediate` on CRITICAL), `model_load_blocked_thermal`, `inference_blocked_thermal`, `THERMAL_STATUS_CODE` | Explicitly distinguishes unsupported thermal API (`ThermalSeverity.UNAVAILABLE`) from real `NOMINAL`. |
| 5 | `INFERENCE_ENGINE` | `LlamaCppBackend.kt`, `VulkanLlamaBackend.kt`, `ResilientFailoverBackend.kt`, `RuntimeOrchestrator.kt` | `engine_initialized`, `cpu_engine_initialized`, `model_load_started`/`completed`/`failed`, `context_created`, `model_unload_completed`, `resources_released`, `tokenization_completed`/`failed`, `detokenization_completed`/`failed`, `tokenization_round_trip_completed`, `context_budget_failed`, `inference_rejected_unsupported_role`, `inference_started`, `prompt_processed`, `inference_completed`, `inference_stopped`, `inference_cancelled`, `inference_failed`, `native_cpu_backend_init_exception`, `native_cpu_model_load_failed`, `native_cpu_inference_failed`, `embedding_completed`/`failed`, `benchmark_*`, `calibration_*`, metrics (`MODEL_LOAD_DURATION_MS`, `TIME_TO_FIRST_TOKEN_MS`, `PROMPT_PROCESSING_TPS`, `GENERATION_TPS`) | Never records private prompts, chat history, or generated text in event details or metrics. |
| 6 | `SESSION_MANAGER` | `SessionCacheManager.kt`, `RuntimeOrchestrator.kt` | `session_snapshot_absent`, `session_corrupted` (`LEGACY_FORMAT`, `MISSING_MANIFEST`, `CORRUPT_MANIFEST`), `session_compatibility_failed` (`SCHEMA_MISMATCH`, spec mismatches), `session_restoration_failed`, `session_restored_verified` (only when `loadedCount >= 0` & non-empty file), `session_save_completed`/`failed`, `KV_CACHE_MEMORY_MB` | Strict zero-tolerance manifest validation prevents reporting corrupted or unverified restores as healthy. |
| 7 | `MODEL_MANAGER` | `HuggingFaceModelRepository.kt`, `QuantRuntimeHost.kt`, `RuntimeOrchestrator.kt` | `hub_search_completed`/`failed`, `repo_metadata_retrieved`/`failed`, `model_imported_saf`/`model_import_failed`, `model_sha256_verified`, `model_verification_failed` (`recordImmediate`), `model_integrity_checked`, `model_delete_blocked_active_mmap`, `model_delete_blocked_lock`, `model_deleted`/`failed`, `model_update_check_completed` | **Model Rollback** is not implemented and documented as such. Hugging Face tokens are never logged. |
| 8 | `DOWNLOAD_MANAGER` | `QuantRuntimeHost.kt`, `HuggingFaceModelRepository.kt` | `download_started`, `download_blocked_storage`, `download_resumed` (`206_append`, `200_reset`, `416_range_complete`), `download_completed`, `download_paused` (`THERMAL_THROTTLED` / user/timeout), `download_cancelled`, `download_auth_required`, `download_failed_storage`, `download_failed_network`, `download_failed`, `DOWNLOAD_THROUGHPUT_MBPS` | Checksums and progress metrics stored cleanly without auth headers or tokens. |
| 9 | `LOCAL_HTTP_API` | `LocalOpenAiServer.kt`, `LocalOpenAiRouter.kt` | `http_server_started` (with routes), `http_server_start_failed` (invalid port, missing token, LAN preflight, bind failure), `http_server_watchdog_stopped`, `http_server_stopped`, `http_request_auth_rejected` (HTTP 401), `http_request_completed`, `http_request_model_unavailable` (`model_not_loaded` vs `engine_busy`), `http_sse_stream_started`, `http_sse_stream_completed`, `http_sse_stream_cancelled` (`client_disconnected`), `http_sse_stream_failed`, `HTTP_REQUEST_LATENCY_MS` | Bearer token auth failures never log raw secrets/tokens. |
| 10 | `ANDROID_LIFECYCLE` | `LifecycleDiagnosticBridge.kt`, `QuantChatApplication.kt`, `ModelDownloadService.kt`, `InferenceForegroundService.kt`, `LocalApiForegroundService.kt`, `ForegroundServiceLauncher.kt`, `ModelMaintenanceWorker.kt`, `QuantRuntimeHost.kt` | `process_started`, `process_prior_unclean_termination` (`recordImmediate`), `activity_created` (`recreated` flag), `app_foreground_entered`, `app_background_entered` (`recordImmediate`), `activity_destroyed`, `runtime_host_initialized`, `fgs_*_started`/`action`/`timeout`/`task_removed`/`destroyed`, `fgs_launch_blocked_background` (`LIFECYCLE_BACKGROUND_RESTRICTED`), `work_maintenance_*` | Pre-init queue in `LifecycleDiagnosticBridge` buffers early `Application.onCreate()` and `Activity` events until `QuantRuntimeHost` attaches `DiagnosticController`. Unclean termination detection uses persistent `PREFS_LIFECYCLE_MARKER` across restarts (no custom `Thread.UncaughtExceptionHandler`). |
| 11 | `AGENT_MANAGER` | `AgentDiagnostics.kt`, `QuantDiagnosticCoordinator.kt` | Multi-agent `workflow_id` timeline contract (`beginWorkflow`, `recordAgentInit`, `recordTaskAssigned`, `recordSequentialTransition`, `recordContextHandoff`, `recordToolExecution`, `recordSearchOperation`, `recordRetry`, `recordTimeout`, `recordCancellation`, `recordWorkflowCompleted`/`Failed`) + `agent_workflow_unavailable` | **Multi-agent runtime is not implemented yet**. `DiagnosticRegistry` keeps `AGENT_MANAGER` honestly marked `DiagnosticResult.NOT_AVAILABLE` (`initialized = false`). |

---

## 2. Immediate vs Async Persistence (`recordImmediate`)

Standard high-frequency telemetry uses non-blocking `Channel` buffering (`DiagnosticController.record(...)`) so token streaming and UI responsiveness are never stalled on disk I/O.  
Critical lifecycle/error events call `DiagnosticController.recordImmediate(...)` (and `SqliteDiagnosticStorage.insertEventsBlocking(...)`) to ensure synchronous persistence before OS process termination, thermal shutdown, or FGS timeout:
- `OutOfMemoryError` (`memory_allocation_failed`)
- `THERMAL_STATUS_CRITICAL` (`thermal_status_changed`, `thermal_protection_action`, `model_load_blocked_thermal`, `inference_blocked_thermal`)
- `model_verification_failed` (corrupted download/GGUF integrity failure in `HuggingFaceModelRepository` and `RuntimeOrchestrator`)
- `fgs_download_timeout`, `fgs_inference_task_removed`, `fgs_local_api_task_removed`, `fgs_launch_blocked_background`, `fgs_launch_failed`, `work_maintenance_failed`
- `process_prior_unclean_termination`, `app_background_entered`

---

## 3. Privacy & Security Guarantees

- All diagnostic details pass through `DiagnosticPrivacyFilter.sanitizeMap(...)` / `sanitizeText(...)`.
- Instrumentation never passes Hugging Face Access Tokens, HTTP `Authorization: Bearer` tokens, private chat prompts, chat history, or model output text into diagnostic events or metric tags.
- Local HTTP API request paths are recorded without query/header credentials.

---

## 4. Verification & Honesty Scope

- **Verified by JVM / Robolectric Automated Tests (`Phase8_CAutomatedDiagnosticsIntegrationTest` & `:app:testDebugUnitTest`)**:
  - CPU topology / thermal `UNAVAILABLE` vs `CRITICAL` / `schedule_config_updated`, Memory pressure / admission block / `OutOfMemoryError` immediate persistence / `PEAK_MEMORY_MB`, Vulkan-to-CPU failover with `ScriptedBackend` (`actual_backend`, TTFT/TPS/load metrics), KV session corruption / compatibility mismatch / verified restore, loopback HTTP `206` download resume + SHA-256 verification/mismatch + active-mmap delete lock, `LocalHttpServer` SSE + HTTP 401 auth rejection + `HTTP_REQUEST_LATENCY_MS`, `QuantChatApplication` / FGS / `ModelMaintenanceWorker` lifecycle events, and `AgentDiagnosticTracker` workflow correlation while `AGENT_MANAGER` stays `NOT_AVAILABLE`.
- **Not Executed / Unverified in Container Environment**:
  - Native C++ `.so` compilation & execution (`enableNativeVulkanBuild=true`, `libquantchat_vulkan.so`, `llama.cpp` JNI `LlamaCppBackend` / `VulkanLlamaBackend` native calls) — `LlamaCppBackend` & `VulkanLlamaBackend` are instrumented in Kotlin and compiled cleanly, but not executed against real native `.so` binaries in Robolectric.
  - Physical ARM64 SoC sysfs cluster frequencies, `PowerManager` hardware thermal HAL callbacks, real GPU Vulkan buffer/shader execution, NPU vendor HALs (`NOT_IMPLEMENTED`), and live Hugging Face / Wi-Fi LAN sockets.
  - Unimplemented features honestly preserved: **Model Rollback**, **Multi-Agent Runtime (`AGENT_MANAGER`)**, **OS CPU core affinity & frequency pinning**, and **`Thread.UncaughtExceptionHandler` stack-trace capture**.
