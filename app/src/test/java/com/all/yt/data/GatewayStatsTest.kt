package com.all.yt.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayStatsTest {
    @Test
    fun cacheUnknownWhenAllPromptTokensAreUnknown() {
        val stats = GatewayStats(promptTokens = 1000, cachedTokens = 0, cacheUnknownPromptTokens = 1000)
        assertTrue(stats.cacheUnknown)
    }

    @Test
    fun cacheKnownWhenSomePromptTokensWereReported() {
        val stats = GatewayStats(promptTokens = 1000, cachedTokens = 800, cacheUnknownPromptTokens = 0)
        assertFalse(stats.cacheUnknown)
        assertEquals(0.8, stats.cacheHitRate, 0.0001)
    }

    @Test
    fun partialUnknownIsNotTreatedAsUnknown() {
        val stats = GatewayStats(promptTokens = 1000, cachedTokens = 500, cacheUnknownPromptTokens = 400)
        assertFalse(stats.cacheUnknown)
    }

    @Test
    fun cacheUnknownRoundTripsThroughJson() {
        val stats = GatewayStats(promptTokens = 1000, cachedTokens = 0, cacheUnknownPromptTokens = 1000)
        val restored = GatewayStats.fromJson(JSONObject(stats.toJson().toString()))
        assertEquals(1000L, restored.cacheUnknownPromptTokens)
        assertTrue(restored.cacheUnknown)
    }
}
