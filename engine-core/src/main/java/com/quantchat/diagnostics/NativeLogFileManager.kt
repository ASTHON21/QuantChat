package com.quantchat.diagnostics

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages asynchronous, rotating native log files on Dispatchers.IO so inference and
 * token streaming threads are never blocked by synchronous disk writes.
 *
 * Covers both:
 * - Kotlin-side native/JNI bridge events (`quantchat_native_0.log`..`quantchat_native_N.log`)
 * - C++-side rotating log files (`quantchat_cpp_0.log`..`quantchat_cpp_N.log`)
 *
 * Safely sanitizes sensitive strings and recovers gracefully from corrupted log files.
 */
class NativeLogFileManager(
    val logDirectory: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxRotatedFiles: Int = DEFAULT_MAX_ROTATED_FILES,
    workerDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(workerDispatcher + SupervisorJob())
    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<String>()
    private val writeLock = Any()
    private val droppedLines = AtomicLong(0L)
    @Volatile
    private var closed = false

    private val wakeSignal = Channel<Unit>(capacity = Channel.CONFLATED)

    init {
        if (!logDirectory.exists()) {
            logDirectory.mkdirs()
        }
        scope.launch {
            for (@Suppress("UNUSED_VARIABLE") signal in wakeSignal) {
                drainQueueAndWrite()
            }
        }
    }

    fun tryLogNativeEvent(
        timestampMs: Long = System.currentTimeMillis(),
        operationId: String?,
        module: DiagnosticSubsystem,
        eventType: String,
        severity: DiagnosticSeverity,
        result: DiagnosticResult,
        errorCode: DiagnosticErrorCode,
        details: Map<String, String> = emptyMap()
    ): Boolean {
        val cleanOp = operationId?.let { DiagnosticPrivacyFilter.sanitizeText(it, 64) } ?: "-"
        val cleanDetails = DiagnosticPrivacyFilter.sanitizeMap(details)
            .entries
            .joinToString(";") { (k, v) -> "$k=$v" }
        val line = buildString {
            append(formatUtc(timestampMs))
            append(" | sev=").append(severity.name)
            append(" | mod=").append(module.id)
            append(" | op=").append(cleanOp)
            append(" | evt=").append(DiagnosticPrivacyFilter.sanitizeText(eventType, 96))
            append(" | res=").append(result.name)
            append(" | err=").append(errorCode.code)
            if (cleanDetails.isNotEmpty()) {
                append(" | det=").append(cleanDetails)
            }
        }
        return enqueueLine(line)
    }

    fun tryLogNativeLine(rawLine: String): Boolean {
        val clean = DiagnosticPrivacyFilter.sanitizeText(rawLine, maxLength = 768)
        if (clean.isBlank()) return false
        return enqueueLine(clean)
    }

    private fun enqueueLine(line: String): Boolean {
        if (closed) {
            droppedLines.incrementAndGet()
            return false
        }
        synchronized(queueLock) {
            if (closed) {
                droppedLines.incrementAndGet()
                return false
            }
            if (pendingQueue.size >= MAX_BUFFERED_LINES) {
                pendingQueue.removeFirst()
                droppedLines.incrementAndGet()
            }
            pendingQueue.addLast(line)
        }
        wakeSignal.trySend(Unit)
        return true
    }

    suspend fun flushNowForExport(): List<File> = withContext(Dispatchers.IO) {
        drainQueueAndWrite()
        listLogFiles()
    }

    fun listLogFiles(): List<File> {
        if (!logDirectory.exists()) return emptyList()
        return logDirectory.listFiles()
            ?.filter { file ->
                file.isFile &&
                    (file.name.startsWith(KOTLIN_PREFIX) || file.name.startsWith(CPP_PREFIX)) &&
                    file.name.endsWith(".log")
            }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    fun totalLogBytes(): Long = listLogFiles().sumOf { it.length() }

    /**
     * Reads all readable lines across rotating native logs, recovering gracefully if a file
     * contains invalid UTF-8 bytes, NUL corruption, or exceeds safety thresholds.
     */
    fun readSanitizedLines(maxLinesPerFile: Int = 500): Map<String, List<String>> {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)

        return synchronized(writeLock) {
            val output = LinkedHashMap<String, List<String>>()
            for (file in listLogFiles()) {
                val safeLines = runCatching {
                    val maxRead = maxFileBytes.coerceAtLeast(16_384L).toInt().coerceAtMost(2 * 1024 * 1024)
                    val bytes = FileInputStream(file).use { fis ->
                        val len = file.length().coerceAtMost(maxRead.toLong()).toInt()
                        val buf = ByteArray(len)
                        var readTotal = 0
                        while (readTotal < len) {
                            val r = fis.read(buf, readTotal, len - readTotal)
                            if (r <= 0) break
                            readTotal += r
                        }
                        if (readTotal < buf.size) buf.copyOf(readTotal) else buf
                    }
                    decoder.reset()
                    val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
                    decoded.lineSequence()
                        .map { DiagnosticPrivacyFilter.sanitizeText(it, 768) }
                        .filter { it.isNotBlank() }
                        .toList()
                        .takeLast(maxLinesPerFile.coerceAtLeast(1))
                }.getOrElse {
                    // Quarantine or drop unreadable corrupted log file safely
                    runCatching { file.delete() }
                    emptyList()
                }
                output[file.name] = safeLines
            }
            output
        }
    }

    fun clearLogs() {
        synchronized(writeLock) {
            synchronized(queueLock) {
                pendingQueue.clear()
            }
            listLogFiles().forEach { runCatching { it.delete() } }
        }
    }

    fun droppedLineCount(): Long = droppedLines.get()

    fun shutdown() {
        closed = true
        wakeSignal.close()
        scope.cancel()
    }

    private fun drainQueueAndWrite() {
        synchronized(writeLock) {
            while (true) {
                val batch = synchronized(queueLock) {
                    if (pendingQueue.isEmpty()) {
                        emptyList()
                    } else {
                        val taken = ArrayList<String>(pendingQueue.size.coerceAtMost(64))
                        while (taken.size < 64 && pendingQueue.isNotEmpty()) {
                            taken.add(pendingQueue.removeFirst())
                        }
                        taken
                    }
                }
                if (batch.isEmpty()) break
                appendBatchLocked(batch)
            }
        }
    }

    private fun appendBatchLocked(lines: List<String>) {
        if (lines.isEmpty()) return
        if (!logDirectory.exists()) {
            logDirectory.mkdirs()
        }
        val activeFile = File(logDirectory, "${KOTLIN_PREFIX}0.log")
        val safeMaxBytes = maxFileBytes.coerceAtLeast(1024L)
        var currentLength = if (activeFile.exists()) activeFile.length() else 0L
        val chunk = java.io.ByteArrayOutputStream()

        fun flushChunk() {
            if (chunk.size() == 0) return
            val bytes = chunk.toByteArray()
            chunk.reset()
            runCatching {
                FileOutputStream(activeFile, true).use { fos ->
                    fos.write(bytes)
                }
                currentLength += bytes.size
            }
        }

        for (line in lines) {
            val lineBytes = (line + "\n").toByteArray(Charsets.UTF_8)
            if (currentLength + chunk.size() + lineBytes.size > safeMaxBytes &&
                (currentLength > 0L || chunk.size() > 0)
            ) {
                flushChunk()
                rotateLocked()
                currentLength = 0L
            }
            chunk.write(lineBytes)
        }
        flushChunk()
    }

    private fun rotateLocked() {
        val safeMaxFiles = maxRotatedFiles.coerceIn(1, 10)
        val oldest = File(logDirectory, "${KOTLIN_PREFIX}${safeMaxFiles - 1}.log")
        if (oldest.exists()) {
            oldest.delete()
        }
        for (idx in (safeMaxFiles - 2) downTo 0) {
            val src = File(logDirectory, "${KOTLIN_PREFIX}$idx.log")
            if (src.exists()) {
                val dst = File(logDirectory, "${KOTLIN_PREFIX}${idx + 1}.log")
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
            }
        }
    }

    private fun formatUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        return fmt.format(Date(ms))
    }

    companion object {
        const val KOTLIN_PREFIX = "quantchat_native_"
        const val CPP_PREFIX = "quantchat_cpp_"
        const val DEFAULT_MAX_FILE_BYTES = 512L * 1024L
        const val DEFAULT_MAX_ROTATED_FILES = 3
        private const val MAX_BUFFERED_LINES = 512
    }
}
