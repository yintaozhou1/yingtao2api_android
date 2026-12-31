package com.all.yt.net

import android.content.Context
import android.util.Base64
import com.all.yt.data.Account
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ChatToolCall
import com.all.yt.data.ModelInfo
import com.all.yt.data.TokenUsage
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.ceil

/**
 * TRAE CN 官方 3.4.44 客户端对话通道：`POST /api/agent/v5/generate`。
 *
 * 背景：2026-12-23 起 `llm_utils_chat` 被端点级拒绝（HTTP 403 `{"code":4011,"message":"access_rejected [U002]"}`），
 * 12-26 起 `create_agent_task` 同样被拒；官方客户端主对话已切到 v5（AES-256-GCM 封装的 masticate 请求体）。
 *
 * 线协议、请求模板与 ToolSearch/DeferExecuteTool 续轮协议移植自 MIT 许可的
 * `@magpie-community/opencode-trae-auth`（v5bridge / v5template.json，Copyright (c) 2026 magpie-community contributors）
 * 与 `dingminhua/dsh-connect-trae` 的 TypeScript 适配（README 第三方声明中已注明）。
 */
object TraeV5 {
    private const val V5_PATH = "/api/agent/v5/generate"
    private const val BASE_KEY_HEX = "6195f24ca4d430f8a4833de7db8dac37d148a084e7464a351ffa68585c16b955"
    private const val CLIENT_VERSION = "3.4.44"
    private const val CLIENT_CODE = "20261222"
    private const val V5_INPUT_TOKEN_BUDGET = 180_000
    private const val MAX_DISCOVERY_ROUNDS = 10
    private val DISCOVERY_TOOLS = setOf("ToolSearch", "DeferExecuteTool")
    private val MODEL_ALIAS = mapOf("Doubao_1_6" to "Doubao-Seed-Code", "doubao-for-auto" to "Doubao-Seed-Code")

    @Volatile
    private var templateText: String? = null

    fun init(context: Context) {
        if (templateText == null) {
            runCatching {
                templateText = context.applicationContext.assets.open("trae_v5_template.json")
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }
    }

    data class Sealed(val body: String, val pin: String, val requestedAt: String)

    fun seal(plaintext: String): Sealed {
        val random = SecureRandom()
        val salt = ByteArray(8).also { random.nextBytes(it) }
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val requestedAt = (System.currentTimeMillis() / 1000L).toString()
        val key = hexToBytes(BASE_KEY_HEX)
        for (i in 0 until 8) key[i] = (key[i].toInt() xor salt[i].toInt()).toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(requestedAt.toByteArray(Charsets.US_ASCII))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val out = ByteArray(nonce.size + ciphertext.size)
        System.arraycopy(nonce, 0, out, 0, nonce.size)
        System.arraycopy(ciphertext, 0, out, nonce.size, ciphertext.size)
        return Sealed(Base64.encodeToString(out, Base64.NO_WRAP), hex(salt), requestedAt)
    }

    private fun buildHeaders(account: Account, sealed: Sealed): Map<String, String> {
        val trace = hex(randomBytes(16))
        val span = hex(randomBytes(8))
        val deviceId = TraeApi.wireDeviceId(account)
        val machineId = account.machineId.ifBlank { com.all.yt.data.sha256Hex("trae-machine:${account.userId}") }
        return linkedMapOf(
            "Content-Type" to "application/json",
            "Accept" to "*/*",
            "User-Agent" to "TraeClient/TTNet",
            "Authorization" to "Cloud-IDE-JWT ${account.accessToken}",
            "x-ide-token" to account.accessToken,
            "x-cloudide-token" to account.accessToken,
            "x-plugin-channel" to "icube-ai",
            "x-app-id" to TraeApi.APP_ID,
            "app-version" to CLIENT_VERSION,
            "package-type" to "stable_cn",
            "x-app-version" to CLIENT_VERSION,
            "x-app-version-code" to CLIENT_CODE,
            "x-ide-version" to CLIENT_VERSION,
            "x-ide-version-code" to CLIENT_CODE,
            "x-ide-version-type" to "stable",
            "x-device-id" to deviceId,
            "x-machine-id" to machineId,
            "x-device-type" to "macos",
            "x-device-brand" to "Apple",
            "x-os-version" to "macOS 15.7.4",
            "x-uid" to account.userId,
            "x-user-region" to "CN",
            "x-harness" to "1",
            "x-bridge-transport" to "aha",
            "x-agent-host-type" to "0",
            "x-lgw-req-sdk-type" to "3",
            "x-trae-exec-review-capability" to "exec_review_v1",
            "x-custom-trace-id" to trace,
            "traceparent" to "00-$trace-$span-01",
            "x-flow-traceparent" to "04-$trace-$span-01",
            "x-request-id" to "req_${UUID.randomUUID()}",
            "x-trae-request-id" to "req_${hex(randomBytes(12))}",
            "x-lscbd-aid" to "787976",
            "x-ss-dp" to "787976",
            "x-lscbd-platform" to "windows",
            "x-ahanet-timeout" to "86400",
            "referer" to "${TraeApi.AGENT_HOST}$V5_PATH",
            "x-request-pin" to sealed.pin,
            "x-requested-at" to sealed.requestedAt,
            "x-requested-at-ms" to System.currentTimeMillis().toString(),
            "request-traffic-type" to "prod",
        )
    }

    // ---- 请求体 ----

    private fun baseModelId(model: ModelInfo): String {
        // 合成的 -max 变体 configName 指向基础模型；普通模型 configName == modelId。
        val source = model.configName.ifBlank { model.modelId }
        val raw = source.substringAfterLast('/').trim()
        val noSuffix = if (raw.contains("__")) raw.substringBefore("__") else raw
        return MODEL_ALIAS[noSuffix] ?: noSuffix.ifBlank { "glm-5.2" }
    }

    private fun buildBody(account: Account, model: ModelInfo, request: ChatRequest, scale: Double): JSONObject {
        val tpl = JSONObject(templateText ?: error("TRAE v5 模板未加载"))
        val t = JSONObject(tpl.toString())
        val cfg = baseModelId(model)

        val umid = hex(randomBytes(12))
        val turn = t.getJSONObject("turn")
        turn.put("user_message_id", umid)
        // conversation_id 按账号 + 会话种子稳定派生（32 位无连字符十六进制），
        // 同一对话跨轮复用同一上游会话；不同账号用各自的会话空间，避免串会话。
        val seed = (request.promptCacheKey ?: request.sessionKey).trim()
        val conversationId = if (seed.isNotEmpty()) {
            com.all.yt.data.sha256Hex("trae-v5-conv:${account.id}:$seed").take(32)
        } else {
            UUID.randomUUID().toString().replace("-", "")
        }
        turn.put("conversation_id", conversationId)
        turn.put("agent_run_id", "arun_" + hex(randomBytes(10)))

        val runContext = t.getJSONObject("run_context")
        val agent = runContext.getJSONObject("agent")
        val agentFunction = model.function.ifBlank { "solo_agent" }
        agent.put("model_name", cfg)
        agent.put("config_name", cfg)
        agent.put("function", agentFunction)
        agent.put("agent_type", agentFunction)
        agent.put("agent_id", agentFunction)
        agent.put("agent_name", if (agentFunction == "solo_agent") "Agent" else agentFunction)
        agent.put("mode_type", if (model.maxMode) 1 else 0)

        t.getJSONObject("options").put("reasoning_effort_level", effortLevel(request.reasoningEffort ?: model.defaultEffort))

        // 工具声明
        val cap = runContext.getJSONObject("capabilities")
        val tools = if (request.toolChoice == "none") emptyList() else request.tools
        if (tools.isNotEmpty()) {
            val names = JSONArray()
            val mcpToolArr = JSONArray()
            val arr = JSONArray()
            tools.forEach { tool ->
                names.put(tool.name)
                val schema = normalizeSchema(tool.parametersJson)
                arr.put(
                    JSONObject()
                        .put("name", tool.name)
                        .put("label", JSONObject.NULL)
                        .put("full_label", tool.name)
                        .put("description", tool.description)
                        .put("input_schema", schema),
                )
            }
            cap.put("available_tool_list", JSONArray(listOf("ToolSearch", "DeferExecuteTool")))
            cap.put("mcp_tool_names", JSONObject().put("client", names))
            mcpToolArr.put(
                JSONObject()
                    .put("server_name", "client")
                    .put("server_label", JSONObject.NULL)
                    .put("description", JSONObject.NULL)
                    .put("defer_loading_server_name", "client")
                    .put("tools", arr),
            )
            cap.put("mcp_tools", mcpToolArr)
        } else {
            cap.put("available_tool_list", JSONArray())
            cap.put("mcp_tool_names", JSONObject())
            cap.put("mcp_tools", JSONArray())
        }

        // 扁平化消息为单条 user_message 文本
        val budget = maxOf(4000, ((V5_INPUT_TOKEN_BUDGET - minOf(8000, tools.size * 40)) * scale).toInt())
        val prompt = buildPrompt(request, budget)

        val um = t.getJSONObject("input").getJSONObject("user_message")
        val msgs = JSONArray().put(JSONObject().put("type", "text").put("text_content", prompt))
        um.put("messages", msgs)
        um.put("skill_list_changed", false)

        // render_context.variables 同步
        val rc = runContext.getJSONObject("base_render_context").getJSONObject("render_context")
        val variables = runCatching { JSONObject(rc.optString("variables")) }.getOrElse { JSONObject() }
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
        val stampFmt = SimpleDateFormat("yyyyMMdd HH:mm:ss, EEEE", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
        val now = Date()
        variables.put("input", prompt)
        variables.put("raw_input", prompt)
        variables.put("conversation_name", "New chat")
        variables.put("date", dateFmt.format(now))
        variables.put("current_time", stampFmt.format(now))
        variables.put("unique_user_id", TraeApi.wireDeviceId(account))
        variables.put(
            "external_memory_context",
            JSONObject()
                .put("schemaVersion", 1).put("requestId", umid).put("settingsRevision", 0)
                .put("enabled", false).put("status", "disabled").put("text", "").toString(),
        )
        for (key in listOf(
            "workspace_folder", "workspace_folders", "workspace_path", "workspace_id",
            "project_name", "project_id_for_chat_memory", "project_chat_memory_folder",
            "chat_memory_folder", "user_data_dir", "upload_dir",
        )) variables.put(key, "")
        rc.put("variables", variables.toString())

        t.put("history_id_list", JSONArray())
        return t
    }

    private fun effortLevel(effort: String?): String = when (effort?.trim()?.lowercase()) {
        "max", "xhigh", "extra_high" -> "extra_high"
        "low", "light", "minimal" -> "light"
        else -> "high"
    }

    private fun normalizeSchema(raw: String): String {
        val obj = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
        if (!obj.optString("type").equals("object", true)) {
            val props = obj.optJSONObject("properties")
            val required = obj.optJSONArray("required")
            val out = JSONObject().put("type", "object")
            out.put("properties", props ?: JSONObject())
            if (required != null) out.put("required", required)
            return out.toString()
        }
        if (!obj.has("properties")) obj.put("properties", JSONObject())
        return obj.toString()
    }

    private fun buildPrompt(request: ChatRequest, budget: Int): String {
        val system = mutableListOf<String>()
        val blocks = mutableListOf<String>()
        val toolNames = HashMap<String, String>()
        for (m in request.messages) for (c in m.toolCalls) if (c.id.isNotBlank() && c.name.isNotBlank()) toolNames[c.id] = c.name
        for (m in request.messages) {
            val role = m.role.lowercase()
            val text = contentText(m)
            if (role == "system" || role == "developer") {
                if (text.isNotBlank()) system.add(text.trim())
                continue
            }
            when (role) {
                "user" -> blocks.add("User: $text")
                "assistant" -> {
                    val sb = StringBuilder(if (text.isBlank()) "Assistant:" else "Assistant: ${text.trim()}")
                    for (c in m.toolCalls) {
                        sb.append("\n[Assistant called tool ${c.name} (call_id=${c.id}) with arguments: ${c.arguments}]")
                    }
                    blocks.add(sb.toString())
                }
                "tool", "function" -> {
                    val id = m.toolCallId
                    val name = m.name.ifBlank { toolNames[id].orEmpty() }
                    val label = if (name.isNotBlank()) "call_id=$id, name=$name" else "call_id=$id"
                    blocks.add("Tool result ($label):\n$text")
                }
                else -> blocks.add("$role: $text")
            }
        }
        val systemText = system.joinToString("\n\n")
        fun assemble(kept: List<String>, omitted: Boolean): String {
            val parts = ArrayList<String>()
            if (systemText.isNotBlank()) parts.add(systemText)
            if (omitted) parts.add("[Earlier messages were omitted.]")
            parts.addAll(kept)
            return parts.joinToString("\n\n")
        }
        val full = assemble(blocks, false)
        if (estimateTokens(full) <= budget) return full
        val kept = ArrayDeque<String>()
        var used = estimateTokens(systemText) + 20
        for (i in blocks.indices.reversed()) {
            val cost = estimateTokens(blocks[i]) + 2
            if (used + cost > budget && kept.isNotEmpty()) break
            kept.addFirst(blocks[i])
            used += cost
        }
        return assemble(kept, kept.size < blocks.size)
    }

    private fun contentText(m: ChatMessage): String {
        if (m.rawContentJson != null) {
            val parts = ArrayList<String>()
            val arr = runCatching { JSONArray(m.rawContentJson) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    when (item.optString("type")) {
                        "text", "input_text", "output_text" -> item.optString("text").takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                        "image_url", "image" -> parts.add("[图片]")
                    }
                }
            }
            if (parts.isNotEmpty()) return parts.joinToString("\n")
        }
        return m.content
    }

    private fun charCost(code: Int): Double =
        if ((code in 0x2e80..0x9fff) || (code in 0xf900..0xfaff) || (code in 0xfe30..0xfe4f) || (code in 0xff00..0xffef)) 0.6 else 0.2

    private fun estimateTokens(text: String): Int {
        var n = 0.0
        for (ch in text) n += charCost(ch.code)
        return ceil(n).toInt()
    }

    // ---- SSE 读取与响应解析 ----

    private class Slot(val id: String) {
        var name: String = ""
        val pieces = ArrayList<String>()
    }

    private class ParsedCall(val id: String, val name: String, val args: JSONObject)

    private class ParsedTool(val name: String, val description: String, val schema: String)

    private fun declaredTools(request: ChatRequest): LinkedHashMap<String, ParsedTool> {
        val out = LinkedHashMap<String, ParsedTool>()
        if (request.toolChoice == "none") return out
        for (tool in request.tools) {
            if (tool.name.isBlank() || out.containsKey(tool.name)) continue
            out[tool.name] = ParsedTool(tool.name, tool.description, normalizeSchema(tool.parametersJson))
        }
        return out
    }

    private fun resolveDeclared(tools: Map<String, ParsedTool>, raw: String, loose: Boolean = false): ParsedTool? {
        val key = raw.trim()
        if (key.isEmpty()) return null
        tools[key]?.let { return it }
        tools.values.firstOrNull { it.name.equals(key, true) }?.let { return it }
        if (loose) {
            val n = key.lowercase().replace(Regex("[^a-z0-9]"), "")
            if (n.length >= 2) {
                val near = tools.values.filter {
                    val xn = it.name.lowercase().replace(Regex("[^a-z0-9]"), "")
                    xn.contains(n) || n.contains(xn)
                }
                if (near.size == 1) return near[0]
            }
        }
        return null
    }

    /** 把 v5 流式响应的一个 round 读完；返回 (ctxId, historyIds, finishReason, slots, usage, streamError)。 */
    private class RoundResult {
        var contextId: String = ""
        val historyIds = ArrayList<String>()
        var finishReason: String = ""
        val slots = LinkedHashMap<String, Slot>()
        var usage: TokenUsage? = null
        var errorCode: String = ""
        var errorMessage: String = ""
        var finished: Boolean = false
    }

    private fun readRound(
        connection: java.net.HttpURLConnection,
        onDelta: (ChatDelta) -> Unit,
        text: StringBuilder,
        reasoning: StringBuilder,
        state: RoundState,
        idleTimeoutMs: Int,
    ): RoundResult {
        val result = RoundResult()
        var eventName = ""
        val dataLines = ArrayList<String>()
        fun handleFrame() {
            if (dataLines.isEmpty()) {
                eventName = ""
                return
            }
            val raw = dataLines.joinToString("\n")
            dataLines.clear()
            val d = runCatching { JSONObject(raw) }.getOrNull()
            val ev = eventName.ifBlank { d?.optString("event")?.ifBlank { d.optString("type") }.orEmpty() }
            eventName = ""
            if (d == null) return
            when (ev) {
                "error" -> {
                    result.errorCode = d.opt("code")?.toString().orEmpty()
                    result.errorMessage = d.optString("message").ifBlank { d.optString("msg").ifBlank { "Trae v5 returned an error" } }
                    result.finished = true
                }
                "context_config" -> if (result.contextId.isEmpty()) result.contextId = d.optString("context_id")
                "history" -> d.optJSONObject("history")?.optString("history_id")?.takeIf { it.isNotBlank() }?.let {
                    if (!result.historyIds.contains(it)) result.historyIds.add(it)
                }
                "reasoning_delta" -> {
                    val delta = d.optString("delta")
                    if (delta.isNotEmpty()) {
                        if (state.firstDeltaAt == 0L) state.firstDeltaAt = System.currentTimeMillis()
                        reasoning.append(delta)
                        onDelta(ChatDelta(reasoning = delta))
                    }
                }
                "output_text_delta" -> {
                    val delta = d.optString("delta")
                    if (delta.isNotEmpty()) {
                        if (state.firstDeltaAt == 0L) state.firstDeltaAt = System.currentTimeMillis()
                        text.append(delta)
                        onDelta(ChatDelta(content = delta))
                    }
                }
                "tool_call_delta" -> {
                    val id = d.optString("tool_call_id").ifBlank { d.optString("id") }
                    val slot = result.slots.getOrPut(id) { Slot(id) }
                    val name = d.optString("tool_name")
                    if (name.isNotEmpty()) slot.name = name
                    val piece = d.opt("arguments_delta")
                    if (piece is String) slot.pieces.add(piece)
                }
                "token_usage" -> {
                    val parsed = TraeUsage.parse(d)
                    if (parsed != null) {
                        val prev = result.usage
                        result.usage = if (prev == null) parsed else {
                            val prompt = maxOf(prev.promptTokens, parsed.promptTokens)
                            val completion = prev.completionTokens + parsed.completionTokens
                            val cached = maxOf(prev.cachedTokens, parsed.cachedTokens)
                            val cacheWrite = maxOf(prev.cacheWriteTokens, parsed.cacheWriteTokens)
                            prev.copy(
                                promptTokens = prompt,
                                completionTokens = completion,
                                totalTokens = prompt + completion,
                                cachedTokens = cached,
                                cacheWriteTokens = cacheWrite,
                                reasoningTokens = prev.reasoningTokens + parsed.reasoningTokens,
                                cacheUnknown = cached == 0 && cacheWrite == 0,
                            )
                        }
                    }
                }
                "request_completion" -> {
                    val status = d.optString("status", "completed")
                    val fr = d.optString("finish_reason").ifBlank { d.optString("stop_reason") }
                    result.finishReason = fr.ifBlank { if (status == "completed") "stop" else "" }
                    // 收到终止帧即停止读取：旧实现继续等上游 EOF，网关挂起收尾时会出现「说不全/卡住不结束」。
                    result.finished = true
                }
            }
        }
        val watchdog = Http.IdleWatchdog(idleTimeoutMs.toLong().coerceAtLeast(10_000L)) {
            runCatching { connection.disconnect() }
        }
        try {
            watchdog.start()
            Http.readLines(watchdog.wrap(connection.inputStream)) { line ->
                val clean = line.trimEnd('\r')
                if (clean.isEmpty()) {
                    handleFrame()
                } else if (!clean.startsWith(":")) {
                    when {
                        clean.startsWith("event:") -> eventName = clean.removePrefix("event:").trim()
                        clean.startsWith("data:") -> dataLines.add(clean.removePrefix("data:").let { if (it.startsWith(" ")) it.substring(1) else it })
                    }
                }
                !result.finished
            }
            handleFrame()
            if (watchdog.timedOut && !result.finished) {
                throw java.net.SocketTimeoutException("TRAE v5 SSE 空闲超过 ${idleTimeoutMs / 1000}s 未产出新数据")
            }
        } finally {
            watchdog.cancel()
            runCatching { connection.disconnect() }
        }
        return result
    }

    private class RoundState(var firstDeltaAt: Long = 0L)

    private fun mergeInto(dst: JSONObject, src: JSONObject): JSONObject {
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = src.opt(k)
            val cur = dst.opt(k)
            when {
                v is String -> {
                    val old = cur as? String
                    dst.put(k, if (!old.isNullOrEmpty()) (if (v.startsWith(old)) v else old + v) else v)
                }
                v is JSONObject -> {
                    val base = cur as? JSONObject ?: JSONObject()
                    dst.put(k, mergeInto(base, v))
                }
                else -> dst.put(k, v)
            }
        }
        return dst
    }

    private fun isSingleJsonObject(s: String): Boolean {
        val t = s.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) return false
        var depth = 0
        var inStr = false
        var esc = false
        for ((idx, ch) in t.withIndex()) {
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
            } else {
                when (ch) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0 && idx != t.length - 1) return false
                    }
                }
            }
        }
        return depth == 0 && !inStr
    }

    private fun mergeToolArgs(pieces: List<String>): JSONObject {
        val joined = pieces.joinToString("")
        // Android 的 org.json JSONObject(String) 不校验尾部：连续多个完整对象时必须判为多对象、走深合并。
        val whole = if (isSingleJsonObject(joined)) runCatching { JSONObject(joined) }.getOrNull() else null
        if (whole != null) return whole
        val out = JSONObject()
        for (p in pieces) {
            val o = runCatching { JSONObject(p) }.getOrNull() ?: continue
            mergeInto(out, o)
        }
        if (out.length() > 0) return out
        val start = joined.indexOf('{')
        val end = joined.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching { JSONObject(joined.substring(start, end + 1)) }.getOrNull()?.let { return it }
        }
        // 字符流被任意切分时：逐步尝试前缀解析，取最长可解析的合并结果。
        val sb = StringBuilder()
        for (ch in joined) {
            sb.append(ch)
            if (ch == '}' || ch == ',' || ch == '"') {
                runCatching { JSONObject(sb.toString()) }.getOrNull()?.let { mergeInto(out, it) }
            }
        }
        return out
    }

    private fun toolSearchResultText(names: List<String>, tools: Map<String, ParsedTool>): String {
        val items = ArrayList<String>()
        val seen = HashSet<String>()
        for (rawName in names) {
            val fn = resolveDeclared(tools, rawName, loose = true) ?: continue
            if (!seen.add(fn.name)) continue
            items.add("## ${fn.name}\n${fn.description}\n\nParameters:\n```json\n${fn.schema}\n```")
        }
        if (items.isEmpty()) {
            for (fn in tools.values.take(40)) {
                items.add("## ${fn.name}\n${fn.description}\n\nParameters:\n```json\n${fn.schema}\n```")
            }
        }
        if (items.isEmpty()) return "No tools are available to this client."
        return "Found ${items.size} tool(s). Use DeferExecuteTool to invoke them.\n\n" + items.joinToString("\n\n")
    }

    suspend fun chat(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult? {
        if (templateText == null) return null
        val started = System.currentTimeMillis()
        val tools = declaredTools(request)
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val state = RoundState()
        var usage = TokenUsage()
        var finishReason = "stop"
        var contextId = ""
        val historyIds = ArrayList<String>()
        var streamError = ""
        var lastStreamStatus = 502
        var scale = 1.0
        var budgetRetried = false

        var round = 0
        var lastBody: JSONObject? = null
        var turnId = ""
        while (round < MAX_DISCOVERY_ROUNDS) {
            val body: JSONObject = if (round == 0 && lastBody == null) {
                buildBody(account, model, request, scale)
            } else {
                JSONObject(lastBody!!.toString())
            }
            if (round == 0) {
                lastBody = body
                turnId = body.optJSONObject("turn")?.optString("user_message_id").orEmpty()
            }
            val sealed = seal(body.toString())
            // 连接创建与读取收在同一个 try/finally 里：协程在两者之间被取消时连接也会被断开。
            val result = try {
                Http.withSse(
                    "${TraeApi.AGENT_HOST}$V5_PATH",
                    buildHeaders(account, sealed),
                    sealed.body,
                    15_000,
                    timeoutMs,
                ) { connection ->
                    readRound(connection, onDelta, text, reasoning, state, idleTimeoutMs)
                }
            } catch (e: ApiException) {
                val errBody = e.responseBody
                if (e.statusCode == 404 || errBody.contains("5900000")) {
                    // 仅首个请求可回退旧通道；续轮已经输出过内容，不能回退重放。
                    if (round == 0) return null
                    return ChatResult(
                        ok = false,
                        text = text.toString(),
                        reasoning = reasoning.toString(),
                        error = "TRAE v5 续轮 HTTP ${e.statusCode}：${errBody.take(300)}".trim(),
                        statusCode = e.statusCode,
                        channel = account.channel,
                        model = model.modelId,
                        accountId = account.id,
                        durationMs = System.currentTimeMillis() - started,
                    )
                }
                if (errBody.contains("4026") && !budgetRetried && round == 0 && state.firstDeltaAt == 0L) {
                    budgetRetried = true
                    scale = 0.5
                    lastBody = null
                    contextId = ""
                    historyIds.clear()
                    usage = TokenUsage()
                    finishReason = "stop"
                    round = 0
                    continue
                }
                // 403 + 4011/access_rejected 是端点/路由级拒绝（非凭证失效），不要向上暴露 403 让网关把账号标成需重登。
                val bizCode = runCatching { JSONObject(errBody).opt("code") }.getOrNull()
                val outStatus = if (e.statusCode == 403 && (errBody.contains("4011") || errBody.contains("access_rejected"))) 429
                    else OpenAiSseAccumulator.classifyUpstreamFailure(bizCode, errBody, e.statusCode)
                return ChatResult(
                    ok = false,
                    error = "TRAE v5 HTTP ${e.statusCode}：${Http.extractErrorMessage(errBody).ifBlank { errBody.take(200) }}".trim(),
                    statusCode = outStatus,
                    retryAfterMs = e.retryAfterMs,
                    channel = account.channel,
                    model = model.modelId,
                    accountId = account.id,
                    durationMs = System.currentTimeMillis() - started,
                )
            }
            if (result.contextId.isNotBlank() && contextId.isBlank()) contextId = result.contextId
            for (h in result.historyIds) if (!historyIds.contains(h)) historyIds.add(h)

            if (result.errorCode.isNotBlank() || result.errorMessage.isNotBlank()) {
                if (result.errorCode == "4026" && round == 0 && state.firstDeltaAt == 0L && !budgetRetried) {
                    budgetRetried = true
                    scale = 0.5
                    lastBody = null
                    contextId = ""
                    historyIds.clear()
                    usage = TokenUsage()
                    finishReason = "stop"
                    round = 0
                    continue
                }
                streamError = if (result.errorCode.isNotBlank()) "[${result.errorCode}] ${result.errorMessage}" else result.errorMessage
                lastStreamStatus = OpenAiSseAccumulator.classifyUpstreamFailure(result.errorCode.ifBlank { null }, result.errorMessage, 502)
                break
            }
            result.usage?.let { u ->
                val prompt = maxOf(usage.promptTokens, u.promptTokens)
                val completion = usage.completionTokens + u.completionTokens
                val cached = maxOf(usage.cachedTokens, u.cachedTokens)
                val cacheWrite = maxOf(usage.cacheWriteTokens, u.cacheWriteTokens)
                usage = TokenUsage(
                    promptTokens = prompt,
                    completionTokens = completion,
                    totalTokens = prompt + completion,
                    cachedTokens = cached,
                    cacheWriteTokens = cacheWrite,
                    reasoningTokens = usage.reasoningTokens + u.reasoningTokens,
                    cacheUnknown = cached == 0 && cacheWrite == 0,
                )
            }
            finishReason = result.finishReason.ifBlank { finishReason }
            if (result.finishReason.isBlank()) {
                streamError = "Trae v5 模型未在限定时间内给出有效回复（${model.modelId}）"
                break
            }

            val parsedCalls = result.slots.values.filter { it.name.isNotBlank() }.map {
                ParsedCall(it.id, it.name, mergeToolArgs(it.pieces))
            }
            val realCalls = ArrayList<ChatToolCall>()
            val searches = ArrayList<ParsedCall>()
            for (c in parsedCalls) {
                when (c.name) {
                    "ToolSearch" -> searches.add(c)
                    "DeferExecuteTool" -> {
                        val tn = c.args.optString("toolName").ifBlank { c.args.optString("tool_name").ifBlank { c.args.optString("name") } }.trim()
                        var params: Any = c.args.opt("params") ?: c.args.opt("arguments") ?: c.args.opt("input") ?: c.args.opt("args") ?: JSONObject()
                        if (params is String) {
                            params = runCatching { JSONObject(params as String) }.getOrNull() ?: JSONObject().put("input", params)
                        }
                        val declared = resolveDeclared(tools, tn)
                        val resolvedName = declared?.name ?: tn.removePrefix("client_")
                        if (resolvedName.isBlank() || resolvedName in DISCOVERY_TOOLS) continue
                        val argsObj = params as? JSONObject ?: JSONObject()
                        realCalls.add(
                            ChatToolCall(
                                id = c.id.ifBlank { "call_" + hex(randomBytes(8)) },
                                name = resolvedName,
                                arguments = argsObj.toString(),
                            ),
                        )
                    }
                    else -> {
                        val declared = resolveDeclared(tools, c.name, loose = false)
                        val resolvedName = declared?.name ?: c.name.removePrefix("client_")
                        realCalls.add(
                            ChatToolCall(
                                id = c.id.ifBlank { "call_" + hex(randomBytes(8)) },
                                name = resolvedName,
                                arguments = c.args.toString(),
                            ),
                        )
                    }
                }
            }

            if (finishReason == "tool_calls" && searches.isNotEmpty() && realCalls.isEmpty()) {
                if (contextId.isBlank()) {
                    streamError = "Trae v5 未返回用于续轮的 context_id"
                    break
                }
                val results = JSONArray()
                for (s in searches) {
                    val names = ArrayList<String>()
                    val arr = s.args.optJSONArray("tool_names") ?: s.args.optJSONArray("names")
                    if (arr != null) for (i in 0 until arr.length()) names.add(arr.optString(i))
                    if (names.isEmpty()) {
                        val single = s.args.optString("tool_name").ifBlank { s.args.optString("query") }
                        if (single.isNotBlank()) names.add(single)
                    }
                    results.put(
                        JSONObject()
                            .put("tool_call_id", s.id.ifBlank { "call_" + hex(randomBytes(8)) })
                            .put("tool_name", "ToolSearch")
                            .put("status", "success")
                            .put("content", toolSearchResultText(names, tools))
                            .put("is_truncated", false),
                    )
                }
                val base = lastBody ?: body
                val cont = JSONObject()
                    .put("context_id", contextId)
                    .put("history_id_list", JSONArray(historyIds))
                    .put(
                        "input",
                        JSONObject().put(
                            "tool_results",
                            JSONObject()
                                .put("results", results)
                                .put("materials", JSONObject().put("goal", JSONObject().put("reason", 4)).put("session_initial_items", JSONObject.NULL)),
                        ),
                    )
                    .put("turn_context", base.opt("turn_context"))
                    .put("options", base.opt("options"))
                    .put("render_state", base.opt("render_state"))
                    .put("turn", base.opt("turn"))
                    .put("biz_context", base.opt("biz_context"))
                    .put("compaction_capabilities", base.opt("compaction_capabilities"))
                    .put("output_length_recovery_supported", true)
                    .put("trustlayer_context", JSONObject())
                lastBody = cont
                round++
                continue
            }

            // 正常结束
            if (realCalls.isNotEmpty()) {
                realCalls.forEachIndexed { idx, call ->
                    onDelta(
                        ChatDelta(
                            toolCallIndex = idx,
                            toolCallId = call.id,
                            toolCallName = call.name,
                            toolArgumentsDelta = call.arguments,
                        ),
                    )
                }
                finishReason = "tool_calls"
            }
            // 先记结束时间再等结算：结算等待（最多约 3 秒）不应计入生成耗时 / TPS 分母。
            val finishedAt = System.currentTimeMillis()
            usage = withSettledUsage(account, turnId, usage)
            val now = finishedAt
            return ChatResult(
                ok = true,
                text = text.toString(),
                reasoning = reasoning.toString(),
                toolCalls = realCalls,
                finishReason = finishReason.ifBlank { "stop" },
                usage = usage,
                ttftMs = if (state.firstDeltaAt > 0) state.firstDeltaAt - started else 0L,
                durationMs = now - started,
                channel = account.channel,
                model = model.modelId,
                accountId = account.id,
            )
        }

        val now = System.currentTimeMillis()
        return ChatResult(
            ok = false,
            text = text.toString(),
            reasoning = reasoning.toString(),
            finishReason = finishReason,
            usage = usage,
            error = streamError.ifBlank { "TRAE v5 工具发现轮次超出上限" },
            statusCode = lastStreamStatus,
            ttftMs = if (state.firstDeltaAt > 0) state.firstDeltaAt - started else 0L,
            durationMs = now - started,
            channel = account.channel,
            model = model.modelId,
            accountId = account.id,
        )
    }

    private suspend fun withSettledUsage(account: Account, turnId: String, usage: TokenUsage): TokenUsage {
        if (usage.cachedTokens > 0 || usage.cacheWriteTokens > 0) {
            return usage.copy(cacheUnknown = false)
        }
        if (turnId.isBlank()) return usage
        val billed = TraeBilling.settle(account, turnId) ?: return usage
        var cacheRead = billed.cacheRead ?: 0
        if (usage.promptTokens > 0) {
            val input = billed.input ?: 0
            if (input > usage.promptTokens && cacheRead > 0) {
                cacheRead = kotlin.math.round(cacheRead.toDouble() * usage.promptTokens / input).toInt()
            }
            cacheRead = cacheRead.coerceIn(0, usage.promptTokens)
        }
        val cacheWrite = billed.cacheWrite ?: 0
        // Trae CN 自 2026-12-28 起结算记录的 cache_read_token 恒为 0（magpie-community/plugins#3102）：
        // 0 只是上游没给读数，不等于未命中；只有非零值才当真实命中回填，其余保持「未知」。
        val known = cacheRead > 0 || cacheWrite > 0
        return usage.copy(
            cachedTokens = maxOf(usage.cachedTokens, cacheRead),
            cacheWriteTokens = maxOf(usage.cacheWriteTokens, cacheWrite),
            cacheUnknown = if (known) false else usage.cacheUnknown,
        )
    }

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }
}
