package com.all.yt.ui

import com.all.yt.data.ModelInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelFilterTest {
    private fun model(id: String, name: String = id, note: String = "") = ModelInfo(
        channel = "buddy",
        modelId = id,
        displayName = name,
        billingNote = note,
    )

    private val models = listOf(
        model("deepseek-v4-flash", "DeepSeek V4 Flash"),
        model("deepseek-v4-pro", "DeepSeek V4 Pro"),
        model("glm-5.3", "GLM-5.3"),
        model("kimi-k3-1", "Kimi K3-1", note = "内置兜底"),
    )

    @Test
    fun blankQueryReturnsAll() {
        assertEquals(models, filterModelsByQuery(models, ""))
        assertEquals(models, filterModelsByQuery(models, "   "))
    }

    @Test
    fun matchesDisplayNameCaseInsensitive() {
        val result = filterModelsByQuery(models, "deepseek")
        assertEquals(listOf("deepseek-v4-flash", "deepseek-v4-pro"), result.map { it.modelId })
        assertEquals(1, filterModelsByQuery(models, "GLM").size)
    }

    @Test
    fun matchesModelIdAndBillingNote() {
        assertEquals(listOf("kimi-k3-1"), filterModelsByQuery(models, "k3-1").map { it.modelId })
        assertEquals(listOf("kimi-k3-1"), filterModelsByQuery(models, "兜底").map { it.modelId })
    }

    @Test
    fun multipleTokensUseAndSemantics() {
        assertEquals(listOf("deepseek-v4-pro"), filterModelsByQuery(models, "deepseek pro").map { it.modelId })
        assertEquals(emptyList<String>(), filterModelsByQuery(models, "deepseek glm").map { it.modelId })
    }
}
