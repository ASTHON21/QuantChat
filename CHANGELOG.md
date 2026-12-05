# Changelog

## v2.15.5.1 (Build 22) - 2026-12-05

### UI=2 · Core=15 · Diagnostics=5 · Security=1 — Diagnostic Persistence Flush Barrier & CI Test Determinism
- **Async Persistence Flush Barrier (`:engine-core`, `DefaultDiagnosticController` & `DefaultMetricsCollector`)**: Tracked monotonic submitted vs. settled event/metric sequences so `flushPendingPersistence()` waits for in-flight consumer batches already popped from `eventChannel` / metrics `channel` to complete SQLite insertion before returning, eliminating multi-core CI query races.
- **Test #5 Offline Shadow & Assertion Observability (`Phase8_CAutomatedDiagnosticsIntegrationTest`)**: Explicitly enforced `setDefaultNetworkActive(false)` + `repo.isNetworkConnected()` pre/post assertions around offline Hub error paths and added descriptive failure messages to every assertion in Test #5.
- **Plain-Console CI Failure Output (`.github/workflows/build-apk.yml`)**: Added `--console=plain` to `:app:testDebugUnitTest` on CI so full assertion messages and stacktraces render cleanly in workflow logs.

## v2.15.4.1 (Build 21) - 2026-12-04

### UI=2 · Core=15 · Diagnostics=4 · Security=1 — GitHub Actions CI Build, KSP2 & Test Observability Fix
- **KSP2 Headless CI Fix (`gradle/libs.versions.toml`)**: Upgraded `com.google.devtools.ksp` from `2.3.5` to `2.3.6` (`google/ksp#2763`), eliminating the `AWT-EventQueue-0` `ApplicationManager.getApplication() is null` `NullPointerException` during headless Gradle/CI KSP execution.
- **Gradle & Unit Test Memory/Observability (`gradle.properties` / `app/build.gradle.kts`)**: Added `-Djava.awt.headless=true` and balanced Gradle daemon heap (`-Xmx3g`) alongside forked `:app:testDebugUnitTest` `maxHeapSize = "1536m"` and full `FAILED` test exception/stacktrace stdout logging so Robolectric API 36 + Compose UI suites do not exhaust the default 512 MB worker heap.
- **GitHub Actions Node 24 & Failure Diagnostics (`.github/workflows/build-apk.yml`)**: Migrated `actions/checkout@v6`, `actions/setup-java@v5`, `gradle/actions/setup-gradle@v6`, `actions/upload-artifact@v6`, and `softprops/action-gh-release@v3` onto Node 24-native runtimes, capped CI test workers (`--max-workers=2 --stacktrace`), and added automatic `if: failure()` upload of `app/build/reports/tests/` and `app/build/test-results/` artifacts.
- **Native Log Rotation & Flush Race Fix (`:engine-core`, `NativeLogFileManager`)**: Replaced the channel-vs-flush race with an `ArrayDeque` + conflated wake signal and line-aware chunk rotation inside `writeLock`, ensuring high-rate bursts split cleanly at `maxFileBytes` instead of bypassing rotation during `flushNowForExport()`.
- **Linux/VM Sysfs Regression Coverage (`Phase1SchedulingTest`)**: Added unit test coverage verifying uniform Linux VM `/sys/devices/system/cpu` sysfs layouts (missing `cpufreq`/`cpu_capacity` with non-core control directories) resolve cleanly without topology/scheduler errors.

## v2.15.3.1 (Build 20) - 2026-12-01

### UI=2 · Core=15 · Diagnostics=3 · Security=1 — P8-C Application-Wide Automated Diagnostics Integration
- **Full Subsystem Automated Diagnostics (`Diagnostics = 3`)**: Integrated centralized event recording, `operation_id` correlation, and hardware/runtime metrics across CPU Manager, GPU/Vulkan Failover & Backend, Memory Manager, Thermal Manager, Inference Engine, Session Manager, Model Manager, Download Manager, Local HTTP API (`LocalOpenAiServer` / `LocalOpenAiRouter`), Android Lifecycle (`QuantChatApplication`, FGS services, `ForegroundServiceLauncher`, `ModelMaintenanceWorker`), and the Multi-Agent `workflow_id` contract (`AgentDiagnosticTracker`).
- **Immediate Persistence, Host Ordering Fix & Failover Telemetry**: Added `DiagnosticController.recordImmediate` (`SqliteDiagnosticStorage.insertEventsBlocking`) for high-risk `OutOfMemoryError`, CRITICAL thermal shutdowns, verification failures, FGS timeouts/blocks, and unclean process restart markers; tracked `PEAK_MEMORY_MB` and explicit `actual_backend` per inference; fixed `QuantRuntimeHost` property initialization order so `QuantDiagnosticCoordinator` never reads uninitialized state flows at construction time.
- **Strict Honesty & Privacy Alignment**: Explicitly kept CPU affinity/clock scaling (`false`), Thermal API `UNAVAILABLE` vs `NOMINAL`, Model Rollback (`Not implemented`), and `AGENT_MANAGER` (`NOT_AVAILABLE`) honest, stripped tokens/keys/private chat content from all payloads, and clearly scoped JVM/Robolectric tests separately from unexecuted C++ NDK/physical device paths.

## v2.15.2.1 (Build 19) - 2026-12-01

### UI=2 · Core=15 · Diagnostics=2 · Security=1 — P8-B Structured Logging, SQLite Persistence & Metrics Collection
- **SQLite Diagnostic Storage (`Diagnostics = 2`, `:engine-core`)**: Implemented `SqliteDiagnosticStorage` with `v1 -> v2` schema migration, indexed `diagnostic_events`, `diagnostic_metrics`, `diagnostic_counters`, and `diagnostic_schema_meta` tables, time/module/severity/`operation_id`/pagination queries, bounded retention cleanup (`maxAgeMs`, `maxEvents`, `maxMetrics`, `maxDatabaseBytes` + WAL checkpoint/VACUUM), and automatic corrupted database recovery.
- **Non-Blocking Native & Engine Logging (`:engine-vulkan` / `:engine-core`)**: Added background-thread rotating C++ log writer (`quantchat_cpp_*.log`) and Kotlin `NativeLogFileManager` (`quantchat_native_*.log`), capturing JNI failures, model load/alloc errors, backend init failures, and prefill/decode faults with timestamps & `operation_id` without blocking token streaming.
- **Metrics, Privacy & Diagnostic Bundle Export**: Implemented `DefaultMetricsCollector` + `CpuUtilizationSampler` covering real numeric gauges, counters, latencies, and snapshots across all 11 canonical metrics (`DiagnosticMetricId`) without fabricated numbers; added `DiagnosticPrivacyFilter` redacting tokens, keys, passwords, and private chat/prompt text across SQLite, native logs, and `DiagnosticBundleExporter` (JSON + optional ZIP).

## v2.15.1.1 (Build 18) - 2026-11-30

### UI=2 · Core=15 · Diagnostics=1 · Security=1 — P8-A Diagnostic System Foundation & Architecture
- **Diagnostics Architecture (`Diagnostics = 1`, `:engine-core`)**: Added backend-independent diagnostic contracts and event model (`DiagnosticController`, `DefaultDiagnosticController`, `DiagnosticRegistry`, `DefaultDiagnosticRegistry`, `DiagnosticModule`, `DiagnosticEvent`, `DiagnosticHealth`, `DiagnosticResult`, `DiagnosticErrorCode`, `DiagnosticCapabilities`, `DiagnosticOperationContext`, and `NativeDiagnosticAdapter`) with non-blocking async `Channel` dispatch and `operation_id` correlation.
- **Native JNI Adapter (`:engine-vulkan`)**: Added bounded thread-safe C++17 `NativeDiagBuffer` (`quantchat_native_diagnostics.h`), JNI drain/correlation methods on `VulkanNativeBridge`, and `VulkanNativeDiagnosticAdapter`.
- **11-Subsystem Registration (`:app`)**: Added `QuantDiagnosticCoordinator` on `QuantRuntimeHost` registering all 11 canonical subsystems (`CPU_MANAGER` through `AGENT_MANAGER`), strictly reporting real initialization/availability states without falsely marking registered modules healthy (`AGENT_MANAGER` honestly reports `NOT_AVAILABLE`), plus `docs/DIAGNOSTICS_ARCHITECTURE_P8A.md`.

## v2.15.0.1 (Build 17) - 2026-11-29

### UI=2 · Core=15 · Diagnostics=0 · Security=1 — M3 Dual-Audience Redesign & 4-Axis Governance
- **UI/UX Iteration (`UI = 2`)**: Redesigned QuantChat into a 3-tab Dual-Audience Material Design 3 architecture (`Chats | Models | Console` via `NavigationBar` / adaptive `NavigationRail`), system-following high-contrast Dark/Light themes (`AppThemeMode` in DataStore), expressive `16–24dp` rounded cards, inline chat telemetry bar with spring-animated hardware/API drawer, and focused Quick Chat Settings bottom sheet, modularizing all UI files under 500 lines.
- **Security Axis (`Security = 1`)**: Formalized Phase 4 transport and API hardening (`127.0.0.1` loopback default, opt-in LAN `0.0.0.0` confirmation & Wi-Fi preflight, constant-time Bearer token auth & rotation, `network_security_config.xml`, sanitized Access Logs) under the dedicated 4th Security version digit.
- **Engineering Governance & CI Validation**: Established `PROJECT_PRINCIPLES.md` (4-axis versioning, GitHub push hygiene checklist, and radical honesty disclosure), added 4-axis breakdown cards to `AppVersionSheet`, and enforced 4-segment version & changelog validation in GitHub Actions CI.

## v1.15.0 (Build 16) - 2026-11-28

### Phase 4: Local OpenAI-Compatible HTTP API Platform
- **Full OpenAI & Runtime Route Matrix (`local-server` / `engine-core` / `resource-manager`)**: Upgraded `LocalOpenAiRouter` and `LocalHttpServer` to default `127.0.0.1:8080/v1`, implementing `GET /health`, `GET /v1/models`, `GET /v1/runtime`, `GET /v1/runtime/status`, `POST /v1/runtime/unload` (idle-only `200`, active-task `503 engine_busy`), `GET /v1/capabilities`, `POST /v1/chat/completions`, raw-prompt `POST /v1/completions`, and single/batch `POST /v1/embeddings`.
- **Real TCP Chunked SSE & Client Disconnect Cancellation (`local-server` / `engine-llamacpp` / `engine-vulkan`)**: Streamed real `Transfer-Encoding: chunked` SSE delta payloads with `temperature`, `top_p`, `max_tokens`, `stop` sequences, and socket disconnect monitors calling `backend.cancel()`.
- **Security Hardening, Opt-In LAN & Watchdog (`local-server` / `app`)**: Kept strict `127.0.0.1` default, added opt-in `0.0.0.0` LAN mode with Wi-Fi preflight & mandatory confirmation, constant-time `MessageDigest.isEqual` Bearer API Token auth & live rotation, sanitized `AccessLogEntry` ring buffer, `network_security_config.xml` (denying cleartext except `127.0.0.1`/`localhost`), DataStore config persistence, and configurable idle auto-stop watchdog.
- **Background Keep-Alive & Settings API Console (`system-integration` / `app`)**: Added `LocalApiForegroundService` (`specialUse` FGS) with Stop notification action, plus upgraded `LocalHttpServerCard` with editable port, LAN security badge & confirmation warning, Bearer token reveal/copy/rotate, idle timeout chips (`5m`/`15m`/`30m`/`Off`), copyable `curl` quick-test snippet, 7-route gate telemetry, and collapsible Access Logs drawer.

## v1.14.0 (Build 15) - 2026-11-27

### Phase 3.4: Native API Self-Check Lab, End-to-End Integration & Release Polish
- **Interactive Native API Self-Check & KV Lab (`app` / `resource-manager`)**: Extracted `NativeApiDiagnosticsCard` into a compact terminal diagnostic lab inside Inference Settings featuring editable probe input, `Tokenize -> Detokenize` token IDs & decoded previews, dedicated Embedding dimension + first-6-element vector slice previews, live `Check Ctx` token breakdown, KV Cache hit/rebuild status telemetry, and a collapsible GGUF Metadata Inspector backed by `OrchestratorSnapshot.activeModelHeader`.
- **End-to-End Pipeline Integration & Cleanup (`session-manager` / `app`)**: Removed redundant legacy bare `.meta` fallback trust in `SessionCacheManager` (retaining automatic stale-cache deletion), verified full pipeline transitions (`loadModel -> GGUF role -> RuntimeCapabilities -> streaming & cancellation -> KV hit & config-change invalidation -> 127.0.0.1 OpenAI HTTP server`), and updated release documentation to `v1.14.0`.

## v1.13.0 (Build 14) - 2026-11-27

### Phase 3.3: Native API Alignment (CPU-First) & Local HTTP Server Control
- **Tokenizer & Context Breakdown APIs (`engine-core` / `resource-manager` / `app`)**: Added `TokenizeRoundTripResult` and `ContextTokenBreakdown` contracts wired through `RuntimeOrchestrator`, `QuantRuntimeHost`, and `QuantTerminalViewModel`, plus empty-array `detokenize` guards in both CPU and Vulkan backends.
- **Embedding Alignment & Vulkan Honest Reporting (`engine-llamacpp` / `engine-vulkan` / `resource-manager`)**: Gated `generateEmbedding()` strictly on `RuntimeCapabilities.embeddings`, returning `EmbeddingResult` (vector, dimensions, L2 norm, elapsedMs) and throwing `EngineError.UnsupportedCapability` on incompatible roles, Vulkan backend, or empty native vectors; tracked real KV token counts in Vulkan JNI (`nativeSaveSessionTokens`) and synced `activeSessionId` in Vulkan `saveSession`/`loadSession`.
- **Calibrated Benchmark Contract & Cancellation (`engine-core` / `engine-llamacpp` / `engine-vulkan` / `resource-manager`)**: Fixed false `isNativeBench` flags across CPU & Vulkan (`BenchmarkMeasurementMode.SEGMENTED_INFERENCE`), enforced `runtimeCapabilities.benchmarking` and Thermal Guard gates, and added mid-run `cancelBenchmark()` isolating `EngineError.Cancelled` from triggering GPU→CPU failover.
- **Local OpenAI HTTP Server Control & Gating (`local-server` / `app`)**: Bound `LocalHttpServer` strictly to `127.0.0.1:11435` with atomic request counting, exposed `startLocalHttpServer` / `stopLocalHttpServer` / `toggleLocalHttpServer`, added `GET /v1/capabilities` & capability-enriched `GET /v1/models`, serialized execution with `503 engine_busy` foreground concurrency protection, and added `LocalHttpServerCard` + Native Tokenizer/Embedding smoke test probes inside Inference Settings.

## v1.12.0 (Build 13) - 2026-11-27

### Phase 3.2: KV Cache Manifest Persistence, Context Management & Cancellation Hardening
- **Structured KV Cache Manifests & Auto-Invalidation (`session-manager`)**: Replaced bare hex `.meta` files with structured JSON `.manifest.json` sidecars capturing `modelId`, `modelVersion`, verified SHA-256 prefix & file size, `ggufVersion`, `architecture`, `tokenizerModel`, `vocabSize`, `chatTemplateSha256`, `n_ctx`, `n_batch`, KV format (`F16`), `backendType`, `systemPromptSha256`, `cachedTokens`, and `turnCount`. Any mismatch or legacy format automatically deletes the stale `.llama_session` + metadata files and emits a `SessionInvalidationEvent` rebuild notice.
- **Dynamic Context Budgeting & Overflow Guard (`session-manager` / `app`)**: Removed the hardcoded 12-turn truncation ceiling so short multi-turn conversations use the full `n_ctx` budget, added fast binary-search history trimming for long conversations, enforced `EngineError.ContextOverflow` before native prefill when prompts exceed `n_ctx`, and synced thread KV cache clearing with Clear Messages and a dedicated Reset KV Cache action.
- **Non-Corrupting Cancellation Hardening (`engine-llamacpp` / `engine-vulkan` / `engine-core` / `resource-manager`)**: Guarded `generate()` against pre-lock `cancel()` in both CPU and Vulkan backends, added `stop_requested` checkpoints + partial KV cleanup inside the Vulkan JNI prefill chunk loop, isolated `EngineError.Cancelled` and `EngineError.ContextOverflow` from triggering GPU→CPU failover, and prevented `RuntimeOrchestrator.streamChat()` from overwriting healthy KV snapshots when `wasStopped == true`.
- **Chat KV Telemetry & Rebuild Banner (`app`)**: Added trimmed-turn telemetry (`-NT`), a `reset_kv_cache_button` in the top bar, and a dismissible `kv_cache_invalidation_banner` inside `ChatDetailScreen`.

## v1.11.0 (Build 12) - 2026-11-26

### Phase 3.1: Unified `RuntimeCapabilities` Contract & GGUF Model Role Classification
- **Canonical Runtime Capability Contract (`engine-core`)**: Added `RuntimeCapabilities` (`chat`, `streaming`, `sessionPersistence`, `tokenization`, `embeddings`, `benchmarking`, `localHttpServer`, `gpuOffload`, `npuOffload`) and `ModelCapabilityRole` (`GENERATIVE_CHAT`, `DEDICATED_EMBEDDING`, `UNKNOWN`), exposing live engine-reported capabilities on `InferenceBackend`, `LlamaCppBackend`, `VulkanLlamaBackend`, `NpuInferenceBackend`, and `ResilientFailoverBackend`.
- **Buffered GGUF Metadata & Role Classifier (`model-manager`)**: Upgraded `GgufHeaderParser` to buffered 64 KiB binary scanning capturing `general.type`, `general.file_type`, `pooling_type`, `tokenizer.ggml.pre`, `vocabSize`, `bosTokenId`/`eosTokenId`, and `tokenizer.chat_template` presence + SHA-256 without filename guessing; added `ModelRoleClassifier` separating dedicated embedding/encoder GGUFs from generative chat models.
- **Orchestrator Routing & Capability Gating (`resource-manager` / `app`)**: Synced `LocalHttpServer` running state and engine `RuntimeCapabilities` into `OrchestratorSnapshot`, routed `DEDICATED_EMBEDDING` models to CPU runtime with `enableEmbedding = true`, and guarded `streamChat` / `QuantRuntimeHost.sendChatMessage` against non-chat models.
- **Capability & Role Diagnostics UI (`app`)**: Added the `RUNTIME CAPABILITIES (ENGINE)` section in `UnifiedCapabilitiesCard`, GGUF role badges and enriched metadata strips in `ModelsScreen`, and capability gate banners/disabled chat input in `ChatDetailScreen`.

## v1.10.0 (Build 11) - 2026-11-26

### Phase 2.4: `ParcelFileDescriptor + mmap` File Lifecycle Governance
- **File Integrity Verification (`model-manager` / `resource-manager`)**: Added `ModelFileVerifier` checking GGUF binary magic/version/tensor header bounds, exact byte size, and streaming SHA-256 digests (from Hugging Face `lfs.oid` and SAF imports), persisting `.verified.json` sidecar manifests and enforcing pre-load verification in `RuntimeOrchestrator`.
- **OS `FileChannel` File Locking (`engine-core`)**: Added `MmapLifecycleRegistry` coordinating ref-counted shared read locks (`FileChannel.tryLock(..., shared = true)`) across active `mmap` leases with exclusive `.lck` write locks during downloads, SAF imports, and safe deletion.
- **Unmap-Before-Unload Lifecycle (`engine-llamacpp` / `engine-vulkan`)**: Tracked `MmapLeaseHandle` and `ParcelFileDescriptor` ownership across native initialization and `unloadLocked()`, releasing native contexts, PFDs, and shared file locks deterministically on unload, fallback, or error.
- **Download Interruption Recovery (`app` / `model-manager`)**: Persisted `.part.checkpoint.json` manifests (repo/URL, expected size, SHA-256, ETag, disk offset), handled HTTP `Range` + `If-Range` (`206` append, `200` reset, verification-gated `416` promotion), and restored paused downloads on cold start.
- **Pre-Flight Storage Space Checks (`model-manager` / `app`)**: Added `StorageSpaceChecker` using Android `StatFs` with a 256 MiB / 5% safety buffer enforced prior to starting or resuming Hub downloads and SAF imports, surfaced via `DeviceStorageAndMmapCard` and Hub inspection warnings.
- **Active-Mapping Pre-Delete Guard (`model-manager` / `app`)**: Added `ModelFileLifecycleManager.deleteSafely` refusing file deletion while any active `mmap` lease or exclusive lock is held, plus `ActiveMmapDeleteConfirmDialog` prompting users to stop & unload before deleting mapped weights.

## v1.9.0 (Build 10) - 2026-11-26

### Phase 2.3: Foreground Services & WorkManager Background Decoupling
- **Activity-Independent Runtime (`app` / `system-integration`)**: Moved active download, model loading, and streaming inference execution into Application-scoped `QuantRuntimeHost` (`QuantChatApplication`) so `ViewModel.onCleared()` and Activity rotation no longer terminate active downloads or generation.
- **`ModelDownloadService` (`dataSync` FGS)**: Added foreground service with `FOREGROUND_SERVICE_DATA_SYNC`, ongoing progress/speed notification, Pause/Cancel `PendingIntent` actions, and Android 15 `onTimeout()` pause compliance.
- **`InferenceForegroundService` (`specialUse` FGS)**: Added foreground service with `FOREGROUND_SERVICE_SPECIAL_USE` and `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, live phase/token/backend notification, Stop action, and `onTaskRemoved()` persistence while inference is active.
- **`ModelMaintenanceWorker` (`WorkManager`)**: Scheduled periodic 24h + 1-tap immediate maintenance sweeps for expired `.part` cleanup, GGUF binary header verification, orphaned KV-cache pruning (`SessionCacheManager.pruneOrphanedCaches`), and Thermal Guard `Result.retry()` deferral (strictly excluded from real-time token generation).
- **Permissions & Background Launch Compliance**: Declared `FOREGROUND_SERVICE*` & `POST_NOTIFICATIONS` permissions, added Compose runtime notification permission request (`API 33+`), guarded background FGS starts against `ForegroundServiceStartNotAllowedException`, and surfaced `BackgroundServicesCard` in Inference Settings.

## v1.8.0 (Build 9) - 2026-11-25

### Phase 2.2: PowerManager Thermal Monitoring & 4-Tier Inference Governance
- **4-Tier Thermal Policy (`engine-core` / `hardware-manager`)**: Added `ThermalInferenceAction`, `ThermalPolicyDecision`, `DeviceCapabilitiesPolicy.evaluateThermalPolicy()`, `EngineError.ThermalShutdown`, and `PowerManager.getThermalHeadroom` telemetry across `THERMAL_STATUS_NONE`, `LIGHT`, `MODERATE`, `SEVERE`, and `CRITICAL`.
- **Load Reduction at `MODERATE`**: Automatically shifts scheduling to `THERMAL_SAFE` and halves Vulkan `n_gpu_layers` in `GpuOffloadPlanner`.
- **Speed Pacing & Task Pause at `SEVERE`**: Routes inference to CPU-only with <=2 background threads, adds cooperative inter-token pacing (`ResilientFailoverBackend`), and pauses/blocks non-essential tasks (benchmarks, thread calibration sweeps, and active model downloads).
- **Emergency Stop & Safe Release at `CRITICAL`**: Immediately cancels ongoing generation, blocks new inference, and calls `unloadModel()` inside `RuntimeOrchestrator` to safely release native weights & KV memory, surfaced via `ThermalStatusMatrixCard` and `ChatThermalGuardBanner`.

## v1.7.0 (Build 8) - 2026-11-25

### Phase 2.1: Memory Admission Control & 5-Term Runtime Budget
- **5-Term Memory Admission Model (`resource-manager`)**: Added `MemoryAdmissionPlanner` and `MemoryBudgetBreakdown` calculating `M_total = M_weights + M_KV + M_compute + M_runtime + M_reserve` from GGUF layer/KV/embedding metadata, `n_ctx`, `n_batch`, GPU offload staging, and Android LMK reserve thresholds instead of relying on nominal device RAM.
- **OS & Process Memory Probing (`hardware-manager`)**: Added `ProcessMemoryProbe` and `ProcessMemoryTelemetry` reading `ActivityManager.MemoryInfo` (`availMem`, `threshold`, `lowMemory`, `memoryClass`), `ActivityManager.getProcessMemoryInfo` (`totalPss`), native heap allocated size, and `/proc/self/status` `VmRSS`.
- **Strict Pre-Load Gate & Auto-Downgrade (`resource-manager` / `app`)**: Enforced `AdmissionVerdict.BLOCKED` inside `RuntimeOrchestrator.loadModel()` before native allocation, computing concrete safe downgrade candidates (`n_ctx` reduction and/or CPU-only 0 GPU layers).
- **Admission Diagnostics & Recovery UI (`app`)**: Added `MemoryAdmissionBreakdownStrip` on local GGUF cards, `ProcessAndAdmissionTelemetrySection` in Inference Settings, and `MemoryAdmissionBlockedDialog` with one-tap **Downgrade & Load**.

## v1.6.0 (Build 7) - 2026-11-25

### Phase 1.4: Unified Hardware Scheduling Interface (`DeviceCapabilities`)
- **Unified Capability Contract (`engine-core`)**: Added canonical `DeviceCapabilities` data class (`cpuCores`, `cpuFeatures`, `gpuBackends`, `npuAvailable`, `availableMemoryBytes`, `thermalStatus`), `HardwareCapabilityProvider` (`deviceCapabilities: StateFlow<DeviceCapabilities>` + synchronous `getDeviceCapabilities()`), and `DeviceCapabilitiesPolicy`.
- **Live Hardware Emission (`hardware-manager`)**: Upgraded `HardwareCapabilityManager` to implement `HardwareCapabilityProvider` and continuously emit unified `DeviceCapabilities` snapshots across hardware initialization, Vulkan/NPU probes, and `PowerManager` thermal transitions.
- **Engine Policy & Thermal Downshift (`engine-core` / `resource-manager`)**: Wired `HardwareCapabilityProvider` directly into `ResilientFailoverBackend` so `loadModel()` and `generate()` enforce GPU eligibility, low-memory/severe-thermal CPU failover, and automatic thread downshifting (`THERMAL_STATUS_MODERATE+`) while syncing snapshots into `RuntimeOrchestrator`.
- **Unified Diagnostics UI (`app`)**: Added `UnifiedCapabilitiesCard` inside Inference Settings showing the live 6-field `DeviceCapabilities` snapshot linked to scheduler routing and thermal guard status.

## v1.5.0 (Build 6) - 2026-11-25

### Phase 1.3: NPU / Hexagon Capability Detection & GGUF Compatibility Gate
- **Multi-Vendor NPU Probing (`hardware-manager`)**: Added `NpuCapabilityProbe` inspecting SoC manufacturer/model, chipset prefixes, OS NNAPI availability/deprecation (API 35+), and optional non-root JNI `dlopen` checks (`libQnnHtp.so` / `libcdsprpc.so`) for Qualcomm Snapdragon Hexagon HTP, MediaTek APU, Google Tensor TPU, Samsung Exynos NPU, and Android NNAPI.
- **Vendor-Agnostic NPU Backend Contract (`engine-core`)**: Added `NpuInferenceBackend`, `NpuVendorDriverAdapter`, `NpuProbeResult`, `ModelArtifactFormat`, `NpuCompatibilityReport`, and `EngineError.NpuBackendError` cleanly wired into `ResilientFailoverBackend`.
- **Automatic GGUF Compatibility Gate (`resource-manager` / `app`)**: Added `NpuCompatibilityEvaluator`, `"Run NPU Probe"` live diagnostics panel (`NpuDiagnosticsSection`) in Inference Settings, and local GGUF NPU compatibility gate badges in Models Screen explaining why `.gguf` files route via `Vulkan GPU → CPU`.

## v1.4.0 (Build 5) - 2026-11-25

### Phase 1.2: Native Vulkan GPU Acceleration & Safe CPU Failover
- **Modular Vulkan Backend (`engine-vulkan`)**: Added pluggable `VulkanLlamaBackend`, `VulkanNativeBridge`, `CMakeLists.txt`, and C++17 `quantchat_vulkan_jni.cpp` integrating `llama.cpp` `ggml-vulkan` (`arm64-v8a` built in GitHub Actions CI with safe `System.loadLibrary` fallback when omitted).
- **Resilient GPU → CPU Failover (`engine-core`)**: Added `ResilientFailoverBackend` that probes Vulkan readiness before GPU load, catches initialization or pre-decode runtime faults, tears down partial Vulkan handles, and falls back seamlessly to the existing `LlamaCppBackend` CPU path.
- **3-Layer Vulkan Probing & Self-Test (`hardware-manager`)**: Added `VulkanCapabilityProbe` inspecting Android `FEATURE_VULKAN_HARDWARE_LEVEL` / version, GPU vendor/memory heaps, `VK_KHR_16bit_storage` / `shaderFloat16`, and executing an actual GPU buffer allocation/transfer + `ggml-vulkan` check (`OpenCL` explicitly tracked as Phase 2).
- **Auto RAM/VRAM `n_gpu_layers` Planner & Controls (`resource-manager` / `app`)**: Added `GpuOffloadPlanner` respecting unified LPDDR safety headroom, DataStore-persisted 3-mode accelerator preference (`Auto`, `Prefer Vulkan`, `CPU Only`), manual layer slider, clickable Chat GPU/CPU status pill, and GPU probe action in Inference Settings.

## v1.3.0 (Build 4) - 2026-11-25

### Phase 1.1: Native CPU Cluster Scheduling & Thread Calibration
- **Sysfs CPU Cluster Probing (`hardware-manager`)**: Reads `/sys/devices/system/cpu/online`, `cpu_capacity`, `cpufreq/cpuinfo_max_freq`, and `topology/cluster_id` with non-root kernel restriction fallback to classify `Prime / Big / LITTLE` core groups.
- **4-Mode Adaptive CPU Scheduler (`resource-manager`)**: Implements `Eco`, `Balanced`, `Performance`, and `Thermal Safe` profiles with prompt/context workload classification (`LIGHT`, `STANDARD`, `LONG_CONTEXT`), dynamic per-request `n_threads` injection, and legal `Process.setThreadPriority` hints (no root ops or model reload required).
- **Live Thermal Protection**: Registers `PowerManager.OnThermalStatusChangedListener` (API 29+) to auto-downshift to `Thermal Safe` at `MODERATE`+ thermal states and restore when cooled.
- **1-Tap Multi-Thread Calibration & Quick Controls**: Sweeps topology-aware thread candidates via `InferenceBackend.benchmarkWithThreads(...)`, persists optimal thread count by device signature in DataStore, and adds a clickable CPU profile pill in Chat Detail plus full cluster matrix and calibration comparison table in Inference Settings.

## v1.2.0 (Build 3) - 2026-11-25

### Phase 0: Core Runtime Architecture & Native Probing
- **8-Module Architecture Decoupling**: Split inference contracts (`engine-core`), `llama.cpp` JNI adapter (`engine-llamacpp`), hardware probing (`hardware-manager`), RAM/thermal/thread scheduling (`resource-manager`), GGUF metadata inspection (`model-manager`), KV-cache sessions (`session-manager`), loopback OpenAI API (`local-server`), and Android share/text-action intent routing (`system-integration`).
- **Unified `InferenceBackend` Contract**: Added sealed `EngineLifecycleState`, structured `EngineError` hierarchy, `ModelId`/`SessionId` isolation, `Mutex`-serialized concurrency, `Flow` streaming, `tokenize`/`detokenize`, `embed`, `saveSession`/`loadSession`, and throughput benchmarking.
- **Native Hardware & RAM Admission Diagnostics**: Reads `/proc/cpuinfo` SIMD flags (`NEON`, `DOTPROD`, `I8MM`, `FP16`), `/sys` CPU cluster frequencies, `ActivityManager` free RAM, and `PowerManager` thermal status; exposes recommended thread tuning and `Run Bench` in Inference Settings.
- **GGUF Binary Header Inspection & KV-Cache Sessions**: Parses GGUF architecture and context length metadata on-device without loading full weights, enforces `n_ctx` token budgets, and saves/restores per-thread KV snapshots.
- **Android Share & Text Selection Entry**: Added `ACTION_SEND` and `ACTION_PROCESS_TEXT` intents to open shared text directly in a local QuantChat draft.

## v1.1.0 (Build 2) - 2026-11-22

### Fixes & Improvements
- **Local GGUF Streaming Fixed**: Enabled `emit_partial_completion` in `LocalLlamaRepository` so `llama.cpp` streams tokens live to the chat bubble instead of stalling on `"Evaluating prompt on local CPU..."`.
- **Chat Message Persistence Fixed**: Replaced Room `OnConflictStrategy.REPLACE` in `ChatDao` with `INSERT (IGNORE)` + `UPDATE` transactions so updating thread previews no longer triggers `ON DELETE CASCADE` and wipes messages.
- **Native Lifecycle Safety**: Serialized model load/unload/completion with a `Mutex` and awaited active generation stop before releasing native contexts.
- **CI Robolectric Reliability**: Configured Gradle-managed offline Robolectric SDK resolution with Google's Maven Central mirror to avoid Maven Central HTTP 429 failures.
- **Formal Releases & In-App Version Info**: Added formal versioned GitHub Releases (`v1.1.0`), versioned APK artifacts with SHA-256 checksums, and an in-app Version & Changelog viewer.

## v1.0.0 (Build 1) - 2026-11-21

### Initial Release
- 100% offline on-device GGUF chat powered by bundled `llama.cpp` (`llamacpp-kotlin 0.4.0`).
- Curated 3.8B–4B models (`Qwen3.5-4B`, `Qwen3-4B`, `Gemma 3 4B`, `Phi-4-mini`), Hugging Face Hub search, resumable OkHttp downloads, and SAF local `.gguf` import.
- Room local conversation persistence and DataStore inference parameter tuning.
