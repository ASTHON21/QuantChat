package com.example.p8c2

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.quantchat.engine.core.VulkanProbeResult
import org.junit.Assume
import java.io.File
import java.io.RandomAccessFile

object DeviceTestConfig {
    const val TAG = "QuantChatP8C2"

    private const val ARG_MODEL_PATH = "quantchat_test_model"
    private const val ARG_MODEL_PATH_ALT = "model_path"
    private const val ARG_REQUIRE_MODEL = "require_model"
    private const val ARG_REQUIRE_VULKAN = "require_vulkan"
    private const val ARG_SMOKE_DURATION_SEC = "smoke_duration_sec"
    private const val ARG_ENDURANCE_DURATION_SEC = "endurance_duration_sec"
    private const val ARG_RUN_ENDURANCE = "run_endurance"
    private const val ARG_N_CTX = "n_ctx"
    private const val ARG_MAX_TOKENS = "max_tokens"

    private fun args(): Bundle = runCatching {
        InstrumentationRegistry.getArguments()
    }.getOrElse { Bundle.EMPTY }

    fun requireModel(): Boolean =
        args().getString(ARG_REQUIRE_MODEL)?.equals("true", ignoreCase = true) == true

    fun requireVulkan(): Boolean =
        args().getString(ARG_REQUIRE_VULKAN)?.equals("true", ignoreCase = true) == true

    fun smokeDurationMs(): Long {
        val sec = args().getString(ARG_SMOKE_DURATION_SEC)?.toLongOrNull()?.coerceAtLeast(5L) ?: 300L
        return sec * 1000L
    }

    fun enduranceEnabled(): Boolean =
        args().getString(ARG_RUN_ENDURANCE)?.equals("true", ignoreCase = true) == true

    fun enduranceDurationMs(): Long {
        val sec = args().getString(ARG_ENDURANCE_DURATION_SEC)?.toLongOrNull()?.coerceAtLeast(30L) ?: 1800L
        return sec * 1000L
    }

    fun contextSize(): Int =
        args().getString(ARG_N_CTX)?.toIntOrNull()?.coerceIn(256, 4096) ?: 512

    fun maxTokens(): Int =
        args().getString(ARG_MAX_TOKENS)?.toIntOrNull()?.coerceIn(4, 128) ?: 24

    fun resolveTestModelFile(context: Context): File? {
        val arguments = args()
        val explicitPath = arguments.getString(ARG_MODEL_PATH)
            ?.takeIf { it.isNotBlank() }
            ?: arguments.getString(ARG_MODEL_PATH_ALT)?.takeIf { it.isNotBlank() }

        if (explicitPath != null) {
            val file = File(explicitPath)
            if (isReadableValidGguf(file)) {
                Log.i(TAG, "Using explicit test GGUF model: ${file.absolutePath} (${file.length()} bytes)")
                return file
            }
            val copied = copyToPrivateTestModelsIfNeeded(context, file)
            if (copied != null) {
                return copied
            }
            Log.w(TAG, "Configured test model path is missing, unreadable, or invalid GGUF: $explicitPath")
            return null
        }

        val searchDirs = listOfNotNull(
            context.getExternalFilesDir("models"),
            File(context.filesDir, "models"),
            File(context.filesDir, "p8c2_test_models"),
            File(context.cacheDir, "models")
        )
        for (dir in searchDirs) {
            val match = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
                ?.sortedBy { it.length() }
                ?.firstOrNull { isReadableValidGguf(it) }
            if (match != null) {
                Log.i(TAG, "Discovered test GGUF model: ${match.absolutePath} (${match.length()} bytes)")
                return match
            }
        }
        return null
    }

    fun requireTestModelOrAssume(context: Context): File {
        val model = resolveTestModelFile(context)
        val instruction =
            "No valid .gguf test model found. Push a small GGUF (e.g. TinyLlama/Qwen-0.5B Q4) via: " +
                "adb push model.gguf ${context.getExternalFilesDir("models")?.absolutePath ?: "/sdcard/Android/data/${context.packageName}/files/models"}/test.gguf " +
                "or pass -e $ARG_MODEL_PATH <path>."
        if (requireModel()) {
            checkNotNull(model) { instruction }
        } else {
            Assume.assumeTrue(instruction, model != null)
        }
        return model!!
    }

    fun requireUsableVulkanOrAssume(probe: VulkanProbeResult) {
        val msg = "Vulkan GPU inference unavailable on this build/device: status=${probe.status.name}, reason=${probe.reason ?: probe.selfTestSummary}"
        if (requireVulkan()) {
            check(probe.isUsableForInference) { msg }
        } else {
            Assume.assumeTrue(msg, probe.isUsableForInference)
        }
    }

    fun isReadableValidGguf(file: File): Boolean {
        if (!file.exists() || !file.isFile || !file.canRead() || file.length() < 1024L) {
            return false
        }
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(4)
                raf.readFully(magic)
                magic[0] == 'G'.code.toByte() &&
                    magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() &&
                    magic[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun copyToPrivateTestModelsIfNeeded(context: Context, source: File): File? {
        if (!source.exists() || !source.isFile || !source.canRead()) return null
        val destDir = File(context.filesDir, "p8c2_test_models").apply { mkdirs() }
        val dest = File(destDir, source.name)
        return runCatching {
            if (!dest.exists() || dest.length() != source.length()) {
                source.inputStream().use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
            }
            if (isReadableValidGguf(dest)) dest else null
        }.getOrNull()
    }
}
