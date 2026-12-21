package com.torch.mcserver

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.StandardCopyOption

actual object Platform {
    actual val dataRoot: String
        get() = System.getProperty("torch.server.home")
            ?: File(System.getProperty("user.home"), ".torch-server").absolutePath

    actual fun now(): Long = System.currentTimeMillis()

    actual fun sleep(ms: Long) { Thread.sleep(ms) }

    actual fun timeFields(epochMs: Long): TimeFields {
        // 用设备本地时区：用户按本地时间设 cron（如晚 8 点），应按时区解释而非 UTC。
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = epochMs
        return TimeFields(
            minute = cal.get(java.util.Calendar.MINUTE),
            hour = cal.get(java.util.Calendar.HOUR_OF_DAY),
            dayOfMonth = cal.get(java.util.Calendar.DAY_OF_MONTH),
            month = cal.get(java.util.Calendar.MONTH) + 1,
            dayOfWeek = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1,
        )
    }

    actual fun mkdirs(path: String) {
        File(path).mkdirs()
    }

    actual fun exists(path: String): Boolean = File(path).exists()

    actual fun writeText(path: String, text: String) {
        val f = File(path)
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
    }

    actual fun readText(path: String): String = File(path).readText(Charsets.UTF_8)

    actual fun delete(path: String): Boolean = File(path).delete()

    actual fun deleteRecursively(path: String): Boolean =
        File(path).deleteRecursively()

    actual fun listChildren(path: String): List<String> =
        File(path).list()?.toList() ?: emptyList()

    actual fun fileSize(path: String): Long = File(path).length()

    actual fun sha1Of(path: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        File(path).inputStream().use { input ->
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } > 0) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    actual fun copy(from: String, to: String, overwrite: Boolean) {
        val src = File(from)
        val dst = File(to)
        dst.parentFile?.mkdirs()
        if (src.isDirectory) {
            src.copyRecursively(dst, overwrite = overwrite)
        } else {
            Files.copy(
                src.toPath(),
                dst.toPath(),
                if (overwrite) StandardCopyOption.REPLACE_EXISTING else StandardCopyOption.COPY_ATTRIBUTES,
            )
        }
    }

    actual fun compressToZip(sourceDir: String, zipPath: String) {
        val src = File(sourceDir)
        val out = File(zipPath)
        out.parentFile?.mkdirs()
        java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { zip ->
            src.walkTopDown().filter { it != src }.forEach { file ->
                val entry = file.relativeTo(src).path.replace(File.separatorChar, '/')
                if (file.isDirectory) {
                    zip.putNextEntry(java.util.zip.ZipEntry("$entry/"))
                    zip.closeEntry()
                } else {
                    zip.putNextEntry(java.util.zip.ZipEntry(entry))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    actual fun extractZip(zipPath: String, destDir: String) {
        val dest = File(destDir)
        dest.mkdirs()
        java.util.zip.ZipInputStream(File(zipPath).inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val target = File(dest, entry.name)
                // 防目录穿越攻击
                if (!target.canonicalPath.startsWith(dest.canonicalPath)) {
                    throw ServerException(ErrorCode.IO_ERROR, "非法压缩包路径: ${entry.name}")
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().buffered().use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    actual fun startProcess(
        command: List<String>,
        workingDir: String,
        env: Map<String, String>,
        onLine: (String) -> Unit,
    ): ProcessHandle {
        if (command.isEmpty()) {
            throw ServerException(ErrorCode.INVALID_ARGUMENT, "启动命令为空")
        }
        val builder = ProcessBuilder(command)
        builder.directory(File(workingDir))
        env.forEach { (k, v) -> builder.environment()[k] = v }
        builder.redirectErrorStream(true)
        val process = try {
            builder.start()
        } catch (e: Exception) {
            throw ServerException(ErrorCode.PROCESS_START_FAILED, "进程启动失败: ${e.message}", e)
        }
        // 独立线程逐行读取 stdout，推送到回调
        Thread {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { onLine(it) }
                }
            } catch (_: Exception) {
                // 进程结束时流会关闭，属正常
            }
        }.apply { isDaemon = true; name = "torch-server-stdout-${process.pid()}" }.start()
        return ProcessHandle(process)
    }

    actual fun rename(from: String, to: String) {
        val src = File(from)
        val dst = File(to)
        dst.parentFile?.mkdirs()
        if (!src.renameTo(dst)) throw ServerException(ErrorCode.IO_ERROR, "重命名失败: $from -> $to")
    }

    actual fun processById(pid: Long): ProcessHandle? = null // JVM 侧不作为外部进程管理入口

    // Linux/Android 页大小几乎恒为 4096；/proc 的 RSS 也按此换算。
    actual val pageSize: Long get() = 4096L

    actual fun procCpuTicks(pid: Long): Long = try {
        val stat = File("/proc/$pid/stat").readText()
        // comm 字段可能含空格并用括号包裹，取最后一个 ')' 之后的字段。
        val rest = stat.substring(stat.lastIndexOf(')') + 1).trim().split(Regex("\\s+"))
        // rest[0]=state, [1]=ppid ... utime 是第 12 项(索引 11)、stime 第 13 项(索引 12)
        val utime = rest.getOrNull(11)?.toLongOrNull() ?: return -1
        val stime = rest.getOrNull(12)?.toLongOrNull() ?: return -1
        utime + stime
    } catch (_: Throwable) { -1 }

    actual fun procRssPages(pid: Long): Long = try {
        // statm 第二项是常驻页数
        File("/proc/$pid/statm").readText().trim().split(Regex("\\s+"))
            .getOrNull(1)?.toLongOrNull() ?: -1
    } catch (_: Throwable) { -1 }
}
