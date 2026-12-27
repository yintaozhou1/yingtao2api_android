package com.all.yt.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class ApiException(
    val statusCode: Int,
    val responseBody: String,
    message: String = "HTTP $statusCode",
) : IOException(message)

data class HttpResult(
    val code: Int,
    val body: String,
)

object Http {
    private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024

    suspend fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 60_000,
    ): HttpResult = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connection.disconnect() }
        }
        try {
            connection.requestMethod = method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = method == "GET"
            connection.useCaches = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (key, value) -> if (value.isNotEmpty()) connection.setRequestProperty(key, value) }
            if (body != null) {
                connection.doOutput = true
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { readAll(it) }.orEmpty()
            HttpResult(code, text)
        } finally {
            cancelHandle?.dispose()
            runCatching { connection.disconnect() }
        }
    }

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = 60_000,
    ): HttpResult = request("GET", url, headers, null, 15_000, readTimeoutMs)

    suspend fun postJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "{}",
        readTimeoutMs: Int = 60_000,
    ): HttpResult = request(
        "POST",
        url,
        headers + mapOf("Content-Type" to "application/json"),
        body,
        15_000,
        readTimeoutMs,
    )

    /**
     * 打开 SSE 连接并交给 [block] 读取，连接生命周期由本函数统一管理。
     *
     * 原来的写法是「openSse 拿到连接 → withConnection 读取」两步，中间存在一个窗口：
     * 连接已经创建但协程还没进入读块就被取消，连接就没人负责关闭。
     * 这里把创建、读取、断开收在同一个 try/finally 里，取消时也能走到 finally。
     */
    suspend fun <T> withSse(
        url: String,
        headers: Map<String, String>,
        body: String,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 120_000,
        block: (HttpURLConnection) -> T,
    ): T = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        var handedOff = false
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connection.disconnect() }
        }
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "text/event-stream")
            headers.forEach { (key, value) -> if (value.isNotEmpty()) connection.setRequestProperty(key, value) }
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val error = runCatching { connection.errorStream?.use { readAll(it) }.orEmpty() }.getOrDefault("")
                throw ApiException(code, error, "上游 HTTP $code")
            }
            handedOff = true
            block(connection)
        } finally {
            cancelHandle?.dispose()
            runCatching { connection.disconnect() }
        }
    }

    fun readLines(connection: HttpURLConnection, onLine: (String) -> Unit) {
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                onLine(line)
            }
        }
    }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun readAll(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_RESPONSE_BYTES) throw IOException("响应体超过 16 MB 上限")
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
