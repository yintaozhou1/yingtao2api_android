package com.all.yt.net

import com.all.yt.data.ChatDelta
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TraeV3HoldTest {
    private fun history(role: String): JSONObject {
        val msg = JSONObject().put("role", role)
        val history = JSONObject().put(
            "messages",
            JSONObject().put("raw_messages", JSONArray().put(msg)),
        )
        return JSONObject().put("history_data", history)
    }

    private fun textOf(deltas: List<ChatDelta>): String =
        deltas.filter { it.content.isNotEmpty() }.joinToString("") { it.content }

    @Test
    fun shortThoughtHoldReleasesAfterTwoSecondsOnNextThought() {
        var now = 0L
        val deltas = ArrayList<ChatDelta>()
        val stream = TraeV3.V3Stream(true, setOf("weather"), { deltas.add(it) }, { now })
        stream.consume("history", history("user"))
        now = 100
        stream.consume("thought", JSONObject().put("thought", "短前言"))
        assertTrue(deltas.isEmpty())

        now = 500
        stream.consume("thought", JSONObject().put("thought", "续"))
        assertTrue("2 秒内仍应扣住短前言", deltas.isEmpty())

        now = 2_100
        stream.consume("thought", JSONObject().put("thought", "放行"))
        assertEquals("短前言续放行", textOf(deltas))
        assertEquals(2_100L, stream.firstDeltaAt)
    }

    @Test
    fun longThoughtStillFlushesImmediately() {
        var now = 0L
        val deltas = ArrayList<ChatDelta>()
        val stream = TraeV3.V3Stream(true, setOf("weather"), { deltas.add(it) }, { now })
        stream.consume("history", history("user"))
        stream.consume("thought", JSONObject().put("thought", "x".repeat(160)))
        assertEquals(160, textOf(deltas).length)
    }

    @Test
    fun withoutToolsThoughtIsNotHeld() {
        var now = 0L
        val deltas = ArrayList<ChatDelta>()
        val stream = TraeV3.V3Stream(false, emptySet(), { deltas.add(it) }, { now })
        stream.consume("thought", JSONObject().put("thought", "直接输出"))
        assertEquals("直接输出", textOf(deltas))
    }
}
