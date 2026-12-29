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
    val retryAfterMs: Long? = null,
) : IOException(message)

/** 解析上游 Retry-After 头（秒数或 HTTP 日期），供账号限流冷却使用。 */
fun parseRetryAfterMs(raw: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    value.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let {
        return (it * 1000.0).coerceAtMost(24 * 3600 * 1000.0).toLong()
    }
    for (pattern in listOf("EEE, dd MMM yyyy HH:mm:ss z", "EEEE, dd-MMM-yy HH:mm:ss z", "EEE MMM d HH:mm:ss yyyy")) {
        val ms = runCatching {
            java.text.SimpleDateFormat(pattern, java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
                .parse(value)?.time
        }.getOrNull() ?: continue
        return (ms - nowMs).coerceIn(0L, 24 * 3600 * 1000L)
    }
    return null
}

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
                throw ApiException(code, error, "上游 HTTP $code：${extractErrorMessage(error).ifBlank { "HTTP $code" }}", parseRetryAfterMs(connection.getHeaderField("Retry-After")))
            }
            block(connection)
        } finally {
            cancelHandle?.dispose()
            runCatching { connection.disconnect() }
        }
    }

    /**
     * 逐行读取上游流，[onLine] 返回 false 时立即停止。
     * 旧签名返回 Unit，遇到 event: done / request_completion 仍会一直阻塞到 EOF；
     * 上游网关挂起收尾时就会表现为「模型已经说完但不结束 / 后续 token 不吐」。
     */
    fun readLines(connection: HttpURLConnection, onLine: (String) -> Boolean) {
        readLines(connection.inputStream, onLine)
    }

    fun readLines(input: InputStream, onLine: (String) -> Boolean) {
        input.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!onLine(line)) return
            }
        }
    }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * 上游读空闲看门狗：HttpURLConnection.readTimeout 按 read() 阻塞计时，
     * 上游只发心跳注释、迟迟不给正文时永远不触发。这里按底层 socket 收到字节计时，
     * 超时后关闭连接，让阻塞中的 readLine 立即退出。
     */
    internal class IdleWatchdog(
        private val timeoutMs: Long,
        private val onTimeout: () -> Unit,
    ) {
        @Volatile
        var timedOut: Boolean = false
            private set
        @Volatile
        private var closed: Boolean = false
        private val lock = Any()
        private var future: java.util.concurrent.ScheduledFuture<*>? = null

        fun start() = schedule()

        fun touch() {
            if (closed || timedOut) return
            schedule()
        }

        private fun schedule() {
            synchronized(lock) {
                if (closed || timedOut) return
                future?.cancel(false)
                future = scheduler.schedule({
                    val fire = synchronized(lock) {
                        if (closed || timedOut) false else {
                            timedOut = true
                            true
                        }
                    }
                    if (fire) runCatching { onTimeout() }
                }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        fun cancel() {
            synchronized(lock) {
                closed = true
                future?.cancel(false)
                future = null
            }
        }

        fun wrap(input: InputStream): InputStream = object : InputStream() {
            override fun read(): Int = input.read().also { if (it >= 0) touch() }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                input.read(b, off, len).also { if (it > 0) touch() }
            override fun close() = input.close()
        }

        private companion object {
            val scheduler: java.util.concurrent.ScheduledExecutorService =
                java.util.concurrent.Executors.newScheduledThreadPool(1) { r ->
                    Thread(r, "cherry-sse-idle-watchdog").apply { isDaemon = true }
                }
        }
    }

    fun extractErrorMessage(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val obj = runCatching { org.json.JSONObject(trimmed) }.getOrNull()
            ?: return trimmed.take(240)
        val err = obj.optJSONObject("error")
        val msg = when {
            err != null -> err.optString("message").ifBlank { err.optString("msg") }
            else -> obj.optString("message").ifBlank { obj.optString("msg") }
        }
        val code = obj.opt("code")?.toString().orEmpty()
        val detail = if (msg.isNotBlank()) msg else obj.optJSONObject("error")?.toString().orEmpty()
        return when {
            code.isNotBlank() && detail.isNotBlank() -> "code=$code $detail"
            detail.isNotBlank() -> detail
            else -> trimmed.take(240)
        }.take(300)
    }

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
