# QuantChat Engineering & Iteration Principles

> **READ FIRST IN EVERY SESSION / CONVERSATION**: These three permanent principles govern every code change, UI refinement, diagnostics/security update, GitHub push, and status report in this repository.

---

## Principle 1: 4-Segment Iteration Versioning (`v<UI>.<Core>.<Diagnostics>.<Security>`)

Central source of truth: [`version.properties`](version.properties) (`VERSION_NAME` + `VERSION_CODE`), synced with [`CHANGELOG.md`](CHANGELOG.md) and [`AppReleaseInfo.kt`](app/src/main/java/com/example/data/AppReleaseInfo.kt).

| Position | Axis Name | Meaning & When to Increment | Current Baseline (`v2.15.0.1`) |
|---|---|---|---|
| **1st** (`UI`) | **UI & UX Layer** | Every user-requested UI/UX layout, Material 3 theme, navigation, or visual/interaction adjustment. | `2` (M3 Dual-Audience Console + Telemetry Drawer redesign) |
| **2nd** (`Core`) | **Core & Native Engine** | Every underlying runtime, `llama.cpp` / Vulkan JNI, model/session/memory, or feature-pipeline iteration. | `15` (Phase 1–4 core runtime & OpenAI HTTP API) |
| **3rd** (`Diagnostics`) | **Error Detection & Telemetry** | Every iteration to app-wide fault/error detection, crash/exception capture, diagnostics, and logging systems. | `0` (Baseline diagnostics before dedicated fault-telemetry system) |
| **4th** (`Security`) | **Security & Hardening** | Every iteration to security controls, auth tokens, LAN/loopback gating, transport/cleartext rules, file locks, or permission hardening. | `1` (Phase 4 Bearer auth, LAN confirmation/preflight, cleartext restriction) |

### Version Bump Rules
1. Increment **only** the axis (or axes) actually modified in the current iteration; do **not** arbitrarily reset right-hand axes unless starting a full milestone reset explicitly requested by the user.
2. Increment `VERSION_CODE` monotonically (`+1`) on every release/push bump (`16 -> 17` for `v2.15.0.1`).
3. Always keep four dot-separated non-negative integers in `version.properties` (`^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$`).

---

## Principle 2: GitHub Push & Release Hygiene Checklist

Every push to `main`/`master` or `v*` tag triggers [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml), which compiles native Vulkan ARM64 libraries, runs JVM/Robolectric tests, builds Debug/Release APKs, extracts notes from `CHANGELOG.md`, and publishes a **GitHub Release**.

Before pushing to GitHub, verify **every item**:

1. **Version & Changelog Sync**:
   - Bump the affected axis in `version.properties` and increment `VERSION_CODE`.
   - Add a matching `## v<VERSION_NAME> (Build <VERSION_CODE>) - YYYY-MM-DD` section at the top of `CHANGELOG.md` (the CI workflow matches `## v<VERSION_NAME>` verbatim).
   - Add the matching `ReleaseChangelogEntry` in `app/src/main/java/com/example/data/AppReleaseInfo.kt` and move the prior `"CURRENT"` badge to `"RELEASED"`.
2. **Secret & Artifact Hygiene**:
   - Never commit `.env`, `*.jks`, `*.keystore`, `debug.keystore`, `local.properties`, `google-services.json`, or Bearer/Hugging Face tokens.
   - Verify `.gitignore` continues excluding build outputs (`build/`, `app/build/`, `.cxx/`, `dist/`).
3. **CI Native Toolchain Awareness**:
   - Note that `engine-vulkan` compiles `libquantchat_vulkan.so` for `arm64-v8a` inside GitHub Actions using NDK `27.2.12479018` + `llama.cpp`; verify any changes to JNI signatures in `VulkanNativeBridge.kt` stay strictly aligned with `engine-vulkan/src/main/cpp/`.
4. **Pre-Push Verification Gates**:
   - Run `gradle :app:testDebugUnitTest` (must pass 100% with 0 failures).
   - Run APK compilation (`gradle :app:assembleDebug` / `compile_applet`).
   - Confirm every Compose UI/screen/component file under `app/src/main/java/com/example/ui/` stays clean and modular (`< 500` lines).
5. **Tagging Discipline**:
   - Do not push an existing tag name if `version.properties` was not bumped, or GitHub Release publishing will overwrite or collide with an older tag.

---

## Principle 3: Radical Honesty & Verification Disclosure

Every engineering summary, pre-push note, or task completion report **must state truth without overclaiming**:

1. **Never equate "Compiles cleanly" with "Fully implemented & verified"**:
   - If a requirement was only partially implemented, stubbed, UI-only, or still missing edge-case wiring, state the exact gap explicitly.
2. **Separate Verification Tiers Honestly**:
   - **Compiled (`assembleDebug` / `compile_applet`)**: Proves Kotlin/Java/XML resources build, not runtime behavior.
   - **JVM / Robolectric Tested (`testDebugUnitTest`)**: Proves Kotlin logic, router/orchestrator contracts, and Compose semantics under simulated Android API 36—does **not** exercise physical JNI C++ `.so` execution, GPU Vulkan drivers, NPU HALs, thermal sensors, or real TCP sockets over Wi-Fi.
   - **Unverified on Physical Hardware**: Explicitly call out anything that requires a real ARM64 Android phone or live emulator (`adb` / `androidTest` are unavailable in the cloud build container).
3. **Cross-Session Note**:
   - Platform AI sessions start with fresh memory; therefore this file, the top section of `README.md`, and the header of `version.properties` serve as permanent workspace anchors so every future session reads and honors these three principles automatically when inspecting the repository.
