package com.torch.mcserver

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

actual object HttpClientFactory {
    private val client = HttpClient(CIO) {
        engine {
            requestTimeout = 0 // 大文件下载不设总超时
        }
    }

    actual suspend fun download(
        url: String,
        destPath: String,
        onProgress: (DownloadProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val file = File(destPath)
        file.parentFile?.mkdirs()
        try {
            client.prepareGet(url) {}.execute { response ->
                val channel = response.bodyAsChannel()
                val total = response.headers["Content-Length"]?.toLongOrNull() ?: -1L
                val out = java.io.BufferedOutputStream(file.outputStream())
                val buf = ByteArray(64 * 1024)
                var downloaded = 0L
                try {
                    while (!channel.isClosedForRead) {
                        val n = channel.readAvailable(buf, 0, buf.size)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        onProgress(DownloadProgress(file.name, downloaded, total))
                    }
                } finally {
                    out.close()
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw ServerException(ErrorCode.DOWNLOAD_FAILED, "下载失败: ${e.message}", e)
        }
    }

    actual suspend fun getString(url: String): String = withContext(Dispatchers.IO) {
        try {
            client.get(url).bodyAsText()
        } catch (e: Exception) {
            throw ServerException(ErrorCode.NETWORK_ERROR, "请求失败: ${e.message}", e)
        }
    }
}

