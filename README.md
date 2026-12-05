# QuantChat

A 100% offline Android GGUF local AI chat application built with Kotlin, Jetpack Compose, Material 3, Room, and modular native `llama.cpp` (CPU + Vulkan GPU) runtime orchestration.

> **Engineering & Iteration Principles ([`PROJECT_PRINCIPLES.md`](PROJECT_PRINCIPLES.md))**
> 1. **4-Segment Versioning (`v<UI>.<Core>.<Diagnostics>.<Security>`)** — Currently **`v2.15.3.1` (`Build 20`)**: `UI` = interface/UX iterations, `Core` = runtime/engine/feature iterations, `Diagnostics` = app-wide fault detection & logging iterations (`P8-A/B/C` Kotlin subsystems & Robolectric JVM tests passing; P8-D UI pending; C++ NDK/physical hardware unverified in container), `Security` = app-wide security & hardening iterations.
> 2. **GitHub Push Hygiene** — Sync `version.properties`, `CHANGELOG.md`, and `AppReleaseInfo.kt`, keep secrets/keystores ignored, and pass `:app:testDebugUnitTest` + APK build before pushing.
> 3. **Radical Honesty** — Explicitly separate build-only compilation, JVM/Robolectric tests, incomplete requirement chains, and unverified real-device hardware paths in every report.

- **Zero Cloud / Zero Firebase Backend**: All conversations, downloaded weights, KV-cache snapshots, and inference run locally on-device.
- **Modular Multi-Engine Runtime**:
  - `engine-core`: Unified `InferenceBackend`, `RuntimeCapabilities` & `ModelCapabilityRole` contracts, `ResilientFailoverBackend` (GPU → CPU failover + thermal pacing), `NpuInferenceBackend` abstraction, `DeviceCapabilities` & `DeviceCapabilitiesPolicy`, and `MmapLifecycleRegistry` (`FileChannel` `FileLock` + PFD/`mmap` lease tracking).
  - `engine-llamacpp`: Native `llamacpp-kotlin` CPU inference, streaming token generation, `tokenize`/`detokenize`, `embed`, segmented prefill/decode benchmarking, KV-cache session save/restore, and explicit capability reporting.
  - `engine-vulkan`: Modular C++17 JNI `ggml-vulkan` GPU acceleration, prefill cancellation checkpoints, real KV session token reporting, and honest capability reporting.
  - `hardware-manager`: Sysfs Prime/Big/LITTLE CPU cluster probing, NPU/Hexagon/APU/NNAPI capability detection, `ProcessMemoryProbe`, and `PowerManager` 4-tier thermal monitoring + headroom forecasting.
  - `resource-manager`: Adaptive 4-mode CPU scheduler, `GpuOffloadPlanner`, 5-term `MemoryAdmissionPlanner`, `ThermalGovernor`, `RuntimeCapabilities` & Native API routing coordinated via `RuntimeOrchestrator`.
  - `model-manager` & `session-manager`: Buffered GGUF header metadata & role classifier (`GgufHeaderParser` / `ModelRoleClassifier`), `ModelFileVerifier` (GGUF + SHA-256), `StorageSpaceChecker` (`StatFs`), `ModelFileLifecycleManager` (active-mmap safe delete), `.part.checkpoint.json` resume manifests, tokenizer-measured `n_ctx` context budgeting, and `.manifest.json` KV-cache validation with automatic invalidation.
  - `system-integration`: `ModelDownloadService` (`dataSync` FGS), `InferenceForegroundService` (`specialUse` FGS), `LocalApiForegroundService` (`specialUse` FGS), `ModelMaintenanceWorker` (`WorkManager`), notification channels, and Share/Process-Text intent routing.
  - `local-server`: Hardened loopback (`127.0.0.1:8080/v1`) + opt-in LAN OpenAI-compatible HTTP API platform (`LocalOpenAiRouter` / `LocalHttpServer`) with real chunked SSE streaming, Bearer API Token auth, sanitized Access Logs, idle auto-stop watchdog, `/v1/runtime/status` & `/v1/runtime/unload`, `/v1/completions`, batch `/v1/embeddings`, and `engine_busy` protection.
- **Application-Scoped Decoupling (`QuantRuntimeHost`)**: Long-running model downloads and streaming inference survive Activity rotation and backgrounding via Foreground Services, while deferrable GGUF verification, expired `.part` cleanup, and orphan KV-cache pruning run via `WorkManager`.

## Automated APK Builds & Releases (GitHub Actions)

App versioning follows the 4-axis standard in [`version.properties`](version.properties) (`VERSION_NAME`, `VERSION_CODE`), [`PROJECT_PRINCIPLES.md`](PROJECT_PRINCIPLES.md), and [`CHANGELOG.md`](CHANGELOG.md). Every push to `main`/`master` or `v*` tag runs `.github/workflows/build-apk.yml`:

1. Validates the 4-segment `UI.Core.Diagnostics.Security` version format and checks `CHANGELOG.md` alignment.
2. Runs JVM/Robolectric unit tests (`gradle :app:testDebugUnitTest`).
3. Builds `QuantChat-v<VERSION_NAME>-debug.apk` (and `QuantChat-v<VERSION_NAME>-release.apk` if signing secrets exist) with `SHA256SUMS.txt`.
4. Publishes a formal versioned **GitHub Release** (`v<VERSION_NAME>`, `prerelease: false`, marked as Latest).

## Local Development

Requirements: JDK 21, Android SDK (API 36), Gradle 9.3.1.

```bash
# Run unit & Robolectric tests
gradle :app:testDebugUnitTest

# Build directly installable debug APK
gradle :app:assembleDebug
```
