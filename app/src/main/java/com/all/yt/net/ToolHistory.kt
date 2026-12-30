package com.all.yt.net

import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatToolCall
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Responses API 的 input 项 -> Chat Completions 消息列表（尚未做工具配对整理）。
 *
 * 兼容 Codex 实际发送的项类型：message / function_call / function_call_output /
 * custom_tool_call / custom_tool_call_output / local_shell_call / local_shell_call_output / reasoning。
 */
internal fun responsesInputToMessages(body: JSONObject, includeInstructions: Boolean = true): List<ChatMessage> {
    val messages = mutableListOf<ChatMessage>()
    val instructions = if (includeInstructions) body.optString("instructions") else ""
    if (instructions.isNotBlank()) {
        messages.add(ChatMessage(role = "system", content = instructions))
    }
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
            if (fallback != null) messages.addAll(chatMessagesFromJson(fallback))
        }
    }
    return messages
}


/** Responses input 项数组（含 previous_response_id 拼回的历史）-> Chat 消息列表。 */
internal fun JSONObject.optBooleanOrNull(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return when (val v = opt(key)) {
        is Boolean -> v
        is String -> when (v.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}

internal fun responsesItemsToMessages(items: JSONArray, instructions: String = ""): List<ChatMessage> {
    val messages = mutableListOf<ChatMessage>()
    if (instructions.isNotBlank()) messages.add(ChatMessage(role = "system", content = instructions))
    for (i in 0 until items.length()) {
        val item = items.optJSONObject(i) ?: continue
        convertResponseItem(item, messages)
    }
    return messages
}

private fun convertResponseItem(item: JSONObject, out: MutableList<ChatMessage>) {
    when (val type = item.optString("type")) {
        "function_call", "custom_tool_call", "local_shell_call" -> {
            val callId = item.optString("call_id").ifBlank { item.optString("id") }
            val name = when (type) {
                "local_shell_call" -> "local_shell"
                else -> item.optString("name")
            }
            val args = when (type) {
                "custom_tool_call" -> JSONObject().put("input", item.optString("input")).toString()
                "local_shell_call" -> item.optJSONObject("action")?.toString()
                    ?: item.optString("arguments").ifBlank { "{}" }
                else -> item.optString("arguments").ifBlank { "{}" }
            }
            if (name.isNotBlank()) {
                out.add(
                    ChatMessage(
                        role = "assistant",
                        content = "",
                        toolCalls = listOf(ChatToolCall(callId, name, args)),
                    ),
                )
            }
        }
        "function_call_output", "custom_tool_call_output", "local_shell_call_output" -> {
            val callId = item.optString("call_id")
            val output = when (val raw = item.opt("output")) {
                is String -> raw
                is JSONArray -> collectTextParts(raw)
                is JSONObject -> raw.toString()
                null -> ""
                else -> raw.toString()
            }
            if (callId.isNotBlank()) {
                out.add(ChatMessage(role = "tool", content = output, toolCallId = callId))
            }
        }
        "reasoning" -> {
            // 历史推理不回传给 chat 上游。
        }
        "message", "" -> {
            val role = when (item.optString("role")) {
                "developer" -> "system"
                "assistant" -> "assistant"
                "system" -> "system"
                else -> "user"
            }
            when (val content = item.opt("content")) {
                is String -> out.add(ChatMessage(role = role, content = content))
                is JSONArray -> convertContentParts(role, content)?.let { out.add(it) }
            }
        }
        else -> {
            // 未知项类型忽略，保持兼容。
        }
    }
}

/** Chat Completions 的 messages 数组解析（保留 rawContentJson 多模态内容）。 */
internal fun chatMessagesFromJson(arr: JSONArray?): List<ChatMessage> {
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

internal fun convertContentParts(role: String, parts: JSONArray): ChatMessage? {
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

internal fun collectTextParts(arr: JSONArray): String {
    val sb = StringBuilder()
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i)
        if (item != null) sb.append(item.optString("text").ifBlank { item.optString("output_text") })
        else sb.append(arr.optString(i))
    }
    return sb.toString()
}

/**
 * 把消息历史整理成上游 chat 接口能接受的工具配对形态：
 *
 * 1. 连续的 `assistant(tool_calls)`（Responses 每个 function_call 各成一条）合并成同一条 assistant 消息，
 *    其 tool_calls 按出现顺序合并；
 * 2. `tool` 结果必须紧跟对应 assistant 消息，且每个 call_id 恰好一条结果；
 * 3. 夹在工具调用与工具结果之间的 assistant 文本并入该 assistant 消息，不打断配对；
 * 4. 孤儿 tool 结果（无对应调用）、无结果的调用、重复 call_id 一律清理，避免上游 400/11148。
 */
internal fun normalizeToolHistory(messages: List<ChatMessage>): List<ChatMessage> {
    val out = ArrayList<ChatMessage>(messages.size)
    val usedCallIds = HashSet<String>()
    var i = 0
    while (i < messages.size) {
        val msg = messages[i]
        if (msg.role == "tool") {
            // 前面没有 assistant(tool_calls) 的孤儿工具结果：丢弃。
            i++
            continue
        }
        if (msg.role == "assistant" && msg.toolCalls.isNotEmpty()) {
            val calls = ArrayList<ChatToolCall>()
            val keyToId = HashMap<String, String>()
            val results = HashMap<String, ChatMessage>()
            val text = StringBuilder()
            val reasoning = StringBuilder()
            val deferred = ArrayList<ChatMessage>()
            // 紧邻在前的 assistant 文本（同一轮的前言）并入本条 assistant(tool_calls)，
            // 避免出现 assistant(text) -> assistant(tool_calls) -> tool 的相邻 assistant 形态。
            val prev = out.lastOrNull()
            if (prev != null && prev.role == "assistant" && prev.toolCalls.isEmpty()) {
                out.removeAt(out.size - 1)
                text.append(prev.content)
                reasoning.append(prev.reasoningContent)
            }
            if (msg.content.isNotBlank()) {
                if (text.isNotEmpty()) text.append('\n')
                text.append(msg.content)
            }
            reasoning.append(msg.reasoningContent)

            fun addCalls(list: List<ChatToolCall>) {
                for (call in list) {
                    val key = call.id.ifBlank { "call_${calls.size}" }
                    if (key in keyToId) continue // 同组重复 id：只保留第一条
                    val emittedId = if (key.isNotBlank() && usedCallIds.add(key)) {
                        key
                    } else {
                        var fresh: String
                        do {
                            fresh = "call_${UUID.randomUUID().toString().replace("-", "").take(24)}"
                        } while (!usedCallIds.add(fresh))
                        fresh
                    }
                    keyToId[key] = emittedId
                    calls.add(call.copy(id = emittedId))
                }
            }

            addCalls(msg.toolCalls)
            var j = i + 1
            var sawResult = false
            while (j < messages.size) {
                val next = messages[j]
                when {
                    next.role == "tool" -> {
                        val id = keyToId[next.toolCallId]
                        if (id != null && id !in results) {
                            results[id] = next
                            sawResult = true
                        }
                        // 未知 id 的结果：孤儿，丢弃。
                        j++
                    }
                    next.role == "assistant" && next.toolCalls.isNotEmpty() -> {
                        if (sawResult) break
                        addCalls(next.toolCalls)
                        if (next.content.isNotBlank()) {
                            if (text.isNotEmpty()) text.append('\n')
                            text.append(next.content)
                        }
                        if (next.reasoningContent.isNotBlank()) reasoning.append(next.reasoningContent)
                        j++
                    }
                    next.role == "assistant" -> {
                        if (sawResult) break
                        if (next.content.isNotBlank()) {
                            if (text.isNotEmpty()) text.append('\n')
                            text.append(next.content)
                        }
                        if (next.reasoningContent.isNotBlank()) reasoning.append(next.reasoningContent)
                        j++
                    }
                    // 插在工具调用与结果之间的 system/developer 消息：先挂起，等本组结果落完再补回，
                    // 否则 tool 结果会与 assistant(tool_calls) 断链触发上游 400/11148。
                    next.role == "system" -> {
                        deferred.add(next)
                        j++
                    }
                    else -> break
                }
            }
            val kept = calls.filter { it.id in results }
            if (kept.isNotEmpty()) {
                out.add(
                    ChatMessage(
                        role = "assistant",
                        content = text.toString(),
                        reasoningContent = reasoning.toString(),
                        toolCalls = kept,
                    ),
                )
                for (call in kept) {
                    val r = results.getValue(call.id)
                    out.add(ChatMessage(role = "tool", content = r.content, toolCallId = call.id, name = r.name))
                }
                out.addAll(deferred)
            } else if (text.isNotBlank() || reasoning.isNotBlank()) {
                out.add(ChatMessage(role = "assistant", content = text.toString(), reasoningContent = reasoning.toString()))
                out.addAll(deferred)
            } else {
                out.addAll(deferred)
            }
            i = j
            continue
        }
        out.add(msg)
        i++
    }
    return out
}
