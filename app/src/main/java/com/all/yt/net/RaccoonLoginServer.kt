package com.all.yt.net

import android.content.Context
import com.all.yt.data.Account
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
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
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Raccoon 本地登录页服务：只监听 127.0.0.1，提供登录页、二维码轮询与短信登录接口。
 *
 * 所有请求在连接层限制行/头/体大小与并发数，[close] 会关闭监听 socket 与全部活动连接。
 */
class RaccoonLoginServer(
    private val context: Context,
) {
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val qrLock = Any()
    private val pollLock = Any()
    private var serverSocket: ServerSocket? = null
    private var qrCode = RaccoonApi.generateQrCode()
    @Volatile private var pendingPhone = ""
    private val result = CompletableDeferred<Account>()
    var loginUrl: String = ""
        private set
    var port: Int = 0
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            serverSocket = socket
            port = socket.localPort
            loginUrl = "http://127.0.0.1:$port/raccoon/login"
            pool.execute { acceptLoop(socket) }
        } catch (e: Throwable) {
            running.set(false)
            // 绑定或启动失败时必须把本地 socket 关掉，否则会泄漏文件描述符。
            runCatching { socket.close() }
            serverSocket = null
            pool.shutdownNow()
            throw e
        }
    }

    suspend fun awaitResult(): Account = result.await()

    fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        pool.shutdownNow()
        if (!result.isCompleted) result.cancel()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                if (!running.get()) break
                continue
            }
            if (!slots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            activeSockets.add(client)
            runCatching {
                pool.execute {
                    try {
                        handle(client)
                    } finally {
                        activeSockets.remove(client)
                        slots.release()
                        runCatching { client.close() }
                    }
                }
            }.onFailure {
                activeSockets.remove(client)
                slots.release()
                runCatching { client.close() }
            }
        }
    }

    private fun handle(socket: Socket) {
        var output: BufferedOutputStream? = null
        try {
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            output = BufferedOutputStream(socket.getOutputStream())
            val request = readRequest(input)
            val path = request.path.substringBefore('?').trimEnd('/')
            when {
                request.method == "GET" && path == "/raccoon/login" -> serveLoginPage(output)
                request.method == "GET" && path == "/raccoon/qr" -> serveJson(output, JSONObject().put("qr", RaccoonApi.buildQrImageUrl(currentQrCode())))
                request.method == "GET" && path == "/raccoon/poll" -> handlePoll(output)
                request.method == "POST" && path == "/raccoon/sms/send" -> handleSmsSend(request.body, output)
                request.method == "POST" && path == "/raccoon/sms/verify" -> handleSmsVerify(request.body, output)
                request.method == "GET" && (path == "/qrcode.js" || path == "/raccoon/qrcode.js") -> serveAsset(output, "qrcode.js", "application/javascript; charset=utf-8")
                else -> serveText(output, 404, "Not found")
            }
        } catch (e: RequestException) {
            runCatching { output?.let { serveText(it, e.status, e.message ?: "Bad request") } }
        } catch (_: Throwable) {
        }
    }

    private fun currentQrCode(): String = synchronized(qrLock) { qrCode }

    private fun serveLoginPage(output: OutputStream) {
        val html = context.assets.open("raccoon_login.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val qrUrl = JSONObject.quote(RaccoonApi.buildQrImageUrl(currentQrCode()))
        val rendered = html.replace("__INITIAL_QR_URL__", qrUrl)
        val bytes = rendered.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun serveAsset(output: OutputStream, name: String, contentType: String) {
        val bytes = context.assets.open(name).use { it.readBytes() }
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun handlePoll(output: OutputStream) {
        // 同一时间只允许一个上游轮询请求在途，防止浏览器并发轮询重复推进二维码状态。
        val polled = synchronized(pollLock) {
            val code = currentQrCode()
            val response = kotlinx.coroutines.runBlocking { RaccoonApi.pollQr(code) }
            if (response.status == "canceled") {
                synchronized(qrLock) { qrCode = RaccoonApi.generateQrCode() }
            }
            response
        }
        when (polled.status) {
            "success" -> {
                val account = Account(
                    channel = com.all.yt.data.Channel.RACCOON.id,
                    accessToken = polled.accessToken,
                    refreshToken = polled.refreshToken,
                    expiresAt = polled.expiresAt,
                )
                serveJson(output, JSONObject().put("status", "success"))
                if (!result.isCompleted) result.complete(account)
            }
            "canceled" -> serveJson(output, JSONObject().put("status", "canceled"))
            "logging" -> serveJson(output, JSONObject().put("status", "logging"))
            else -> serveJson(output, JSONObject().put("status", "pending"))
        }
    }

    private fun handleSmsSend(body: ByteArray, output: OutputStream) {
        val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val phone = json?.optString("phone").orEmpty().trim()
        val captcha = json?.optString("captchaParam").orEmpty()
        if (phone.isBlank()) {
            serveJson(output, JSONObject().put("ok", false).put("message", "请输入手机号"))
            return
        }
        try {
            kotlinx.coroutines.runBlocking { RaccoonApi.sendSms(phone, captcha) }
            pendingPhone = phone
            serveJson(output, JSONObject().put("ok", true))
        } catch (e: Throwable) {
            serveJson(output, JSONObject().put("ok", false).put("message", e.message ?: "发送失败"))
        }
    }

    private fun handleSmsVerify(body: ByteArray, output: OutputStream) {
        val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val smsCode = json?.optString("smsCode").orEmpty().trim()
        val phone = pendingPhone
        if (phone.isBlank()) {
            serveJson(output, JSONObject().put("ok", false).put("message", "请先获取手机验证码"))
            return
        }
        if (smsCode.isBlank()) {
            serveJson(output, JSONObject().put("ok", false).put("message", "请输入验证码"))
            return
        }
        try {
            val account = kotlinx.coroutines.runBlocking { RaccoonApi.loginSms(phone, smsCode) }
            serveJson(output, JSONObject().put("ok", true))
            if (!result.isCompleted) result.complete(account)
        } catch (e: Throwable) {
            serveJson(output, JSONObject().put("ok", false).put("message", e.message ?: "登录失败"))
        }
    }

    private fun serveJson(output: OutputStream, payload: JSONObject) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun serveText(output: OutputStream, status: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${reasonPhrase(status)}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private data class LocalRequest(val method: String, val path: String, val body: ByteArray)

    private class RequestException(val status: Int, message: String) : Exception(message)

    private fun readRequest(input: InputStream): LocalRequest {
        val requestLine = readLine(input, MAX_LINE) ?: throw RequestException(400, "Empty request")
        val parts = requestLine.split(" ")
        if (parts.size < 2) throw RequestException(400, "Malformed request line")
        val method = parts[0].uppercase()
        val path = parts[1]
        if (!path.startsWith("/")) throw RequestException(400, "Malformed path")
        var contentLength = 0
        var headerCount = 0
        while (true) {
            val line = readLine(input, MAX_LINE) ?: break
            if (line.isEmpty()) break
            headerCount++
            if (headerCount > MAX_HEADERS) throw RequestException(431, "Too many headers")
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals("content-length", true)) {
                val raw = line.substring(idx + 1).trim()
                val parsed = raw.toIntOrNull() ?: throw RequestException(400, "Invalid Content-Length")
                if (parsed < 0) throw RequestException(400, "Invalid Content-Length")
                contentLength = parsed
            }
        }
        if (contentLength > MAX_BODY) throw RequestException(413, "Request body too large")
        val body = if (contentLength > 0) {
            val bytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(bytes, offset, contentLength - offset)
                if (read < 0) break
                offset += read
            }
            bytes.copyOf(offset)
        } else ByteArray(0)
        return LocalRequest(method, path, body)
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) return out.toString(Charsets.UTF_8.name()).removeSuffix("\r")
            if (out.size() >= maxBytes) throw RequestException(400, "Request line or header too long")
            out.write(b)
        }
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_BODY = 64 * 1024
        private const val MAX_CONNECTIONS = 8
    }
}
