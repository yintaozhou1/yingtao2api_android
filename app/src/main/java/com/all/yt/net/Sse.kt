package com.all.yt.net

import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatResult
import com.all.yt.data.ChatToolCall
import com.all.yt.data.TokenUsage
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection

class OpenAiSseAccumulator(
    private val onDelta: (ChatDelta) -> Unit = {},
) {
    /**
     * 累积文本上限（字符）。
     *
     * 上游持续输出时读超时不会触发，文本会一直增长；设硬上限避免单请求吃满内存。
     */
    private val maxTextChars = 8 * 1024 * 1024
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val toolBuilders = LinkedHashMap<Int, ToolBuilder>()
    private var finishReason: String? = null
    private var usage = TokenUsage()
    private var sawUsage = false
    private var sawDone = false
    val isTerminal: Boolean get() = sawDone || errorMessage != null
    private var firstDeltaAt = 0L
    var statusCode: Int = 0
        private set
    var retryAfterMs: Long? = null
        private set
    var sawAnyFrame = false
        private set
    var errorMessage: String? = null
        private set

    private data class ToolBuilder(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder(),
    )

    fun feed(rawData: String) {
        val data = rawData.trim()
        if (data.isEmpty() || isTerminal) return
        if (data == "[DONE]") {
            sawDone = true
            return
        }
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return
        sawAnyFrame = true
        val topCode = obj.opt("code")?.toString().orEmpty()
        val topMessage = obj.optString("message").ifBlank { obj.optString("msg") }
        // HTTP 200 下发的业务错误：{code:6004/402/401, message:...}（无 choices）。
        if (obj.optJSONArray("choices") == null && obj.optJSONObject("error") == null &&
            topCode.isNotBlank() && topCode != "0" && topCode != "200" && topMessage.isNotBlank()
        ) {
            statusCode = classifyUpstreamFailure(obj.opt("code"), topMessage, 502)
            errorMessage = topMessage
            return
        }
        obj.optJSONObject("error")?.let { err ->
            val code = err.opt("code") ?: obj.opt("code")
            val msg = err.optString("message").ifBlank { err.optString("msg") }.ifBlank { err.toString() }
            statusCode = classifyUpstreamFailure(code, msg, 502)
            errorMessage = msg
            return
        }
        obj.optJSONObject("usage")?.let { u ->
            sawUsage = true
            usage = parseUsage(u)
        }
        val choices = obj.optJSONArray("choices") ?: run {
            // 某些上游把 finish_reason 放在顶层（如 {code:0, finish_reason:"stop"}），有就收下。
            obj.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }?.let { finishReason = it }
            return
        }
        val choice = choices.optJSONObject(0) ?: return
        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
        if (delta != null) {
            val content = delta.optString("content", "").takeIf { it != "null" }.orEmpty()
            val reasoningContent = delta.optString("reasoning_content", "").ifBlank {
                delta.optString("reasoning", "")
            }.takeIf { it != "null" }.orEmpty()
            if (content.isNotEmpty()) {
                if (firstDeltaAt == 0L) firstDeltaAt = System.currentTimeMillis()
                appendBounded(text, content)
                onDelta(ChatDelta(content = content))
            }
            if (reasoningContent.isNotEmpty()) {
                if (firstDeltaAt == 0L) firstDeltaAt = System.currentTimeMillis()
                appendBounded(reasoning, reasoningContent)
                onDelta(ChatDelta(reasoning = reasoningContent))
            }
            delta.optJSONArray("tool_calls")?.let { calls ->
                for (i in 0 until calls.length()) {
                    val call = calls.optJSONObject(i) ?: continue
                    val index = call.optInt("index", i)
                    val builder = toolBuilders.getOrPut(index) { ToolBuilder() }
                    val id = call.optString("id", "")
                    if (id.isNotEmpty()) builder.id = id
                    val fn = call.optJSONObject("function")
                    val name = fn?.optString("name", "").orEmpty()
                    if (name.isNotEmpty()) builder.name = name
                    val args = fn?.optString("arguments", "").orEmpty()
                    if (args.isNotEmpty()) {
                        if (firstDeltaAt == 0L) firstDeltaAt = System.currentTimeMillis()
                        builder.arguments.append(args)
                    }
                    onDelta(
                        ChatDelta(
                            toolCallIndex = index,
                            toolCallId = id,
                            toolCallName = name,
                            toolArgumentsDelta = args,
                        ),
                    )
                }
            }
        }
        choice.optString("finish_reason", "").takeIf { it.isNotBlank() && it != "null" }?.let { finishReason = it }
    }

    private fun appendBounded(builder: StringBuilder, value: String) {
        if (builder.length >= maxTextChars) return
        val room = maxTextChars - builder.length
        builder.append(value, 0, minOf(value.length, room))
    }

    fun result(
        startedAt: Long,
        channel: String,
        model: String,
        accountId: String,
    ): ChatResult {
        val now = System.currentTimeMillis()
        val calls = toolBuilders.toSortedMap().map { (_, b) ->
            ChatToolCall(
                id = b.id.ifBlank { "call_${b.name.ifBlank { "tool" }}" },
                name = b.name,
                arguments = b.arguments.toString().ifBlank { "{}" },
            )
        }.filter { it.name.isNotBlank() }
        val effectiveFinish = finishReason ?: if (calls.isNotEmpty()) "tool_calls" else "stop"
        val effectiveUsage = if (sawUsage) usage else TokenUsage(cacheUnknown = true)
        val terminated = finishReason != null || sawDone
        val completed = errorMessage == null && sawAnyFrame && terminated
        val error = errorMessage ?: if (!completed) "上游 SSE 提前结束（未收到 finish_reason/[DONE]）" else ""
        val rawStatus = statusCode.takeIf { it in 400..599 } ?: 502
        return ChatResult(
            ok = completed,
            text = text.toString(),
            reasoning = reasoning.toString(),
            toolCalls = calls,
            finishReason = effectiveFinish,
            usage = effectiveUsage,
            error = error,
            statusCode = if (completed) 200 else rawStatus,
            retryAfterMs = retryAfterMs,
            ttftMs = if (firstDeltaAt > 0) firstDeltaAt - startedAt else 0L,
            durationMs = now - startedAt,
            channel = channel,
            model = model,
            accountId = accountId,
        )
    }

    companion object {
        /** 把上游业务错误码（可能藏在 HTTP 200 或 400 body 里）映射为可路由决策的状态码。 */
        fun classifyUpstreamFailure(code: Any?, message: String, httpStatus: Int): Int {
            val codeStr = code?.toString()?.trim().orEmpty()
            // 有些错误体把业务码放在 message 里（如 "access_rejected [4011]" 或 "code: 4011"），一并提取。
            val embeddedCode = Regex("\\b(4011|4017|3004|4008|4026|6004)\\b").find(message)?.value.orEmpty()
            val effectiveCode = codeStr.ifBlank { embeddedCode }
            val text = message.lowercase()
            if (httpStatus == 401 || codeStr == "401" || text.contains("invalid token") || text.contains("token expired") ||
                text.contains("unauthorized") || text.contains("登录态") || text.contains("令牌过期")
            ) return 401
            if (effectiveCode in setOf("4026", "4008", "402")) return 429
            if (httpStatus == 402) return 402
            if (httpStatus == 429 || effectiveCode in setOf("6004", "4011", "4017", "3004", "429") ||
                Regex("rate.?limit|too many requests|频率限制|请求过快|频繁|积分不足|余额不足|insufficient[_\\s]+(points|balance|credits|quota)", RegexOption.IGNORE_CASE).containsMatchIn(text)
            ) return 429
            if (codeStr in setOf("1005") && httpStatus >= 400) return 429
            if (httpStatus == 403 && !(text.contains("4011") || text.contains("access_rejected"))) {
                // 内容安全拦截（如 WB code 11140）不封禁账号，保持 403 原样但不切号；
                // 权限/套餐/额度不足则由冷却策略按业务文本处理。
                return 403
            }
            if (httpStatus in 400..599) return httpStatus
            return 502
        }

        private fun parseUsage(u: JSONObject): TokenUsage {
            fun nonNeg(source: JSONObject?, key: String): Int? {
                if (source == null || !source.has(key) || source.isNull(key)) return null
                return when (val value = source.opt(key)) {
                    null -> null
                    is Number -> value.toDouble().takeIf { it.isFinite() && it >= 0 }?.toLong()
                        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                    is String -> value.trim().toLongOrNull()?.takeIf { it >= 0 }
                        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                    else -> null
                }
            }
            val prompt = nonNeg(u, "prompt_tokens") ?: nonNeg(u, "input_tokens") ?: 0
            val completion = nonNeg(u, "completion_tokens") ?: nonNeg(u, "output_tokens") ?: 0
            val total = nonNeg(u, "total_tokens") ?: (prompt.toLong() + completion).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val promptDetails = u.optJSONObject("prompt_tokens_details")
            val inputDetails = u.optJSONObject("input_tokens_details")
            val completionDetails = u.optJSONObject("completion_tokens_details")
            val outputDetails = u.optJSONObject("output_tokens_details")
            val cached = nonNeg(promptDetails, "cached_tokens")
                ?: nonNeg(inputDetails, "cached_tokens")
                ?: nonNeg(u, "prompt_cache_hit_tokens")
                ?: nonNeg(u, "cache_read_input_tokens")
                ?: nonNeg(u, "cached_tokens")
                ?: 0
            val cacheWrite = nonNeg(promptDetails, "cache_write_tokens")
                ?: nonNeg(inputDetails, "cache_write_tokens")
                ?: nonNeg(u, "cache_creation_input_tokens")
                ?: nonNeg(u, "cache_write_tokens")
                ?: 0
            val reasoning = nonNeg(completionDetails, "reasoning_tokens")
                ?: nonNeg(outputDetails, "reasoning_tokens")
                ?: nonNeg(u, "reasoning_tokens")
                ?: 0
            val cacheNamed = nonNeg(promptDetails, "cached_tokens") != null ||
                nonNeg(inputDetails, "cached_tokens") != null ||
                nonNeg(u, "prompt_cache_hit_tokens") != null ||
                nonNeg(u, "cache_read_input_tokens") != null ||
                nonNeg(u, "cached_tokens") != null ||
                nonNeg(promptDetails, "cache_write_tokens") != null ||
                nonNeg(inputDetails, "cache_write_tokens") != null ||
                nonNeg(u, "cache_creation_input_tokens") != null ||
                nonNeg(u, "cache_write_tokens") != null
            return TokenUsage(
                promptTokens = prompt,
                completionTokens = completion,
                totalTokens = total,
                cachedTokens = cached,
                cacheWriteTokens = cacheWrite,
                reasoningTokens = reasoning,
                cacheUnknown = !cacheNamed,
            )
        }
    }
}

object SseReader {
    /**
     * 单次 SSE 流的帧数上限。
     *
     * 上游一直发数据时读超时不会触发，帧数与累积文本会无限增长；
     * 设一个硬上限让异常流能尽早失败，而不是把内存吃光。
     */
    private const val MAX_FRAMES = 100_000

    /** 单帧最大长度（字节），防止单个超长 data 帧占满内存。 */
    private const val MAX_FRAME_CHARS = 4 * 1024 * 1024

    /** Delivers SSE frames, joining data lines with a newline. Return false to stop reading. */
    fun read(connection: HttpURLConnection, onData: (String) -> Boolean) {
        read(connection.inputStream, onData)
    }

    fun read(input: java.io.InputStream, onData: (String) -> Boolean) {
        input.bufferedReader(Charsets.UTF_8).use { reader -> read(reader, onData) }
    }

    internal fun read(reader: java.io.BufferedReader, onData: (String) -> Boolean) {
        val dataLines = ArrayList<String>()
        var frameCount = 0
        fun dispatch(): Boolean {
            if (dataLines.isEmpty()) return true
            val data = dataLines.joinToString("\n")
            dataLines.clear()
            frameCount++
            if (frameCount > MAX_FRAMES) {
                throw IOException("SSE 帧数超过 $MAX_FRAMES 上限")
            }
            return onData(data)
        }
        while (true) {
            val line = reader.readLine() ?: break
            if (line.length > MAX_FRAME_CHARS) {
                throw IOException("SSE 单行长度超过 $MAX_FRAME_CHARS 上限")
            }
            when {
                line.isEmpty() -> if (!dispatch()) return
                line.startsWith("data:") -> dataLines.add(line.removePrefix("data:").removePrefix(" "))
                line == "data" -> dataLines.add("")
            }
        }
        dispatch()
    }
}
