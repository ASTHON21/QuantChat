package com.quantchat.hardware

import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Samples real device or process CPU utilization without fabricating unavailable numbers.
 * Returns null cleanly when /proc/stat is blocked by SELinux or when a prior baseline
 * delta has not yet elapsed.
 */
object CpuUtilizationSampler {

    private val lock = Any()
    private var lastSystemTotal: Long = -1L
    private var lastSystemIdle: Long = -1L
    private val lastProcCpuMs = AtomicLong(-1L)
    private val lastWallMs = AtomicLong(-1L)

    fun samplePercent(): Double? {
        sampleProcStatDelta()?.let { return it }
        return sampleProcessCpuDelta()
    }

    private fun sampleProcStatDelta(): Double? = synchronized(lock) {
        val line = runCatching {
            File("/proc/stat").takeIf { it.canRead() }?.bufferedReader()?.use { it.readLine() }
        }.getOrNull() ?: return null
        if (!line.startsWith("cpu ")) return null
        val parts = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (parts.size < 4) return null
        val idle = parts[3] + (parts.getOrNull(4) ?: 0L)
        val total = parts.sum()
        val prevTotal = lastSystemTotal
        val prevIdle = lastSystemIdle
        lastSystemTotal = total
        lastSystemIdle = idle
        if (prevTotal < 0L || total <= prevTotal) return null
        val totalDelta = (total - prevTotal).toDouble()
        val idleDelta = (idle - prevIdle).coerceAtLeast(0L).toDouble()
        val busyPct = ((totalDelta - idleDelta) / totalDelta) * 100.0
        return busyPct.coerceIn(0.0, 100.0)
    }

    private fun sampleProcessCpuDelta(): Double? {
        val nowWall = SystemClock.elapsedRealtime()
        val nowCpu = runCatching { Process.getElapsedCpuTime() }.getOrNull() ?: return null
        if (nowCpu < 0L) return null
        val prevWall = lastWallMs.getAndSet(nowWall)
        val prevCpu = lastProcCpuMs.getAndSet(nowCpu)
        if (prevWall < 0L || prevCpu < 0L) return null
        val wallDelta = (nowWall - prevWall).coerceAtLeast(1L)
        val cpuDelta = (nowCpu - prevCpu).coerceAtLeast(0L)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val pct = (cpuDelta.toDouble() / (wallDelta.toDouble() * cores)) * 100.0
        return pct.coerceIn(0.0, 100.0)
    }
}
