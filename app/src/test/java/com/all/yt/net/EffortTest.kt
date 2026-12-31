package com.all.yt.net

import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatMessage
import com.all.yt.data.ModelInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class EffortTest {
    private val trae = ModelInfo(channel = "trae", modelId = "kimi-k3.2-flash-max", displayName = "Kimi")
    private val buddy = ModelInfo(channel = "buddy", modelId = "glm-5.3", displayName = "GLM", defaultEffort = "medium")
    private val noDefault = ModelInfo(channel = "buddy", modelId = "glm-5.3", displayName = "GLM")

    @Test
    fun chatRequestAcceptsEffortAliasesAndIgnoresJsonNull() {
        val body = JSONObject().put("reasoning_effort", "high")
        assertEquals("high", parseEffort(body))
        assertEquals("xhigh", parseEffort(JSONObject().put("reasoning_effort_level", "xhigh")))
        assertEquals("max", parseEffort(JSONObject().put("effort", "max")))
        assertEquals("low", parseEffort(JSONObject().put("reasoningEffort", "low")))
        assertEquals("medium", parseEffort(JSONObject().put("reasoning", JSONObject().put("effort", "medium"))))
        assertEquals("", parseEffort(JSONObject().put("reasoning_effort", JSONObject.NULL)))
        assertEquals("high", parseEffort(JSONObject().put("reasoning_effort", "high").put("reasoning", JSONObject().put("effort", "low"))))
        assertEquals("", parseEffort(JSONObject().put("reasoning_effort", JSONObject.NULL)))
    }

    @Test
    fun responsesPrefersNestedEffortButFallsBackToTopLevel() {
        assertEquals("high", parseEffort(JSONObject().put("reasoning", JSONObject().put("effort", "high")), preferResponses = true))
        assertEquals("max", parseEffort(JSONObject().put("reasoning_effort", "max"), preferResponses = true))
        assertEquals("xhigh", parseEffort(JSONObject().put("reasoning_effort_level", "xhigh"), preferResponses = true))
    }

    @Test
    fun resolveEffortUsesExplicitThenChannelDefaults() {
        val request = ChatRequest(messages = listOf(ChatMessage(role = "user", content = "hi")))
        assertEquals("high", resolveEffort("trae", noDefault, request))
        assertEquals("medium", resolveEffort("buddy", buddy, request))
        assertEquals("", resolveEffort("buddy", noDefault, request))
        assertEquals("low", resolveEffort("trae", noDefault, request.copy(reasoningEffort = "low")))
        assertEquals("max", resolveEffort("buddy", buddy, request.copy(reasoningEffort = "max")))
    }
}
