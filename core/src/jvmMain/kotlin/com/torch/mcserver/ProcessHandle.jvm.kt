package com.torch.mcserver

import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit

actual class ProcessHandle internal constructor(private val process: Process) {
    actual val pid: Long get() = process.pid()
    actual val alive: Boolean get() = process.isAlive

    private val outputWriter: java.io.BufferedWriter? = try {
        process.outputStream.bufferedWriter(Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    actual fun sendCommand(line: String) {
        val w = outputWriter ?: throw ServerException(ErrorCode.PROCESS_NOT_RUNNING, "进程 stdin 不可用")
        try {
            w.write(line)
            w.newLine()
            w.flush()
        } catch (e: Exception) {
            throw ServerException(ErrorCode.IO_ERROR, "写入指令失败: ${e.message}", e)
        }
    }

    actual fun destroy() { process.destroy() }

    actual fun destroyForcibly() { process.destroyForcibly() }

    actual fun waitFor() {
        try {
            process.waitFor()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ServerException(ErrorCode.ILLEGAL_STATE, "等待进程被中断", e)
        }
    }

    actual fun exitValue(): Int = process.exitValue()

    /** ticks/秒，x86/ARM 为 100。 */
    private val USER_HZ: Double = 100.0
    private var lastTicks: Long = -1L
    private var lastSampleMs: Long = 0L

    actual fun cpuPercent(): Double {
        val ticks = Platform.procCpuTicks(pid)
        if (ticks < 0) return 0.0
        val nowMs = System.currentTimeMillis()
        val prevTicks = lastTicks
        val prevMs = lastSampleMs
        lastTicks = ticks
        lastSampleMs = nowMs
        if (prevTicks < 0 || nowMs <= prevMs) return 0.0
        val deltaTicks = ticks - prevTicks
        if (deltaTicks < 0) return 0.0
        // 满负载 N 核时返回 N*100
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val seconds = (nowMs - prevMs) / 1000.0
        return (deltaTicks / USER_HZ / seconds * 100.0).coerceIn(0.0, 100.0 * cores)
    }

    actual fun memoryBytes(): Long {
        val pages = Platform.procRssPages(pid)
        return if (pages < 0) 0L else pages * Platform.pageSize
    }
}
