package com.torch.mcserver

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.serializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.Executors

object BuildInfo {
    const val VERSION = "0.1.0"
}

/**
 * JVM 入口。
 *   java -jar torch-server-all.jar [--host 127.0.0.1] [--port 8080] [--token xxx]
 * 不给 token 就不校验；对外监听时必须给，否则拒绝启动。
 */
fun main(args: Array<String>) {
    fun arg(name: String): String? {
        val i = args.indexOf(name)
        return if (i >= 0) args.getOrNull(i + 1) else null
    }
    val port = arg("--port")?.toIntOrNull() ?: 8080
    val host = arg("--host") ?: "127.0.0.1"
    val token = resolveAdminToken(arg("--token"), host)
    val isPublic = host != "127.0.0.1" && host != "localhost" && host != "::1"
    if (isPublic && token.isBlank()) {
        System.err.println("拒绝启动：对外监听($host)必须设置 --token 或 TORCH_ADMIN_TOKEN，否则管理接口无任何鉴权。")
        kotlin.system.exitProcess(2)
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val server = TorchServer(scope)
    server.startBackground()

    val http = HttpServer.create(InetSocketAddress(host, port), 0)
    registerRoutes(http, server, token)
    http.executor = Executors.newFixedThreadPool(8)
    http.start()

    println("Torch Server ${BuildInfo.VERSION} 已启动")
    println("dataRoot  = ${Platform.dataRoot}")
    println("管理接口  = http://$host:$port")
    println(if (token.isBlank()) "鉴权      = 未启用（仅本机监听时可用；对外请设置 --token）" else "鉴权      = 已启用（Authorization: Bearer <token>）")

    // 挂住主线程
    java.util.concurrent.CountDownLatch(1).await()
}

/** --token > TORCH_ADMIN_TOKEN > 空。空表示不校验。 */
private fun resolveAdminToken(explicit: String?, host: String): String =
    explicit ?: System.getenv("TORCH_ADMIN_TOKEN") ?: ""

/** 注册路由。 */
private fun registerRoutes(http: HttpServer, server: TorchServer, token: String) {
    http.createContext("/health") { ex ->
        respond(ex, 200, """{"status":"ok","version":"${BuildInfo.VERSION}"}""")
    }

    guarded(http, token, "/api/instances") { ex ->
        respond(ex, 200, JsonCodec.encode(server.registry.snapshots()))
    }
    guarded(http, token, "/api/instances/start") { ex ->
        val id = JsonCodec.field(JsonCodec.readBody(ex), "id")
        server.registry.get(id).start()
        respond(ex, 200, """{"ok":true}""")
    }
    guarded(http, token, "/api/instances/stop") { ex ->
        val id = JsonCodec.field(JsonCodec.readBody(ex), "id")
        server.registry.get(id).stop()
        respond(ex, 200, """{"ok":true}""")
    }
    guarded(http, token, "/api/instances/command") { ex ->
        val body = JsonCodec.readBody(ex)
        val id = JsonCodec.field(body, "id")
        val cmd = JsonCodec.field(body, "command")
        server.registry.get(id).command(cmd)
        respond(ex, 200, """{"ok":true}""")
    }
    guarded(http, token, "/api/versions") { ex ->
        try {
            // HttpExchange 必须在 handler 内同步响应，不能跨协程
            val versions = kotlinx.coroutines.runBlocking { server.downloader.listVanillaVersions() }
            respond(ex, 200, JsonCodec.encode(versions))
        } catch (e: ServerException) {
            respondError(ex, 502, e.message ?: "上游拉取失败")
        }
    }
}

/** 鉴权与异常处理。 */
private fun guarded(
    http: HttpServer,
    token: String,
    path: String,
    handler: (HttpExchange) -> Unit,
) {
    http.createContext(path) { ex ->
        if (token.isNotBlank()) {
            val supplied = ex.requestHeaders.getFirst("Authorization")
                ?.removePrefix("Bearer ")?.trim()
                ?: ex.requestHeaders.getFirst("X-Auth-Token")?.trim()
            if (!constTimeEquals(supplied, token)) {
                respondError(ex, 401, "unauthorized")
                return@createContext
            }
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

/** 错误消息做 JSON 转义。 */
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

/** 定长比较。 */
private fun constTimeEquals(a: String?, b: String): Boolean {
    val x = (a ?: return false).toByteArray(Charsets.UTF_8)
    val y = b.toByteArray(Charsets.UTF_8)
    if (x.size != y.size) return false
    var diff = 0
    for (i in x.indices) diff = diff or (x[i].toInt() xor y[i].toInt())
    return diff == 0
}

/** JSON 读写工具。 */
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
