# Torch Server

跨平台 Minecraft 服务器管理核心，参考 [MSLX](https://github.com/MSLTeam/MSLX) 的功能设计，用 **Kotlin Multiplatform** 实现。

**一份核心代码，两种产物：**

- 🖥️ **JVM 独立进程**（`java -jar`）：跑在 Linux 服务器上，自带轻量 HTTP 管理接口。
- 📱 **Android AAR**：火把启动器直接依赖，用于手机本地开服，零 JNI。

采用前后端解耦设计：本仓库是"核心与守护层"，Web/桌面面板可对接 HTTP API 自行实现。

## 许可

Apache License 2.0。详见 [LICENSE](LICENSE)。

## 功能清单

| 模块 | 能力 | 状态 |
|---|---|---|
| 实例管理 | 创建 / 配置 / 启动 / 停止 / 强杀 / 删除 / 多实例 | ✅ |
| 核心下载 | Vanilla / Paper / Spigot / Fabric / Forge / NeoForge / 基岩版，sha1 校验 | ✅ |
| 版本列表 | 拉取 Mojang 版本清单 | ✅ |
| 配置 | server.properties 可视化读写（未知项保留）、eula 需用户显式同意 | ✅ |
| 进程守护 | stdout/stderr 流、崩溃自动重启、优雅 stop | ✅ |
| 控制台 | 实时日志流、指令下发（say/list/stop…） | ✅ |
| 定时任务 | 标准 5 段 cron：重启 / 停止 / 备份 / 自定义指令 | ✅ |
| 备份 | zip 打包 / 恢复 / 索引 / 删除（防目录穿越） | ✅ |
| 玩家管理 | 白名单 / OP / 封禁（原生 JSON 读写） | ✅ |
| 监控 | TPS / 在线人数（日志解析）、CPU / 内存快照流 | ✅ |
| FRP 配置 | 配置文件持久化（通用进程托管） | ✅ |
| HTTP 管理接口 | /health /api/instances /api/versions（JDK 内置 HttpServer） | ✅ |

### 明确不做（依赖外部服务、无法自研复刻）

- ❌ 内置 MEFRP / MSLFrp 等第三方内网穿透服务（账号/服务在别人手里）。
- FRP 仅提供"通用进程托管 + 配置文件管理"能力，用户可自行放置 `frpc` 二进制与配置。

## 构建

```bash
# JVM 独立可执行 JAR（含全部依赖）
./gradlew :core:fatJar
java -Dtorch.server.home=/var/lib/torch-server -jar core/build/libs/torch-server-0.1.0-all.jar --port 8080

# Android AAR
./gradlew :core:assembleRelease   # 产物 core/build/outputs/aar/
```

## JVM 独立进程用法

```bash
# 默认只监听 127.0.0.1；token 仍必需（未指定时自动生成到 <dataRoot>/admin.token）
java -jar torch-server-all.jar --port 8080

# 对外监听建议显式指定 token（不指定也会生成随机 token，从令牌文件取）
java -jar torch-server-all.jar --port 8080 --host 0.0.0.0 --token 你的密钥
# 也可用环境变量 TORCH_ADMIN_TOKEN
```

管理接口（除 `/health` 外，**一律**需要 `Authorization: Bearer <token>` 或 `X-Auth-Token` 头；
令牌优先级：`--token` > `TORCH_ADMIN_TOKEN` > `<dataRoot>/admin.token`（首次启动自动生成，权限 600）。
变更类接口只接受 `POST`，方法不符返回 405：

- `GET  /health` — 健康检查
- `GET  /api/instances` — 所有实例快照
- `GET  /api/versions` — 可安装的 MC 版本
- `POST /api/instances/start`  body `{"id":"..."}` — 启动
- `POST /api/instances/stop`   body `{"id":"..."}` — 停止
- `POST /api/instances/command` body `{"id":"...","command":"say hi"}` — 下发指令

数据目录默认 `~/.torch-server`，可用 `-Dtorch.server.home=/path` 覆盖。目录结构：

```
<dataRoot>/
├── instances.json        # 实例配置
├── tasks.json            # 定时任务
├── backups/              # 备份 zip + 索引
└── instances/<id>/       # 各实例：server.jar / server.properties / eula.txt / world / ...
```

## Android 集成（火把）

```kotlin
// 1. 注入数据目录（在应用初始化时）
TorchServerAndroid.configureDataRoot(filesDir.resolve("mcserver").absolutePath)

// 2. 创建核心
val torch = TorchServerAndroid.create(viewModelScope)

// 3. 安装实例（下载核心 + 默认配置）
val instance = torch.install("我的世界", "1.20.1", CoreType.PAPER, maxMemoryMb = 1024) { progress ->
    // 下载进度
}

// 4. 用户明确同意 EULA 后
torch.acceptEula(instance.config.id)

// 5. 启动（javaPath 需传自带的 JRE bin/java）
instance.start()
```

> Android 上 `ProcessBuilder` 能否 exec 取决于 ROM 与 SELinux；生产环境建议由宿主（火把）接管进程启动，把 `javaPath` 指向自带 JRE。

## 设计原则

- **不吞异常**：所有失败以 `ServerException(code, message, cause)` 上抛，携带稳定 `ErrorCode`。
- **EULA 合规**：绝不自动同意，必须由宿主 UI 在用户明确同意后调用 `acceptEula()`。
- **安全**：备份解压防目录穿越；核心下载 sha1 校验。
- **可替换**：平台能力集中在 `Platform` expect/actual，JVM 与 Android 各自实现。
