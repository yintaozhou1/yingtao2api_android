package com.all.yt.net

import com.all.yt.data.Account
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatToolCall
import com.all.yt.data.ModelInfo
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TraeV3ContextFitTest {
    private val limit = TraeV3.INPUT_MAX_BYTES - 1024

    private fun joined(flat: TraeV3.Flat): String =
        if (flat.system.isNotBlank()) "${flat.system}\n\n${flat.prompt}" else flat.prompt

    private fun assertFits(messages: List<ChatMessage>): TraeV3.Flat {
        val flat = checkNotNull(TraeV3.fitFlat(messages))
        val prompt = joined(flat)
        val account = Account(channel = "trae", userId = "100000000000000001", accessToken = "tok")
        val model = ModelInfo(
            channel = "trae", modelId = "kimi-k3.2-flash", displayName = "kimi-k3.2-flash", function = "solo_agent",
        )
        val body = checkNotNull(TraeV3.buildTaskBody(
            account, model, ChatRequest(messages = messages),
            conv = "conv-1", deviceId = "123456789012345", machineId = "m", flat = flat,
        ))
        val userInput = body.getJSONObject("user_input")
        assertEquals(prompt, userInput.getJSONArray("messages").getJSONObject(0).getString("text_content"))
        val query = userInput.getString("query")
        assertEquals(query, body.getString("query"))
        assertEquals(prompt, JSONArray(query).getJSONObject(0).getJSONObject("data").getString("content"))
        val size = TraeV3.inputSizeForPrompt(prompt)
        assertTrue("user_input $size exceeds $limit", size <= limit)
        assertEquals(size, TraeV3.inputSize(body))
        assertTrue(TraeV3.inputSize(body) <= TraeV3.INPUT_MAX_BYTES)
        return flat
    }

    @Test
    fun smallConversationIsUnchangedWithMultimodalTextAndJsonEscapes() {
        val messages = listOf(
            ChatMessage("system", "系统规则"),
            ChatMessage("developer", "开发者规则"),
            ChatMessage("user", rawContentJson = """[{"type":"text","text":"读 \"文件\"\n路径 C:\\中文😀</tag>"},{"type":"image_url"}]"""),
        )
        val original = checkNotNull(TraeV3.flatten(messages))
        val flat = assertFits(messages)
        assertEquals("系统规则\n\n开发者规则", flat.system)
        assertEquals(original.system, flat.system)
        assertEquals(original.prompt, flat.prompt)
        assertTrue(flat.prompt.contains("\"文件\"\n路径 C:\\中文😀</tag>\n[图片]"))
        assertFalse(flat.prompt.contains("已省略"))
        assertFalse(flat.prompt.contains("已截断"))
        val fullPrompt = joined(original)
        val exactFit = checkNotNull(TraeV3.fitFlat(messages, limit = TraeV3.inputSizeForPrompt(fullPrompt)))
        assertEquals(fullPrompt, joined(exactFit))
    }

    @Test
    fun retainsLargestContinuousSuffixWithinBudget() {
        val messages = List(10) { i ->
            ChatMessage(if (i % 2 == 0) "user" else "assistant", "turn-${i}:" + "x".repeat(20 * 1024))
        }
        assertTrue(TraeV3.inputSizeForPrompt(joined(checkNotNull(TraeV3.flatten(messages)))) > TraeV3.INPUT_MAX_BYTES)
        val flat = assertFits(messages)
        assertTrue(flat.prompt.startsWith("[较早的 4 条对话已省略"))
        assertTrue(flat.prompt.endsWith(messages.last().content))
        val suffix = checkNotNull(TraeV3.flatten(messages.takeLast(6))).prompt
        assertEquals(suffix, flat.prompt.substringAfter("\n\n"))
    }

    @Test
    fun restoresInitialUserWithoutDisplacingRecentMessages() {
        val messages = listOf(
            ChatMessage("system", "保留系统指令"),
            ChatMessage("user", "初始任务：写一个解析器"),
            ChatMessage("assistant", "过长的旧回复:" + "x".repeat(140 * 1024)),
            ChatMessage("user", "最后要求：补充测试"),
        )
        val flat = assertFits(messages)
        assertEquals("保留系统指令", flat.system)
        assertEquals(
            "[较早的 1 条对话已省略，以适配 TRAE 上下文上限]\n\nUser: 初始任务：写一个解析器\n\nUser: 最后要求：补充测试",
            flat.prompt,
        )
    }

    @Test
    fun singleOversizedMessageKeepsBothEndsWithoutSplittingEmoji() {
        val messages = listOf(ChatMessage("user", "消息开头|" + "😀".repeat(75 * 1024) + "|消息结尾"))
        val prompt = joined(assertFits(messages))
        val marker = "\n…[中间部分已截断]…\n"
        assertTrue(prompt.startsWith("User: 消息开头|"))
        assertTrue(prompt.endsWith("|消息结尾"))
        assertTrue(prompt.contains(marker))
        assertTrue(prompt.substringBefore(marker).endsWith("😀"))
        assertTrue(prompt.substringAfter(marker).startsWith("😀"))
    }

    @Test
    fun oversizedSystemTruncatesEvenWithoutConversationAndKeepsLastMessageWhenPresent() {
        val system = ChatMessage("system", "系统开头|" + "规".repeat(100 * 1024) + "|系统结尾")
        val systemOnly = joined(assertFits(listOf(system)))
        assertTrue(systemOnly.startsWith("系统开头|"))
        assertTrue(systemOnly.endsWith("|系统结尾\n\n"))
        assertTrue(systemOnly.contains("[中间部分已截断]"))
        val withUser = joined(assertFits(listOf(system, ChatMessage("user", "最新消息"))))
        assertTrue(withUser.startsWith("系统开头|"))
        assertTrue(withUser.contains("[中间部分已截断]"))
        assertTrue(withUser.endsWith("User: 最新消息"))
    }

    @Test
    fun suffixNeverSplitsMatchedToolCallAndResult() {
        val messages = listOf(
            ChatMessage("assistant", "旧消息:" + "x".repeat(140 * 1024)),
            ChatMessage("assistant", "x".repeat(100 * 1024), toolCalls = listOf(ChatToolCall("c1", "lookup"))),
            ChatMessage("tool", "工具结果:" + "y".repeat(35 * 1024), toolCallId = "c1"),
            ChatMessage("user", "最后一条"),
        )
        val withoutPair = assertFits(messages)
        assertTrue(withoutPair.prompt.startsWith("[较早的 3 条对话已省略"))
        assertFalse(withoutPair.prompt.contains("call_id=c1"))
        assertTrue(withoutPair.prompt.endsWith("User: 最后一条"))

        val withPair = assertFits(messages.toMutableList().apply { this[1] = this[1].copy(content = "查一下") })
        assertTrue(withPair.prompt.startsWith("[较早的 1 条对话已省略"))
        assertTrue(withPair.prompt.contains("Assistant called tool lookup (call_id=c1)"))
        assertTrue(withPair.prompt.contains("Tool result (call_id=c1, name=lookup):\n工具结果:"))
    }

    @Test
    fun oversizedSystemKeepsWholeLatestToolPairWhenItFitsOnItsOwn() {
        val output = "工具输出:" + "x".repeat(90 * 1024)
        val messages = listOf(
            ChatMessage("system", "系统开头|" + "规".repeat(100 * 1024)),
            ChatMessage("assistant", toolCalls = listOf(ChatToolCall("c1", "lookup"))),
            ChatMessage("tool", output, toolCallId = "c1"),
        )
        val prompt = joined(assertFits(messages))
        assertTrue(prompt.startsWith("系统开头|"))
        assertTrue(prompt.contains("[中间部分已截断]"))
        assertTrue(prompt.contains("Assistant called tool lookup (call_id=c1)"))
        assertTrue(prompt.endsWith("Tool result (call_id=c1, name=lookup):\n$output"))
    }

    @Test
    fun oversizedLatestToolResultIsTruncatedInsteadOfDroppingTheTurn() {
        val messages = listOf(
            ChatMessage("assistant", toolCalls = listOf(ChatToolCall("c1", "lookup"))),
            ChatMessage("tool", "输出开头|" + "x".repeat(300 * 1024) + "|输出结尾", toolCallId = "c1"),
        )
        val prompt = joined(assertFits(messages))
        assertTrue(prompt.contains("Assistant called tool lookup (call_id=c1)"))
        assertTrue(prompt.contains("Tool result (call_id=c1, name=lookup):\n输出开头|"))
        assertTrue(prompt.contains("[中间部分已截断]"))
        assertTrue(prompt.endsWith("|输出结尾"))
    }
}
