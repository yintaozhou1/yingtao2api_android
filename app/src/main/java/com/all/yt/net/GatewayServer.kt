package com.all.yt.net

import com.all.yt.data.AppRepository
import com.all.yt.data.Channel
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ChatTool
import com.all.yt.data.ChatToolCall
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
            route(request, output)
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

    private fun route(request: HttpRequest, output: OutputStream) {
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
        when {
            request.method == "GET" && (path == "/v1/models" || path == "/models") -> handleModels(output)
            request.method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions") ->
                handleChat(request, output)
            request.method == "POST" && (path == "/v1/responses" || path == "/responses") ->
                handleResponses(request, output)
            else -> writeError(output, 404, "no route for ${request.method} ${path}", code = "not_found")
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

    private fun handleChat(request: HttpRequest, output: OutputStream) {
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
        val chatRequest = parseChatRequest(body, sessionKey)
        if (chatRequest.messages.isEmpty()) {
            val result = ChatResult(ok = false, error = "`messages` must be a non-empty array", statusCode = 400, channel = channel, model = model.modelId)
            recordFailure("/v1/chat/completions", modelKeyRequested, result, stream, startedAt)
            writeError(output, 400, result.error, code = "invalid_request")
            return
        }
        val cacheKey = if (!stream && repo.settings.value.responseCacheEnabled) {
            sha256Hex("chat|$sessionKey|${body}")
        } else null
        if (cacheKey != null) {
            val cached = cache.get(cacheKey)
            if (cached != null) {
                val result = cached.copy(durationMs = 0L, ttftMs = 0L)
                writeChatCompletion(output, modelKeyRequested, result)
                recordRequest("/v1/chat/completions", modelKeyRequested, result.copy(channel = channel), stream = false, cacheHit = true, startedAt = startedAt)
                return
            }
        }
        val endpoint = "/v1/chat/completions"
        if (!stream) {
            val result = executeChat(channel, model, chatRequest, endpoint, false, startedAt) {}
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
        val result = executeChat(channel, model, chatRequest, endpoint, true, startedAt) { delta ->
            if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                emitted = true
                writer.start()
                sendChatDelta(writer, id, created, modelKeyRequested, delta)
            }
        }
        if (!result.ok && !emitted) {
            writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            return
        }
        writer.start()
        if (!result.ok) {
            writer.send(JSONObject().put("error", JSONObject().put("message", result.error).put("type", "server_error").put("code", "upstream_error")).toString())
            writer.send("[DONE]")
            writer.close()
            return
        }
        sendChatFinish(writer, id, created, modelKeyRequested, result)
        writer.close()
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

    private fun handleResponses(request: HttpRequest, output: OutputStream) {
        val startedAt = System.currentTimeMillis()
        val body = parseJsonBody(request.body)
        if (body == null) {
            writeError(output, 400, "request body must be valid JSON")
            return
        }
        val modelKeyRequested = body.optString("model")
        if (!body.isNull("previous_response_id") && body.optString("previous_response_id").isNotBlank()) {
            writeError(output, 400, "previous_response_id is not supported", code = "unsupported_parameter")
            return
        }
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
        val chatRequest = parseResponsesRequest(body, sessionKey)
        if (chatRequest == null) {
            writeError(output, 400, "invalid responses input", code = "invalid_request")
            return
        }
        val responseId = "resp_${UUID.randomUUID().toString().replace("-", "")}"
        val createdAt = System.currentTimeMillis() / 1000L
        val endpoint = "/v1/responses"
        if (!stream) {
            val result = executeChat(channel, model, chatRequest, endpoint, false, startedAt) {}
            if (!result.ok) {
                writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            } else {
                writeJson(output, 200, buildResponseObject(responseId, modelKeyRequested, createdAt, result, body))
            }
            return
        }
        val writer = SseWriter(output)
        val responsesWriter = ResponsesStreamWriter(writer, responseId, modelKeyRequested, createdAt, body)
        var emitted = false
        val result = executeChat(channel, model, chatRequest, endpoint, true, startedAt) { delta ->
            if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                emitted = true
                responsesWriter.onDelta(delta)
            }
        }
        if (!result.ok && !emitted) {
            writeError(output, result.statusCode.coerceIn(400, 599), result.error.ifBlank { "upstream error" }, type = errorType(result.statusCode), code = errorCode(result.statusCode))
            return
        }
        if (!result.ok) {
            responsesWriter.fail(result.error.ifBlank { "upstream error" })
        } else {
            responsesWriter.complete(result)
        }
        writer.close()
    }

    private fun executeChat(
        channel: String,
        model: ModelInfo,
        request: ChatRequest,
        endpoint: String,
        stream: Boolean,
        startedAt: Long,
        onDelta: (ChatDelta) -> Unit,
    ): ChatResult {
        val candidates = repo.candidateAccounts(channel, request.sessionKey)
        if (candidates.isEmpty()) {
            val result = ChatResult(ok = false, error = "no logged-in account for ${Channel.fromId(channel)?.displayName ?: channel}", statusCode = 503, channel = channel, model = model.modelId)
            recordFailure(endpoint, model.key, result, stream, startedAt)
            return result
        }
        val maxAttempts = min(candidates.size, repo.settings.value.maxRetries.coerceAtLeast(1))
        val timeoutMs = (repo.settings.value.requestTimeoutSeconds * 1000).coerceAtLeast(5_000)
        var last: ChatResult? = null
        for (candidate in candidates.take(maxAttempts)) {
            val account = runBlocking { repo.ensureFreshToken(candidate) } ?: continue
            var attemptEmitted = false
            val attempt = try {
                runBlocking {
                    ChannelApi.chat(account, model, request, timeoutMs) { delta ->
                        if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                            attemptEmitted = true
                        }
                        onDelta(delta)
                    }
                }
            } catch (e: ApiException) {
                ChatResult(ok = false, error = e.message ?: "upstream HTTP ${e.statusCode}", statusCode = e.statusCode, channel = channel, model = model.modelId, accountId = account.id)
            } catch (e: Throwable) {
                ChatResult(ok = false, error = e.message ?: "transport error", statusCode = 502, channel = channel, model = model.modelId, accountId = account.id)
            }
            last = attempt
            if (attempt.ok) {
                repo.recordUsage(account.id)
                val finalResult = attempt.copy(accountId = account.id, durationMs = attempt.durationMs.takeIf { it > 0 } ?: (System.currentTimeMillis() - startedAt))
                recordRequest(endpoint, model.key, finalResult, stream, false, startedAt)
                return finalResult
            }
            // 已向客户端输出过内容后不换账号重放，终止当前流。
            if (attemptEmitted) {
                val failed = attempt.copy(accountId = account.id, durationMs = attempt.durationMs.takeIf { it > 0 } ?: (System.currentTimeMillis() - startedAt))
                recordRequest(endpoint, model.key, failed, stream, false, startedAt)
                return failed
            }
            if (attempt.statusCode == 400) {
                recordRequest(endpoint, model.key, attempt, stream, false, startedAt)
                return attempt
            }
            if (attempt.statusCode == 401 || attempt.statusCode == 403) {
                repo.markNeedsReloginIfToken(account.id, account.accessToken)
            }
        }
        val result = last ?: ChatResult(ok = false, error = "no available account", statusCode = 503, channel = channel, model = model.modelId)
        recordRequest(endpoint, model.key, result, stream, false, startedAt)
        return result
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
                if (repo.settings.value.whitelistOnly && !model.enabled) return null
                return channel to model
            }
        }
        val matches = repo.models.value.filter { it.modelId == clean || it.key == clean }
            .filter { !repo.settings.value.whitelistOnly || it.enabled }
        return if (matches.size == 1) matches.first().channel to matches.first() else null
    }

    private fun sessionKey(body: JSONObject, headers: Map<String, String>): String {
        val candidates = listOf(
            body.optString("user"),
            body.optString("conversation"),
            body.optString("session_id"),
            body.optString("prompt_cache_key"),
            headers["x-session-id"].orEmpty(),
            headers["x-conversation-id"].orEmpty(),
        )
        return candidates.firstOrNull { it.isNotBlank() } ?: "shared"
    }

    private fun parseChatRequest(body: JSONObject, sessionKey: String): ChatRequest {
        val messages = parseMessages(body.optJSONArray("messages"))
        val tools = parseTools(body.optJSONArray("tools"))
        val maxTokens = body.optInt("max_completion_tokens", 0).takeIf { it > 0 }
            ?: body.optInt("max_tokens", 0).takeIf { it > 0 }
        val temperature = body.optDouble("temperature", Double.NaN).takeIf { it.isFinite() }
        val stop = parseStop(body.opt("stop"))
        val effort = body.optString("reasoning_effort").ifBlank {
            body.optJSONObject("reasoning")?.optString("effort").orEmpty()
        }.ifBlank { null }
        val toolChoice = when (val raw = body.opt("tool_choice")) {
            null -> null
            is String -> raw
            is JSONObject -> if (raw.optString("type") == "function" || raw.has("function")) "required" else null
            else -> null
        }
        return ChatRequest(
            messages = messages,
            tools = tools,
            toolChoice = toolChoice,
            maxTokens = maxTokens,
            temperature = temperature,
            topP = body.optDouble("top_p", Double.NaN).takeIf { it.isFinite() },
            stop = stop,
            reasoningEffort = effort,
            sessionKey = sessionKey,
            promptCacheKey = body.optString("prompt_cache_key").ifBlank { sessionKey },
        )
    }

    private fun parseResponsesRequest(body: JSONObject, sessionKey: String): ChatRequest? {
        val messages = mutableListOf<ChatMessage>()
        val instructions = body.optString("instructions")
        if (instructions.isNotBlank()) messages.add(ChatMessage(role = "system", content = instructions))
        val input = body.opt("input")
        when {
            input is String -> messages.add(ChatMessage(role = "user", content = input))
            input is JSONArray -> {
                for (i in 0 until input.length()) {
                    val item = input.optJSONObject(i) ?: continue
                    convertResponseItem(item, messages)
                }
            }
            else -> {
                val fallback = body.optJSONArray("messages")
                if (fallback != null) messages.addAll(parseMessages(fallback))
            }
        }
        if (messages.isEmpty()) return null
        val tools = parseTools(body.optJSONArray("tools"))
        val maxTokens = body.optInt("max_output_tokens", 0).takeIf { it > 0 }
            ?: body.optInt("max_tokens", 0).takeIf { it > 0 }
        val temperature = body.optDouble("temperature", Double.NaN).takeIf { it.isFinite() }
        val effort = body.optJSONObject("reasoning")?.optString("effort")?.takeIf { it.isNotBlank() }
        val toolChoice = when (val raw = body.opt("tool_choice")) {
            null -> null
            is String -> raw
            is JSONObject -> if (raw.optString("type") == "function" || raw.has("function")) "required" else null
            else -> null
        }
        return ChatRequest(
            messages = messages,
            tools = tools,
            toolChoice = toolChoice,
            maxTokens = maxTokens,
            temperature = temperature,
            reasoningEffort = effort,
            sessionKey = sessionKey,
            promptCacheKey = sessionKey,
        )
    }

    private fun convertResponseItem(item: JSONObject, out: MutableList<ChatMessage>) {
        val type = item.optString("type")
        when (type) {
            "function_call" -> {
                val callId = item.optString("call_id").ifBlank { item.optString("id") }
                val name = item.optString("name")
                val args = item.optString("arguments").ifBlank { "{}" }
                out.add(ChatMessage(role = "assistant", content = "", toolCalls = listOf(ChatToolCall(callId, name, args))))
            }
            "function_call_output" -> {
                val callId = item.optString("call_id")
                val output = when (val raw = item.opt("output")) {
                    is String -> raw
                    is JSONArray -> collectTextParts(raw)
                    is JSONObject -> raw.toString()
                    null -> ""
                    else -> raw.toString()
                }
                out.add(ChatMessage(role = "tool", content = output, toolCallId = callId))
            }
            "reasoning" -> {
                // Historical reasoning is not sent back to chat upstreams.
            }
            "message", "" -> {
                val role = when (item.optString("role")) {
                    "developer" -> "system"
                    "assistant" -> "assistant"
                    "system" -> "system"
                    else -> "user"
                }
                val content = item.opt("content")
                when (content) {
                    is String -> out.add(ChatMessage(role = role, content = content))
                    is JSONArray -> {
                        val msg = convertContentParts(role, content)
                        if (msg != null) out.add(msg)
                    }
                }
            }
            else -> {
                // Unknown item types are ignored for compatibility.
            }
        }
    }

    private fun parseMessages(arr: JSONArray?): List<ChatMessage> {
        if (arr == null) return emptyList()
        val result = mutableListOf<ChatMessage>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val role = when (obj.optString("role")) {
                "developer" -> "system"
                "assistant" -> "assistant"
                "system" -> "system"
                "tool" -> "tool"
                else -> "user"
            }
            val contentRaw = obj.opt("content")
            var msg: ChatMessage = when (contentRaw) {
                is String -> ChatMessage(role = role, content = contentRaw)
                is JSONArray -> convertContentParts(role, contentRaw) ?: continue
                null -> ChatMessage(role = role, content = "")
                else -> ChatMessage(role = role, content = contentRaw.toString())
            }
            if (role == "assistant") {
                val calls = obj.optJSONArray("tool_calls")
                if (calls != null) {
                    val list = mutableListOf<ChatToolCall>()
                    for (j in 0 until calls.length()) {
                        val call = calls.optJSONObject(j) ?: continue
                        val fn = call.optJSONObject("function")
                        val name = fn?.optString("name").orEmpty()
                        val args = when (val a = fn?.opt("arguments")) {
                            is String -> a
                            is JSONObject -> a.toString()
                            else -> "{}"
                        }
                        if (name.isNotBlank()) list.add(ChatToolCall(call.optString("id"), name, args))
                    }
                    msg = msg.copy(toolCalls = list)
                }
                val reasoning = obj.optString("reasoning_content")
                if (reasoning.isNotBlank()) msg = msg.copy(reasoningContent = reasoning)
            }
            if (role == "tool") {
                val text = msg.content.ifBlank {
                    msg.rawContentJson?.let { raw -> runCatching { collectTextParts(JSONArray(raw)) }.getOrDefault("") }.orEmpty()
                }
                msg = msg.copy(content = text, rawContentJson = null, toolCallId = obj.optString("tool_call_id"), name = obj.optString("name"))
            }
            result.add(msg)
        }
        return result
    }

    private fun convertContentParts(role: String, parts: JSONArray): ChatMessage? {
        val text = StringBuilder()
        val rawParts = JSONArray()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i)
            if (part == null) {
                val s = parts.optString(i)
                if (s.isNotBlank()) text.append(s)
                continue
            }
            val type = part.optString("type")
            when (type) {
                "text", "input_text", "output_text" -> {
                    val t = part.optString("text")
                    if (t.isNotEmpty()) text.append(t)
                }
                "refusal" -> text.append(part.optString("refusal"))
                "image_url" -> rawParts.put(part)
                "input_image" -> {
                    val url = when (val u = part.opt("image_url")) {
                        null -> ""
                        is String -> u
                        is JSONObject -> u.optString("url")
                        else -> ""
                    }
                    if (url.isNotBlank()) rawParts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)))
                }
                else -> {
                    val t = part.optString("text")
                    if (t.isNotEmpty()) text.append(t)
                }
            }
        }
        if (rawParts.length() == 0) return ChatMessage(role = role, content = text.toString())
        val content = JSONArray()
        if (text.isNotEmpty()) content.put(JSONObject().put("type", "text").put("text", text.toString()))
        for (i in 0 until rawParts.length()) content.put(rawParts.opt(i))
        return ChatMessage(role = role, content = text.toString(), rawContentJson = content.toString())
    }

    private fun collectTextParts(arr: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i)
            if (item != null) sb.append(item.optString("text").ifBlank { item.optString("output_text") })
            else sb.append(arr.optString(i))
        }
        return sb.toString()
    }

    private fun parseTools(arr: JSONArray?): List<ChatTool> {
        if (arr == null) return emptyList()
        val result = mutableListOf<ChatTool>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("type")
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
        )
        repo.addLog(log)
        repo.recordStats(result.ok, usage, duration, ttft)
    }

    private fun recordFailure(endpoint: String, model: String, result: ChatResult, stream: Boolean, startedAt: Long) {
        recordRequest(endpoint, model, result, stream, false, startedAt)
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
            .append("Access-Control-Allow-Headers: authorization, content-type, x-api-key\r\n")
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
        "Access-Control-Allow-Headers" to "authorization, content-type, x-api-key",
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

    private inner class SseWriter(private val output: OutputStream) {
        var started = false
            private set

        fun start() {
            if (started) return
            started = true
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

        fun send(data: String, event: String? = null) {
            start()
            val payload = buildString {
                if (event != null) append("event: ").append(event).append('\n')
                append("data: ").append(data).append("\n\n")
            }
            writeChunk(payload.toByteArray(Charsets.UTF_8))
        }

        fun close() {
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
