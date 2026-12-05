# P8-A — Diagnostic System Foundation & Architecture

## 1. Scope & Design Goals
P8-A establishes the **backend-independent, thread-safe, asynchronous architecture** for QuantChat's centralized Automated Diagnostics and Observability System.

- **Included in P8-A**:
  - Canonical diagnostic contracts, event schema, error codes, operation correlation contexts, subsystem registry, and async controller in `:engine-core` (`com.quantchat.diagnostics`).
  - JNI/C++ native diagnostic ring buffer and Kotlin adapter in `:engine-vulkan` (`quantchat_native_diagnostics.h`, `VulkanNativeBridge`, `VulkanNativeDiagnosticAdapter`).
  - Registration adapters for all **11 canonical subsystems** in `:app` (`QuantDiagnosticCoordinator` wired on `QuantRuntimeHost`).
- **Explicitly Deferred (Later Phases)**:
  - Persistent SQLite/Room diagnostic log storage.
  - Continuous background hardware monitoring loops.
  - Automated self-healing / recovery state machines.
  - Jetpack Compose Diagnostic Dashboard UI.
  - Full cross-phase diagnostic regression suites.

---

## 2. Module Dependency & Decoupling Architecture

```
┌────────────────────────────────────────────────────────────────────────┐
│                              :app                                      │
│  QuantRuntimeHost ──▶ QuantDiagnosticCoordinator                       │
│   • Registers 11 DiagnosticModules (honest uninitialized/ready states) │
│   • Registers NativeDiagnosticAdapters                                 │
└───────────────────────────────┬────────────────────────────────────────┘
                                │ depends on (NO llama.cpp in diagnostics)
┌───────────────────────────────▼────────────────────────────────────────┐
│                     :engine-core (com.quantchat.diagnostics)           │
│  • DiagnosticController  ──▶ DefaultDiagnosticController (Channel+Flow)│
│  • DiagnosticRegistry    ──▶ DefaultDiagnosticRegistry (ConcurrentMap) │
│  • DiagnosticModule      / DiagnosticHealth / DiagnosticCapabilities   │
│  • DiagnosticEvent       / DiagnosticSeverity / DiagnosticResult       │
│  • DiagnosticErrorCode   / DiagnosticOperationContext                  │
│  • NativeDiagnosticAdapter / NativeDiagnosticRecord                    │
└───────────────▲────────────────────────────────────────▲───────────────┘
                │                                        │
┌───────────────┴───────────────┐        ┌───────────────┴───────────────┐
│        :engine-vulkan         │        │  Other Library Modules        │
│ VulkanNativeDiagnosticAdapter │        │  :hardware-manager            │
│        ▲                      │        │  :resource-manager            │
│        │ JNI drain            │        │  :model-manager               │
│ quantchat_native_diagnostics.h│        │  :session-manager             │
│ (C++17 bounded mutex ring)    │        │  :local-server                │
└───────────────────────────────┘        │  :system-integration          │
                                         │  :engine-llamacpp             │
                                         └───────────────────────────────┘
```

### Key Architectural Guarantees
1. **Zero `llama.cpp` Coupling**: `:engine-core` imports zero `llamacpp-kotlin` or `llama.h` symbols. All native runtime details stay behind `NativeDiagnosticAdapter` and mapped `DiagnosticErrorCode` enums.
2. **Non-Blocking Inference Safety**: `DiagnosticController.tryRecord()` and `record()` enqueue immutable `DiagnosticEvent` objects onto a bounded `Channel(capacity = 512, BufferOverflow.DROP_OLDEST)` via `trySend`—never blocking active token generation or disk I/O.
3. **Asynchronous Dispatch & Correlation**: A single `Dispatchers.Default + SupervisorJob()` consumer updates bounded in-memory history and broadcasts on `SharedFlow<DiagnosticEvent>`. `DiagnosticOperationContext` propagates `operation_id` across Kotlin calls and JNI via `VulkanNativeBridge.setDiagnosticOperationId`.
4. **Honest Registration Rule**: `DefaultDiagnosticRegistry.register(module)` never marks a subsystem `PASS` merely for registering. Modules report real state (`NOT_TESTED`, `NOT_AVAILABLE`, `WARNING`, `FAIL`, `RECOVERED`, `PASS`); unregistered or unimplemented subsystems such as `AGENT_MANAGER` honestly report `NOT_AVAILABLE`.

---

## 3. Unified `DiagnosticEvent` Schema

| Field | Type | Description |
|---|---|---|
| `timestamp` | `Long` | Epoch milliseconds when the event was recorded |
| `event_id` | `String` | Unique event identifier (`evt_...`) |
| `operation_id` | `String?` | Correlation ID propagated from `DiagnosticOperationContext` |
| `module` | `DiagnosticSubsystem` | One of the 11 canonical subsystems |
| `event_type` | `String` | Structured snake_case event identifier |
| `severity` | `DiagnosticSeverity` | `DEBUG`, `INFO`, `WARNING`, `ERROR`, `CRITICAL` |
| `result` | `DiagnosticResult` | `PASS`, `FAIL`, `WARNING`, `NOT_TESTED`, `NOT_AVAILABLE`, `RECOVERED` |
| `error_code` | `DiagnosticErrorCode` | Typed backend-independent fault code (`DIAG_OK`, etc.) |
| `duration_ms` | `Long?` | Optional operation duration |
| `app_version` | `String` | App 4-segment version (`BuildConfig.VERSION_NAME`) |
| `runtime_version` | `String` | Runtime contract identifier |
| `device_state` | `DiagnosticDeviceState` | Lightweight RAM/thermal/backend/foreground metadata |
| `diagnostic_details` | `Map<String, String>` | Sanitized structured key-value context |

---

## 4. Canonical Subsystem Registration Matrix

| # | Enum (`DiagnosticSubsystem`) | Implementation Status in Project | Honest Initial Report |
|---|---|---|---|
| 1 | `CPU_MANAGER` | Implemented (`HardwareCapabilityManager`, `CpuTopologyParser`) | `NOT_TESTED` until hardware profile probed, then `PASS` |
| 2 | `GPU_VULKAN_BACKEND` | Implemented (`VulkanLlamaBackend`, `VulkanNativeBridge`) | `NOT_TESTED` until probed; `PASS` or `NOT_AVAILABLE` |
| 3 | `MEMORY_MANAGER` | Implemented (`ProcessMemoryProbe`, `MemoryAdmissionPlanner`) | `NOT_TESTED` until sampled; `PASS` or `WARNING` |
| 4 | `THERMAL_MANAGER` | Implemented (`HardwareCapabilityManager`, `ThermalGovernor`) | `NOT_TESTED` until sampled; `PASS`/`WARNING`/`FAIL`/`NOT_AVAILABLE` |
| 5 | `INFERENCE_ENGINE` | Implemented (`RuntimeOrchestrator`, `LlamaCppBackend`, `ResilientFailoverBackend`) | `NOT_TESTED` when `Uninitialized`; `PASS` or `FAIL` |
| 6 | `SESSION_MANAGER` | Implemented (`SessionCacheManager`) | `NOT_TESTED` when idle; `PASS` or `WARNING` |
| 7 | `MODEL_MANAGER` | Implemented (`LocalModelRegistry`, `ModelFileLifecycleManager`) | `PASS` or `WARNING` on low storage |
| 8 | `DOWNLOAD_MANAGER` | Implemented (`HuggingFaceModelRepository`, `ModelDownloadService`) | `NOT_TESTED` when idle; `PASS` or `FAIL` |
| 9 | `LOCAL_HTTP_API` | Implemented (`LocalHttpServer`, `LocalOpenAiRouter`) | `NOT_TESTED` when `Stopped`; `PASS` (`Running`) or `FAIL` (`Error`) |
| 10 | `ANDROID_LIFECYCLE` | Implemented (`QuantChatApplication`, `BackgroundTaskRegistry`) | `PASS` or `WARNING` (missing notification permission) |
| 11 | `AGENT_MANAGER` | **Not implemented** | `initialized = false`, `NOT_AVAILABLE` (`DIAG_SUBSYSTEM_UNAVAILABLE`) |
