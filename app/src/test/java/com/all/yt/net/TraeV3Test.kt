package com.all.yt.net

import com.all.yt.data.Account
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatTool
import com.all.yt.data.ModelInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TraeV3Test {
    private fun account() = Account(channel = "trae", userId = "100000000000000001", accessToken = "tok")

    private fun model(id: String = "kimi-k3.2-flash", config: String = id, maxMode: Boolean = false) = ModelInfo(
        channel = "trae",
        modelId = id,
        displayName = id,
        function = "solo_agent",
        configName = config,
        maxMode = maxMode,
        reasoningEfforts = listOf("high", "extra_high", "max"),
    )

    private fun request(messages: List<ChatMessage> = listOf(ChatMessage(role = "user", content = "hi")), tools: List<ChatTool> = emptyList(), effort: String? = null) =
        ChatRequest(messages = messages, tools = tools, reasoningEffort = effort)

    private fun stream(
        events: List<Pair<String, String>>,
        declared: Set<String> = emptySet(),
        onDelta: (ChatDelta) -> Unit = {},
    ): TraeV3.V3Stream {
        val s = TraeV3.V3Stream(hasTools = declared.isNotEmpty(), declared = declared, onDelta = onDelta)
        for ((ev, data) in events) s.consume(ev, JSONObject(data))
        s.finishCalls()
        return s
    }

    @Test
    fun bodyPadsToolListToSixteenAndUsesBaseModelName() {
        val body = TraeV3.buildTaskBody(
            account(), model("kimi-k3.2-flash", "kimi-k3.2-flash", maxMode = true),
            request(tools = listOf(ChatTool("weather", "weather tool", "{\"type\":\"object\",\"properties\":{}}"))),
            conv = "", deviceId = "123456789012345", machineId = "m",
        )!!
        assertEquals("kimi-k3.2-flash", body.getString("model_name"))
        assertEquals("kimi-k3.2-flash", body.getString("config_name"))
        assertEquals("solo_agent", body.getString("function"))
        val available = body.getJSONArray("available_tool_list")
        assertEquals(16, available.length())
        assertEquals("client_weather", available.getString(0))
        assertTrue(available.getString(1).startsWith("client___trae_client_tool_slot_"))
        val tools = body.getJSONArray("mcp_tool_list").getJSONObject(0).getJSONArray("tools")
        assertEquals(16, tools.length())
        // user_input 里的文本是展开后的对话
        val prompt = body.getJSONObject("user_input").getJSONArray("messages").getJSONObject(0).getString("text_content")
        assertEquals("User: hi", prompt)
        // render_context.variables 是 JSON 字符串
        val vars = JSONObject(body.getJSONObject("render_context").getString("variables"))
        assertEquals(prompt, vars.getString("input"))
        assertEquals("kimi-k3.2-flash", vars.getString("powered_by"))
    }

    @Test
    fun bodyWithoutToolsStillPadsAndSetsEffort() {
        val body = TraeV3.buildTaskBody(
            account(), model(), request(effort = "xhigh"),
            conv = "conv-1", deviceId = "123456789012345", machineId = "m",
        )!!
        assertEquals(16, body.getJSONArray("available_tool_list").length())
        assertEquals("extra_high", body.getString("reasoning_effort_level"))
        assertEquals("conv-1", body.getString("conversation_id"))
    }

    @Test
    fun bodyDoesNotSendUnknownEffort() {
        val body = TraeV3.buildTaskBody(
            account(), model().copy(reasoningEfforts = listOf("low")), request(effort = "high"),
            conv = "", deviceId = "123456789012345", machineId = "m",
        )!!
        assertFalse(body.has("reasoning_effort_level"))
    }

    @Test
    fun streamReadsThoughtAsTextAndReasoningAndCompletes() {
        val deltas = ArrayList<ChatDelta>()
        val s = stream(
            listOf(
                "task_created" to "{\"task_id\":\"t1\"}",
                "thought" to "{\"reasoning_content\":\"think-1\"}",
                "thought" to "{\"thought\":\"Hel\"}",
                "thought" to "{\"thought\":\"lo\"}",
                "token_usage" to "{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}",
                "turn_completion" to "{\"task_completion\":true}",
            ),
            onDelta = { deltas.add(it) },
        )
        assertTrue(s.completed)
        assertEquals("Hello", s.text.toString())
        assertEquals("think-1", s.reasoning.toString())
        assertEquals("stop", s.finishReason.ifBlank { "stop" })
        assertEquals(14, s.usage.totalTokens)
        assertEquals("Hello", deltas.filter { it.content.isNotEmpty() }.joinToString("") { it.content })
    }

    @Test
    fun streamUnwrapsRunMcpCallsAndDropsSlotCalls() {
        val slot = "{\"toolcall_id\":\"s1\",\"tool_name\":\"client___trae_client_tool_slot_3\",\"arguments\":\"{}\"}"
        val mcp = "{\"toolcall_id\":\"c1\",\"tool_name\":\"run_mcp\",\"require_local_execution\":true," +
            "\"arguments\":\"{\\\"server_name\\\":\\\"client\\\",\\\"tool_name\\\":\\\"weather\\\",\\\"args\\\":{\\\"city\\\":\\\"Paris\\\"}}\"}"
        val second = "{\"toolcall_id\":\"c2\",\"tool_name\":\"client_weather\",\"arguments\":\"{\\\"city\\\":\\\"Rome\\\"}\"}"
        val s = stream(
            listOf(
                "thought" to "{\"thought\":\"ok\"}",
                "tool_call" to slot,
                "tool_call" to mcp,
                "tool_call" to second,
                "turn_completion" to "{\"finish_reason\":\"tool_use\"}",
            ),
            declared = setOf("weather"),
        )
        assertEquals(2, s.calls.size)
        assertEquals("weather", s.calls[0].name)
        assertEquals("Paris", JSONObject(s.calls[0].arguments).getString("city"))
        assertEquals("weather", s.calls[1].name)
        assertEquals("Rome", JSONObject(s.calls[1].arguments).getString("city"))
    }

    @Test
    fun streamMergesArgumentFragmentsAndIgnoresSubAgentEvents() {
        val s = stream(
            listOf(
                "thought" to "{\"thought\":\"mine\",\"parent_agent_run_id\":\"sub-1\"}",
                "tool_call" to "{\"toolcall_id\":\"c1\",\"tool_name\":\"run_mcp\",\"require_local_execution\":true,\"arguments\":\"{\\\"server_name\\\":\\\"client\\\",\\\"tool_name\\\":\\\"calc\\\",\\\"args\\\":\\\"{\\\\\\\"expr\\\\\\\":\\\\\\\"1\\\"}\"}",
                "tool_call" to "{\"toolcall_id\":\"c1\",\"tool_name\":\"run_mcp\",\"require_local_execution\":true,\"arguments\":\"{\\\"server_name\\\":\\\"client\\\",\\\"tool_name\\\":\\\"calc\\\",\\\"args\\\":\\\"+1\\\\\\\"}\\\"}\"}",
                "tool_call" to "{\"toolcall_id\":\"x\",\"tool_name\":\"weather\",\"require_local_execution\":false,\"arguments\":\"{}\"}",
                "thought" to "{\"thought\":\"visible\"}",
                "turn_completion" to "{\"task_completion\":true}",
            ),
            declared = setOf("calc", "weather"),
        )
        assertEquals("visible", s.text.toString())
        assertEquals(1, s.calls.size)
        assertEquals("calc", s.calls[0].name)
        assertEquals("1+1", JSONObject(s.calls[0].arguments).getString("expr"))
    }

    @Test
    fun streamTreatsNullParentAgentRunIdAsTopLevel() {
        // 真实事件里 parent_agent_run_id 常为 JSON null；Android org.json 的 optString 会返回字面量 "null"，
        // 误判成子代理事件而把整轮输出吞掉，导致「answered nothing」。
        val s = stream(
            listOf(
                "thought" to "{\"thought\":\"hi\",\"parent_agent_run_id\":null}",
                "tool_call" to "{\"toolcall_id\":\"c1\",\"tool_name\":\"weather\",\"parent_agent_run_id\":null,\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}",
                "turn_completion" to "{\"task_completion\":true,\"finish_reason\":\"tool_use\"}",
            ),
            declared = setOf("weather"),
        )
        assertEquals("hi", s.text.toString())
        assertEquals(1, s.calls.size)
        assertEquals("weather", s.calls[0].name)
    }

    @Test
    fun finishCallsReportsEmptyTurnWithUpstreamWording() {
        val empty = stream(listOf("turn_completion" to "{\"task_completion\":true}"))
        assertEquals("Trae's agent task answered nothing", empty.finishCalls())
        val unfinished = stream(listOf("turn_completion" to "{\"task_completion\":false}"))
        assertEquals("Trae's agent task ended its turn unfinished, with nothing said", unfinished.finishCalls())
        val ok = stream(listOf("thought" to "{\"thought\":\"ok\"}", "turn_completion" to "{\"task_completion\":true}"))
        assertNull(ok.finishCalls())
    }

    @Test
    fun streamReportsErrorAndMissingCompletion() {
        val err = stream(listOf("error" to "{\"code\":4026,\"message\":\"context too long\"}"))
        assertFalse(err.completed)
        assertEquals("4026", err.errorCode)
        assertEquals("context too long", err.errorMessage)

        val cut = stream(listOf("thought" to "{\"thought\":\"partial\"}"))
        assertFalse(cut.completed)
        assertEquals("partial", cut.text.toString())
    }

    @Test
    fun flattenCarriesSystemPromptAndToolHistory() {
        val flat = TraeV3.flatten(
            listOf(
                ChatMessage(role = "system", content = "rules"),
                ChatMessage(role = "user", content = "go"),
                ChatMessage(role = "assistant", content = "", toolCalls = listOf(com.all.yt.data.ChatToolCall("c1", "weather", "{\"city\":\"Rome\"}"))),
                ChatMessage(role = "tool", toolCallId = "c1", content = "sunny"),
            ),
        )
        assertNotNull(flat)
        assertEquals("rules", flat!!.system)
        assertTrue(flat.prompt.contains("User: go"))
        assertTrue(flat.prompt.contains("[Assistant called tool weather (call_id=c1)"))
        assertTrue(flat.prompt.contains("Tool result (call_id=c1, name=weather):\nsunny"))
    }

    @Test
    fun sealRoundTripsWithBaseKey() {
        val sealed = TraeV3.seal("{\"hello\":\"世界\"}", nowSec = 1_700_000_000L)
        assertEquals("1700000000", sealed.at)
        assertEquals(16, sealed.pin.length)
        // 用同一 BASE_KEY 解密，校验 nonce(12) ‖ ciphertext ‖ tag(16) 的封装
        val key = hexToBytes("6195f24ca4d430f8a4833de7db8dac37d148a084e7464a351ffa68585c16b955")
        val salt = hexToBytes(sealed.pin)
        for (i in 0 until 8) key[i] = (key[i].toInt() xor salt[i].toInt()).toByte()
        val raw = java.util.Base64.getDecoder().decode(sealed.body)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, raw.copyOfRange(0, 12)),
        )
        cipher.updateAAD("1700000000".toByteArray(Charsets.US_ASCII))
        val plain = cipher.doFinal(raw.copyOfRange(12, raw.size))
        assertEquals("{\"hello\":\"世界\"}", String(plain, Charsets.UTF_8))
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }
}
