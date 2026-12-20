package com.torch.mcserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

/**
 * TorchServer —— 顶层门面（单一入口）。
 *
 * JVM 独立进程：`java -jar torch-server-all.jar` 启动后拿到该实例，接 CLI/HTTP 面板。
 * Android 库：火把依赖 AAR 后 `TorchServer(scope)` 直接用，注入 dataRoot 即可本地开服。
 *
 * 所有公开方法在生产级语义下：不吞异常、错误以 [ServerException] 携带 [ErrorCode] 上抛。
 */
class TorchServer(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob()),
) {
    val downloader = CoreDownloader()
    val registry = InstanceRegistry(scope)
    val backups = BackupManager(registry)
    val scheduler = Scheduler(registry, backups, scope)
    val monitor = Monitor(registry, scope)

    private val _events = MutableSharedFlow<ServerEvent>(replay = 50)
    val events: Flow<ServerEvent> = _events.asSharedFlow()

    /** 安装一个新实例（下载核心 + 生成默认配置 + 写 eula 待用户同意）。 */
    suspend fun install(
        name: String,
        version: String,
        coreType: CoreType,
        maxMemoryMb: Int = 2048,
        onProgress: (DownloadProgress) -> Unit = {},
    ): ServerInstance {
        val id = generateId(name, version, coreType)
        val config = InstanceConfig(
            id = id,
            name = name,
            version = version,
            coreType = coreType,
            maxMemoryMb = maxMemoryMb,
        )
        // 校验必须发生在创建实例之前：否则抛 UNSUPPORTED 时实例目录已经建好、
        // 注册表里留着一个永远启动不了的僵尸实例，重装还会命中 ALREADY_EXISTS 直接返回它。
        if (coreType == CoreType.FORGE || coreType == CoreType.NEOFORGE) {
            throw ServerException(
                ErrorCode.UNSUPPORTED,
                "Forge/NeoForge 需要先运行 installer 安装服务端，暂不支持自动安装，请用原版或 Paper",
            )
        }
        if (coreType == CoreType.BEDROCK) {
            throw ServerException(
                ErrorCode.UNSUPPORTED,
                "基岩版服务端是 zip 包，需解压后单独运行，暂不支持，请用 Java 版核心",
            )
        }
        val artifact = downloader.resolve(version, coreType)

        val instance = try {
            registry.create(config)
        } catch (e: ServerException) {
            if (e.code == ErrorCode.ALREADY_EXISTS) return registry.get(id)
            throw e
        }
        // 固定落盘名为 "${id}.jar"，与 ServerInstance.start() 的查找路径一致。
        try {
            downloader.download(artifact, instance.instanceDir, onProgress, jarName = coreJarName(id))
        } catch (e: Throwable) {
            // 下载/校验失败时回滚，别留半成品实例
            runCatching { registry.remove(id, deleteFiles = true) }
            throw e
        }
        // 生成默认 properties
        instance.properties.write(
            ServerProperties.Values(
                motd = "由 Torch Server 托管",
                port = config.port,
                maxPlayers = 20,
                onlineMode = true,
            ),
        )
        _events.emit(ServerEvent.InstanceInstalled(instance.config))
        return instance
    }

    /** 同意 EULA（必须由宿主 UI 在用户明确同意后调用）。 */
    fun acceptEula(instanceId: String) {
        registry.get(instanceId).properties.acceptEula()
    }

    /** 启动调度器与监控。 */
    fun startBackground() {
        scheduler.start()
        monitor.start()
        registry.all().forEach { monitor.observe(it) }
    }

    fun stopBackground() {
        scheduler.stop()
        monitor.stop()
    }

    /** 玩家管理入口。 */
    fun players(instanceId: String): PlayerManager =
        PlayerManager(registry.get(instanceId).instanceDir)

    /** FRP 隧道配置持久化（通用进程托管，不内置任何第三方服务）。 */
    fun saveFrpConfig(instanceId: String, config: FrpConfig) {
        val path = "${registry.get(instanceId).instanceDir}/frp.json"
        Platform.writeText(path, kotlinx.serialization.json.Json { prettyPrint = true }.encodeToString(config))
    }

    fun loadFrpConfig(instanceId: String): FrpConfig {
        val path = "${registry.get(instanceId).instanceDir}/frp.json"
        if (!Platform.exists(path)) return FrpConfig()
        return try {
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                .decodeFromString<FrpConfig>(Platform.readText(path))
        } catch (e: Exception) {
            throw ServerException(ErrorCode.IO_ERROR, "读取 FRP 配置失败: ${e.message}", e)
        }
    }

    private fun generateId(name: String, version: String, coreType: CoreType): String {
        val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(20)
        return "${slug}-${version}-${coreType.id}".replace(Regex("[^a-z0-9-]+"), "-")
    }

    /** 顶层事件。 */
    sealed interface ServerEvent {
        data class InstanceInstalled(val config: InstanceConfig) : ServerEvent
        data class InstanceStateChanged(val id: String, val state: InstanceState) : ServerEvent
        data class Error(val code: ErrorCode, val message: String) : ServerEvent
    }
}
