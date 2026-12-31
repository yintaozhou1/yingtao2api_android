package com.all.yt.net

import com.all.yt.data.AppRepository
import com.all.yt.data.Channel
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ChatTool
import com.all.yt.data.GatewayLog
import com.all.yt.data.ModelInfo
import com.all.yt.data.TokenUsage
import com.all.yt.data.sha256Hex
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

class GatewayServer(
    private val repo: AppRepository,
    private val requestedPort: Int,
    private val onState: (running: Boolean, port: Int, error: String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val socketLock = Any()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = ThreadPoolExecutor(
        4,
        16,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
        ThreadFactory { r -> Thread(r, "cherry-gateway").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val cache = ResponseCache()

    fun isRunning(): Boolean = running.get()

    fun start(): Boolean {
        if (running.get()) return true
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort))
            serverSocket = socket
            running.set(true)
            Thread({ acceptLoop(socket) }, "cherry-gateway-accept").apply { isDaemon = true }.start()
            onState(true, socket.localPort, "")
            return true
        } catch (e: Throwable) {
            running.set(false)
            runCatching { socket.close() }
            serverSocket = null
            // 启动中途失败时，已经派发出去的任务和已登记的连接也要收尾，
            // 否则下一次 start() 会新建一个实例，而旧实例的 worker 仍在跑。
            closeAll()
            onState(false, 0, e.message ?: "网关启动失败")
            return false
        }
    }

    /**
     * 关闭监听 socket、全部活动连接与 worker 池。
     *
     * 幂等：无论从正常停止、启动失败还是 accept 异常退出调用，效果一致。
     */
    private fun closeAll() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(socketLock) {
            activeSockets.forEach { runCatching { it.close() } }
            activeSockets.clear()
        }
        pool.shutdownNow()
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            // 已经不在运行也要保证资源收尾：启动失败路径可能没走到 running=true。
            closeAll()
            return
        }
        closeAll()
        onState(false, 0, "")
    }

    private fun acceptLoop(socket: ServerSocket) {
        try {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    synchronized(socketLock) {
                        if (!running.get()) {
                            client.close()
                            return
                        }
                        activeSockets.add(client)
                    }
                    try {
                        pool.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        activeSockets.remove(client)
                        runCatching { client.close() }
                    } catch (_: Throwable) {
                        // 提交任务的其他异常同样要关掉连接，否则会留在活动集合里直到下次停止。
                        activeSockets.remove(client)
                        runCatching { client.close() }
                    }
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        } finally {
            // accept 线程异常退出时也要把服务状态置回未运行，避免界面显示在跑但实际不再接受连接。
            if (running.get()) {
                running.set(false)
                closeAll()
                onState(false, 0, "网关已停止")
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val request = readRequest(input) ?: return
            // 请求头/体读完后取消 30s 读超时：流式响应期间不向客户端继续读数据，
            // 避免某些客户端 keep-alive 探测触发异常；写超时由 socket 自身控制。
            socket.soTimeout = 0
            route(request, input, output, socket)
        } catch (e: BodyTooLargeException) {
            runCatching { writeError(BufferedOutputStream(socket.getOutputStream()), 413, e.message ?: "request body is too large", code = "request_too_large") }
        } catch (e: BadRequestException) {
            runCatching { writeError(BufferedOutputStream(socket.getOutputStream()), 400, e.message ?: "bad request", code = "invalid_request") }
        } catch (_: Throwable) {
            // Client disconnected or connection closed on shutdown.
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun route(request: HttpRequest, input: InputStream, output: OutputStream, socket: Socket) {
        val path = request.path.trimEnd('/').ifEmpty { "/" }
        if (request.method == "OPTIONS") {
            writeEmpty(output, 204, corsHeaders())
            return
        }
        if (path == "/" || path == "/health") {
            writeJson(output, 200, JSONObject().put("ok", true).put("service", "cherry-gateway").put("port", repo.gatewayPort.value))
            return
        }
        if (!authorized(request.headers)) {
            writeError(output, 401, "missing or invalid API key", type = "authentication_error", code = "invalid_api_key")
            return
        }
        // Codex 对 Responses WebSocket 发 GET + Upgrade: websocket，先于普通路由处理。
        val isWebSocketUpgrade = request.method == "GET" &&
            request.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true
        if (isWebSocketUpgrade && (path == "/v1/responses" || path == "/responses")) {
            handleResponsesWebSocket(request, input, output, socket)
            return
        }
        when {
            request.method == "GET" && (path == "/v1/models" || path == "/models") -> handleModels(output)
            request.method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions") ->
                handleChat(request, output, socket)
            request.method == "POST" && (path == "/v1/responses" || path == "/responses") ->
                handleResponses(request, output, socket)
            else -> writeError(output, 404, "no route for ${request.method} ${path}", code = "not_found")
        }
    }

    /**
     * Responses WebSocket 模式（Codex responses_websockets）：
     * 101 升级后每条 `response.create` 复用同一套 parseResponsesRequest/executeChat，
     * 把 ResponsesStreamWriter 的 SSE 事件以 JSON 文本帧发回。
     * 同一连接上 `previous_response_id` 拼回历史，支持增量续轮。
     */
    private fun handleResponsesWebSocket(request: HttpRequest, input: InputStream, output: OutputStream, socket: Socket) {
        val key = request.headers["sec-websocket-key"].orEmpty().trim()
        if (key.isEmpty()) {
            writeError(output, 400, "missing sec-websocket-key", code = "invalid_request")
            return
        }
        // 复用 readRequest 已包好的 BufferedInputStream，避免丢掉预读字节。
        runCatching {
            output.write(WsConnection.handshakeResponse(key).toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }.onFailure { return }
        val ws = WsConnection(input, output)
        try {
            while (true) {
                // 读帧（含分片重组）；文本帧可能包含多个 JSON 消息（JSONL 容错）。
                val message = readWsTextMessage(ws) ?: break
                val payload = runCatching { JSONObject(message) }.getOrNull() ?: continue
                val type = payload.optString("type")
                when (type) {
                    "response.create" -> {
                        val requestBody = JSONObject(payload.toString())
                        requestBody.remove("type")
                        handleResponsesCreateOverWs(ws, requestBody, request.headers)
                    }
                    "response.interrupt", "response.cancel" -> {
                        // 当前实现为同步阻塞逐条处理，没有可中断的并发响应；直接确认。
                        val responseId = payload.optString("response_id")
                        val ack = JSONObject()
                            .put("type", if (type == "response.interrupt") "response.interrupt.accepted" else "response.cancel.acknowledged")
                            .put("response_id", responseId)
                        ws.sendText(ack.toString())
                    }
                    "response.steer" -> {
                        // 不支持中途 steer：返回失败事件，客户端会重发完整请求。
                        ws.sendText(
                            JSONObject()
                                .put("type", "response.interrupt.failed")
                                .put("response_id", payload.optString("response_id"))
                                .toString(),
                        )
                    }
                    else -> {
                        // 未知控制事件忽略，保持连接。
                    }
                }
            }
        } catch (_: IOException) {
            // 客户端断开或服务停止。
        } finally {
            ws.sendClose()
        }
    }

    /** 读取一个完整的文本消息（处理分片、Ping/Pong、Close）；返回 null 表示连接结束。 */
    private fun readWsTextMessage(ws: WsConnection): String? {
        val chunks = java.io.ByteArrayOutputStream()
        var messageOpcode = -1
        while (true) {
            val frame = ws.readFrame() ?: return null
            when (frame.opcode) {
                WsConnection.OPCODE_PING -> ws.sendPong(frame.payload)
                WsConnection.OPCODE_PONG -> {}
                WsConnection.OPCODE_CLOSE -> {
                    ws.sendClose()
                    return null
                }
                WsConnection.OPCODE_TEXT -> {
                    messageOpcode = frame.opcode
                    chunks.write(frame.payload)
                    if (frame.fin) return chunks.toString(Charsets.UTF_8.name())
                }
                WsConnection.OPCODE_BINARY -> {
                    // 客户端不会发二进制数据帧；丢弃该消息继续读下一帧。
                    chunks.reset()
                    messageOpcode = -1
                }
                WsConnection.OPCODE_CONTINUATION -> {
                    if (messageOpcode == WsConnection.OPCODE_TEXT) {
                        chunks.write(frame.payload)
                        if (frame.fin) return chunks.toString(Charsets.UTF_8.name())
                    } else if (frame.fin) {
                        chunks.reset()
                        messageOpcode = -1
                    }
                }
                else -> {}
            }
        }
    }

    private fun handleResponsesCreateOverWs(
        ws: WsConnection,
        body: JSONObject,
        headers: Map<String, String>,
    ) {
        val startedAt = System.currentTimeMillis()
        val modelKeyRequested = body.optString("model")
        val responseId = "resp_${UUID.randomUUID().toString().replace("-", "")}"
        val createdAt = System.currentTimeMillis() / 1000L
        val endpoint = "/v1/responses"

        fun fail(code: String, message: String, status: Int = 400) {
            ws.sendText(
                JSONObject()
                    .put("type", "error")
                    .put("status", status)
                    .put("error", JSONObject().put("code", code).put("message", message).put("type", errorType(status)))
                    .toString(),
            )
        }

        val resolved = resolveModel(modelKeyRequested)
        if (resolved == null) {
            recordFailure(endpoint, modelKeyRequested, ChatResult(ok = false, error = "model not found: $modelKeyRequested", statusCode = 404, model = modelKeyRequested), true, startedAt)
            fail("model_not_found", "model not found: $modelKeyRequested", 404)
            return
        }
        val (channel, model) = resolved
        val previousId = if (body.isNull("previous_response_id")) null else body.optString("previous_response_id").takeIf { it.isNotBlank() }
        val instructions = body.optString("instructions")
        // 拼回历史：previous_response_id 指向本连接上缓存的历史 + 本次增量 input。
        val fullInput = JSONArray()
        if (previousId != null) {
            val prior = synchronized(responsesHistoryLock) { responsesHistory[previousId] }
            if (prior == null) {
                // 连接重建或历史被淘汰：让 Codex 回退为发送完整 input 重试。
                ws.sendText(
                    JSONObject()
                        .put("type", "error")
                        .put("error", JSONObject()
                            .put("code", "previous_response_not_found")
                            .put("message", "Previous response was not found. Retrying the full request.")
                            .put("type", "invalid_request_error"))
                        .toString(),
                )
                return
            }
            for (i in 0 until prior.length()) fullInput.put(prior.opt(i))
        }
        val deltaInput = body.opt("input")
        if (deltaInput is JSONArray) {
            for (i in 0 until deltaInput.length()) fullInput.put(deltaInput.opt(i))
        } else if (deltaInput is String && deltaInput.isNotEmpty()) {
            fullInput.put(JSONObject().put("type", "message").put("role", "user").put("content", deltaInput))
        }
        val effectiveBody = JSONObject(body.toString())
        effectiveBody.put("input", fullInput)
        effectiveBody.put("instructions", instructions)
        effectiveBody.put("previous_response_id", JSONObject.NULL)
        effectiveBody.put("stream", true)
        // Codex 的预热请求：generate=false 只建连不推理，回一个空 completed 并缓存 input 供续轮拼接。
        if (body.has("generate") && !body.isNull("generate") && body.opt("generate") == false) {
            val warm = buildResponseObject(responseId, modelKeyRequested, createdAt, ChatResult(ok = true), effectiveBody)
                .put("status", "completed")
                .put("output", JSONArray())
            ws.sendText(JSONObject().put("type", "response.created").put("sequence_number", 0).put("response", warm).toString())
            ws.sendText(JSONObject().put("type", "response.completed").put("sequence_number", 1).put("response", warm).toString())
            saveResponseHistory(responseId, effectiveBody, ChatResult(ok = true), includeOutput = false)
            return
        }
        val sessionKey = sessionKey(effectiveBody, headers)
        val chatRequest = parseResponsesRequest(effectiveBody, sessionKey, promptCacheKey(effectiveBody, sessionKey))
        if (chatRequest == null) {
            fail("invalid_request", "invalid responses input")
            return
        }
        val effort = resolveEffort(channel, model, chatRequest)
        // 事件发送器：ResponsesStreamWriter 依赖 SseWriter，WS 模式下 send() 直接发文本帧。
        val writer = SseWriter(ByteArrayOutputStream(), wsSink = { data, _ -> ws.sendText(data) })
        val responsesWriter = ResponsesStreamWriter(writer, responseId, modelKeyRequested, createdAt, effectiveBody)
        var emitted = false
        val result = try {
            executeChat(channel, model, chatRequest, endpoint, true, startedAt, socket = null, effort = effort) { delta ->
                if (ws.isClosed) throw ClientDisconnectedException()
                if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                    synchronized(writer) {
                        emitted = true
                        responsesWriter.onDelta(delta)
                    }
                }
            }
        } catch (_: ClientDisconnectedException) {
            return
        }
        // WS 的「response.create」实际输入是 effectiveBody.input（含 previous_response_id 拼回的历史），
        // 不是 delta；但 effectiveBody.input 已包含拼接后的全量，直接保存即可。
        if (!result.ok && !emitted && !writer.started) {
            fail(errorCode(result.statusCode), result.error.ifBlank { "upstream error" }, result.statusCode.coerceIn(400, 599))
            return
        }
        if (!result.ok) {
            responsesWriter.fail(result.error.ifBlank { "upstream error" })
        } else {
            responsesWriter.complete(result)
        }
        // 记录本轮完整 input（delta + 模型输出项），供后续 previous_response_id 续轮拼接。
        if (result.ok) {
            saveResponseHistory(responseId, effectiveBody, result)
        }
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val settings = repo.settings.value
        if (!settings.keyEnabled) return true
        val expected = settings.localKey
        if (expected.length != 7) return false
        val bearer = headers["authorization"]?.let { value ->
            if (value.startsWith("Bearer ", ignoreCase = true)) value.substring(7).trim() else null
        }
        val presented = bearer ?: headers["x-api-key"]?.trim().orEmpty()
        return presented.isNotEmpty() && MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), presented.toByteArray(Charsets.UTF_8))
    }

    private fun handleModels(output: OutputStream) {
        val arr = JSONArray()
        repo.enabledModels().forEach { model ->
            val input = JSONArray().put("text")
            if (model.supportsImages) input.put("image")
            val obj = JSONObject()
                .put("id", model.key)
                .put("object", "model")
                .put("created", model.fetchedAt / 1000L)
                .put("owned_by", model.channel)
                .put("name", model.displayName)
                .put("context_window", model.contextWindow)
                .put("max_tokens", model.maxOutputTokens)
                .put("multiplier", model.multiplier)
                .put("input", input)
                .put("reasoning_efforts", JSONArray(model.reasoningEfforts))
            model.defaultEffort?.let { obj.put("reasoning_effort_default", it) }
            arr.put(obj)
        }
        writeJson(output, 200, JSONObject().put("object", "list").put("data", arr))
    }

    private class ClientDisconnectedException : IOException("client disconnected")

    /** 15s 一次的 SSE 注释心跳（与 deferred-response 同语义）：首 Token 等待期保持下游连接活跃，不算正文输出。 */
    private class SseKeepAlive(private val writer: SseWriter) {
        private val stopped = AtomicBoolean(false)
        private val thread = Thread({
            try {
                while (!stopped.get()) {
                    Thread.sleep(15_000L)
                    if (stopped.get()) break
                    runCatching { writer.keepAlive() }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "cherry-sse-keepalive").apply { isDaemon = true }

        fun start() = thread.start()
        fun stop() {
            stopped.set(true)
            thread.interrupt()
        }
    }

    private fun handleChat(request: HttpRequest, output: OutputStream, socket: Socket) {
        val startedAt = System.currentTimeMillis()
        val body = parseJsonBody(request.body)
        if (body == null) {
            writeError(output, 400, "request body must be valid JSON")
            return
        }
        val modelKeyRequested = body.optString("model")
        val resolved = resolveModel(modelKeyRequested)
        if (resolved == null) {
            val result = ChatResult(ok = false, error = "model not found: $modelKeyRequested", statusCode = 404, model = modelKeyRequested)
            recordFailure("/v1/chat/completions", modelKeyRequested, result, body.optBoolean("stream", false), startedAt)
            writeError(output, 404, result.error, code = "model_not_found")
            return
        }
        val (channel, model) = resolved
        val stream = body.optBoolean("stream", false)
        val sessionKey = sessionKey(body, request.headers)
        val cacheKeyText = promptCacheKey(body, sessionKey)
        val chatRequest = parseChatRequest(body, sessionKey, cacheKeyText)
        val effort = resolveEffort(channel, model, chatRequest)
        if (chatRequest.messages.isEmpty()) {
            val result = ChatResult(ok = false, error = "`messages` must be a non-empty array", statusCode = 400, channel = channel, model = model.modelId)
            recordFailure("/v1/chat/completions", modelKeyRequested, result, stream, startedAt, effort)
            writeError(output, 400, result.error, code = "invalid_request")
            return
        }
        // 本地响应缓存按完整请求体（含 model/messages/tools/temperature 等）匹配，
        // 不掺 sessionKey：同一对话内容换账号或缺 sessionKey 时也应命中同一份缓存。
        val cacheKey = if (!stream && repo.settings.value.responseCacheEnabled) {
            sha256Hex("chat|${body.toString()}")
        } else null
        if (cacheKey != null) {
            val cached = cache.get(cacheKey)
            if (cached != null) {
                val result = cached.copy(durationMs = 0L, ttftMs = 0L)
                writeChatCompletion(output, modelKeyRequested, result)
                recordRequest("/v1/chat/completions", modelKeyRequested, result.copy(channel = channel), stream = false, cacheHit = true, startedAt = startedAt, effort = effort)
                return
            }
        }
        val endpoint = "/v1/chat/completions"
        if (!stream) {
            val result = executeChat(channel, model, chatRequest, endpoint, false, startedAt, effort = effort) {}
            if (!result.ok) {
                writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            } else {
                writeChatCompletion(output, modelKeyRequested, result)
                if (cacheKey != null) cache.put(cacheKey, result, repo.settings.value.responseCacheTtlSeconds, repo.settings.value.responseCacheMaxEntries)
            }
            return
        }
        val id = "chatcmpl-${UUID.randomUUID()}"
        val created = System.currentTimeMillis() / 1000L
        val writer = SseWriter(output)
        var emitted = false
        var roleSent = false
        val keepAlive = SseKeepAlive(writer)
        keepAlive.start()
        val result = try {
            executeChat(channel, model, chatRequest, endpoint, true, startedAt, socket = socket, effort = effort) { delta ->
                if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                    synchronized(writer) {
                        emitted = true
                        writer.start()
                        if (!roleSent) {
                            roleSent = true
                            sendChatRoleChunk(writer, id, created, modelKeyRequested)
                        }
                        sendChatDelta(writer, id, created, modelKeyRequested, delta)
                    }
                }
            }
        } catch (_: ClientDisconnectedException) {
            return
        } finally {
            keepAlive.stop()
        }
        if (!result.ok && !emitted && !writer.started) {
            writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            return
        }
        if (!result.ok) {
            writer.send(JSONObject().put("error", JSONObject().put("message", result.error).put("type", "server_error").put("code", "upstream_error")).toString())
            writer.send("[DONE]")
            writer.close()
            return
        }
        // 保证首个 chunk 带 delta.role（OpenAI 官方流式规范）。
        if (!roleSent) sendChatRoleChunk(writer, id, created, modelKeyRequested)
        sendChatFinish(writer, id, created, modelKeyRequested, result)
        writer.close()
    }

    private fun sendChatRoleChunk(writer: SseWriter, id: String, created: Long, model: String) {
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put(
                "choices",
                JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject().put("role", "assistant").put("content", "")).put("finish_reason", JSONObject.NULL)),
            )
        writer.send(obj.toString())
    }

    private fun sendChatDelta(writer: SseWriter, id: String, created: Long, model: String, delta: ChatDelta) {
        val d = JSONObject()
        if (delta.content.isNotEmpty()) d.put("content", delta.content)
        if (delta.reasoning.isNotEmpty()) d.put("reasoning_content", delta.reasoning)
        if (delta.toolCallIndex >= 0) {
            val call = JSONObject().put("index", delta.toolCallIndex)
            if (delta.toolCallId.isNotEmpty()) call.put("id", delta.toolCallId)
            if (delta.toolCallName.isNotEmpty()) call.put("type", "function")
            val fn = JSONObject()
            if (delta.toolCallName.isNotEmpty()) fn.put("name", delta.toolCallName)
            if (delta.toolArgumentsDelta.isNotEmpty()) fn.put("arguments", delta.toolArgumentsDelta)
            if (fn.length() > 0) call.put("function", fn)
            d.put("tool_calls", JSONArray().put(call))
        }
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", d).put("finish_reason", JSONObject.NULL)))
        writer.send(obj.toString())
    }

    private fun sendChatFinish(writer: SseWriter, id: String, created: Long, model: String, result: ChatResult) {
        val finish = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put(
                "choices",
                JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject()).put("finish_reason", result.finishReason)),
            )
        writer.send(finish.toString())
        if (result.usage.totalTokens > 0 || result.usage.promptTokens > 0 || result.usage.completionTokens > 0) {
            val usage = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray())
                .put("usage", usageJson(result.usage))
            writer.send(usage.toString())
        }
        writer.send("[DONE]")
    }

    private fun writeChatCompletion(output: OutputStream, model: String, result: ChatResult) {
        val message = JSONObject().put("role", "assistant")
        if (result.text.isNotEmpty()) message.put("content", result.text)
        else message.put("content", if (result.toolCalls.isNotEmpty()) JSONObject.NULL else "")
        if (result.reasoning.isNotEmpty()) message.put("reasoning_content", result.reasoning)
        if (result.toolCalls.isNotEmpty()) {
            val calls = JSONArray()
            result.toolCalls.forEach { call ->
                calls.put(
                    JSONObject()
                        .put("id", call.id)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)),
                )
            }
            message.put("tool_calls", calls)
        }
        val finish = result.finishReason.takeIf { it.isNotBlank() } ?: if (result.toolCalls.isNotEmpty()) "tool_calls" else "stop"
        val obj = JSONObject()
            .put("id", "chatcmpl-${UUID.randomUUID()}")
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000L)
            .put("model", model)
            .put(
                "choices",
                JSONArray().put(JSONObject().put("index", 0).put("message", message).put("finish_reason", finish)),
            )
        if (result.usage.totalTokens > 0 || result.usage.promptTokens > 0 || result.usage.completionTokens > 0) {
            obj.put("usage", usageJson(result.usage))
        }
        writeJson(output, 200, obj)
    }

    private fun handleResponses(request: HttpRequest, output: OutputStream, socket: Socket) {
        val startedAt = System.currentTimeMillis()
        val body = parseJsonBody(request.body)
        if (body == null) {
            writeError(output, 400, "request body must be valid JSON")
            return
        }
        val modelKeyRequested = body.optString("model")
        val textFormat = body.optJSONObject("text")?.optJSONObject("format")?.optString("type").orEmpty()
        if (textFormat.isNotBlank() && textFormat != "text") {
            writeError(output, 400, "text.format type is not supported", code = "unsupported_parameter")
            return
        }
        val resolved = resolveModel(modelKeyRequested)
        if (resolved == null) {
            val result = ChatResult(ok = false, error = "model not found: $modelKeyRequested", statusCode = 404, model = modelKeyRequested)
            recordFailure("/v1/responses", modelKeyRequested, result, body.optBoolean("stream", false), startedAt)
            writeError(output, 404, result.error, code = "model_not_found")
            return
        }
        val (channel, model) = resolved
        val stream = body.optBoolean("stream", false)
        val sessionKey = sessionKey(body, request.headers)
        // HTTP 模式也支持 previous_response_id：用内存历史把上一轮的 input+output 拼回。
        val responseHistoryBody = if (!body.isNull("previous_response_id") && body.optString("previous_response_id").isNotBlank()) {
            val prior = synchronized(responsesHistoryLock) { responsesHistory[body.optString("previous_response_id")] }
            if (prior == null) {
                writeError(output, 400, "Previous response was not found. Retrying the full request.", code = "previous_response_not_found")
                return
            }
            val merged = JSONArray()
            for (i in 0 until prior.length()) merged.put(prior.opt(i))
            val delta = body.opt("input")
            if (delta is JSONArray) {
                for (i in 0 until delta.length()) merged.put(delta.opt(i))
            } else if (delta is String && delta.isNotEmpty()) {
                merged.put(JSONObject().put("type", "message").put("role", "user").put("content", delta))
            }
            JSONObject(body.toString()).apply {
                put("input", merged)
                put("previous_response_id", JSONObject.NULL)
            }
        } else body
        val chatRequest = parseResponsesRequest(responseHistoryBody, sessionKey, promptCacheKey(responseHistoryBody, sessionKey))
        if (chatRequest == null) {
            writeError(output, 400, "invalid responses input", code = "invalid_request")
            return
        }
        val effort = resolveEffort(channel, model, chatRequest)
        val responseId = "resp_${UUID.randomUUID().toString().replace("-", "")}"
        val createdAt = System.currentTimeMillis() / 1000L
        val endpoint = "/v1/responses"
        if (!stream) {
            val result = executeChat(channel, model, chatRequest, endpoint, false, startedAt, effort = effort) {}
            if (!result.ok) {
                writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            } else {
                saveResponseHistory(responseId, responseHistoryBody, result)
                writeJson(output, 200, buildResponseObject(responseId, modelKeyRequested, createdAt, result, responseHistoryBody))
            }
            return
        }
        val writer = SseWriter(output)
        val responsesWriter = ResponsesStreamWriter(writer, responseId, modelKeyRequested, createdAt, responseHistoryBody)
        var emitted = false
        val keepAlive = SseKeepAlive(writer)
        keepAlive.start()
        val result = try {
            executeChat(channel, model, chatRequest, endpoint, true, startedAt, socket = socket, effort = effort) { delta ->
                if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                    synchronized(writer) {
                        emitted = true
                        responsesWriter.onDelta(delta)
                    }
                }
            }
        } catch (_: ClientDisconnectedException) {
            return
        } finally {
            keepAlive.stop()
        }
        if (!result.ok && !emitted && !writer.started) {
            writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            return
        }
        if (!result.ok) {
            responsesWriter.fail(result.error.ifBlank { "upstream error" })
        } else {
            saveResponseHistory(responseId, responseHistoryBody, result)
            responsesWriter.complete(result)
        }
        writer.close()
    }

    /** Responses HTTP 模式的 previous_response_id 历史（进程内，最多保留 32 条）。 */
    private val responsesHistoryLock = Any()
    private val responsesHistory = LinkedHashMap<String, JSONArray>()

    private fun saveResponseHistory(responseId: String, body: JSONObject, result: ChatResult, includeOutput: Boolean = true) {
        val items = JSONArray()
        val input = body.opt("input")
        if (input is JSONArray) {
            for (i in 0 until input.length()) items.put(input.opt(i))
        } else if (input is String) {
            items.put(JSONObject().put("type", "message").put("role", "user").put("content", input))
        }
        if (!includeOutput) {
            synchronized(responsesHistoryLock) {
                responsesHistory[responseId] = items
                while (responsesHistory.size > 32) {
                    val first = responsesHistory.keys.firstOrNull() ?: break
                    responsesHistory.remove(first)
                }
            }
            return
        }
        if (result.reasoning.isNotEmpty()) {
            items.put(
                JSONObject()
                    .put("type", "reasoning")
                    .put("summary", JSONArray().put(JSONObject().put("type", "summary_text").put("text", result.reasoning))),
            )
        }
        if (result.text.isNotEmpty() || result.toolCalls.isEmpty()) {
            items.put(
                JSONObject()
                    .put("type", "message")
                    .put("role", "assistant")
                    .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", result.text))),
            )
        }
        result.toolCalls.forEach { call ->
            items.put(
                JSONObject()
                    .put("type", "function_call")
                    .put("call_id", call.id)
                    .put("name", call.name)
                    .put("arguments", call.arguments),
            )
        }
        synchronized(responsesHistoryLock) {
            responsesHistory[responseId] = items
            while (responsesHistory.size > 32) {
                val first = responsesHistory.keys.firstOrNull() ?: break
                responsesHistory.remove(first)
            }
        }
    }

    /** 正在处理中的对话请求数：停止网关时有未完成请求就不清零概览。 */
    private val inFlightChats = AtomicInteger(0)

    /** 当前是否有未完成的对话请求（用于停止网关时判断是否允许清零下一轮概览）。 */
    fun hasInFlightRequests(): Boolean = inFlightChats.get() > 0

    private fun executeChat(
        channel: String,
        model: ModelInfo,
        request: ChatRequest,
        endpoint: String,
        stream: Boolean,
        startedAt: Long,
        socket: Socket? = null,
        effort: String,
        onDelta: (ChatDelta) -> Unit,
    ): ChatResult {
        inFlightChats.incrementAndGet()
        try {
            return executeChatInternal(channel, model, request, endpoint, stream, startedAt, socket, effort, onDelta)
        } finally {
            inFlightChats.decrementAndGet()
        }
    }

    private fun executeChatInternal(
        channel: String,
        model: ModelInfo,
        request: ChatRequest,
        endpoint: String,
        stream: Boolean,
        startedAt: Long,
        socket: Socket? = null,
        effort: String,
        onDelta: (ChatDelta) -> Unit,
    ): ChatResult {
        val candidates = repo.candidateAccounts(channel, request.sessionKey, model.modelId)
        if (candidates.isEmpty()) {
            val result = ChatResult(ok = false, error = "no logged-in account for ${Channel.fromId(channel)?.displayName ?: channel}", statusCode = 503, channel = channel, model = model.modelId)
            recordFailure(endpoint, model.key, result, stream, startedAt, effort)
            return result
        }
        // 重试上限只限制「已发起对话且失败」的次数；刷新失败没发出请求的账号不占预算。
        // 保证至少尝试前 4 个候选（旧存档默认 maxRetries=3 时也不会少切一个号）。
        val maxRetries = repo.settings.value.maxRetries.coerceAtLeast(1)
        val maxAttempts = min(candidates.size, maxOf(maxRetries, 4))
        val timeoutMs = (repo.settings.value.requestTimeoutSeconds * 1000).coerceAtLeast(5_000)
        val idleTimeoutMs = timeoutMs
        var last: ChatResult? = null
        val triedIds = HashSet<String>()
        var attempts = 0
        for (candidate in candidates) {
            if (candidate.id in triedIds) continue
            if (attempts >= maxAttempts) break
            val account = try {
                runBlocking { repo.ensureFreshToken(candidate) }
            } catch (e: Throwable) {
                null
            }
            if (account == null || account.needsRelogin || account.disabled || account.accessToken.isBlank()) {
                // 刷新不出可用 token：不占对话尝试预算，直接跳下一个候选。
                continue
            }
            val usableAccount: com.all.yt.data.Account = account
            triedIds.add(usableAccount.id)
            attempts++
            var attemptEmitted = false
            var firstByteSent = false
            var activeAccount: com.all.yt.data.Account = usableAccount
            var attempt: ChatResult = ChatResult(ok = false, error = "no attempt", statusCode = 502, channel = channel, model = model.modelId)
            // 401 时先用 refresh_token 强制续期并重试一次（不消耗切换账号预算）；
            // 续期被拒（refresh_token 失效）才标需重登，避免 access token 过期被误判成需重新登录。
            for (tokenTry in 0..1) {
                attemptEmitted = false
                firstByteSent = false
                attempt = try {
                    runBlocking {
                        ChannelApi.chat(activeAccount, model, request, timeoutMs, { delta ->
                            if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                                attemptEmitted = true
                            }
                            // 非流式请求的增量只在网关内部聚合，不向客户端发送；
                            // 因此非流式即使收到半截内容后失败，也可以安全丢弃并切号重试。
                            if (stream) {
                                if (!clientSocketAlive(socket)) throw ClientDisconnectedException()
                                try {
                                    onDelta(delta)
                                } catch (e: ClientDisconnectedException) {
                                    throw e
                                } catch (e: IOException) {
                                    throw ClientDisconnectedException()
                                }
                                firstByteSent = true
                            }
                        }, idleTimeoutMs)
                    }
                } catch (e: ClientDisconnectedException) {
                    return ChatResult(
                        ok = false,
                        error = "client disconnected",
                        statusCode = 499,
                        channel = channel,
                        model = model.modelId,
                        accountId = activeAccount.id,
                        durationMs = System.currentTimeMillis() - startedAt,
                    ).also { recordRequest(endpoint, model.key, it, stream, false, startedAt, effort) }
                } catch (e: ApiException) {
                    ChatResult(
                        ok = false,
                        error = Http.extractErrorMessage(e.responseBody).takeIf { it.isNotBlank() } ?: (e.message ?: "upstream HTTP ${e.statusCode}"),
                        statusCode = OpenAiSseAccumulator.classifyUpstreamFailure(
                            runCatching { JSONObject(e.responseBody).opt("code") }.getOrNull(),
                            e.responseBody,
                            e.statusCode,
                        ),
                        retryAfterMs = e.retryAfterMs,
                        channel = channel,
                        model = model.modelId,
                        accountId = activeAccount.id,
                        durationMs = System.currentTimeMillis() - startedAt,
                    )
                } catch (e: Throwable) {
                    val isTimeout = e is java.net.SocketTimeoutException
                    ChatResult(
                        ok = false,
                        error = e.message?.take(300) ?: if (isTimeout) "上游响应超时" else "transport error",
                        statusCode = if (isTimeout) 504 else 502,
                        channel = channel,
                        model = model.modelId,
                        accountId = activeAccount.id,
                        durationMs = System.currentTimeMillis() - startedAt,
                    )
                }
                if (attempt.ok || attempt.statusCode != 401 || tokenTry == 1 || attemptEmitted) break
                // 401 且尚未向客户端输出：强制续期一次再重试，续期失败则退出由下面健康标记处理。
                val refreshed = try {
                    runBlocking { repo.refreshAfterUnauthorized(activeAccount.id, activeAccount.accessToken) }
                } catch (e: Throwable) {
                    null
                }
                if (refreshed == null || refreshed.needsRelogin || refreshed.accessToken.isBlank()) break
                activeAccount = refreshed
                firstByteSent = false
            }

            last = attempt
            if (attempt.ok) {
                // 成功后才提交粘性：后备账号成功会把该会话绑定迁移到真正健康的账号。
                repo.clearCooldownsForAccount(activeAccount.id)
                repo.commitStickyAccount(channel, request.sessionKey, activeAccount.id)
                repo.recordUsage(activeAccount.id)
                val finalResult = attempt.copy(
                    accountId = activeAccount.id,
                    text = if (stream) attempt.text else attempt.text,
                    durationMs = attempt.durationMs.takeIf { it > 0 } ?: (System.currentTimeMillis() - startedAt),
                )
                recordRequest(endpoint, model.key, finalResult, stream, false, startedAt, effort)
                return finalResult
            }

            // 健康标记放在「是否已向客户端输出」判断之前：即使流已中止，也要把坏号标记/冷却，
            // 否则下一个请求粘性表仍把它选回来。401 时已先强制续期重试过一次，
            // 此处仍为 401 说明续期后的 token 也被拒（refresh_token 失效），才标需重登。
            applyAccountFailureHealth(activeAccount, model.modelId, attempt, firstByteSent)

            // 已向客户端流式输出过内容后不换账号重放（避免两段不同回复拼在一起）。
            if (stream && attemptEmitted) {
                val failed = attempt.copy(accountId = activeAccount.id, durationMs = attempt.durationMs.takeIf { it > 0 } ?: (System.currentTimeMillis() - startedAt))
                recordRequest(endpoint, model.key, failed, stream, false, startedAt, effort)
                return failed
            }

            // 纯请求格式错误（与账号无关）不盲目轮换烧号：参数错误、prompt 超长、code 11128。
            if (isRequestLevelError(attempt)) {
                val failed = attempt.copy(accountId = activeAccount.id, durationMs = attempt.durationMs.takeIf { it > 0 } ?: (System.currentTimeMillis() - startedAt))
                recordRequest(endpoint, model.key, failed, stream, false, startedAt, effort)
                return failed
            }
            // 继续尝试下一个候选账号。
        }
        val result = last ?: ChatResult(ok = false, error = "no available account", statusCode = 503, channel = channel, model = model.modelId)
        recordRequest(endpoint, model.key, result.copy(accountId = result.accountId), stream, false, startedAt, effort)
        return result
    }

    private fun clientSocketAlive(socket: Socket?): Boolean {
        if (socket == null) return true
        return !socket.isClosed
    }

    private fun isRequestLevelError(attempt: ChatResult): Boolean {
        val err = attempt.error
        if (Regex("11128|prompt\\s+is\\s+too\\s+long|context\\s+(length|window)|invalid_request_error|first message is not system", RegexOption.IGNORE_CASE).containsMatchIn(err)) {
            return true
        }
        // 普通 400 参数错误：非限流/非额度/非凭证类 400 不换号。
        return attempt.statusCode == 400
    }

    private fun applyAccountFailureHealth(account: com.all.yt.data.Account, modelId: String, attempt: ChatResult, emitted: Boolean) {
        val channel = attempt.channel
        val err = attempt.error
        val lower = err.lowercase()
        when (attempt.statusCode) {
            401 -> {
                // 401 且强制续期后仍被拒：只有 refresh_token 被拒（或本机无 refresh_token）
                // 已在仓库里置为 needsRelogin 时才标需重登；瞬时网络失败导致的续期失败不标死，只短冷却。
                val latest = repo.accountById(account.id)
                if (latest != null && latest.needsRelogin) {
                    repo.markNeedsReloginIfToken(account.id, account.accessToken)
                    repo.invalidateStickyAccount(account.id)
                } else {
                    repo.coolDownAccount(account.id, modelId, attempt.retryAfterMs ?: 30_000L)
                    repo.invalidateStickyAccount(account.id)
                }
            }
            403 -> {
                // 403 区分凭证失效与内容安全/端点拒绝（如 11140 安全策略、access_rejected）。
                val isContentPolicy = Regex("11140|request illegal|安全审核|safety review", RegexOption.IGNORE_CASE).containsMatchIn(err)
                val isEndpointReject = err.contains("4011") || err.contains("access_rejected")
                when {
                    isContentPolicy || isEndpointReject -> {
                        // 内容/路由级拒绝与账号资格弱相关，短冷却或不冷却；不标死账号。
                        if (!isContentPolicy) repo.coolDownAccount(account.id, modelId, attempt.retryAfterMs ?: 60_000L, modelScoped = true)
                    }
                    else -> {
                        // 普通 403 可能是封禁/权限异常：短冷却并解绑粘性，让其它账号先服务。
                        repo.coolDownAccount(account.id, modelId, attempt.retryAfterMs ?: 120_000L)
                        repo.invalidateStickyAccount(account.id)
                    }
                }
            }
            429, 402 -> {
                // 限流/额度不足：先冷却再切号。TRAE 4011/4017/3004 软限流短冷却；明确日限额冷却更久。
                val retryAfter = attempt.retryAfterMs
                val perDay = Regex("per.?day|daily|每天|今日|当日|每日", RegexOption.IGNORE_CASE).containsMatchIn(err)
                val quotaExhausted = attempt.statusCode == 402 ||
                    Regex("积分不足|余额不足|insufficient[_\\s]+(points|balance|credits)|exceeded the quota|4008", RegexOption.IGNORE_CASE).containsMatchIn(err)
                val duration = when {
                    retryAfter != null -> retryAfter.coerceAtLeast(10_000L)
                    perDay || (quotaExhausted && channel != Channel.TRAE.id) -> 30 * 60_000L
                    else -> 120_000L
                }
                // 纯单模型配额（如某模型单独限流）只对模型生效；账号积分/额度不足是账号级。
                val modelScoped = !quotaExhausted && Regex("rate.?limit|RPM|TPM|频率限制", RegexOption.IGNORE_CASE).containsMatchIn(err)
                repo.coolDownAccount(account.id, modelId, duration, modelScoped = modelScoped)
                repo.invalidateStickyAccount(account.id)
            }
            502, 503, 504 -> {
                // 上游网关/超时/流中断：先给同号 10s 短冷却，同时立刻切其它账号；避免连续请求都砸向同一故障节点。
                if (attempt.ttftMs == 0L || !emitted) {
                    repo.coolDownAccount(account.id, modelId, 10_000L)
                    repo.invalidateStickyAccount(account.id)
                }
            }
            else -> {
                if (attempt.statusCode !in 400..499) {
                    repo.coolDownAccount(account.id, modelId, 15_000L)
                }
            }
        }
    }

    private fun resolveModel(requested: String): Pair<String, ModelInfo>? {
        val clean = requested.trim().let { value ->
            if (value.endsWith(")")) {
                val idx = value.lastIndexOf('(')
                if (idx > 0) value.substring(0, idx).trim() else value
            } else value
        }
        if (clean.isBlank()) return null
        val slash = clean.indexOf('/')
        if (slash > 0) {
            val channel = clean.substring(0, slash)
            val modelId = clean.substring(slash + 1)
            if (Channel.fromId(channel) != null) {
                val model = repo.modelByKey("$channel/$modelId") ?: return null
                if (!model.enabled) return null
                return channel to model
            }
        }
        val matches = repo.models.value.filter { it.modelId == clean || it.key == clean }
            .filter { it.enabled }
        return if (matches.size == 1) matches.first().channel to matches.first() else null
    }

    private fun sessionKey(body: JSONObject, headers: Map<String, String>): String {
        fun str(key: String): String = (body.opt(key) as? String).orEmpty().trim()
        // 明确的会话/对话标识优先于 user：同一用户的多个对话不应互相抢占账号与缓存会话。
        val candidates = listOf(
            headers["x-session-id"].orEmpty().trim(),
            headers["x-conversation-id"].orEmpty().trim(),
            str("conversation_id"),
            str("session_id"),
            str("conversation"),
            str("prompt_cache_key"),
            str("user"),
        )
        return candidates.firstOrNull { it.isNotBlank() }?.take(256).orEmpty()
    }

    private fun promptCacheKey(body: JSONObject, sessionKey: String): String? {
        val explicit = (body.opt("prompt_cache_key") as? String)?.trim().orEmpty()
        return explicit.ifBlank { sessionKey.ifBlank { null } }
    }

    private fun parseChatRequest(body: JSONObject, sessionKey: String, cacheKey: String? = null): ChatRequest {
        val messages = parseMessages(body.optJSONArray("messages"))
        val tools = parseTools(body.optJSONArray("tools"))
        val maxTokens = body.optInt("max_completion_tokens", 0).takeIf { it > 0 }
            ?: body.optInt("max_tokens", 0).takeIf { it > 0 }
        val temperature = body.optDouble("temperature", Double.NaN).takeIf { it.isFinite() }
        val stop = parseStop(body.opt("stop"))
        val effort = parseEffort(body).ifBlank { null }
        val toolChoice = when (val raw = body.opt("tool_choice")) {
            null -> null
            is String -> raw
            is JSONObject -> if (raw.optString("type") == "function" || raw.has("function")) "required" else null
            else -> null
        }
        return ChatRequest(
            messages = normalizeToolHistory(messages),
            tools = tools,
            toolChoice = toolChoice,
            maxTokens = maxTokens,
            temperature = temperature,
            topP = body.optDouble("top_p", Double.NaN).takeIf { it.isFinite() },
            stop = stop,
            reasoningEffort = effort,
            sessionKey = sessionKey,
            promptCacheKey = cacheKey ?: promptCacheKey(body, sessionKey),
            parallelToolCalls = body.optBooleanOrNull("parallel_tool_calls"),
        )
    }

    private fun parseResponsesRequest(body: JSONObject, sessionKey: String, cacheKey: String? = null): ChatRequest? {
        val messages = responsesInputToMessages(body)
        if (messages.isEmpty()) return null
        val tools = parseTools(body.optJSONArray("tools"))
        val maxTokens = body.optInt("max_output_tokens", 0).takeIf { it > 0 }
            ?: body.optInt("max_tokens", 0).takeIf { it > 0 }
        val temperature = body.optDouble("temperature", Double.NaN).takeIf { it.isFinite() }
        val effort = parseEffort(body, preferResponses = true).ifBlank { null }
        val toolChoice = when (val raw = body.opt("tool_choice")) {
            null -> null
            is String -> raw
            is JSONObject -> if (raw.optString("type") == "function" || raw.has("function")) "required" else null
            else -> null
        }
        return ChatRequest(
            messages = normalizeToolHistory(messages),
            tools = tools,
            toolChoice = toolChoice,
            maxTokens = maxTokens,
            temperature = temperature,
            reasoningEffort = effort,
            sessionKey = sessionKey,
            promptCacheKey = cacheKey ?: promptCacheKey(body, sessionKey),
            parallelToolCalls = body.optBooleanOrNull("parallel_tool_calls"),
        )
    }

    private fun parseMessages(arr: JSONArray?): List<ChatMessage> = chatMessagesFromJson(arr)

    private fun parseTools(arr: JSONArray?): List<ChatTool> {
        if (arr == null) return emptyList()
        val result = mutableListOf<ChatTool>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("type")
            if (type == "custom") {
                // Codex 的自由格式工具（如 apply_patch）：声明成单字符串参数的 function。
                val customName = obj.optString("name")
                if (customName.isNotBlank()) {
                    val params = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("input", JSONObject().put("type", "string")),
                        )
                        .put("required", JSONArray().put("input"))
                    result.add(ChatTool(name = customName, description = obj.optString("description"), parametersJson = params.toString()))
                }
                continue
            }
            if (type.isNotBlank() && type != "function") continue
            val fn = obj.optJSONObject("function")
            val name = fn?.optString("name")?.takeIf { it.isNotBlank() } ?: obj.optString("name")
            if (name.isBlank()) continue
            val desc = fn?.optString("description") ?: obj.optString("description")
            val params = fn?.opt("parameters") ?: obj.opt("parameters")
            val paramsJson = when (params) {
                is JSONObject -> params.toString()
                is String -> params
                else -> "{\"type\":\"object\",\"properties\":{}}"
            }
            result.add(ChatTool(name = name, description = desc, parametersJson = paramsJson))
        }
        return result
    }

    private fun parseStop(raw: Any?): List<String> = when (raw) {
        is String -> if (raw.isEmpty()) emptyList() else listOf(raw)
        is JSONArray -> (0 until raw.length()).mapNotNull { raw.optString(it).takeIf(String::isNotBlank) }
        else -> emptyList()
    }

    private fun usageJson(usage: TokenUsage): JSONObject {
        val obj = JSONObject()
            .put("prompt_tokens", usage.promptTokens)
            .put("completion_tokens", usage.completionTokens)
            .put("total_tokens", usage.totalTokens)
        if (usage.cachedTokens > 0 || usage.cacheWriteTokens > 0) {
            val details = JSONObject().put("cached_tokens", usage.cachedTokens)
            if (usage.cacheWriteTokens > 0) details.put("cache_write_tokens", usage.cacheWriteTokens)
            obj.put("prompt_tokens_details", details)
            if (usage.cachedTokens > 0) obj.put("prompt_cache_hit_tokens", usage.cachedTokens)
        }
        if (usage.reasoningTokens > 0) {
            obj.put("completion_tokens_details", JSONObject().put("reasoning_tokens", usage.reasoningTokens))
            obj.put("reasoning_tokens", usage.reasoningTokens)
        }
        return obj
    }

    private fun responseUsageJson(usage: TokenUsage): JSONObject = JSONObject()
        .put("input_tokens", usage.promptTokens)
        .put("input_tokens_details", JSONObject().put("cached_tokens", usage.cachedTokens))
        .put("output_tokens", usage.completionTokens)
        .put("output_tokens_details", JSONObject().put("reasoning_tokens", usage.reasoningTokens))
        .put("total_tokens", usage.totalTokens)

    private fun buildResponseObject(
        responseId: String,
        model: String,
        createdAt: Long,
        result: ChatResult,
        requestBody: JSONObject,
    ): JSONObject {
        val output = JSONArray()
        if (result.reasoning.isNotEmpty()) {
            output.put(
                JSONObject()
                    .put("id", "rs_${UUID.randomUUID().toString().replace("-", "")}")
                    .put("type", "reasoning")
                    .put("summary", JSONArray().put(JSONObject().put("type", "summary_text").put("text", result.reasoning))),
            )
        }
        if (result.text.isNotEmpty() || result.toolCalls.isEmpty()) {
            output.put(
                JSONObject()
                    .put("id", "msg_${UUID.randomUUID().toString().replace("-", "")}")
                    .put("type", "message")
                    .put("status", "completed")
                    .put("role", "assistant")
                    .put(
                        "content",
                        JSONArray().put(JSONObject().put("type", "output_text").put("text", result.text).put("annotations", JSONArray())),
                    ),
            )
        }
        result.toolCalls.forEach { call ->
            output.put(
                JSONObject()
                    .put("id", "fc_${UUID.randomUUID().toString().replace("-", "")}")
                    .put("type", "function_call")
                    .put("status", "completed")
                    .put("call_id", call.id)
                    .put("name", call.name)
                    .put("arguments", call.arguments),
            )
        }
        val incompleteReason = responsesIncompleteReason(result.finishReason)
        val incomplete = incompleteReason != null
        val obj = JSONObject()
            .put("id", responseId)
            .put("object", "response")
            .put("created_at", createdAt)
            .put("status", if (incomplete) "incomplete" else "completed")
            .put("background", false)
            .put("error", JSONObject.NULL)
            .put("incomplete_details", if (incomplete) JSONObject().put("reason", incompleteReason) else JSONObject.NULL)
            .put("instructions", requestBody.opt("instructions") ?: JSONObject.NULL)
            .put("max_output_tokens", requestBody.opt("max_output_tokens") ?: JSONObject.NULL)
            .put("model", model)
            .put("output", output)
            .put("parallel_tool_calls", requestBody.optBoolean("parallel_tool_calls", true))
            .put("previous_response_id", JSONObject.NULL)
            .put("reasoning", requestBody.optJSONObject("reasoning") ?: JSONObject().put("effort", JSONObject.NULL).put("summary", JSONObject.NULL))
            .put("store", false)
            .put("temperature", requestBody.opt("temperature") ?: JSONObject.NULL)
            .put("text", requestBody.optJSONObject("text") ?: JSONObject().put("format", JSONObject().put("type", "text")))
            .put("tool_choice", requestBody.opt("tool_choice") ?: "auto")
            .put("tools", requestBody.optJSONArray("tools") ?: JSONArray())
            .put("top_p", requestBody.opt("top_p") ?: JSONObject.NULL)
            .put("truncation", requestBody.optString("truncation", "disabled"))
            .put("usage", responseUsageJson(result.usage))
            .put("user", requestBody.opt("user") ?: JSONObject.NULL)
            .put("metadata", requestBody.optJSONObject("metadata") ?: JSONObject())
        return obj
    }

    private data class ToolStreamItem(
        val itemId: String,
        val outputIndex: Int,
        var callId: String,
        var name: String,
        val arguments: StringBuilder = StringBuilder(),
    )

    private inner class ResponsesStreamWriter(
        private val writer: SseWriter,
        private val responseId: String,
        private val model: String,
        private val createdAt: Long,
        private val requestBody: JSONObject,
    ) {
        private var sequence = 0
        private var createdSent = false
        private var messageItemId: String? = null
        private var messageOutputIndex = -1
        private val messageText = StringBuilder()
        private var reasoningItemId: String? = null
        private var reasoningOutputIndex = -1
        private val reasoningText = StringBuilder()
        private val toolItems = LinkedHashMap<Int, ToolStreamItem>()
        private var nextOutputIndex = 0

        private fun event(type: String, payload: JSONObject) {
            payload.put("type", type)
            payload.put("sequence_number", sequence++)
            writer.send(payload.toString(), event = type)
        }

        private fun ensureCreated() {
            if (createdSent) return
            createdSent = true
            val response = buildResponseObject(responseId, model, createdAt, ChatResult(ok = true, usage = TokenUsage()), requestBody)
                .put("status", "in_progress")
                .put("output", JSONArray())
                .put("usage", JSONObject.NULL)
            event("response.created", JSONObject().put("response", response))
            event("response.in_progress", JSONObject().put("response", response))
        }

        fun onDelta(delta: ChatDelta) {
            ensureCreated()
            if (delta.reasoning.isNotEmpty()) {
                val itemId = reasoningItemId ?: "rs_${UUID.randomUUID().toString().replace("-", "")}".also {
                    reasoningItemId = it
                    reasoningOutputIndex = nextOutputIndex++
                    val item = JSONObject()
                        .put("id", it)
                        .put("type", "reasoning")
                        .put("summary", JSONArray())
                    event(
                        "response.output_item.added",
                        JSONObject().put("output_index", reasoningOutputIndex).put("item", item),
                    )
                }
                reasoningText.append(delta.reasoning)
                event(
                    "response.reasoning_summary_text.delta",
                    JSONObject()
                        .put("item_id", itemId)
                        .put("output_index", reasoningOutputIndex)
                        .put("summary_index", 0)
                        .put("delta", delta.reasoning),
                )
            }
            if (delta.content.isNotEmpty()) {
                val itemId = messageItemId ?: "msg_${UUID.randomUUID().toString().replace("-", "")}".also {
                    messageItemId = it
                    messageOutputIndex = nextOutputIndex++
                    val item = JSONObject()
                        .put("id", it)
                        .put("type", "message")
                        .put("status", "in_progress")
                        .put("role", "assistant")
                        .put("content", JSONArray())
                    event("response.output_item.added", JSONObject().put("output_index", messageOutputIndex).put("item", item))
                    event(
                        "response.content_part.added",
                        JSONObject()
                            .put("item_id", it)
                            .put("output_index", messageOutputIndex)
                            .put("content_index", 0)
                            .put("part", JSONObject().put("type", "output_text").put("text", "").put("annotations", JSONArray())),
                    )
                }
                messageText.append(delta.content)
                event(
                    "response.output_text.delta",
                    JSONObject()
                        .put("item_id", itemId)
                        .put("output_index", messageOutputIndex)
                        .put("content_index", 0)
                        .put("delta", delta.content),
                )
            }
            if (delta.toolCallIndex >= 0) {
                val index = delta.toolCallIndex
                val existing = toolItems[index]
                if (existing == null) {
                    val itemId = "fc_${UUID.randomUUID().toString().replace("-", "")}"
                    val outputIndex = nextOutputIndex++
                    val callId = delta.toolCallId.ifBlank { "call_$index" }
                    val item = ToolStreamItem(itemId, outputIndex, callId, delta.toolCallName)
                    toolItems[index] = item
                    val added = JSONObject()
                        .put("id", itemId)
                        .put("type", "function_call")
                        .put("status", "in_progress")
                        .put("call_id", callId)
                        .put("name", delta.toolCallName)
                        .put("arguments", "")
                    event("response.output_item.added", JSONObject().put("output_index", outputIndex).put("item", added))
                } else {
                    if (delta.toolCallId.isNotBlank()) existing.callId = delta.toolCallId
                    if (delta.toolCallName.isNotBlank()) existing.name = delta.toolCallName
                }
                val item = toolItems.getValue(index)
                if (delta.toolArgumentsDelta.isNotEmpty()) {
                    item.arguments.append(delta.toolArgumentsDelta)
                    event(
                        "response.function_call_arguments.delta",
                        JSONObject()
                            .put("item_id", item.itemId)
                            .put("output_index", item.outputIndex)
                            .put("delta", delta.toolArgumentsDelta),
                    )
                }
            }
        }

        fun complete(result: ChatResult) {
            ensureCreated()
            if (result.reasoning.isNotEmpty() && reasoningItemId == null) {
                onDelta(ChatDelta(reasoning = result.reasoning))
            }
            if (result.text.isNotEmpty() && messageItemId == null) {
                onDelta(ChatDelta(content = result.text))
            }
            reasoningItemId?.let { id ->
                event(
                    "response.reasoning_summary_text.done",
                    JSONObject().put("item_id", id).put("output_index", reasoningOutputIndex).put("summary_index", 0).put("text", reasoningText.toString()),
                )
                event(
                    "response.output_item.done",
                    JSONObject().put("output_index", reasoningOutputIndex).put(
                        "item",
                        JSONObject()
                            .put("id", id)
                            .put("type", "reasoning")
                            .put("summary", JSONArray().put(JSONObject().put("type", "summary_text").put("text", reasoningText.toString()))),
                    ),
                )
            }
            messageItemId?.let { id ->
                val text = messageText.toString().ifEmpty { result.text }
                event(
                    "response.output_text.done",
                    JSONObject().put("item_id", id).put("output_index", messageOutputIndex).put("content_index", 0).put("text", text),
                )
                val part = JSONObject().put("type", "output_text").put("text", text).put("annotations", JSONArray())
                event(
                    "response.content_part.done",
                    JSONObject().put("item_id", id).put("output_index", messageOutputIndex).put("content_index", 0).put("part", part),
                )
                event(
                    "response.output_item.done",
                    JSONObject().put("output_index", messageOutputIndex).put(
                        "item",
                        JSONObject()
                            .put("id", id)
                            .put("type", "message")
                            .put("status", "completed")
                            .put("role", "assistant")
                            .put("content", JSONArray().put(part)),
                    ),
                )
            }
            val existingToolIds = toolItems.values.map { it.callId }.toSet()
            var nextToolIndex = (toolItems.keys.maxOrNull() ?: -1) + 1
            result.toolCalls.forEach { call ->
                if (call.id !in existingToolIds) {
                    onDelta(
                        ChatDelta(
                            toolCallIndex = nextToolIndex++,
                            toolCallId = call.id,
                            toolCallName = call.name,
                            toolArgumentsDelta = call.arguments,
                        ),
                    )
                }
            }
            toolItems.toSortedMap().values.forEach { item ->
                event(
                    "response.function_call_arguments.done",
                    JSONObject().put("item_id", item.itemId).put("output_index", item.outputIndex).put("arguments", item.arguments.toString()),
                )
                event(
                    "response.output_item.done",
                    JSONObject().put("output_index", item.outputIndex).put(
                        "item",
                        JSONObject()
                            .put("id", item.itemId)
                            .put("type", "function_call")
                            .put("status", "completed")
                            .put("call_id", item.callId)
                            .put("name", item.name)
                            .put("arguments", item.arguments.toString()),
                    ),
                )
            }
            val finalResponse = buildResponseObject(responseId, model, createdAt, result, requestBody)
                .put("output", outputItems())
            val terminal = if (finalResponse.optString("status") == "incomplete") "response.incomplete" else "response.completed"
            event(terminal, JSONObject().put("response", finalResponse))
        }

        fun fail(message: String) {
            ensureCreated()
            val response = buildResponseObject(responseId, model, createdAt, ChatResult(ok = false, error = message), requestBody)
                .put("output", outputItems())
                .put("status", "failed")
                .put("error", JSONObject().put("code", "server_error").put("message", message))
            event("response.failed", JSONObject().put("response", response))
        }

        private fun outputItems(): JSONArray {
            val entries = ArrayList<Pair<Int, JSONObject>>()
            reasoningItemId?.let { id ->
                entries.add(
                    reasoningOutputIndex to JSONObject()
                        .put("id", id)
                        .put("type", "reasoning")
                        .put(
                            "summary",
                            JSONArray().put(JSONObject().put("type", "summary_text").put("text", reasoningText.toString())),
                        ),
                )
            }
            messageItemId?.let { id ->
                entries.add(
                    messageOutputIndex to JSONObject()
                        .put("id", id)
                        .put("type", "message")
                        .put("status", "completed")
                        .put("role", "assistant")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "output_text")
                                    .put("text", messageText.toString())
                                    .put("annotations", JSONArray()),
                            ),
                        ),
                )
            }
            toolItems.values.forEach { item ->
                entries.add(
                    item.outputIndex to JSONObject()
                        .put("id", item.itemId)
                        .put("type", "function_call")
                        .put("status", "completed")
                        .put("call_id", item.callId)
                        .put("name", item.name)
                        .put("arguments", item.arguments.toString()),
                )
            }
            entries.sortBy { it.first }
            val out = JSONArray()
            entries.forEach { out.put(it.second) }
            return out
        }
    }

    private fun recordRequest(
        endpoint: String,
        model: String,
        result: ChatResult,
        stream: Boolean,
        cacheHit: Boolean,
        startedAt: Long,
        effort: String = "",
    ) {
        val usage = result.usage
        val duration = result.durationMs.takeIf { it > 0 } ?: (System.currentTimeMillis() - startedAt)
        val ttft = result.ttftMs.coerceAtLeast(0)
        val decodeMs = (duration - ttft).coerceAtLeast(0)
        val tps = if (decodeMs > 0 && usage.completionTokens > 0) {
            usage.completionTokens.toDouble() / (decodeMs / 1000.0)
        } else 0.0
        val noUsage = usage.promptTokens == 0 && usage.completionTokens == 0 && usage.cachedTokens == 0 && usage.cacheWriteTokens == 0
        val log = GatewayLog(
            endpoint = endpoint,
            channel = result.channel,
            model = model,
            accountId = result.accountId,
            ok = result.ok,
            statusCode = result.statusCode,
            error = result.error,
            durationMs = duration,
            ttftMs = ttft,
            tps = tps,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            totalTokens = usage.totalTokens,
            cachedTokens = usage.cachedTokens,
            cacheWriteTokens = usage.cacheWriteTokens,
            reasoningTokens = usage.reasoningTokens,
            cacheHitRate = usage.cacheHitRate,
            stream = stream,
            kind = if (result.ok) "call" else "error",
            cacheHit = cacheHit,
            cacheUnknown = !cacheHit && (usage.cacheUnknown || noUsage),
            effort = effort,
        )
        repo.addLog(log)
        repo.recordStats(result.ok, usage, duration, ttft)
    }

    private fun recordFailure(endpoint: String, model: String, result: ChatResult, stream: Boolean, startedAt: Long, effort: String = "") {
        recordRequest(endpoint, model, result, stream, false, startedAt, effort)
    }

    private fun errorType(status: Int): String = when (status) {
        401 -> "authentication_error"
        403 -> "permission_error"
        404 -> "invalid_request_error"
        429 -> "rate_limit_error"
        else -> if (status in 400..499) "invalid_request_error" else "server_error"
    }

    private fun errorCode(status: Int): String = when (status) {
        401 -> "invalid_api_key"
        404 -> "model_not_found"
        429 -> "rate_limit_exceeded"
        else -> "upstream_error"
    }

    private fun parseJsonBody(body: ByteArray): JSONObject? {
        val text = String(body, Charsets.UTF_8).trim()
        if (text.isEmpty()) return JSONObject()
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(" ")
        if (parts.size < 3) throw BadRequestException("invalid request line")
        val method = parts[0].uppercase()
        val target = parts[1]
        val path = target.substringBefore('?')
        val headers = HashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLine(input) ?: throw BadRequestException("unexpected EOF in headers")
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADERS) throw BadRequestException("too many headers")
            val idx = line.indexOf(':')
            if (idx <= 0) throw BadRequestException("malformed header")
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            if (headers.containsKey("content-length") && name == "content-length" && headers["content-length"] != value) {
                throw BadRequestException("conflicting content-length")
            }
            headers[name] = value
        }
        val transfer = headers["transfer-encoding"]?.lowercase().orEmpty()
        val body = if (transfer.isNotEmpty()) {
            if (transfer != "chunked") throw BadRequestException("unsupported transfer-encoding")
            readChunked(input)
        } else {
            val rawLength = headers["content-length"]
            val length = if (rawLength == null) 0L else rawLength.toLongOrNull()
                ?: throw BadRequestException("invalid content-length")
            if (length < 0) throw BadRequestException("invalid content-length")
            if (length > MAX_BODY) throw BodyTooLargeException("request body is too large")
            readExactly(input, length.toInt())
        }
        return HttpRequest(method, path, headers, body)
    }

    private fun readLine(input: InputStream, maxBytes: Int = MAX_HEADER_LINE): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (out.size() == 0) return null
                throw BadRequestException("unexpected EOF")
            }
            if (b == '\n'.code) {
                val text = out.toString(Charsets.UTF_8.name())
                return text.removeSuffix("\r")
            }
            out.write(b)
            if (out.size() > maxBytes) throw BadRequestException("line too long")
        }
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bytes, offset, length - offset)
            if (read < 0) throw IOException("unexpected EOF")
            offset += read
        }
        return bytes
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: throw BadRequestException("unexpected EOF in chunked body")
            val size = line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 }
                ?: throw BadRequestException("bad chunk size")
            if (size == 0L) {
                while (true) {
                    val trailer = readLine(input) ?: throw BadRequestException("unexpected EOF in trailers")
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (size > MAX_BODY - out.size()) throw BodyTooLargeException("request body is too large")
            out.write(readExactly(input, size.toInt()))
            val crlf = readLine(input) ?: throw BadRequestException("unexpected EOF after chunk")
            if (crlf.isNotEmpty()) throw BadRequestException("malformed chunk terminator")
        }
        return out.toByteArray()
    }

    private fun writeJson(output: OutputStream, status: Int, payload: JSONObject) {
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        val headers = StringBuilder()
            .append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            .append("Content-Type: application/json; charset=utf-8\r\n")
            .append("Content-Length: ").append(body.size).append("\r\n")
            .append("Cache-Control: no-store\r\n")
            .append("Access-Control-Allow-Origin: *\r\n")
            .append("Access-Control-Allow-Headers: authorization, content-type, x-api-key, x-session-id, x-conversation-id, conversation-id\r\n")
            .append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            .append("Connection: close\r\n\r\n")
        output.write(headers.toString().toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun writeEmpty(output: OutputStream, status: Int, headers: Map<String, String>) {
        val sb = StringBuilder()
            .append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Content-Length: 0\r\nConnection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeError(
        output: OutputStream,
        status: Int,
        message: String,
        type: String = "invalid_request_error",
        code: String? = null,
        param: Any? = null,
    ) {
        val error = JSONObject()
            .put("message", message)
            .put("type", type)
            .put("param", param ?: JSONObject.NULL)
            .put("code", code ?: JSONObject.NULL)
        runCatching { writeJson(output, status, JSONObject().put("error", error)) }
    }

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Headers" to "authorization, content-type, x-api-key, x-session-id, x-conversation-id, conversation-id",
        "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
        "Access-Control-Max-Age" to "600",
    )

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Status"
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private class BodyTooLargeException(message: String) : IOException(message)

    private class BadRequestException(message: String) : IOException(message)

    private inner class SseWriter(
        private val output: OutputStream,
        /** 非空时进入 WebSocket 模式：send() 直接把 JSON 文本发成 WS 帧，不写 SSE 头与心跳。 */
        private val wsSink: ((String, String?) -> Unit)? = null,
    ) {
        @Volatile
        var started = false
            private set

        @Synchronized
        fun keepAlive() {
            if (wsSink != null) return
            // 只有已提交 SSE 流（writer.started）才发注释心跳；首段前不提交 200 头，
            // 这样上游首 Token 前失败仍能切号并以正常 HTTP 4xx/5xx 返回错误给客户端。
            if (started) {
                runCatching { writeChunk(": ping\n\n".toByteArray(Charsets.UTF_8)) }
            }
        }

        @Synchronized
        fun start() {
            if (started) return
            started = true
            if (wsSink != null) return
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-cache, no-transform\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "X-Accel-Buffering: no\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            output.write(head.toByteArray(Charsets.UTF_8))
            output.flush()
        }

        @Synchronized
        fun send(data: String, event: String? = null) {
            start()
            val sink = wsSink
            if (sink != null) {
                sink(data, event)
                return
            }
            val payload = buildString {
                if (event != null) append("event: ").append(event).append('\n')
                append("data: ").append(data).append("\n\n")
            }
            writeChunk(payload.toByteArray(Charsets.UTF_8))
        }

        @Synchronized
        fun close() {
            if (wsSink != null) return
            if (!started) return
            runCatching {
                output.write("0\r\n\r\n".toByteArray(Charsets.UTF_8))
                output.flush()
            }
        }

        private fun writeChunk(bytes: ByteArray) {
            output.write("${bytes.size.toString(16)}\r\n".toByteArray(Charsets.UTF_8))
            output.write(bytes)
            output.write("\r\n".toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    private class ResponseCache {
        private data class Entry(val value: ChatResult, val expiresAt: Long)
        private val map = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
        }
        private var maxEntries = 64

        @Synchronized
        fun get(key: String): ChatResult? {
            val entry = map[key] ?: return null
            if (entry.expiresAt <= System.currentTimeMillis()) {
                map.remove(key)
                return null
            }
            return entry.value
        }

        @Synchronized
        fun put(key: String, value: ChatResult, ttlSeconds: Int, maxEntries: Int) {
            this.maxEntries = maxEntries.coerceIn(1, 512)
            map[key] = Entry(value, System.currentTimeMillis() + ttlSeconds * 1000L)
            while (map.size > this.maxEntries) {
                val first = map.keys.firstOrNull() ?: break
                map.remove(first)
            }
        }
    }

    companion object {
        private const val MAX_BODY = 16 * 1024 * 1024
        private const val MAX_HEADER_LINE = 16 * 1024
        private const val MAX_HEADERS = 128
    }
}

internal fun responsesIncompleteReason(finishReason: String): String? = when (finishReason) {
    "length" -> "max_output_tokens"
    "content_filter" -> "content_filter"
    else -> null
}
