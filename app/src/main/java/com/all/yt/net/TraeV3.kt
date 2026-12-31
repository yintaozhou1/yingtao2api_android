package com.all.yt.net

import com.all.yt.data.Account
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ChatTool
import com.all.yt.data.ChatToolCall
import com.all.yt.data.ModelInfo
import com.all.yt.data.TokenUsage
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * TRAE CN 智能体通道（agent-v3）：`POST /api/agent/v3/create_agent_task`。
 *
 * 背景：2026-12-29 起 Trae CN 对 `POST /api/agent/v5/generate` 也开始返回
 * HTTP 403 `{"code":4011,"message":"access_rejected [U002]"}`（magpie-community/plugins#2998、
 * dingminhua/dsh-connect-trae#170），而官方 3.4.46 客户端的 `create_agent_task` 仍对同一账号
 * 返回 200。该端点还校验 `available_tool_list` 至少 16 项（plugins#3140），少于阈值同样 403 4011；
 * 请求体与 v5 一样使用 AES-256-GCM 封包（x-request-pin / x-requested-at）。
 *
 * 协议移植自 MIT 许可的 `@magpie-community/plugins`（packages/trae/agentv3.mjs，v0.2.112，
 * Copyright (c) 2026 magpie-community contributors），与 v5 共用同一 BASE_KEY。
 */
internal object TraeV3 {
    const val PATH = "/api/agent/v3/create_agent_task"
    const val HOST = "https://api5-normal.mchost.guru"
    const val FALLBACK_HOST = "https://trae-api-cn.mchost.guru"
    const val CLIENT_VERSION = "3.4.38"
    const val CLIENT_CODE = "20261124"
    private const val BASE_KEY_HEX = "6195f24ca4d430f8a4833de7db8dac37d148a084e7464a351ffa68585c16b955"
    private const val AGENT_TASK_MIN_TOOLS = 16
    private const val SLOT = "__trae_client_tool_slot_"
    private const val SLOT_CALL = "^(?:client_)?__trae_client_tool_slot_\\d+$"
    /** user_input 的 JSON 字节上限：超过即被上游以 403 4011 拒绝（plugins#3142）。 */
    const val INPUT_MAX_BYTES = 256 * 1024

    private val DISPATCH = setOf("ToolSearch", "DeferExecuteTool", "Agent", "SendMessage", "new_context", "run_mcp")
    private val TRAE_OWN = setOf("ToolSearch", "DeferExecuteTool", "Agent", "SendMessage", "new_context")
    private val MODEL_ALIAS = mapOf("Doubao_1_6" to "Doubao-Seed-Code", "doubao-for-auto" to "Doubao-Seed-Code")
    private val FINISH = mapOf(
        "end_turn" to "stop", "tool_use" to "tool_calls", "max_tokens" to "length",
        "stop" to "stop", "tool_calls" to "tool_calls", "length" to "length",
        "content_filter" to "content_filter",
    )

    /** v5 4011 拒绝对该账号 + 模型的「改走 agent-v3」有效期：1 小时内直接走 v3（按账号+模型分键）。 */
    private const val V3_HOLD_MS = 60 * 60 * 1000L
    private val v3Hold = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun holdKey(accountId: String, modelId: String): String = "$accountId|$modelId"

    fun isV3Preferred(accountId: String, modelId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val at = v3Hold[holdKey(accountId, modelId)] ?: return false
        return nowMs - at < V3_HOLD_MS
    }

    fun markV3Preferred(accountId: String, modelId: String, nowMs: Long = System.currentTimeMillis()) {
        v3Hold[holdKey(accountId, modelId)] = nowMs
    }

    fun clearV3Preferred(accountId: String, modelId: String) {
        v3Hold.remove(holdKey(accountId, modelId))
    }

    data class Sealed(val body: String, val pin: String, val at: String)

    fun seal(plaintext: String, nowSec: Long = System.currentTimeMillis() / 1000L): Sealed {
        val random = SecureRandom()
        val salt = ByteArray(8).also { random.nextBytes(it) }
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val key = hexToBytes(BASE_KEY_HEX)
        for (i in 0 until 8) key[i] = (key[i].toInt() xor salt[i].toInt()).toByte()
        val at = nowSec.toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(at.toByteArray(Charsets.US_ASCII))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val out = ByteArray(nonce.size + ct.size)
        System.arraycopy(nonce, 0, out, 0, nonce.size)
        System.arraycopy(ct, 0, out, nonce.size, ct.size)
        return Sealed(Base64.getEncoder().encodeToString(out), hex(salt), at)
    }

    // ---- 会话展开 ----

    class Flat(val prompt: String, val system: String)

    private class MessageBlock(val message: ChatMessage, val text: String)

    private class FlatParts(val blocks: List<MessageBlock>, val system: String) {
        fun flat(): Flat? = if (blocks.isEmpty() && system.isEmpty()) null
        else Flat(blocks.joinToString("\n\n") { it.text }, system)
    }

    fun flatten(messages: List<ChatMessage>): Flat? = flattenParts(messages).flat()

    private fun flattenParts(messages: List<ChatMessage>): FlatParts {
        val names = HashMap<String, String>()
        for (m in messages) for (c in m.toolCalls) if (c.id.isNotBlank() && c.name.isNotBlank()) names[c.id] = c.name
        val blocks = ArrayList<MessageBlock>()
        val system = ArrayList<String>()
        for (m in messages) {
            val role = m.role.lowercase()
            val text = contentText(m)
            if (role == "system" || role == "developer") {
                if (text.isNotBlank()) system.add(text.trim())
                continue
            }
            val block = when (role) {
                "user" -> "User: $text"
                "assistant" -> {
                    val sb = StringBuilder(if (text.isBlank()) "Assistant:" else "Assistant: ${text.trim()}")
                    for (c in m.toolCalls) {
                        if (c.name.isBlank()) continue
                        sb.append("\n[Assistant called tool ${c.name} (call_id=${c.id}) with arguments: ${c.arguments}]")
                    }
                    sb.toString()
                }
                "tool", "function" -> {
                    val id = m.toolCallId
                    val name = m.name.ifBlank { names[id].orEmpty() }
                    val label = if (name.isNotBlank()) "call_id=$id, name=$name" else "call_id=$id"
                    "Tool result ($label):\n$text"
                }
                else -> "$role: $text"
            }
            blocks.add(MessageBlock(m, block))
        }
        return FlatParts(blocks, system.joinToString("\n\n"))
    }

    internal fun fitFlat(messages: List<ChatMessage>, limit: Int = INPUT_MAX_BYTES - 1024): Flat? {
        val parts = flattenParts(messages)
        val original = parts.flat() ?: return null
        fun fits(flat: Flat): Boolean = 2L * (flat.prompt.length.toLong() + flat.system.length) <= limit &&
            inputSizeForPrompt(wirePrompt(flat)) <= limit
        if (fits(original)) return original

        val blocks = parts.blocks
        if (blocks.isEmpty()) return trimPrompt(wirePrompt(original), limit)
        fun tail(start: Int, firstUser: Int = -1): Flat = Flat(buildString {
            val omitted = start - (if (firstUser >= 0) 1 else 0)
            if (omitted > 0) append("[较早的 ${omitted} 条对话已省略，以适配 TRAE 上下文上限]\n\n")
            if (firstUser >= 0) append(blocks[firstUser].text).append("\n\n")
            for (i in start until blocks.size) {
                if (i > start) append("\n\n")
                append(blocks[i].text)
            }
        }, original.system)

        // 从最短的完整尾窗开始；切点不能落在已配对的工具调用与结果之间。
        val starts = tailStarts(blocks)
        var best = starts.lastIndex
        var fitted = tail(starts[best])
        if (!fits(fitted)) {
            // 连最短尾窗都放不下时，截断系统指令与尾窗合并后的文本，而不是拒绝请求。
            return trimPrompt(wirePrompt(fitted), limit, preferredTail = fitted.prompt.length)
        }
        val tailLengths = LongArray(blocks.size + 1)
        for (i in blocks.indices.reversed()) tailLengths[i] = tailLengths[i + 1] + blocks[i].text.length
        var lo = 1 // start = 0 就是原始对话，已经确认超限。
        var hi = best - 1
        while (lo <= hi) {
            val mid = lo + (hi - lo) / 2
            val start = starts[mid]
            // 文本在 JSON 中出现两次；字符数的下界已超限时，不再拼接这个候选。
            val candidate = if (2 * (tailLengths[start] + original.system.length) > limit) null else tail(start)
            if (candidate != null && fits(candidate)) {
                fitted = candidate
                best = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        val firstUser = blocks.indexOfFirst { it.message.role.equals("user", ignoreCase = true) }
        val start = starts[best]
        if (firstUser in 0 until start &&
            2 * (tailLengths[start] + original.system.length + blocks[firstUser].text.length) <= limit
        ) {
            val withFirstUser = tail(start, firstUser)
            if (fits(withFirstUser)) return withFirstUser
        }
        return fitted
    }

    private fun tailStarts(blocks: List<MessageBlock>): List<Int> {
        val calls = HashMap<String, Int>()
        val changes = IntArray(blocks.size + 1)
        for ((i, block) in blocks.withIndex()) {
            val m = block.message
            when (m.role.lowercase()) {
                "assistant" -> for (c in m.toolCalls) {
                    if (c.id.isNotBlank() && c.name.isNotBlank()) calls[c.id] = i
                }
                "tool", "function" -> calls[m.toolCallId]?.let { call ->
                    changes[call + 1]++
                    changes[i + 1]--
                }
            }
        }
        var open = 0
        return blocks.indices.filter { start ->
            open += changes[start]
            open == 0
        }
    }

    private fun trimPrompt(prompt: String, limit: Int, preferredTail: Int = 0): Flat? {
        if (inputSizeForPrompt("") > limit) return null
        val marker = "\n…[中间部分已截断]…\n".takeIf { inputSizeForPrompt(it) <= limit }.orEmpty()
        fun splitsSurrogate(at: Int): Boolean = at in 1 until prompt.length &&
            Character.isSurrogatePair(prompt[at - 1], prompt[at])

        var best = marker
        var minTail = 0
        // 如果只裁系统指令就能保住整个尾窗（含完整工具配对），优先这样做。
        val firstCharEnd = if (splitsSurrogate(1)) 2 else 1
        if (preferredTail in 1..limit / 2 && firstCharEnd <= prompt.length - preferredTail) {
            val withWholeTail = prompt.take(firstCharEnd) + marker + prompt.takeLast(preferredTail)
            if (inputSizeForPrompt(withWholeTail) <= limit) {
                best = withWholeTail
                minTail = preferredTail
            }
        }
        var lo = maxOf(1, minTail)
        // 两份 prompt 都计入字节数，另留两个字符供代理对边界向内取整。
        var hi = minOf(prompt.length, limit / 2 + 2)
        while (lo <= hi) {
            val kept = lo + (hi - lo) / 2
            var head = minOf(kept / 2, kept - minTail)
            var tail = prompt.length - (kept - head)
            if (splitsSurrogate(head)) head--
            if (splitsSurrogate(tail)) tail++
            val candidate = prompt.take(head) + marker + prompt.substring(tail)
            if (inputSizeForPrompt(candidate) <= limit) {
                best = candidate
                lo = kept + 1
            } else {
                hi = kept - 1
            }
        }
        return Flat(best, "")
    }

    private fun contentText(m: ChatMessage): String {
        if (m.rawContentJson != null) {
            val parts = ArrayList<String>()
            val arr = runCatching { JSONArray(m.rawContentJson) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    when (item.str("type")) {
                        "text", "input_text", "output_text" -> item.str("text").takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                        "image_url", "image", "input_image" -> parts.add("[图片]")
                    }
                }
            }
            if (parts.isNotEmpty()) return parts.joinToString("\n")
        }
        return m.content
    }

    // ---- 工具声明（补齐到 16 个） ----

    fun offeredTools(request: ChatRequest): List<ChatTool> {
        if (request.toolChoice == "none") return emptyList()
        val out = LinkedHashMap<String, ChatTool>()
        for (t in request.tools) {
            val name = t.name.trim()
            if (name.isEmpty() || out.containsKey(name)) continue
            out[name] = t
        }
        return out.values.toList()
    }

    fun toolLabel(name: String, declared: Set<String>): String {
        var label = name
        if (name in DISPATCH) {
            while (label in declared) label = "client_$label"
        }
        return label
    }

    class TaskTools(val available: JSONArray, val mcpToolList: JSONArray, val mcpToolName: JSONObject, val labels: Map<String, String>)

    fun fillTaskTools(tools: List<ChatTool>): TaskTools {
        val declared = tools.map { it.name.trim() }.filter { it.isNotEmpty() }.toSet()
        val entries = JSONArray()
        val names = ArrayList<String>()
        val labels = LinkedHashMap<String, String>()
        for (t in tools) {
            val name = t.name.trim()
            if (name.isEmpty()) continue
            val label = toolLabel(name, declared)
            labels[name] = label
            names.add(name)
            entries.put(
                JSONObject()
                    .put("name", name)
                    .put("full_label", label)
                    .put("description", t.description)
                    .put("input_schema", normalizeSchema(t.parametersJson)),
            )
        }
        var slot = 0
        while (names.size < AGENT_TASK_MIN_TOOLS) {
            val slotName = "$SLOT$slot"
            slot++
            if (names.contains(slotName)) continue
            entries.put(
                JSONObject()
                    .put("name", slotName)
                    .put("full_label", "client_$slotName")
                    .put("description", "预留槽位，仅供协议对齐，不提供任何功能，禁止调用。")
                    .put("input_schema", "{\"type\":\"object\",\"properties\":{}}"),
            )
            names.add(slotName)
        }
        val available = JSONArray()
        for (n in names) available.put("client_$n")
        val server = JSONObject()
            .put("server_name", "client")
            .put("defer_loading_server_name", "client")
            .put("tools", entries)
        val mcpToolList = JSONArray().put(server)
        val mcpToolName = JSONObject().put("client", JSONArray(names))
        return TaskTools(available, mcpToolList, mcpToolName, labels)
    }

    private fun normalizeSchema(raw: String): String {
        val obj = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
        if (!obj.str("type").equals("object", true)) {
            val props = obj.optJSONObject("properties")
            val required = obj.optJSONArray("required")
            val out = JSONObject().put("type", "object").put("properties", props ?: JSONObject())
            if (required != null) out.put("required", required)
            return out.toString()
        }
        if (!obj.has("properties")) obj.put("properties", JSONObject())
        return obj.toString()
    }

    // ---- 请求体 ----

    fun baseModelId(model: ModelInfo): String {
        val source = model.configName.ifBlank { model.modelId }
        val raw = source.substringAfterLast('/').trim()
        val noSuffix = if (raw.contains("__")) raw.substringBefore("__") else raw
        val noMax = if (model.configName.isBlank() && noSuffix.endsWith("-max")) noSuffix.removeSuffix("-max") else noSuffix
        return MODEL_ALIAS[noMax] ?: noMax.ifBlank { "glm-5.2" }
    }

    private fun effortLevel(model: ModelInfo, request: ChatRequest): String? {
        val raw = (request.reasoningEffort ?: model.defaultEffort)?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty()) return null
        val mine = when (raw) {
            "low", "light", "minimal" -> "light"
            "medium" -> "medium"
            "high" -> "high"
            "xhigh", "extra_high" -> "extra_high"
            "max" -> if (model.reasoningEfforts.contains("max")) "max" else "extra_high"
            else -> raw
        }
        val levels = model.reasoningEfforts
        if (levels.isNotEmpty() && !levels.contains(mine)) return null
        return mine
    }

    private fun dayOf(now: Date): Pair<String, String> {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
        val stampFmt = SimpleDateFormat("yyyyMMdd HH:mm:ss, EEEE", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
        return dateFmt.format(now) to stampFmt.format(now)
    }

    private fun variablesOf(account: Account, model: String, prompt: String, system: String, deviceId: String, now: Date): String {
        val (date, stamp) = dayOf(now)
        val vars = JSONObject()
        vars.put("agent_name", "Agent")
        vars.put("agent_type", "solo_agent")
        vars.put("is_solo_mode", true)
        vars.put("is_in_chat_mode", false)
        vars.put("is_in_plan_v2", true)
        vars.put("finish_tool_name", "finish")
        vars.put("response_can_be_text", true)
        vars.put("native_function_call", true)
        vars.put("is_auto_mode", false)
        vars.put("powered_by", model)
        vars.put("date", date)
        vars.put("current_time", stamp)
        vars.put("user_timezone", "Asia/Shanghai")
        vars.put("workspace_folder", "")
        vars.put("workspace_folders", "")
        vars.put("workspace_rule", "")
        vars.put("global_rule", "")
        vars.put("left_turns", JSONObject.NULL)
        vars.put("enable_multi_agent_reader", false)
        vars.put("sub_agents", JSONObject.NULL)
        vars.put("parent_agent_instruction", JSONObject.NULL)
        vars.put("user_auto_run_prompt", JSONObject.NULL)
        vars.put("custom_agent_prompt", if (system.isBlank()) JSONObject.NULL else system)
        vars.put("system_type", "Windows")
        vars.put("locale", "zh-cn")
        vars.put("language_settings", "zh-cn")
        vars.put("environment_context", "")
        vars.put("os_version", "Windows 11 Pro")
        vars.put("available_commands", JSONObject.NULL)
        vars.put("actived_environments", "")
        vars.put("supported_environments", "")
        vars.put("init_env_enabled", "true")
        vars.put("has_terminal_info", true)
        vars.put("max_terminals_count", 5)
        vars.put("available_terminals_count", 0)
        vars.put("available_terminals", "\nNo available terminals. Running command will automatically create a new terminal.\n")
        vars.put("terminal_shell_type", "powershell7+")
        vars.put("memory_info", JSONObject.NULL)
        vars.put("project_chat_memory_folder", "")
        vars.put("chat_memory_folder", "")
        vars.put("project_id_for_chat_memory", "")
        vars.put("enable_chat_memory_with_history", false)
        vars.put("enable_todo_list", true)
        vars.put("empty_todo_list", true)
        vars.put("current_filename", "")
        vars.put("brand", "Trae")
        vars.put("hash_workspace", false)
        vars.put("hash_code", 0)
        vars.put("hash_file", 0)
        vars.put("hash_folder", 0)
        vars.put("is_command", false)
        vars.put("identifier", "")
        vars.put("is_inline_chat", false)
        vars.put("badge_clickable", true)
        vars.put("workspace_path", "")
        vars.put("file_path", JSONObject.NULL)
        vars.put("is_workspace_folder_changed", false)
        vars.put("is_worktree", false)
        vars.put("home_dir", "")
        vars.put("unique_user_id", deviceId.ifBlank { account.userId })
        vars.put("workspace_id", "")
        vars.put("user_data_dir", "")
        vars.put("skills_dir", JSONObject.NULL)
        vars.put("vm_session_base_dir", JSONObject.NULL)
        vars.put("work_dir", JSONObject.NULL)
        vars.put("upload_dir", JSONObject.NULL)
        vars.put("design_libraries_dir", JSONObject.NULL)
        vars.put("enable_terminal_tool", JSONObject.NULL)
        vars.put("enable_plan_mode", JSONObject.NULL)
        vars.put("language", "")
        vars.put("raw_input", prompt)
        vars.put("input", prompt)
        vars.put("doc_type", "")
        vars.put("sandbox_mode_enabled", "true")
        vars.put("sandbox_filesystem_config", "")
        vars.put("sandbox_network_config", JSONObject.NULL)
        vars.put("ralph_loop_context", JSONObject.NULL)
        vars.put("is_scheduled_task", JSONObject.NULL)
        return vars.toString()
    }

    private fun wirePrompt(flat: Flat): String =
        if (flat.system.isNotBlank()) "${flat.system}\n\n${flat.prompt}" else flat.prompt

    private fun queryForPrompt(prompt: String): String = JSONArray().put(
        JSONObject().put("type", "text").put("data", JSONObject().put("content", prompt)),
    ).toString()

    private fun userInput(prompt: String, query: String, id: String): JSONObject = JSONObject()
        .put("id", id)
        .put("messages", JSONArray().put(JSONObject().put("type", "text").put("text_content", prompt)))
        .put("query", query)

    /** 按实际请求的两处 prompt 和 JSON 转义计算 UTF-8 字节数；24 位十六进制 ID 等长。 */
    internal fun inputSizeForPrompt(prompt: String): Int =
        userInput(prompt, queryForPrompt(prompt), "000000000000000000000000").toString().toByteArray(Charsets.UTF_8).size

    fun buildTaskBody(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        conv: String,
        deviceId: String,
        machineId: String,
        nowMs: Long = System.currentTimeMillis(),
        flat: Flat? = null,
    ): JSONObject? {
        val f = flat ?: flatten(request.messages) ?: return null
        val cfg = baseModelId(model)
        val tools = fillTaskTools(offeredTools(request))
        val prompt = wirePrompt(f)
        val query = queryForPrompt(prompt)
        val now = Date(nowMs)
        val body = JSONObject()
        body.put("agent_id", JSONObject.NULL)
        body.put("tunnel_id", JSONObject.NULL)
        body.put("is_custom_model", false)
        body.put("provider", "")
        body.put("conversation_id", conv.ifBlank { UUID.randomUUID().toString() })
        body.put("session_id", hex(ByteArray(12).also { SecureRandom().nextBytes(it) }))
        body.put("user_id", account.userId)
        body.put("device_id", deviceId)
        body.put("ide_version", CLIENT_VERSION)
        body.put("plugin_channel", "stable_cn")
        body.put("agent_type", "solo_agent")
        body.put("function", "solo_agent")
        body.put("config_name", cfg)
        body.put("model_name", cfg)
        body.put("config_source", 1)
        body.put("agent_version", "v3")
        body.put("mode_type", 2)
        body.put("is_solo_mode", true)
        body.put("session_type", "side_chat")
        body.put("permission_profile_id", "auto_approval")
        body.put("extra", JSONObject().put("auth_token", account.accessToken).put("user_scope", "marscode"))
        body.put("query", query)
        body.put("user_input", userInput(prompt, query, hex(ByteArray(12).also { SecureRandom().nextBytes(it) })))
        body.put("history_id_list", JSONArray())
        body.put("missing_history", JSONObject.NULL)
        body.put("available_tool_list", tools.available)
        body.put("mcp_tool_list", tools.mcpToolList)
        body.put("mcp_tool_name", tools.mcpToolName)
        body.put(
            "render_context",
            JSONObject()
                .put("variables", variablesOf(account, cfg, prompt, f.system, deviceId, now))
                .put("references", JSONObject()),
        )
        body.put("request_seq", 1)
        body.put("queue_id", JSONObject.NULL)
        body.put("custom_agent_list", JSONArray())
        body.put("custom_subagent_info", JSONObject())
        body.put(
            "extra_config",
            JSONObject()
                .put("disable_parallel_agent", true)
                .put("enable_todo_list", true)
                .put("enable_core_memory", false)
                .put("enable_ask_user_question_tool_user_config", true)
                .put("enable_init_command_user_config", false)
                .put("enable_chat_memory_user_config", false)
                .put("enable_cloud_memory_client_config", false)
                .put("disable_exit_plan_mode_tool", true)
                .put("visible_session_ids", JSONObject.NULL)
                .put("hooks_configured", false),
        )
        body.put("skill_list", JSONArray())
        body.put("skill_list_changed", false)
        body.put("access_type", 0)
        body.put("is_remote_req", false)
        body.put("mcp_folder_base_path", "")
        body.put("enable_decouple_model_extra_config", true)
        body.put("history_message_limit", 600)
        body.put("raw_rules", JSONArray())
        effortLevel(model, request)?.let { body.put("reasoning_effort_level", it) }
        return body
    }

    /** user_input 的 JSON 字节数（与上游 256 KiB 阈值同口径）。 */
    fun inputSize(body: JSONObject): Int {
        val ui = body.optJSONObject("user_input") ?: return 0
        return ui.toString().toByteArray(Charsets.UTF_8).size
    }

    fun buildHeaders(account: Account, sealed: Sealed, deviceId: String, machineId: String): Map<String, String> {
        val trace = hex(randomBytes(16))
        val span = hex(randomBytes(8))
        return linkedMapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
            "User-Agent" to "TraeClient/TTNet",
            "Authorization" to "Cloud-IDE-JWT ${account.accessToken}",
            "X-Cloudide-Token" to account.accessToken,
            "X-Ide-Token" to account.accessToken,
            "X-Uid" to account.userId,
            "X-App-Id" to TraeApi.APP_ID,
            "App-Version" to CLIENT_VERSION,
            "X-App-Version" to CLIENT_VERSION,
            "X-Ide-Version" to CLIENT_VERSION,
            "X-Ide-Version-Code" to CLIENT_CODE,
            "X-App-Version-Code" to CLIENT_CODE,
            "X-Ide-Version-Type" to "stable",
            "X-Plugin-Channel" to "stable_cn",
            "Package-Type" to "stable_cn",
            "X-Device-Id" to deviceId,
            "X-Machine-Id" to machineId,
            "X-Device-Type" to "windows",
            "X-Device-Cpu" to "Intel",
            "X-OS-Version" to "Windows 11 Pro",
            "X-Device-Brand" to "All%20Series",
            "Request-Traffic-Type" to "prod",
            "X-User-Region" to "CN",
            "X-Harness" to "1",
            "X-Bridge-Transport" to "aha",
            "X-Agent-Host-Type" to "0",
            "X-Lgw-Req-Sdk-Type" to "3",
            "X-Custom-Trace-Id" to trace,
            "Traceparent" to "00-$trace-$span-01",
            "X-Flow-Traceparent" to "04-$trace-$span-01",
            "X-Request-Id" to "req_${UUID.randomUUID()}",
            "X-Trae-Request-Id" to UUID.randomUUID().toString(),
            "X-Request-Pin" to sealed.pin,
            "X-Requested-At" to sealed.at,
            "X-Requested-At-Ms" to System.currentTimeMillis().toString(),
        )
    }

    // ---- SSE 事件解析（纯函数，便于单测） ----

    private class CallAcc(var id: String, var name: String, val pieces: ArrayList<Any>)

    internal class V3Stream(
        private val hasTools: Boolean,
        private val declared: Set<String>,
        private val onDelta: (ChatDelta) -> Unit,
        private val nowMs: () -> Long = { System.currentTimeMillis() },
    ) {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        var firstDeltaAt: Long = 0L
        var finishReason: String = ""
        var errorCode: String = ""
        var errorMessage: String = ""
        var completed: Boolean = false
        var sawAnything: Boolean = false
        /** turn_completion 的 task_completion；null 表示该帧未给出该字段。 */
        var taskCompletion: Boolean? = null
        val calls: List<ChatToolCall> get() = finalCalls
        val usage: TokenUsage get() = aggregateUsage()
        private val callMap = LinkedHashMap<String, CallAcc>()
        private val usageCounts = ArrayList<TokenUsage>()
        private val pending = ArrayList<Pair<String, JSONObject>>()
        private var hold = false
        private var holdStartedAt = 0L
        private var shown = 0
        private var chars = 0
        private var finalCalls: List<ChatToolCall> = emptyList()

        fun consume(event: String, d: JSONObject) {
            val ev = event.ifBlank { d.str("event").ifBlank { d.str("type") } }
            if (hasTools && d.str("parent_agent_run_id").isNotBlank() &&
                ev in setOf("history", "thought", "tool_call", "message", "output")
            ) return
            if (hasTools && ev == "history") {
                val step = historyStep(d)
                if (step != null) {
                    if (step.first == "assistant" && step.second.isNotEmpty() && step.second.all { it == "ToolSearch" }) {
                        pending.clear()
                    } else if (step.first == "assistant" && step.second.contains("DeferExecuteTool")) {
                        // 只保留 thought 文本（丢弃 reasoning），与上游 v0.2.112 行为一致。
                        val kept = pending
                            .filter { it.first == "thought" && it.second.str("thought").isNotEmpty() }
                            .map { it.first to JSONObject().put("thought", it.second.str("thought")) }
                        pending.clear()
                        pending.addAll(kept)
                    }
                }
                flushPending()
                hold = step != null && (step.first == "user" || step.first == "tool")
                chars = 0
                shown = 0
                return
            }
            if (hold && ev == "thought") {
                if (pending.isEmpty()) holdStartedAt = nowMs()
                pending.add(ev to d)
                shown += d.str("thought").length
                chars += d.str("reasoning_content").length
                // 与参考实现一致：短前言最多扣 2 秒，之后收到下一个 thought 就整体放行，
                // 避免低速小 thought / tool_call 场景下首个增量被无限期扣住。
                if (shown < 160 && chars < 4096 && pending.size < 1024 && nowMs() - holdStartedAt < 2000L) return
                hold = false
                flushPending()
                return
            }
            if (ev == "output" || ev == "message" || ev == "turn_completion" || ev == "done" || ev == "chat_done") {
                hold = false
                flushPending()
            }
            handle(ev, d)
        }

        private fun flushPending() {
            if (pending.isEmpty()) return
            val items = ArrayList(pending)
            pending.clear()
            for ((ev, d) in items) handle(ev, d)
        }

        private fun historyStep(d: JSONObject): Pair<String, List<String>>? {
            return try {
                var h: Any? = d.opt("history_data")
                if (h is String) h = JSONObject(h)
                if (h !is JSONObject) return null
                var m: Any? = h.opt("messages")
                if (m is String) m = JSONObject(m)
                if (m !is JSONObject) return null
                val raw = m.optJSONArray("raw_messages") ?: return null
                val msg = raw.optJSONObject(0) ?: return null
                val calls = msg.optJSONArray("tool_calls") ?: return msg.str("role") to emptyList()
                val names = ArrayList<String>()
                for (i in 0 until calls.length()) {
                    val c = calls.optJSONObject(i) ?: continue
                    val fc = c.optJSONObject("function_call")
                    val n = fc?.str("name").orEmpty()
                    if (n.isNotBlank()) names.add(n)
                }
                msg.str("role") to names
            } catch (_: Throwable) {
                null
            }
        }

        private fun emitText(delta: String) {
            if (delta.isEmpty()) return
            if (firstDeltaAt == 0L) firstDeltaAt = nowMs()
            text.append(delta)
            onDelta(ChatDelta(content = delta))
        }

        private fun emitReasoning(delta: String) {
            if (delta.isEmpty()) return
            if (firstDeltaAt == 0L) firstDeltaAt = nowMs()
            reasoning.append(delta)
            onDelta(ChatDelta(reasoning = delta))
        }

        private fun handle(ev: String, d: JSONObject) {
            when (ev) {
                "error" -> {
                    errorCode = d.str("code")
                    val e = d.optJSONObject("error")
                    errorMessage = d.str("message").ifBlank { d.str("msg") }
                        .ifBlank { e?.str("message").orEmpty() }
                        .ifBlank { "Trae's agent task returned an error" }
                }
                "thought", "output", "message" -> {
                    val r = d.opt("reasoning_content")
                    if (r is String && r.isNotEmpty()) emitReasoning(r)
                    val t = when (ev) {
                        "thought" -> d.opt("thought")
                        else -> if (d.has("response") && !d.isNull("response")) d.opt("response") else d.opt("content")
                    }
                    if (t is String && t.isNotEmpty()) {
                        sawAnything = true
                        emitText(t)
                    }
                }
                "tool_call" -> {
                    if (d.has("require_local_execution") && !d.optBoolean("require_local_execution", true)) return
                    val id = firstString(d, "toolcall_id", "tool_call_id", "toolCallId")
                    val name = firstString(d, "tool_name", "name")
                    if (id.isBlank() && name.isBlank()) return
                    val key = id.ifBlank { "name:$name" }
                    val acc = callMap.getOrPut(key) { CallAcc(id, name, ArrayList()) }
                    if (name.isNotBlank()) acc.name = name
                    val args = d.opt("arguments") ?: d.opt("args")
                    if (args != null && args != JSONObject.NULL) {
                        val s = args.toString()
                        if (s.isNotEmpty()) acc.pieces.add(args)
                    }
                }
                "token_usage" -> {
                    val u = d.optJSONObject("usage") ?: d
                    TraeUsage.parse(u)?.let { usageCounts.add(it) }
                }
                "turn_completion", "done", "chat_done" -> {
                    completed = true
                    if (d.has("task_completion") && !d.isNull("task_completion")) {
                        taskCompletion = d.optBoolean("task_completion", true)
                    }
                    val fr = firstString(d, "finish_reason", "stop_reason").trim().lowercase()
                    FINISH[fr]?.let { finishReason = it }
                }
            }
        }

        /**
         * 结束整条事件流后的收尾：把工具调用拼出，并在「既无正文也无工具调用」时按上游口径生成错误信息。
         * 返回 null 表示有可用输出；返回错误文案表示空轮次。
         */
        fun finishCalls(): String? {
            val out = ArrayList<ChatToolCall>()
            for (c in callMap.values) {
                val rawName = c.name.trim()
                if (rawName.isEmpty()) continue
                val merged = mergeArgs(c.pieces)
                val unwrapped = unwrapCall(rawName, merged)
                val name = unwrapped.first
                if (name.isEmpty()) continue
                var resolved = resolveName(name, declared)
                if (resolved !in declared) {
                    val plain = resolved.lowercase().replace(Regex("[\\s_.-]+"), "")
                    declared.firstOrNull { it.lowercase().replace(Regex("[\\s_.-]+"), "") == plain }?.let { resolved = it }
                }
                if (isSlot(resolved, declared)) continue
                if (resolved in TRAE_OWN && resolved !in declared) continue
                if (rawName in TRAE_OWN && rawName !in declared) continue
                out.add(
                    ChatToolCall(
                        id = c.id.ifBlank { "call_" + hex(randomBytes(8)) },
                        name = resolved,
                        arguments = unwrapped.second.toString(),
                    ),
                )
            }
            finalCalls = out
            if (out.isNotEmpty() || text.isNotEmpty()) return null
            return if (taskCompletion == false) "Trae's agent task ended its turn unfinished, with nothing said"
            else "Trae's agent task answered nothing"
        }

        private fun aggregateUsage(): TokenUsage {
            if (usageCounts.isEmpty()) return TokenUsage(cacheUnknown = true)
            val each = ArrayList<TokenUsage>()
            for (i in usageCounts.indices) {
                val next = usageCounts.getOrNull(i + 1)
                if (next != null && next.promptTokens == usageCounts[i].promptTokens) continue
                each.add(usageCounts[i])
            }
            if (each.size == 1) return each[0]
            val first = each[0]
            var completion = 0
            var reasoningTokens = 0
            for (u in each) {
                completion += u.completionTokens
                reasoningTokens += u.reasoningTokens
            }
            val cached = each.maxOf { it.cachedTokens }
            val cacheWrite = each.maxOf { it.cacheWriteTokens }
            return first.copy(
                completionTokens = completion,
                totalTokens = first.promptTokens + completion,
                cachedTokens = cached,
                cacheWriteTokens = cacheWrite,
                reasoningTokens = reasoningTokens,
                cacheUnknown = cached == 0 && cacheWrite == 0,
            )
        }
    }

    // ---- 工具调用合并与解包 ----

    private fun unwrapCall(name: String, args: JSONObject): Pair<String, JSONObject> {
        if (name != "run_mcp") return name to args
        val server = args.str("server_name")
        if (server.isNotBlank() && server != "client") return "" to JSONObject()
        val inner = firstString(args, "tool_name", "name").trim()
        if (inner.isEmpty()) return "" to JSONObject()
        var a: Any? = args.opt("args") ?: args.opt("arguments")
        if (a is String) {
            a = runCatching { JSONObject(a) }.getOrNull() ?: JSONObject().put("arguments", a)
        }
        val obj = a as? JSONObject ?: JSONObject()
        return inner to obj
    }

    private fun resolveName(name: String, declared: Set<String>): String {
        if (name in declared) return name
        if (name.startsWith("client_") && declared.contains(name.removePrefix("client_"))) return name.removePrefix("client_")
        return name
    }

    private fun isSlot(name: String, declared: Set<String>): Boolean {
        if (name in declared) return false
        return Regex(SLOT_CALL).matches(name)
    }

    /** 与上游一致的参数分片合并：字符串字段若新值以旧值开头则视为完整快照替换，否则拼接；非字符串直接覆盖。 */
    private fun mergeArgs(pieces: List<Any>): JSONObject {
        class Field {
            val s = StringBuilder()
            var raw: Any? = null
            var hasRaw = false
        }
        val keys = LinkedHashMap<String, Field>()
        for (p in pieces) {
            val o: JSONObject = when (p) {
                is JSONObject -> p
                is String -> runCatching { JSONObject(p) }.getOrNull()
                else -> null
            } ?: continue
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = o.opt(k)
                val f = keys.getOrPut(k) { Field() }
                if (v is String) {
                    if (v.isEmpty()) continue
                    val old = f.s.toString()
                    f.s.setLength(0)
                    f.s.append(if (old.isNotEmpty() && v.startsWith(old)) v else old + v)
                    f.hasRaw = false
                    f.raw = null
                } else {
                    f.raw = v
                    f.hasRaw = true
                }
            }
        }
        val out = JSONObject()
        for ((k, f) in keys) {
            if (f.s.isNotEmpty()) out.put(k, f.s.toString())
            else if (f.hasRaw && f.raw != null && f.raw != JSONObject.NULL) out.put(k, f.raw)
        }
        return out
    }

    /** 字符串取值：null 视为空串（Android org.json 的 optString 会把 JSON null 返回成字面量 "null"）。 */
    private fun JSONObject.str(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val v = opt(key) ?: return ""
        if (v == JSONObject.NULL) return ""
        return v.toString()
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k) ?: continue
            if (v == JSONObject.NULL) continue
            val s = v.toString()
            if (s.isNotEmpty()) return s
        }
        return ""
    }

    // ---- 通道入口 ----

    private fun isAccessRejected(errBody: String): Boolean =
        errBody.contains("4011") || errBody.contains("access_rejected")

    suspend fun chat(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult? {
        val flat = fitFlat(request.messages) ?: return null
        val deviceId = TraeApi.wireDeviceId(account)
        val machineId = account.machineId.ifBlank { com.all.yt.data.sha256Hex("trae-machine:${account.userId}") }
        val seed = (request.promptCacheKey ?: request.sessionKey).trim()
        val conv = if (seed.isNotEmpty()) com.all.yt.data.sha256Hex("trae-v3-conv:${account.id}:$seed").take(32) else ""
        val body = buildTaskBody(account, model, request, conv, deviceId, machineId, flat = flat) ?: return null
        val size = inputSize(body)
        val started = System.currentTimeMillis()
        if (size > INPUT_MAX_BYTES) {
            return ChatResult(
                ok = false,
                error = "TRAE agent task prompt is too long：user_input ${size} bytes 超过 256 KiB 上限，请压缩上下文后重试",
                statusCode = 400,
                channel = account.channel,
                model = model.modelId,
                accountId = account.id,
                durationMs = System.currentTimeMillis() - started,
            )
        }
        val declared = offeredTools(request).map { it.name.trim() }.filter { it.isNotEmpty() }.toSet()
        val hasTools = declared.isNotEmpty()
        // agent-v3 的结算记录按请求体里的 session_id 记账（不是 task_created 的 task_id）。
        val billingSessionId = body.optString("session_id")
        val sealed = seal(body.toString())
        val headers = buildHeaders(account, sealed, deviceId, machineId)
        var host = HOST
        var attempt = 0
        while (true) {
            attempt++
            val result = try {
                Http.withSse("$host$PATH", headers, sealed.body, 15_000, timeoutMs) { connection ->
                    readStream(connection, declared, hasTools, onDelta, idleTimeoutMs)
                }
            } catch (e: ApiException) {
                val errBody = e.responseBody
                val bizCode = runCatching { JSONObject(errBody).opt("code") }.getOrNull()
                val unsupported = e.statusCode == 404 || errBody.contains("5900000")
                if (unsupported && attempt == 1 && host == HOST) {
                    host = FALLBACK_HOST
                    null
                } else {
                    val outStatus = when {
                        e.statusCode == 403 && isAccessRejected(errBody) -> 429
                        bizCode?.toString() == "4001" || errBody.contains("4001") && errBody.contains("config item is empty") -> 400
                        else -> OpenAiSseAccumulator.classifyUpstreamFailure(bizCode, errBody, e.statusCode)
                    }
                    return ChatResult(
                        ok = false,
                        error = "TRAE v3 HTTP ${e.statusCode}：${Http.extractErrorMessage(errBody).ifBlank { errBody.take(200) }}".trim(),
                        statusCode = outStatus,
                        retryAfterMs = e.retryAfterMs,
                        channel = account.channel,
                        model = model.modelId,
                        accountId = account.id,
                        durationMs = System.currentTimeMillis() - started,
                    )
                }
            } ?: continue
            val usage = result.usage
            val sessionId = billingSessionId
            val sink = result.sink
            val emptyErr = sink.finishCalls()
            val now = System.currentTimeMillis()
            if (sink.errorCode.isNotBlank() || sink.errorMessage.isNotBlank()) {
                val code = sink.errorCode
                val msg = sink.errorMessage
                val outStatus = when {
                    code == "4001" -> 400
                    code == "4011" -> 429
                    else -> OpenAiSseAccumulator.classifyUpstreamFailure(code.ifBlank { null }, msg, 502)
                }
                return ChatResult(
                    ok = false,
                    text = sink.text.toString(),
                    reasoning = sink.reasoning.toString(),
                    error = (if (code.isNotBlank()) "[$code] $msg" else msg).trim(),
                    statusCode = outStatus,
                    channel = account.channel,
                    model = model.modelId,
                    accountId = account.id,
                    ttftMs = if (sink.firstDeltaAt > 0) sink.firstDeltaAt - started else 0L,
                    durationMs = now - started,
                )
            }
            if (!sink.completed) {
                return ChatResult(
                    ok = false,
                    text = sink.text.toString(),
                    reasoning = sink.reasoning.toString(),
                    error = "Trae's agent task ended before its turn did",
                    statusCode = 502,
                    channel = account.channel,
                    model = model.modelId,
                    accountId = account.id,
                    ttftMs = if (sink.firstDeltaAt > 0) sink.firstDeltaAt - started else 0L,
                    durationMs = now - started,
                )
            }
            val calls = sink.calls
            if (calls.isEmpty() && sink.text.isEmpty()) {
                return ChatResult(
                    ok = false,
                    text = sink.text.toString(),
                    reasoning = sink.reasoning.toString(),
                    error = emptyErr ?: "Trae's agent task answered nothing",
                    statusCode = 502,
                    channel = account.channel,
                    model = model.modelId,
                    accountId = account.id,
                    ttftMs = if (sink.firstDeltaAt > 0) sink.firstDeltaAt - started else 0L,
                    durationMs = now - started,
                )
            }
            calls.forEachIndexed { idx, call ->
                onDelta(
                    ChatDelta(
                        toolCallIndex = idx,
                        toolCallId = call.id,
                        toolCallName = call.name,
                        toolArgumentsDelta = call.arguments,
                    ),
                )
            }
            var finalUsage = usage
            if (finalUsage.cachedTokens == 0 && finalUsage.cacheWriteTokens == 0 && sessionId.isNotBlank()) {
                TraeBilling.settle(account, sessionId)?.let { billed ->
                    val cacheRead = billed.cacheRead ?: 0
                    val cacheWrite = billed.cacheWrite ?: 0
                    // Trae CN 自 2026-12-28 起结算记录的 cache_read_token 恒为 0（magpie-community/plugins#3102）：
                    // 0 只表示上游没给读数，不等于未命中；只有非零值才当作真实命中回填，其余保持「未知」。
                    if (cacheRead > 0 || cacheWrite > 0) {
                        finalUsage = finalUsage.copy(
                            cachedTokens = maxOf(finalUsage.cachedTokens, cacheRead),
                            cacheWriteTokens = maxOf(finalUsage.cacheWriteTokens, cacheWrite),
                            cacheUnknown = false,
                        )
                    }
                }
            }
            var finish = sink.finishReason.ifBlank { "stop" }
            // 所有工具调用都被过滤掉时，不能让 finish 仍停在 tool_calls（客户端会等不存在的调用）。
            if (calls.isEmpty() && finish == "tool_calls") finish = "stop"
            if (calls.isNotEmpty() && finish != "length") finish = "tool_calls"
            return ChatResult(
                ok = true,
                text = sink.text.toString(),
                reasoning = sink.reasoning.toString(),
                toolCalls = calls,
                finishReason = finish,
                usage = finalUsage,
                ttftMs = if (sink.firstDeltaAt > 0) sink.firstDeltaAt - started else 0L,
                durationMs = now - started,
                channel = account.channel,
                model = model.modelId,
                accountId = account.id,
            )
        }
    }

    private class StreamOut(val sink: V3Stream, val usage: TokenUsage)

    private fun readStream(
        connection: java.net.HttpURLConnection,
        declared: Set<String>,
        hasTools: Boolean,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int,
    ): StreamOut {
        val sink = V3Stream(hasTools, declared, onDelta)
        var eventName = ""
        val dataLines = ArrayList<String>()
        var done = false
        fun handleFrame() {
            if (dataLines.isEmpty()) {
                eventName = ""
                return
            }
            val raw = dataLines.joinToString("\n")
            dataLines.clear()
            val d = runCatching { JSONObject(raw) }.getOrNull()
            val ev = eventName.ifBlank { d?.str("event")?.ifBlank { d?.str("type") }.orEmpty() }.let(::normalizeEvent)
            eventName = ""
            if (d == null) return
            sink.consume(ev, d)
            if (sink.completed || sink.errorCode.isNotBlank() || sink.errorMessage.isNotBlank()) done = true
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
                        clean.startsWith("event:") -> {
                            if (dataLines.isNotEmpty()) handleFrame()
                            eventName = clean.removePrefix("event:").trim()
                        }
                        clean.startsWith("data:") -> dataLines.add(clean.removePrefix("data:").let { if (it.startsWith(" ")) it.substring(1) else it })
                    }
                }
                !done
            }
            if (!done) handleFrame()
            if (watchdog.timedOut && !done) {
                throw java.net.SocketTimeoutException("TRAE v3 SSE 空闲超过 ${idleTimeoutMs / 1000}s 未产出新数据")
            }
        } finally {
            watchdog.cancel()
            runCatching { connection.disconnect() }
        }
        return StreamOut(sink, sink.usage)
    }

    private fun normalizeEvent(raw: String): String =
        raw.trim()
            .replace(Regex("([a-z0-9])([A-Z])"), "${'$'}1_${'$'}2")
            .replace(Regex("[^A-Za-z0-9]+"), "_")
            .lowercase()
            .trim('_')

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }
}
