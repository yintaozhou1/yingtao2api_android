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

    fun openSse(
        url: String,
        headers: Map<String, String>,
        body: String,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 120_000,
    ): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        var handedOff = false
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
            return connection
        } finally {
            if (!handedOff) runCatching { connection.disconnect() }
        }
    }

    /** Runs a blocking stream read and disconnects the connection on coroutine cancellation or completion. */
    suspend fun <T> withConnection(connection: HttpURLConnection, block: () -> T): T = withContext(Dispatchers.IO) {
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connection.disconnect() }
        }
        try {
            block()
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
