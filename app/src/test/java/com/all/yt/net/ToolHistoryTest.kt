package com.all.yt.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolHistoryTest {
    private fun fc(callId: String, name: String = "shell", args: String = "{}") =
        JSONObject().put("type", "function_call").put("call_id", callId).put("name", name).put("arguments", args)

    private fun fco(callId: String, output: String = "ok") =
        JSONObject().put("type", "function_call_output").put("call_id", callId).put("output", output)

    private fun user(text: String) =
        JSONObject().put("type", "message").put("role", "user").put("content", text)

    @Test
    fun mergesParallelFunctionCallsIntoOneAssistantMessage() {
        val input = JSONArray()
            .put(user("go"))
            .put(fc("c1"))
            .put(fc("c2"))
            .put(fco("c1", "r1"))
            .put(fco("c2", "r2"))
        val body = JSONObject().put("input", input)
        val messages = normalizeToolHistory(responsesInputToMessages(body))
        // user, assistant(tool_calls c1+c2), tool(c1), tool(c2)
        assertEquals(4, messages.size)
        assertEquals("user", messages[0].role)
        assertEquals("assistant", messages[1].role)
        assertEquals(listOf("c1", "c2"), messages[1].toolCalls.map { it.id })
        assertEquals("tool", messages[2].role)
        assertEquals("c1", messages[2].toolCallId)
        assertEquals("r1", messages[2].content)
        assertEquals("tool", messages[3].role)
        assertEquals("c2", messages[3].toolCallId)
    }

    @Test
    fun dropsOrphanToolResultsAndMissingResults() {
        val input = JSONArray()
            .put(user("go"))
            .put(fco("ghost", "orphan"))
            .put(fc("c1"))
            .put(fco("c1", "r1"))
            .put(fc("c2")) // 无结果
            .put(user("next"))
        val messages = normalizeToolHistory(responsesInputToMessages(JSONObject().put("input", input)))
        assertEquals(4, messages.size)
        assertEquals("assistant", messages[1].role)
        assertEquals(listOf("c1"), messages[1].toolCalls.map { it.id })
        assertEquals("tool", messages[2].role)
        assertEquals("user", messages[3].role)
    }

    @Test
    fun keepsSystemMessageBetweenCallAndResultAfterToolResults() {
        val input = JSONArray()
            .put(user("go"))
            .put(fc("c1"))
            .put(JSONObject().put("type", "message").put("role", "developer").put("content", "hook context"))
            .put(fco("c1", "r1"))
            .put(user("next"))
        val messages = normalizeToolHistory(responsesInputToMessages(JSONObject().put("input", input)))
        // user, assistant(tool_calls), tool, system(deferred), user
        assertEquals(5, messages.size)
        assertEquals("assistant", messages[1].role)
        assertEquals("tool", messages[2].role)
        assertEquals("system", messages[3].role)
        assertEquals("hook context", messages[3].content)
        assertEquals("user", messages[4].role)
    }

    @Test
    fun deduplicatesRepeatedCallIds() {
        val input = JSONArray()
            .put(user("go"))
            .put(fc("dup"))
            .put(fc("dup"))
            .put(fco("dup", "r"))
        val messages = normalizeToolHistory(responsesInputToMessages(JSONObject().put("input", input)))
        val assistant = messages.first { it.role == "assistant" }
        assertEquals(1, assistant.toolCalls.size)
    }

    @Test
    fun preservesCustomToolCallAndOutput() {
        val input = JSONArray()
            .put(user("go"))
            .put(JSONObject().put("type", "custom_tool_call").put("call_id", "ct1").put("name", "apply_patch").put("input", "*** Begin Patch"))
            .put(JSONObject().put("type", "custom_tool_call_output").put("call_id", "ct1").put("output", "done"))
        val messages = normalizeToolHistory(responsesInputToMessages(JSONObject().put("input", input)))
        val assistant = messages.first { it.role == "assistant" }
        assertEquals("apply_patch", assistant.toolCalls.single().name)
        assertTrue(assistant.toolCalls.single().arguments.contains("Begin Patch"))
        assertEquals("tool", messages.last().role)
        assertEquals("ct1", messages.last().toolCallId)
    }

    @Test
    fun mergesPrecedingAssistantTextIntoAssistantToolCall() {
        val input = JSONArray()
            .put(user("go"))
            .put(JSONObject().put("type", "message").put("role", "assistant").put("content", "I will run it"))
            .put(fc("c1"))
            .put(fco("c1", "r1"))
        val messages = normalizeToolHistory(responsesInputToMessages(JSONObject().put("input", input)))
        assertEquals(3, messages.size)
        assertEquals("assistant", messages[1].role)
        assertEquals("I will run it", messages[1].content)
        assertEquals(listOf("c1"), messages[1].toolCalls.map { it.id })
    }

    @Test
    fun parallelToolCallsFlagIsTriState() {
        val body = JSONObject().put("model", "m").put("input", "hi")
        assertNull(body.optBooleanOrNull("parallel_tool_calls"))
        body.put("parallel_tool_calls", false)
        assertEquals(false, body.optBooleanOrNull("parallel_tool_calls"))
        body.put("parallel_tool_calls", JSONObject.NULL)
        assertNull(body.optBooleanOrNull("parallel_tool_calls"))
    }
}
