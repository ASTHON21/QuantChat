package com.example.data

import com.example.BuildConfig

data class ReleaseChangelogEntry(
    val version: String,
    val buildNumber: Int,
    val date: String,
    val badge: String,
    val highlights: List<String>
)

data class VersionAxesBreakdown(
    val ui: Int,
    val core: Int,
    val diagnostics: Int,
    val security: Int
)

object AppReleaseInfo {
    val versionName: String get() = BuildConfig.VERSION_NAME
    val versionCode: Int get() = BuildConfig.VERSION_CODE
    val buildType: String get() = BuildConfig.BUILD_TYPE
    val gitSha: String get() = BuildConfig.GIT_SHA
    val fullVersionLabel: String get() = "v$versionName ($versionCode)"
    val versionAxes: VersionAxesBreakdown get() = parseVersionAxes(versionName)

    fun parseVersionAxes(rawVersion: String = versionName): VersionAxesBreakdown {
        val cleaned = rawVersion.trim().removePrefix("v").removePrefix("V")
        val segments = cleaned.split('.').mapNotNull { it.trim().toIntOrNull() }
        return VersionAxesBreakdown(
            ui = segments.getOrElse(0) { 0 },
            core = segments.getOrElse(1) { 0 },
            diagnostics = segments.getOrElse(2) { 0 },
            security = segments.getOrElse(3) { 0 }
        )
    }

    val changelog: List<ReleaseChangelogEntry> = listOf(
        ReleaseChangelogEntry(
            version = "v2.15.5.1",
            buildNumber = 22,
            date = "2026-12-05",
            badge = "CURRENT",
            highlights = listOf(
                "Diagnostic Flush Barrier (:engine-core): Added monotonic submitted/settled tracking to DefaultDiagnosticController and DefaultMetricsCollector so flushPendingPersistence() waits for in-flight consumer SQLite writes already dequeued from async channels.",
                "Test #5 Network & Assertion Hardening: Enforced explicit online/offline network capability checks (setDefaultNetworkActive(false)) and descriptive failure diagnostics across download resume, SHA-256 verification, SAF import, delete guard, and token scrubbing checks.",
                "CI Log Clarity (.github/workflows/build-apk.yml): Enabled --console=plain on CI :app:testDebugUnitTest runs to preserve full failure details."
            )
        ),
        ReleaseChangelogEntry(
            version = "v2.15.4.1",
            buildNumber = 21,
            date = "2026-12-04",
            badge = "RELEASED",
            highlights = listOf(
                "KSP 2.3.6 CI Fix: Upgraded com.google.devtools.ksp (2.3.5 -> 2.3.6) and enabled -Djava.awt.headless=true to resolve headless AWT ApplicationManager NullPointerException during CI KSP tasks.",
                "NativeLogFileManager Rotation & Flush Fix (:engine-core): Eliminated the background worker vs flushNowForExport() race and enforced line-boundary rotation inside writeLock so batched log bursts rotate deterministically.",
                "Test Worker Memory & Failure Logging: Set 1536m maxHeapSize and full failed-test stacktrace logging for :app:testDebugUnitTest alongside 3GB Gradle daemon headroom for 7GB Linux CI runners.",
                "GitHub Actions Node 24 & Artifact Diagnostics: Upgraded checkout@v6, setup-java@v5, setup-gradle@v6, upload-artifact@v6, and action-gh-release@v3, and added failure-triggered upload of JUnit HTML/XML test reports."
            )
        ),
        ReleaseChangelogEntry(
            version = "v2.15.3.1",
            buildNumber = 20,
            date = "2026-12-01",
            badge = "RELEASED",
            highlights = listOf(
                "Diagnostics = 3 (P8-C Application-Wide Integration): Automated event emission, operation_id correlation, and hardware/runtime metrics across Hardware/CPU, Vulkan GPU/CPU Failover, Memory (PEAK_MEMORY_MB + OOM guard), Thermal API, Inference Engine, Session KV manifests, Model/Download lifecycle, Local HTTP API/SSE, Android FGS/WorkManager/Application lifecycle, and Agent workflow correlation.",
                "Urgent Immediate Persistence & Init Ordering Fix: Added DiagnosticController.recordImmediate for critical thermal shutdowns, OutOfMemoryError, GGUF verification failures, FGS timeouts/background blocks, and unclean prior process restarts; fixed QuantRuntimeHost property initialization ordering before QuantDiagnosticCoordinator construction.",
                "Radical Honesty & Privacy: Explicitly distinguishes unsupported Thermal API from NOMINAL, flags CPU affinity/frequency controls unsupported, keeps AGENT_MANAGER NOT_AVAILABLE, documents Model Rollback as unimplemented, strips tokens/private chat content, and scopes JVM/Robolectric tests separately from unverified C++ NDK/device execution."
            )
        ),
        ReleaseChangelogEntry(
            version = "v2.15.2.1",
            buildNumber = 19,
            date = "2026-12-01",
            badge = "RELEASED",
            highlights = listOf(
                "Diagnostics = 2 (P8-B Storage & Metrics): Added SQLite DiagnosticStorage (v1 -> v2 migration, filtered/paginated queries, bounded retention cleanup, corruption recovery) plus unified DefaultMetricsCollector covering all 11 real hardware, inference, download, and HTTP metrics without fabricated values.",
                "Native & Kotlin Rotating Logs (:engine-vulkan / :engine-core): Added non-blocking async background C++ log rotation and Kotlin NativeLogFileManager capturing JNI, load, alloc, and inference errors with operation_id correlation.",
                "Privacy Filter & Bundle Export: Enforced DiagnosticPrivacyFilter across SQLite, native log files, and DiagnosticBundleExporter (JSON + ZIP runtime/health/events/metrics/logs) never storing API keys, tokens, or chat content."
            )
        ),
        ReleaseChangelogEntry(
            version = "v2.15.1.1",
            buildNumber = 18,
            date = "2026-11-30",
            badge = "RELEASED",
            highlights = listOf(
                "Diagnostics = 1 (P8-A Foundation): Established backend-independent DiagnosticController, DiagnosticRegistry, unified DiagnosticEvent schema, DiagnosticErrorCode, DiagnosticOperationContext (operation_id correlation), and async non-blocking Channel dispatch in :engine-core.",
                "JNI / C++ Adapter (:engine-vulkan): Added bounded C++17 NativeDiagBuffer, JNI drain/correlation entry points, and VulkanNativeDiagnosticAdapter translating native records without exposing llama.cpp internals.",
                "11-Subsystem Registration (:app): Wired QuantDiagnosticCoordinator on QuantRuntimeHost registering all 11 canonical subsystems and reporting true initialization states (including AGENT_MANAGER as NOT_AVAILABLE)."
            )
        ),
        ReleaseChangelogEntry(
            version = "v2.15.0.1",
            buildNumber = 17,
            date = "2026-11-29",
            badge = "RELEASED",
            highlights = listOf(
                "UI = 2 (M3 Dual-Audience Redesign): Replaced the single long settings sheet with a 3-tab NavigationBar / adaptive NavigationRail shell (Chats | Models | Console), high-contrast system-following Dark/Light themes, expressive 16–24dp rounded surfaces, and an expandable inline telemetry drawer.",
                "Security = 1 (Phase 4 API & Transport Hardening): Formalized 127.0.0.1 loopback default, opt-in 0.0.0.0 LAN confirmation + Wi-Fi preflight, constant-time Bearer token auth & rotation, network_security_config.xml cleartext restrictions, and sanitized Access Logs under the 4th Security axis.",
                "4-Axis Versioning & Engineering Governance: Adopted v<UI>.<Core>.<Diagnostics>.<Security> in version.properties, added PROJECT_PRINCIPLES.md (GitHub push checklist & radical honesty rules), and enforced CI 4-segment + changelog verification."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.15.0",
            buildNumber = 16,
            date = "2026-11-28",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 4: Upgraded local OpenAI-compatible HTTP API platform (http://127.0.0.1:8080/v1) implementing /health, /v1/models, /v1/runtime, /v1/runtime/status, /v1/runtime/unload, /v1/capabilities, /v1/chat/completions, /v1/completions (raw prompt mode), and batch /v1/embeddings.",
                "Added true HTTP Transfer-Encoding: chunked SSE streaming (stream: true), full temperature / top_p / max_tokens / stop sequence enforcement, client disconnect -> backend.cancel(), and busy 503 engine_busy / model_not_loaded protection.",
                "Added hardened loopback default (127.0.0.1) + opt-in LAN remote access (0.0.0.0) with network preflight, constant-time Bearer API Token authentication & live rotation, sanitized Access Log ring buffer, network_security_config.xml cleartext restriction, and idle auto-stop watchdog.",
                "Added LocalApiForegroundService (specialUse FGS) keeping the local API server alive in the background with Stop notification action, plus upgraded Settings API Console UI with editable port, LAN security confirmation, token management, idle timeout chips, copyable curl quick-test, and 7-route gate telemetry."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.14.0",
            buildNumber = 15,
            date = "2026-11-27",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 3.4: Added interactive terminal-style Native API Self-Check & KV Lab inside Inference Settings with editable probe input, Tokenize→Detokenize ID/text previews, dedicated embedding vector dimension & slice previews, Context Token Breakdown probes, live KV Cache hit/rebuild status, and a collapsible GGUF Metadata Inspector.",
                "Exposed activeModelHeader on OrchestratorSnapshot for live GGUF role/architecture/quant/vocab/template inspection without re-parsing files.",
                "Cleaned up legacy bare .meta KV cache fallback paths in SessionCacheManager while retaining automatic legacy cleanup and adding Phase 3.4 end-to-end integration coverage."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.13.0",
            buildNumber = 14,
            date = "2026-11-27",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 3.3: Wired real tokenize/detokenize round-trips and context token breakdowns (system, history, prompt, headroom) across RuntimeOrchestrator, QuantRuntimeHost, and QuantTerminalViewModel.",
                "Aligned embeddings & honest capability reporting: RuntimeOrchestrator.generateEmbedding returns dimensions, L2 norm, and elapsed timing only when RuntimeCapabilities.embeddings is ready; incompatible models and empty vectors throw EngineError.UnsupportedCapability; Vulkan backend fixes saveSession token count and sessionId state sync.",
                "Calibrated benchmark contracts: corrected CPU & Vulkan isNativeBench=false with BenchmarkMeasurementMode.SEGMENTED_INFERENCE, added cancelBenchmark mid-run cancellation without GPU→CPU failover, and enforced Thermal Guard + benchmarking capability gates.",
                "Wired Local OpenAI HTTP Server (127.0.0.1:11435) into Settings (LocalHttpServerCard toggle, loopback endpoint, served counter, live route gates) with mutex serialization, engine_busy protection, /v1/capabilities, and strict RuntimeCapabilities enforcement on /v1/chat/completions & /v1/embeddings."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.12.0",
            buildNumber = 13,
            date = "2026-11-27",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 3.2: Upgraded SessionCacheManager to structured JSON manifests (.manifest.json) fingerprinting modelId, modelVersion, file digest/size, tokenizerModel, vocabSize, chatTemplateSha256, n_ctx, n_batch, KV format, backendType, system prompt SHA-256, cached tokens, and turn count.",
                "Added strict zero-tolerance KV cache compatibility validation that automatically deletes mismatched or legacy .llama_session caches on restore and surfaces SessionInvalidationEvent rebuild banners in ChatDetailScreen.",
                "Removed the hardcoded 12-turn context truncation cap in favor of dynamic tokenizer-measured sliding history trimming (binary-searched for long histories), added EngineError.ContextOverflow pre-flight gating, and added manual Reset KV Cache actions.",
                "Hardened generation cancellation across LlamaCppBackend, VulkanLlamaBackend, Vulkan JNI prefill chunk loops, ResilientFailoverBackend, and RuntimeOrchestrator so cancelled turns never deadlock mutexes, recover Ready state cleanly, and never overwrite healthy KV snapshots."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.11.0",
            buildNumber = 12,
            date = "2026-11-26",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 3.1: Added unified RuntimeCapabilities contract (chat, streaming, sessionPersistence, tokenization, embeddings, benchmarking, localHttpServer, gpuOffload, npuOffload) and ModelCapabilityRole (GENERATIVE_CHAT, DEDICATED_EMBEDDING, UNKNOWN) in :engine-core.",
                "Upgraded GgufHeaderParser with buffered 64 KiB binary scanning and ModelRoleClassifier distinguishing dedicated encoder/embedding GGUFs (general.type, pooling_type > 0, encoder archs) from generative chat LLMs (chat_template, decoder archs) with file type, vocab size, and template SHA-256 inspection.",
                "Synced live RuntimeCapabilities across LlamaCppBackend, VulkanLlamaBackend, ResilientFailoverBackend, NpuInferenceBackend, LocalHttpServer, and RuntimeOrchestrator — routing dedicated embedding GGUFs safely to CPU embedding mode.",
                "Added Runtime Capabilities section in UnifiedCapabilitiesCard, GGUF role badges & metadata rows in ModelsScreen, and capability-gated chat banners/send guards in ChatDetailScreen."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.10.0",
            buildNumber = 11,
            date = "2026-11-26",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 2.4: Retained ParcelFileDescriptor + mmap model loading with full file lifecycle governance across download, verification, mapping, unload, and safe deletion.",
                "Added GGUF structural header + Hugging Face LFS SHA-256 verification (ModelFileVerifier & .verified.json sidecars) enforcing pre-load integrity checks in RuntimeOrchestrator and on-demand Verify actions.",
                "Added OS FileChannel FileLock coordination (MmapLifecycleRegistry) pairing ref-counted shared read locks during active mmap leases with exclusive .lck write locks during downloads, SAF imports, and deletion.",
                "Tracked ParcelFileDescriptor & mmap leases in LlamaCppBackend and VulkanLlamaBackend so unloadModel() cleanly closes native contexts, PFDs, and FileLocks before releasing storage, plus active-mapping guards blocking deletion until unloaded.",
                "Added persistent .part.checkpoint.json manifests with HTTP Range/If-Range resume recovery (206 append, 200 reset, verified 416 promotion) and StatFs storage space checks with 256 MiB / 5% safety buffers."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.9.0",
            buildNumber = 10,
            date = "2026-11-26",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 2.3: Decoupled long-running GGUF downloads and local LLM inference from Activity/ViewModel lifecycles via Application-scoped QuantRuntimeHost and Android Foreground Services.",
                "Added ModelDownloadService (foregroundServiceType=\"dataSync\") with live progress notifications, Pause/Cancel notification actions, and Android 15 onTimeout safety handling.",
                "Added InferenceForegroundService (foregroundServiceType=\"specialUse\" with PROPERTY_SPECIAL_USE_FGS_SUBTYPE) displaying live token/backend telemetry, Stop action, and background survival on Activity rotation or task removal.",
                "Added ModelMaintenanceWorker via WorkManager for deferrable 24h storage cleanup (expired .part removal, GGUF magic check, orphan KV cache pruning, and catalog check) with Thermal Guard deferral, plus Android 13+ POST_NOTIFICATIONS & FGS background launch compliance."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.8.0",
            buildNumber = 9,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 2.2: Implemented 4-tier Android PowerManager Thermal API governance covering THERMAL_STATUS_NONE / LIGHT / MODERATE / SEVERE / CRITICAL and PowerManager thermal headroom forecasting.",
                "MODERATE thermal state automatically reduces CPU threads (Thermal Safe) and halves GPU layer offload (n_gpu_layers) in GpuOffloadPlanner.",
                "SEVERE thermal state enforces CPU-only execution, throttles token generation speed via inter-token pacing delays, and pauses non-essential tasks (thread calibration, hardware benchmarks, and active Hub downloads).",
                "CRITICAL thermal state immediately stops active inference (EngineError.ThermalShutdown), cancels pending tasks, and safely unloads the active llama.cpp / Vulkan context to release memory, with live status matrix and chat thermal banners."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.7.0",
            buildNumber = 8,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 2.1: Implemented 5-term memory admission planning (M_total = M_weights + M_KV + M_compute + M_runtime + M_reserve) using GGUF architecture dimensions, context window, batch size, and Vulkan GPU staging costs.",
                "Added ProcessMemoryProbe in :hardware-manager combining ActivityManager.MemoryInfo (availMem, threshold, lowMemory, memoryClass), process PSS, native heap allocation, and /proc/self/status VmRSS.",
                "Added strict pre-load admission gating in RuntimeOrchestrator throwing EngineError.InsufficientMemory before native llama.cpp allocation when headroom is exceeded, with automated safe n_ctx / CPU-only downgrade suggestions.",
                "Added 5-term memory admission breakdown pills on downloaded model cards, live process telemetry in Inference Settings, and an interactive Blocked Admission recovery dialog with 1-tap Downgrade & Load."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.6.0",
            buildNumber = 7,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 1.4: Added canonical DeviceCapabilities schema and HardwareCapabilityProvider contract in :engine-core with both reactive StateFlow updates and synchronous getDeviceCapabilities() snapshots.",
                "Upgraded HardwareCapabilityManager to maintain and emit live unified CPU, SIMD, GPU, NPU, memory, and integer thermal status snapshots across probes and PowerManager thermal callbacks.",
                "Integrated DeviceCapabilitiesPolicy directly into ResilientFailoverBackend for automatic GPU eligibility gating (low-memory & severe-thermal CPU fallback) and per-request thermal thread downshifting.",
                "Added Unified Device Capabilities card in Inference Settings displaying the live 6-field snapshot linked directly to engine routing and thermal guard status."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.5.0",
            buildNumber = 6,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 1.3: Added non-root Android NPU hardware detection (NpuCapabilityProbe) prioritizing Qualcomm Snapdragon Hexagon HTP (SM8xxx/SM7xxx generation hints) alongside MediaTek APU, Google Tensor TPU, Samsung Exynos NPU, and Android NNAPI.",
                "Added vendor-agnostic NpuInferenceBackend & NpuVendorDriverAdapter abstraction in :engine-core with typed EngineError.NpuBackendError rejection for unbundled SDKs or incompatible artifacts.",
                "Added optional JNI dlopen runtime check (libQnnHtp.so / libcdsprpc.so) in VulkanNativeBridge respecting non-root Android SELinux linker namespace boundaries.",
                "Added NpuCompatibilityEvaluator & UI NPU Diagnostics / Compatibility Gate banners that automatically route .gguf weights to Vulkan GPU or CPU with clear operator/format explanations."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.4.0",
            buildNumber = 5,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 1.2: Added modular :engine-vulkan backend with C++17 JNI integration against llama.cpp ggml-vulkan and CI arm64-v8a cross-compilation.",
                "Added 3-layer Vulkan capability probing (Android system features, GPU heap/16-bit/FP16 inspection, and live GPU buffer copy/operator self-test) with OpenCL documented as Phase 2.",
                "Added ResilientFailoverBackend routing and automatic CPU failover on Vulkan probe, load, or pre-decode inference failures without breaking existing CPU inference.",
                "Added unified Android RAM/VRAM auto GPU layer offload planner (n_gpu_layers) plus manual override slider, Chat GPU/CPU status pill, and GPU probe diagnostics."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.3.0",
            buildNumber = 4,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Phase 1.1: Upgraded sysfs CPU topology inspection (/sys/devices/system/cpu/) to classify Prime / Big / LITTLE clusters via cpu_capacity and frequency fallback.",
                "Added 4 adaptive CPU scheduling profiles (Eco, Balanced, Performance, Thermal Safe) with per-request dynamic n_threads injection and legal Process.setThreadPriority hints without reloading GGUF weights.",
                "Added live PowerManager thermal status listener that automatically downshifts to Thermal Safe at Moderate+ device temperatures and restores when cooled.",
                "Added 1-tap multi-thread benchmark calibration (Calibrate Optimal Threads) with DataStore device-signature persistence and clickable chat telemetry profile pill."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.2.0",
            buildNumber = 3,
            date = "2026-11-25",
            badge = "RELEASED",
            highlights = listOf(
                "Refactored runtime into 8 decoupled Gradle modules with unified InferenceBackend contracts and EngineLifecycleState.",
                "Added real Android CPU SIMD/cluster topology, free RAM admission, thermal monitoring, and hardware Run Bench diagnostics.",
                "Added binary GGUF header metadata parser, token context budgeting, and per-thread KV-cache session persistence.",
                "Established loopback OpenAI router module and Android Share / Process Text local prompt integration."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.1.0",
            buildNumber = 2,
            date = "2026-11-22",
            badge = "RELEASED",
            highlights = listOf(
                "Enabled llama.cpp partial token streaming so responses appear token-by-token instead of stalling on CPU prompt evaluation.",
                "Fixed Room foreign-key cascade bug where updating thread metadata wiped existing chat messages.",
                "Serialized native model load/unload lifecycle with active generation cancellation and added live token counter.",
                "Added versioned formal GitHub Releases, BuildConfig commit tracking, and in-app changelog viewer."
            )
        ),
        ReleaseChangelogEntry(
            version = "v1.0.0",
            buildNumber = 1,
            date = "2026-11-21",
            badge = "INITIAL",
            highlights = listOf(
                "100% offline GGUF local inference powered by bundled llama.cpp (arm64-v8a / x86_64).",
                "Curated 3.8B–4B models, Hugging Face Hub search, resumable OkHttp downloads, and SAF local .gguf import.",
                "Room local conversation persistence and DataStore inference parameter tuning."
            )
        )
    )
}
