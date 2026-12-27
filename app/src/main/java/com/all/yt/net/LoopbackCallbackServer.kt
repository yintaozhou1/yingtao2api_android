package com.all.yt.net

import kotlinx.coroutines.CompletableDeferred
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * 一次性本机回环回调服务。
 *
 * 绑定 127.0.0.1 的首选端口（被占用或不可用时退回系统分配的随机端口），
 * 等待系统浏览器跳转到 [callbackPath]（如 `/authorize`），拿到完整回调 URL 后
 * 立即向浏览器回一个可关闭页面，并通过 [await] 把 URL 交给登录协程。
 *
 * 请求解析限制行/头长度与并发数；[close] 会关闭监听 socket 和全部活动连接。
 * 生命周期由调用方控制：必须调用 [close]（LoginActivity 在 DisposableEffect 与
 * LaunchedEffect 的 finally 中都会关闭），线程为 daemon，不会阻止进程退出。
 */
class LoopbackCallbackServer(
    preferredPort: Int = 0,
    private val callbackPath: String = "/authorize",
    private val donePage: String = DONE_HTML,
    private val accept: (String) -> Boolean = { true },
) {
    private val socket: ServerSocket = bind(preferredPort)
    val port: Int = socket.localPort
    private val deferred = CompletableDeferred<String>()
    @Volatile private var running = true
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val thread: Thread = Thread({ acceptLoop() }, "cherry-loopback-callback").apply {
        isDaemon = true
        start()
    }

    suspend fun await(): String = deferred.await()

    fun close() {
        running = false
        runCatching { socket.close() }
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        if (!deferred.isCompleted) deferred.cancel()
    }

    private fun acceptLoop() {
        while (running) {
            val client: Socket = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                if (!running) break
                continue
            }
            if (!slots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            activeSockets.add(client)
            val worker = Thread({
                try {
                    handle(client)
                } finally {
                    activeSockets.remove(client)
                    slots.release()
                    runCatching { client.close() }
                }
            }, "cherry-loopback-client")
            worker.isDaemon = true
            try {
                worker.start()
            } catch (_: Throwable) {
                activeSockets.remove(client)
                slots.release()
                runCatching { client.close() }
            }
        }
    }

    private fun handle(client: Socket) {
        var output: OutputStream? = null
        try {
            client.soTimeout = 15_000
            val input = BufferedInputStream(client.getInputStream())
            output = BufferedOutputStream(client.getOutputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) {
                respond(output, 400, "text/plain; charset=utf-8", "bad request".toByteArray(Charsets.UTF_8))
                return
            }
            var headerCount = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                headerCount++
                if (headerCount > MAX_HEADERS) {
                    respond(output, 431, "text/plain; charset=utf-8", "too many headers".toByteArray(Charsets.UTF_8))
                    return
                }
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            val path = target.substringBefore('?')
            if (method != "GET") {
                respond(output, 405, "text/plain; charset=utf-8", "method not allowed".toByteArray(Charsets.UTF_8))
            } else if (path == callbackPath && accept(target)) {
                respond(output, 200, "text/html; charset=utf-8", donePage.toByteArray(Charsets.UTF_8))
                if (!deferred.isCompleted) deferred.complete("http://127.0.0.1:$port$target")
                running = false
                runCatching { socket.close() }
            } else if (path == callbackPath) {
                // 缺少授权参数的 /authorize 请求（如浏览器的预取或误跳转）不结束等待。
                respond(output, 400, "text/plain; charset=utf-8", "invalid callback".toByteArray(Charsets.UTF_8))
            } else {
                respond(output, 404, "text/plain; charset=utf-8", "not found".toByteArray(Charsets.UTF_8))
            }
        } catch (_: RequestTooLong) {
            runCatching { output?.let { respond(it, 400, "text/plain; charset=utf-8", "request too large".toByteArray(Charsets.UTF_8)) } }
        } catch (_: Throwable) {
        }
    }

    private class RequestTooLong : Exception()

    private fun respond(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val head = "HTTP/1.1 $status ${reasonPhrase(status)}\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) return out.toString(Charsets.UTF_8.name()).removeSuffix("\r")
            if (out.size() >= MAX_LINE) throw RequestTooLong()
            out.write(b)
        }
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        431 -> "Request Header Fields Too Large"
        else -> "Error"
    }

    companion object {
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_CONNECTIONS = 4

        private fun bind(preferredPort: Int): ServerSocket {
            val first = ServerSocket()
            first.reuseAddress = true
            try {
                first.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferredPort))
                return first
            } catch (_: Throwable) {
                runCatching { first.close() }
            }
            // 退回到随机端口时如果绑定也失败，必须把 socket 关掉，
            // 否则会泄漏一个文件描述符。
            val fallback = ServerSocket()
            try {
                fallback.reuseAddress = true
                fallback.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                return fallback
            } catch (e: Throwable) {
                runCatching { fallback.close() }
                throw e
            }
        }

        private const val DONE_HTML =
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>授权完成</title><style>body{font-family:sans-serif;padding:48px 24px;text-align:center;color:#1f2329}" +
                "h1{font-size:18px}p{color:#666;font-size:14px}</style></head><body>" +
                "<h1>已收到授权</h1><p>可以关闭此页面并返回 樱桃网关。</p></body></html>"
    }
}
