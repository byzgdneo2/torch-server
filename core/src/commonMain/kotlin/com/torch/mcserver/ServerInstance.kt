package com.torch.mcserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 单个 MC 服务器实例：管理进程生命周期、控制台输出、自动重启。
 * 生产级设计：状态机受控、日志不吞、异常上抛由上层决定。
 */
class ServerInstance(
    val config: InstanceConfig,
    private val scope: CoroutineScope,
) {
    val instanceDir: String get() = "${Platform.dataRoot}/instances/${config.id}"

    private val _state = MutableStateFlow(InstanceState.STOPPED)
    val state: StateFlow<InstanceState> = _state.asStateFlow()

    private val _startedAt = MutableStateFlow<Long?>(null)
    val startedAt: StateFlow<Long?> = _startedAt.asStateFlow()

    private val _console = MutableSharedFlow<ConsoleLine>(
        replay = 200,
        extraBufferCapacity = 1000,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val console: Flow<ConsoleLine> = _console.asSharedFlow()

    private var process: ProcessHandle? = null
    private var monitorJob: Job? = null
    private var intentionalStop = false

    val properties = ServerProperties(instanceDir)

    /** 启动实例。重复启动会抛 ILLEGAL_STATE。 */
    fun start() {
        when (_state.value) {
            InstanceState.RUNNING, InstanceState.STARTING ->
                throw ServerException(ErrorCode.ILLEGAL_STATE, "实例 ${config.id} 已在运行")
            else -> Unit
        }
        if (!properties.eulaAccepted()) {
            throw ServerException(ErrorCode.ILLEGAL_STATE, "必须先同意 EULA 才能启动: ${config.id}")
        }
        val jar = "${instanceDir}/${coreJarName(config.id)}"
        if (!Platform.exists(jar)) {
            throw ServerException(ErrorCode.NOT_FOUND, "服务端核心不存在: $jar")
        }

        intentionalStop = false
        _state.value = InstanceState.STARTING

        val java = config.javaPath ?: "java"
        val command = buildList {
            add(java)
            add("-Xmx${config.maxMemoryMb}M")
            add("-Xms${config.minMemoryMb}M")
            addAll(config.extraJvmArgs.split(Regex("\\s+")).filter { it.isNotBlank() })
            add("-jar")
            add(coreJarName(config.id))
            add("nogui")
            addAll(config.extraServerArgs.split(Regex("\\s+")).filter { it.isNotBlank() })
        }

        try {
            process = Platform.startProcess(
                command = command,
                workingDir = instanceDir,
                onLine = { line ->
                    emitLine(line)
                    markReadyIfDone(line)
                },
            )
        } catch (e: ServerException) {
            _state.value = InstanceState.STOPPED
            throw e
        }

        _startedAt.value = Platform.now()
        // 保持 STARTING，直到日志里出现 "Done (x.xxxs)!" 再置 RUNNING。
        // 之前一启动就置 RUNNING，前端看到的“运行中”并不代表服务端真的接客。
        emitLine("实例进程已拉起 (pid=${process?.pid})，等待服务端就绪", LogLevel.INFO)

        // 守护：进程退出后按策略决定是否重启
        monitorJob = scope.launch {
            val p = process ?: return@launch
            try {
                p.waitFor()
            } catch (e: ServerException) {
                emitLine("进程等待异常: ${e.message}", LogLevel.ERROR)
            }
            val code = try { p.exitValue() } catch (_: Exception) { -1 }
            if (!intentionalStop) {
                _state.value = InstanceState.CRASHED
                emitLine("进程意外退出 (code=$code)", LogLevel.ERROR)
                if (config.autoRestart) {
                    emitLine("${config.restartDelaySeconds}s 后自动重启", LogLevel.WARN)
                    kotlinx.coroutines.delay(config.restartDelaySeconds * 1000L)
                    if (!intentionalStop) {
                        try { start() } catch (e: Exception) {
                            emitLine("自动重启失败: ${e.message}", LogLevel.ERROR)
                        }
                    }
                }
            } else {
                _state.value = InstanceState.STOPPED
            }
        }
    }

    /** 优雅停止：发送 stop 指令，等待；超时强制杀。 */
    fun stop() {
        if (_state.value == InstanceState.STOPPED) return
        intentionalStop = true
        val p = process ?: run {
            _state.value = InstanceState.STOPPED
            return
        }
        _state.value = InstanceState.STOPPING
        var forceKilled = false
        try {
            p.sendCommand("stop")
        } catch (e: ServerException) {
            emitLine("发送 stop 失败，强制终止: ${e.message}", LogLevel.WARN)
            p.destroyForcibly()
            forceKilled = true
        }
        // 等进程真正退出，再清状态。否则调度器紧接着 start() 会撞端口。
        // 轮询 alive 而非 waitFor()，避免无限阻塞；超时则强杀。
        val deadline = Platform.now() + STOP_TIMEOUT_MS
        while (p.alive && Platform.now() < deadline) {
            Platform.sleep(50)
        }
        if (p.alive) {
            emitLine("停止超时，强制终止进程", LogLevel.WARN)
            p.destroyForcibly()
            forceKilled = true
        }
        monitorJob?.cancel()
        _state.value = InstanceState.STOPPED
        process = null
        _startedAt.value = null
        emitLine(if (forceKilled) "实例已强制停止" else "实例已停止", LogLevel.INFO)
    }

    /** 强制终止。 */
    fun kill() {
        intentionalStop = true
        process?.destroyForcibly()
        monitorJob?.cancel()
        process = null
        _state.value = InstanceState.STOPPED
        _startedAt.value = null
        emitLine("实例已强制终止", LogLevel.WARN)
    }

    /** 下发控制台指令。 */
    fun command(line: String) {
        val p = process ?: throw ServerException(ErrorCode.PROCESS_NOT_RUNNING, "实例未运行: ${config.id}")
        if (!p.alive) throw ServerException(ErrorCode.PROCESS_NOT_RUNNING, "进程已退出: ${config.id}")
        p.sendCommand(line)
        emitLine("> $line", LogLevel.DEBUG)
    }

    /**
     * 采集当前进程的 CPU/内存。未运行或采集失败返回 0。
     * Monitor 每次轮询调用，cpuPercent 依赖两次采样的时间差。
     */
    fun sampleProcess(): Pair<Double, Long> {
        val p = process ?: return 0.0 to 0L
        if (_state.value != InstanceState.RUNNING) return 0.0 to 0L
        return try {
            p.cpuPercent() to (p.memoryBytes() / (1024 * 1024))
        } catch (_: Throwable) {
            0.0 to 0L
        }
    }

    /** 当前快照（监控信息由外部 Monitor 注入）。 */
    fun snapshot(
        cpuPercent: Double = 0.0,
        memoryMb: Long = 0,
        tps: Double? = null,
        onlinePlayers: Int = 0,
    ): InstanceSnapshot = InstanceSnapshot(
        config = config,
        state = _state.value,
        pid = process?.pid,
        startedAt = _startedAt.value,
        cpuPercent = cpuPercent,
        memoryMb = memoryMb,
        tps = tps,
        onlinePlayers = onlinePlayers,
    )

    private fun emitLine(text: String, level: LogLevel = parseLevel(text)) {
        _console.tryEmit(ConsoleLine(config.id, Platform.now(), level, text))
    }

    private fun parseLevel(text: String): LogLevel = when {
        text.contains("[ERROR]", true) || text.contains("Exception", true) -> LogLevel.ERROR
        text.contains("[WARN]", true) || text.contains("WARNING", true) -> LogLevel.WARN
        text.contains("[DEBUG]", true) -> LogLevel.DEBUG
        else -> LogLevel.INFO
    }

    /** 日志里出现就绪标志后再把状态从 STARTING 改成 RUNNING。 */
    private fun markReadyIfDone(line: String) {
        if (_state.value == InstanceState.STARTING && READY_PATTERN.containsMatchIn(line)) {
            _state.value = InstanceState.RUNNING
            emitLine("服务端已就绪", LogLevel.INFO)
        }
    }

    companion object {
        /** 发 stop 后等待进程退出的上限，超时强杀。 */
        private const val STOP_TIMEOUT_MS = 10_000L

        /** 原版 / Paper 系核心的就绪标志。 */
        private val READY_PATTERN = Regex("""Done \([\d.,]+s\)!""")
    }
}
