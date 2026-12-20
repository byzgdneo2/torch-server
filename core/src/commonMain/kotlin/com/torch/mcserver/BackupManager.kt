package com.torch.mcserver

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 备份管理：对实例目录打包成 zip（保留 world / 配置 / 插件），记录元信息。 */
class BackupManager(private val registry: InstanceRegistry) {
    private val backupRoot: String get() = "${Platform.dataRoot}/backups"

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val metaPath get() = "$backupRoot/index.json"

    @Serializable
    data class BackupRecord(
        val id: String,
        val instanceId: String,
        val createdAt: Long,
        val sizeBytes: Long,
        val fileName: String,
    )

    fun list(instanceId: String? = null): List<BackupRecord> {
        if (!Platform.exists(metaPath)) return emptyList()
        return try {
            val all = json.decodeFromString<List<BackupRecord>>(Platform.readText(metaPath))
            if (instanceId == null) all else all.filter { it.instanceId == instanceId }
        } catch (e: Exception) {
            throw ServerException(ErrorCode.IO_ERROR, "读取备份索引失败: ${e.message}", e)
        }
    }

    /** 创建备份。只有真正停下来的实例才允许备份。 */
    fun create(instance: ServerInstance): BackupRecord {
        // 只判断 RUNNING 会漏掉 STARTING：服务端刚拉起、世界文件正在写的时候备份，
        // 拿到的是半成品。STOPPING 同理。
        val st = instance.state.value
        if (st != InstanceState.STOPPED && st != InstanceState.CRASHED) {
            throw ServerException(
                ErrorCode.ILLEGAL_STATE,
                "请先停止实例再备份（当前状态: $st）: ${instance.config.id}",
            )
        }
        Platform.mkdirs(backupRoot)
        val id = "${instance.config.id}-${Platform.now()}"
        val fileName = "$id.zip"
        val dest = "$backupRoot/$fileName"
        try {
            Platform.compressToZip(instance.instanceDir, dest)
        } catch (e: Exception) {
            throw ServerException(ErrorCode.IO_ERROR, "备份失败: ${e.message}", e)
        }
        val record = BackupRecord(
            id = id,
            instanceId = instance.config.id,
            createdAt = Platform.now(),
            sizeBytes = Platform.fileSize(dest),
            fileName = fileName,
        )
        val all = list().toMutableList()
        all.add(record)
        try {
            Platform.writeText(metaPath, json.encodeToString(all))
        } catch (e: Exception) {
            throw ServerException(ErrorCode.IO_ERROR, "写入备份索引失败: ${e.message}", e)
        }
        return record
    }

    /** 恢复到指定实例目录（会先清空目标目录）。 */
    fun restore(record: BackupRecord, targetInstance: ServerInstance) {
        if (targetInstance.state.value != InstanceState.STOPPED) {
            throw ServerException(ErrorCode.ILLEGAL_STATE, "恢复前实例必须停止")
        }
        val src = "$backupRoot/${record.fileName}"
        if (!Platform.exists(src)) throw ServerException(ErrorCode.NOT_FOUND, "备份文件不存在: $src")
        val target = targetInstance.instanceDir
        val staged = "${target}.restore-new"
        val old = "${target}.restore-old"
        // 先解压到临时目录：解压失败时原存档完全不动。
        Platform.deleteRecursively(staged)
        try {
            Platform.extractZip(src, staged)
        } catch (e: Exception) {
            Platform.deleteRecursively(staged)
            throw ServerException(ErrorCode.IO_ERROR, "恢复失败（备份解压出错，原存档未改动）: ${e.message}", e)
        }
        // 解压成功后再原子替换：原目录 -> old，临时 -> 正式。
        try {
            Platform.deleteRecursively(old)
            if (Platform.exists(target)) Platform.rename(target, old)
            Platform.rename(staged, target)
            Platform.deleteRecursively(old)
        } catch (e: Exception) {
            // 替换失败：尽力回滚到原目录。
            if (!Platform.exists(target) && Platform.exists(old)) {
                try { Platform.rename(old, target) } catch (_: Exception) {}
            }
            throw ServerException(ErrorCode.IO_ERROR, "恢复替换失败，已尝试回滚: ${e.message}", e)
        }
    }

    fun delete(record: BackupRecord) {
        Platform.delete("$backupRoot/${record.fileName}")
        val all = list().filterNot { it.id == record.id }
        Platform.writeText(metaPath, json.encodeToString(all))
    }
}
