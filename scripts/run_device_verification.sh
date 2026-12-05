#!/usr/bin/env bash
set -euo pipefail

# P8-C2 Real Android Device Verification & Build Runner
# Automates JVM tests, Robolectric tests, Debug + AndroidTest APK builds,
# ADB model push, instrumentation execution, and diagnostic log collection.

APP_ID="com.aistudio.quantchat.qk7mpx"
TEST_RUNNER="${APP_ID}.test/androidx.test.runner.AndroidJUnitRunner"
MODEL_DEVICE_DIR="/sdcard/Android/data/${APP_ID}/files/models"

MODE="build-and-unit"
MODEL_LOCAL_PATH=""
SMOKE_SECONDS="300"
ENDURANCE_SECONDS="1800"
RUN_ENDURANCE="false"
REQUIRE_VULKAN="false"
TARGET_CLASS=""
WITH_VULKAN_NATIVE="false"
OUT_DIR="device_verification_artifacts"

usage() {
  cat <<EOF
Usage: $0 [options]

Modes (--mode):
  build-and-unit   Run JVM + Robolectric unit tests and build Debug + AndroidTest APKs (default)
  quick            Build APKs, install on ADB device, run Tasks 1-6 + 30s smoke check
  smoke            Build APKs, install on ADB device, run full 5-minute configurable smoke test
  endurance        Build APKs, install on ADB device, run opt-in 30-minute endurance test
  suite            Build APKs, install on ADB device, run a specific instrumentation class (-c)

Options:
  --mode <mode>              Execution mode (build-and-unit | quick | smoke | endurance | suite)
  --model <path.gguf>        Local GGUF test model to push via ADB before running device tests
  --smoke-sec <seconds>      Duration override for smoke test (default: 300)
  --endurance-sec <seconds>  Duration override for endurance test (default: 1800)
  --require-vulkan           Fail instead of skipping if Vulkan GPU inference is unavailable
  --with-vulkan-native       Pass -PenableNativeVulkanBuild=true to Gradle (requires NDK + LLAMA_CPP_DIR)
  -c, --class <fqcn>         Fully qualified test class name for '--mode suite'
  --out <dir>                Output directory for logs and pulled DB artifacts (default: $OUT_DIR)
  -h, --help                 Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode) MODE="$2"; shift 2 ;;
    --model) MODEL_LOCAL_PATH="$2"; shift 2 ;;
    --smoke-sec) SMOKE_SECONDS="$2"; shift 2 ;;
    --endurance-sec) ENDURANCE_SECONDS="$2"; shift 2 ;;
    --require-vulkan) REQUIRE_VULKAN="true"; shift ;;
    --with-vulkan-native) WITH_VULKAN_NATIVE="true"; shift ;;
    -c|--class) TARGET_CLASS="$2"; shift 2 ;;
    --out) OUT_DIR="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1"; usage; exit 1 ;;
  esac
done

GRADLE_BIN="gradle"
if [[ -x "./gradlew" ]] && command -v gradle >/dev/null 2>&1; then
  GRADLE_BIN="gradle"
elif [[ -x "./gradlew" ]]; then
  GRADLE_BIN="./gradlew"
fi

GRADLE_FLAGS=("--no-configuration-cache")
if [[ "$WITH_VULKAN_NATIVE" == "true" ]]; then
  GRADLE_FLAGS+=("-PenableNativeVulkanBuild=true")
fi

echo "==> [1/4] Running JVM + Robolectric unit tests..."
"$GRADLE_BIN" :app:testDebugUnitTest "${GRADLE_FLAGS[@]}"

echo "==> [2/4] Building Debug APK & Android Instrumentation Test APK..."
"$GRADLE_BIN" :app:assembleDebug :app:assembleDebugAndroidTest "${GRADLE_FLAGS[@]}"

DEBUG_APK="app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
echo "    Debug APK:       $DEBUG_APK"
echo "    AndroidTest APK: $TEST_APK"

if [[ "$MODE" == "build-and-unit" ]]; then
  echo "==> build-and-unit complete. Attach a physical ARM64 Android device with ADB to execute instrumentation tests."
  exit 0
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: 'adb' not found on PATH. Connect an Android device and ensure Android Platform Tools are installed."
  exit 2
fi

DEVICE_STATE=$(adb get-state 2>/dev/null || true)
if [[ "$DEVICE_STATE" != "device" ]]; then
  echo "ERROR: No active ADB device detected (adb get-state returned: '$DEVICE_STATE')."
  exit 3
fi

mkdir -p "$OUT_DIR"

echo "==> [3/4] Installing APKs onto connected ADB device..."
adb install -r "$DEBUG_APK"
adb install -r -t "$TEST_APK"

EXTRA_ARGS=""
if [[ -n "$MODEL_LOCAL_PATH" ]]; then
  if [[ ! -f "$MODEL_LOCAL_PATH" ]]; then
    echo "ERROR: Model file not found: $MODEL_LOCAL_PATH"
    exit 4
  fi
  MODEL_BASENAME=$(basename "$MODEL_LOCAL_PATH")
  REMOTE_MODEL_PATH="${MODEL_DEVICE_DIR}/${MODEL_BASENAME}"
  echo "==> Pushing GGUF model to $REMOTE_MODEL_PATH..."
  adb shell "mkdir -p '$MODEL_DEVICE_DIR'"
  adb push "$MODEL_LOCAL_PATH" "$REMOTE_MODEL_PATH"
  EXTRA_ARGS="$EXTRA_ARGS -e quantchat_test_model $REMOTE_MODEL_PATH -e require_model true"
fi

if [[ "$REQUIRE_VULKAN" == "true" ]]; then
  EXTRA_ARGS="$EXTRA_ARGS -e require_vulkan true"
fi

echo "==> [4/4] Executing instrumentation tests (mode=$MODE)..."
adb logcat -c || true

case "$MODE" in
  quick)
    adb shell am instrument -w -r \
      -e package com.example.p8c2 \
      -e smoke_duration_sec 30 \
      $EXTRA_ARGS \
      "$TEST_RUNNER" | tee "$OUT_DIR/instrument_quick.log"
    ;;
  smoke)
    adb shell am instrument -w -r \
      -e class com.example.p8c2.LongRunningDeviceEnduranceTest#smokeTest_5MinConfigurable \
      -e smoke_duration_sec "$SMOKE_SECONDS" \
      $EXTRA_ARGS \
      "$TEST_RUNNER" | tee "$OUT_DIR/instrument_smoke.log"
    ;;
  endurance)
    adb shell am instrument -w -r \
      -e class com.example.p8c2.LongRunningDeviceEnduranceTest#enduranceTest_30MinOptional \
      -e run_endurance true \
      -e endurance_duration_sec "$ENDURANCE_SECONDS" \
      $EXTRA_ARGS \
      "$TEST_RUNNER" | tee "$OUT_DIR/instrument_endurance.log"
    ;;
  suite)
    if [[ -z "$TARGET_CLASS" ]]; then
      echo "ERROR: --mode suite requires -c <fully.qualified.TestClass>"
      exit 5
    fi
    adb shell am instrument -w -r \
      -e class "$TARGET_CLASS" \
      $EXTRA_ARGS \
      "$TEST_RUNNER" | tee "$OUT_DIR/instrument_suite.log"
    ;;
  *)
    echo "ERROR: Unsupported mode '$MODE'"
    exit 1
    ;;
esac

echo "==> Collecting diagnostic logcat & persisted artifacts to $OUT_DIR/..."
adb logcat -d -s QuantChatP8C2:* QuantChatVulkanJNI:* VulkanLlamaBackend:* AndroidRuntime:E > "$OUT_DIR/device_logcat.txt" || true
adb shell "run-as $APP_ID ls -la databases files/native_diagnostics" > "$OUT_DIR/app_storage_listing.txt" 2>/dev/null || true

echo "==> Done. Review outputs in $OUT_DIR/"
