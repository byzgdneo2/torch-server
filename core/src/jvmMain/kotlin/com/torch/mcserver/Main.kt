package com.torch.mcserver

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.serializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.Executors

object BuildInfo {
    const val VERSION = "0.1.0"
}

/**
 * JVM 独立进程入口：
 *   java -jar torch-server-all.jar [--host 127.0.0.1] [--port 8080] [--token xxx]
 *
 * 管理接口鉴权策略：**永远需要 token**，本机也不例外。
 * 早期版本在 127.0.0.1 下放行，等于让本机任意网页都能 POST 起停服务器（CSRF）。
 * 未显式提供时自动生成一份随机 token 落到 <dataRoot>/admin.token，用户去那个文件里取。
 */
fun main(args: Array<String>) {
    fun arg(name: String): String? {
        val i = args.indexOf(name)
        return if (i >= 0) args.getOrNull(i + 1) else null
    }
    val port = arg("--port")?.toIntOrNull() ?: 8080
    val host = arg("--host") ?: "127.0.0.1"
    val token = resolveAdminToken(arg("--token"), host)

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val server = TorchServer(scope)
    server.startBackground()

    val http = HttpServer.create(InetSocketAddress(host, port), 0)
    registerRoutes(http, server, token)
    http.executor = Executors.newFixedThreadPool(8)
    http.start()

    println("Torch Server ${BuildInfo.VERSION} 已启动")
    println("dataRoot  = ${Platform.dataRoot}")
    println("管理接口  = http://$host:$port  (/health 公开，其余需 Bearer token)")
    println("令牌文件  = ${tokenFilePath()}（或 --token / TORCH_ADMIN_TOKEN 指定）")

    // 用 CountDownLatch 挂住主线程：Any() 没有 wait()，而 Thread.sleep 会占着线程空转。
    java.util.concurrent.CountDownLatch(1).await()
}

/** 令牌优先级：--token > TORCH_ADMIN_TOKEN > 复用/生成 dataRoot/admin.token。 */
private fun resolveAdminToken(explicit: String?, host: String): String {
    val given = explicit ?: System.getenv("TORCH_ADMIN_TOKEN") ?: ""
    if (given.isNotBlank()) return given
    val file = File(tokenFilePath())
    if (file.exists()) {
        val saved = runCatching { file.readText().trim() }.getOrDefault("")
        if (saved.isNotBlank()) return saved
    }
    val generated = randomToken()
    runCatching {
        file.parentFile?.mkdirs()
        file.writeText(generated)
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
    }
    return generated
}

private fun tokenFilePath(): String = File(Platform.dataRoot, "admin.token").absolutePath

private fun randomToken(): String {
    val bytes = ByteArray(24)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

/** 路由表：鉴权 + 方法 + 统一错误处理集中在这里，别让每个 handler 自己抄一遍。 */
private fun registerRoutes(http: HttpServer, server: TorchServer, token: String) {
    // 探活接口不返回版本号，避免无鉴权泄漏构建信息。
    http.createContext("/health") { ex -> respond(ex, 200, """{"status":"ok"}""") }

    guarded(http, token, "/api/instances", "GET") { ex ->
        respond(ex, 200, JsonCodec.encode(server.registry.snapshots()))
    }
    guarded(http, token, "/api/instances/start", "POST") { ex ->
        val id = JsonCodec.field(JsonCodec.readBody(ex), "id")
        server.registry.get(id).start()
        respond(ex, 200, """{"ok":true}""")
    }
    guarded(http, token, "/api/instances/stop", "POST") { ex ->
        val id = JsonCodec.field(JsonCodec.readBody(ex), "id")
        server.registry.get(id).stop()
        respond(ex, 200, """{"ok":true}""")
    }
    guarded(http, token, "/api/instances/command", "POST") { ex ->
        val body = JsonCodec.readBody(ex)
        val id = JsonCodec.field(body, "id")
        val cmd = JsonCodec.field(body, "command")
        server.registry.get(id).command(cmd)
        respond(ex, 200, """{"ok":true}""")
    }
    guarded(http, token, "/api/versions", "GET") { ex ->
        try {
            // HttpExchange 必须在 handler 内同步响应，不能跨协程
            val versions = kotlinx.coroutines.runBlocking { server.downloader.listVanillaVersions() }
            respond(ex, 200, JsonCodec.encode(versions))
        } catch (e: ServerException) {
            respondError(ex, 502, e.message ?: "上游拉取失败")
        }
    }
}

/** 鉴权 + 方法校验 + 异常兜底。method 为 null 表示不限方法。 */
private fun guarded(
    http: HttpServer,
    token: String,
    path: String,
    method: String?,
    handler: (HttpExchange) -> Unit,
) {
    http.createContext(path) { ex ->
        val supplied = ex.requestHeaders.getFirst("Authorization")
            ?.removePrefix("Bearer ")?.trim()
            ?: ex.requestHeaders.getFirst("X-Auth-Token")?.trim()
        if (!constTimeEquals(supplied, token)) {
            respondError(ex, 401, "unauthorized")
            return@createContext
        }
        if (method != null && !ex.requestMethod.equals(method, ignoreCase = true)) {
            ex.responseHeaders.set("Allow", method)
            respondError(ex, 405, "method not allowed, use $method")
            return@createContext
        }
        try {
            handler(ex)
        } catch (e: ServerException) {
            respondError(ex, 400, e.message ?: e.code.name)
        } catch (e: Throwable) {
            respondError(ex, 500, e.message ?: e::class.simpleName ?: "internal error")
        }
    }
}

private fun respond(ex: HttpExchange, code: Int, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
    ex.sendResponseHeaders(code, bytes.size.toLong())
    ex.responseBody.use { it.write(bytes) }
}

/** 错误消息必须转义：路径里带引号/换行时，直接插值会吐出非法 JSON。 */
private fun respondError(ex: HttpExchange, code: Int, message: String) {
    respond(ex, code, """{"error":"${jsonEscape(message)}"}""")
}

private fun jsonEscape(raw: String): String {
    val sb = StringBuilder(raw.length + 16)
    for (c in raw) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

/** 定长比较，避免按 token 长度泄漏信息。 */
private fun constTimeEquals(a: String?, b: String): Boolean {
    val x = (a ?: return false).toByteArray(Charsets.UTF_8)
    val y = b.toByteArray(Charsets.UTF_8)
    if (x.size != y.size) return false
    var diff = 0
    for (i in x.indices) diff = diff or (x[i].toInt() xor y[i].toInt())
    return diff == 0
}

/** 极简 JSON 工具，用 kotlinx.serialization 解析，避免正则抠字段遇到转义就崩。 */
private object JsonCodec {
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
    inline fun <reified T> encode(value: T): String = json.encodeToString(serializer<T>(), value)

    fun readBody(ex: HttpExchange): String = ex.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }

    fun field(body: String, name: String): String = try {
        json.parseToJsonElement(body).jsonObject[name]?.jsonPrimitive?.content ?: ""
    } catch (_: Throwable) {
        ""
    }
}
