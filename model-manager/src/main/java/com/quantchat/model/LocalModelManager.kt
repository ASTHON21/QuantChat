package com.quantchat.model

import com.quantchat.engine.core.ModelCapabilityRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class GgufHeaderMetadata(
    val ggufVersion: Int,
    val tensorCount: Long,
    val kvCount: Long,
    val architecture: String?,
    val modelName: String?,
    val declaredContextLength: Int?,
    val embeddingLength: Int?,
    val blockCount: Int?,
    val kvHeadCount: Int?,
    val tokenizerModel: String?,
    val modelType: String? = null,
    val modelVersion: String? = null,
    val fileTypeCode: Int? = null,
    val fileTypeLabel: String? = null,
    val sizeLabel: String? = null,
    val poolingType: Int? = null,
    val tokenizerPre: String? = null,
    val vocabSize: Int? = null,
    val bosTokenId: Int? = null,
    val eosTokenId: Int? = null,
    val hasChatTemplate: Boolean = false,
    val chatTemplateSha256: String? = null,
    val modelRole: ModelCapabilityRole = ModelCapabilityRole.UNKNOWN,
    val roleClassificationReason: String = "Awaiting GGUF role classification"
) {
    val poolingTypeLabel: String?
        get() = when (poolingType) {
            0 -> "None"
            1 -> "Mean"
            2 -> "CLS"
            3 -> "Last"
            4 -> "Rank"
            null -> null
            else -> "Type($poolingType)"
        }

    fun estimateRuntimeMemoryMb(fileSizeBytes: Long, activeContextSize: Int): Long {
        val weightsMb = ((fileSizeBytes * 0.95) / (1024.0 * 1024.0)).toLong().coerceAtLeast(16L)
        val layers = blockCount ?: 32
        val kvHeads = kvHeadCount ?: 8
        val headDim = if (embeddingLength != null && kvHeads > 0) {
            (embeddingLength / maxOf(kvHeads, 1)).coerceIn(64, 256)
        } else {
            128
        }
        // F16 KV cache ~ 2 (K+V) * 2 bytes * layers * kvHeads * headDim * n_ctx
        val kvBytes = 4L * layers * kvHeads * headDim * activeContextSize.toLong()
        val kvMb = (kvBytes / (1024L * 1024L)).coerceAtLeast(32L)
        val runtimeScratchMb = 128L
        return weightsMb + kvMb + runtimeScratchMb
    }
}

object ModelRoleClassifier {

    private val DEDICATED_EMBEDDING_ARCHS = setOf(
        "bert",
        "nomic-bert",
        "nomic-bert-moe",
        "neo-bert",
        "jina-bert-v2",
        "roberta",
        "xlm-roberta",
        "t5encoder",
        "bge",
        "modernbert"
    )

    private val GENERATIVE_CHAT_ARCHS = setOf(
        "llama",
        "llama4",
        "qwen",
        "qwen2",
        "qwen2moe",
        "qwen3",
        "qwen3moe",
        "qwen35",
        "qwen35moe",
        "gemma",
        "gemma2",
        "gemma3",
        "gemma3n",
        "phi2",
        "phi3",
        "phimoe",
        "deepseek",
        "deepseek2",
        "mistral",
        "mixtral",
        "starcoder",
        "starcoder2",
        "command-r",
        "cohere2",
        "internlm2",
        "olmo",
        "olmo2",
        "granite",
        "granitemoe",
        "smollm",
        "smollm2",
        "smollm3",
        "baichuan",
        "yi",
        "chatglm",
        "falcon",
        "gpt2",
        "mpt",
        "rwkv6"
    )

    fun classify(
        architecture: String?,
        modelType: String?,
        poolingType: Int?,
        hasChatTemplate: Boolean,
        modelName: String? = null
    ): Pair<ModelCapabilityRole, String> {
        val archLower = architecture?.trim()?.lowercase(Locale.US).orEmpty()
        val typeLower = modelType?.trim()?.lowercase(Locale.US).orEmpty()

        if (typeLower == "embedding" || typeLower == "encoder" || typeLower == "reranker") {
            return ModelCapabilityRole.DEDICATED_EMBEDDING to
                "GGUF general.type=$modelType declares a dedicated embedding/encoder model"
        }

        if (archLower in DEDICATED_EMBEDDING_ARCHS) {
            return ModelCapabilityRole.DEDICATED_EMBEDDING to
                "GGUF architecture '$architecture' is a dedicated encoder/embedding family"
        }

        if (poolingType != null && poolingType > 0) {
            return ModelCapabilityRole.DEDICATED_EMBEDDING to
                "GGUF $archLower.pooling_type=$poolingType enables sequence pooling for embeddings"
        }

        if (hasChatTemplate) {
            val archLabel = architecture ?: "decoder"
            return ModelCapabilityRole.GENERATIVE_CHAT to
                "GGUF tokenizer.chat_template present ($archLabel generative chat)"
        }

        if (archLower in GENERATIVE_CHAT_ARCHS) {
            return ModelCapabilityRole.GENERATIVE_CHAT to
                "GGUF architecture '$architecture' is an autoregressive decoder LLM"
        }

        if (archLower.isNotBlank()) {
            return ModelCapabilityRole.GENERATIVE_CHAT to
                "GGUF architecture '$architecture' has no pooling encoder flags (treated as generative)"
        }

        val nameHint = modelName?.trim()?.takeIf { it.isNotBlank() } ?: "GGUF"
        return ModelCapabilityRole.UNKNOWN to
            "$nameHint lacks general.architecture/pooling metadata; assuming chat only"
    }

    fun resolveFileTypeLabel(code: Int?): String? = when (code) {
        0 -> "ALL_F32"
        1 -> "MOSTLY_F16"
        2 -> "MOSTLY_Q4_0"
        3 -> "MOSTLY_Q4_1"
        4 -> "MOSTLY_Q4_1_SOME_F16"
        7 -> "MOSTLY_Q8_0"
        8 -> "MOSTLY_Q5_0"
        9 -> "MOSTLY_Q5_1"
        10 -> "MOSTLY_Q2_K"
        11 -> "MOSTLY_Q3_K_S"
        12 -> "MOSTLY_Q3_K_M"
        13 -> "MOSTLY_Q3_K_L"
        14 -> "MOSTLY_Q4_K_S"
        15 -> "MOSTLY_Q4_K_M"
        16 -> "MOSTLY_Q5_K_S"
        17 -> "MOSTLY_Q5_K_M"
        18 -> "MOSTLY_Q6_K"
        19 -> "MOSTLY_IQ2_XXS"
        20 -> "MOSTLY_IQ2_XS"
        21 -> "MOSTLY_Q2_K_S"
        22 -> "MOSTLY_IQ3_XS"
        23 -> "MOSTLY_IQ3_XXS"
        24 -> "MOSTLY_IQ1_S"
        25 -> "MOSTLY_IQ4_NL"
        26 -> "MOSTLY_IQ3_S"
        27 -> "MOSTLY_IQ3_M"
        28 -> "MOSTLY_IQ2_S"
        29 -> "MOSTLY_IQ2_M"
        30 -> "MOSTLY_IQ4_XS"
        31 -> "MOSTLY_IQ1_M"
        32 -> "MOSTLY_BF16"
        36 -> "MOSTLY_TQ1_0"
        37 -> "MOSTLY_TQ2_0"
        else -> code?.let { "FTYPE_$it" }
    }
}

object GgufHeaderParser {

    private const val GGUF_MAGIC_LE = 0x46554747 // "GGUF" in little-endian
    private const val MAX_KV_SCAN = 512
    private const val MAX_STRING_BYTES = 16 * 1024
    private const val MAX_TEMPLATE_BYTES = 64 * 1024

    fun isValidMagic(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 24L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val magic = readIntLe(raf)
                magic == GGUF_MAGIC_LE
            }
        }.getOrDefault(false)
    }

    suspend fun parseHeader(file: File): GgufHeaderMetadata? = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || file.length() < 24L) return@withContext null
        runCatching {
            BufferedInputStream(FileInputStream(file), 64 * 1024).use { bis ->
                val dis = DataInputStream(bis)
                val magic = readIntLe(dis)
                if (magic != GGUF_MAGIC_LE) return@withContext null
                val version = readIntLe(dis)
                if (version !in 1..4) return@withContext null
                val tensorCount = readLongLe(dis)
                val kvCount = readLongLe(dis)

                val props = mutableMapOf<String, String>()
                var tokenArrayCount: Int? = null
                val limit = kvCount.coerceAtMost(MAX_KV_SCAN.toLong()).toInt()
                for (i in 0 until limit) {
                    val key = readGgufString(dis, MAX_STRING_BYTES) ?: break
                    val valueType = readIntLe(dis)
                    val maxStr = if (key == "tokenizer.chat_template") MAX_TEMPLATE_BYTES else MAX_STRING_BYTES
                    var parsedArrayCount: Long? = null
                    val valueStr = readGgufValueAsString(dis, valueType, maxStr) { count ->
                        parsedArrayCount = count
                    } ?: break
                    if (key == "tokenizer.ggml.tokens" && parsedArrayCount != null) {
                        tokenArrayCount = parsedArrayCount?.toInt()
                    }
                    if (key.length <= 128) {
                        props[key] = valueStr
                    }
                }

                val arch = props["general.architecture"]
                val name = props["general.name"]
                val modelType = props["general.type"]
                val modelVersion = props["general.version"]
                    ?: props["general.quantization_version"]?.let { "qver-$it" }
                val fileTypeCode = props["general.file_type"]?.toIntOrNull()
                val fileTypeLabel = ModelRoleClassifier.resolveFileTypeLabel(fileTypeCode)
                val sizeLabel = props["general.size_label"]

                val ctxLen = arch?.let { props["$it.context_length"]?.toIntOrNull() }
                val embLen = arch?.let { props["$it.embedding_length"]?.toIntOrNull() }
                val blocks = arch?.let { props["$it.block_count"]?.toIntOrNull() }
                val kvHeads = arch?.let { props["$it.attention.head_count_kv"]?.toIntOrNull() }
                val poolingType = arch?.let { props["$it.pooling_type"]?.toIntOrNull() }
                    ?: props["pooling_type"]?.toIntOrNull()
                val vocabSize = tokenArrayCount
                    ?: arch?.let { props["$it.vocab_size"]?.toIntOrNull() }

                val tokModel = props["tokenizer.ggml.model"]
                val tokPre = props["tokenizer.ggml.pre"]
                val bosTokenId = props["tokenizer.ggml.bos_token_id"]?.toIntOrNull()
                val eosTokenId = props["tokenizer.ggml.eos_token_id"]?.toIntOrNull()
                val chatTemplate = props["tokenizer.chat_template"]?.takeIf { it.isNotBlank() }
                val chatTemplateHash = chatTemplate?.let { shortSha256(it) }

                val (role, roleReason) = ModelRoleClassifier.classify(
                    architecture = arch,
                    modelType = modelType,
                    poolingType = poolingType,
                    hasChatTemplate = chatTemplate != null,
                    modelName = name ?: file.name
                )

                GgufHeaderMetadata(
                    ggufVersion = version,
                    tensorCount = tensorCount,
                    kvCount = kvCount,
                    architecture = arch,
                    modelName = name,
                    declaredContextLength = ctxLen,
                    embeddingLength = embLen,
                    blockCount = blocks,
                    kvHeadCount = kvHeads,
                    tokenizerModel = tokModel,
                    modelType = modelType,
                    modelVersion = modelVersion,
                    fileTypeCode = fileTypeCode,
                    fileTypeLabel = fileTypeLabel,
                    sizeLabel = sizeLabel,
                    poolingType = poolingType,
                    tokenizerPre = tokPre,
                    vocabSize = vocabSize,
                    bosTokenId = bosTokenId,
                    eosTokenId = eosTokenId,
                    hasChatTemplate = chatTemplate != null,
                    chatTemplateSha256 = chatTemplateHash,
                    modelRole = role,
                    roleClassificationReason = roleReason
                )
            }
        }.getOrNull()
    }

    private fun readGgufString(dis: DataInputStream, maxKeepBytes: Int): String? {
        val lenLong = readLongLe(dis)
        if (lenLong < 0 || lenLong > 4 * 1024 * 1024L) return null
        val len = lenLong.toInt()
        if (len == 0) return ""
        val readLen = len.coerceAtMost(maxKeepBytes)
        val bytes = ByteArray(readLen)
        dis.readFully(bytes)
        if (len > readLen) {
            skipFully(dis, (len - readLen).toLong())
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun skipGgufString(dis: DataInputStream): Boolean {
        val lenLong = readLongLe(dis)
        if (lenLong < 0 || lenLong > 4 * 1024 * 1024L) return false
        if (lenLong > 0L) {
            skipFully(dis, lenLong)
        }
        return true
    }

    private fun readGgufValueAsString(
        dis: DataInputStream,
        type: Int,
        maxStringBytes: Int,
        onArrayCount: ((Long) -> Unit)? = null
    ): String? {
        return when (type) {
            0 -> dis.readUnsignedByte().toString() // UINT8
            1 -> dis.readByte().toString() // INT8
            2 -> readShortLe(dis).toUShort().toString() // UINT16
            3 -> readShortLe(dis).toString() // INT16
            4 -> readIntLe(dis).toUInt().toString() // UINT32
            5 -> readIntLe(dis).toString() // INT32
            6 -> java.lang.Float.intBitsToFloat(readIntLe(dis)).toString() // FLOAT32
            7 -> (dis.readUnsignedByte() != 0).toString() // BOOL
            8 -> readGgufString(dis, maxStringBytes) // STRING
            9 -> { // ARRAY
                val elemType = readIntLe(dis)
                val count = readLongLe(dis)
                if (count < 0 || count > 2_000_000L) return null
                onArrayCount?.invoke(count)
                if (!skipGgufArray(dis, elemType, count)) return null
                "[array:$count]"
            }
            10 -> readLongLe(dis).toULong().toString() // UINT64
            11 -> readLongLe(dis).toString() // INT64
            12 -> java.lang.Double.longBitsToDouble(readLongLe(dis)).toString() // FLOAT64
            else -> null
        }
    }

    private fun skipGgufArray(dis: DataInputStream, elemType: Int, count: Long): Boolean {
        val fixedSize = when (elemType) {
            0, 1, 7 -> 1L
            2, 3 -> 2L
            4, 5, 6 -> 4L
            10, 11, 12 -> 8L
            else -> -1L
        }
        if (fixedSize > 0) {
            skipFully(dis, fixedSize * count)
            return true
        }
        if (elemType == 8) {
            for (i in 0 until count) {
                if (!skipGgufString(dis)) return false
            }
            return true
        }
        for (i in 0 until count) {
            readGgufValueAsString(dis, elemType, MAX_STRING_BYTES) ?: return false
        }
        return true
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                if (input.read() == -1) throw EOFException("Unexpected EOF skipping $bytesToSkip bytes")
                remaining--
            }
        }
    }

    private fun readShortLe(dis: DataInputStream): Short {
        val b = ByteArray(2)
        dis.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).short
    }

    private fun readIntLe(dis: DataInputStream): Int {
        val b = ByteArray(4)
        dis.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readLongLe(dis: DataInputStream): Long {
        val b = ByteArray(8)
        dis.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private fun readIntLe(raf: RandomAccessFile): Int {
        val b = ByteArray(4)
        raf.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun shortSha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(Locale.US, it) }
    }
}

class LocalModelRegistry(private val modelsDir: File) {

    private data class CacheKey(val fileName: String, val size: Long, val lastModified: Long)
    private val headerCache = ConcurrentHashMap<CacheKey, GgufHeaderMetadata>()

    suspend fun inspectHeader(fileName: String): GgufHeaderMetadata? {
        val file = File(modelsDir, fileName)
        if (!file.exists() || !file.isFile) return null
        val key = CacheKey(file.name, file.length(), file.lastModified())
        headerCache[key]?.let { return it }
        val parsed = GgufHeaderParser.parseHeader(file) ?: return null
        headerCache[key] = parsed
        return parsed
    }

    fun extractQuantTag(fileName: String): String {
        val upper = fileName.uppercase(Locale.US)
        val regex = Regex("(IQ[1-4]_[A-Z0-9_]+|Q[2-8]_[A-Z0-9_]+|BF16|F16|FP16|F32)")
        return regex.find(upper)?.value ?: "GGUF"
    }
}
