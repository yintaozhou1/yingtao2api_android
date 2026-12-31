package com.all.yt.ui

import com.all.yt.data.GatewayLog
import org.junit.Assert.assertEquals
import org.junit.Test

class LogEffortTest {
    private val dark = cherryPalette(true)
    private val light = cherryPalette(false)

    @Test
    fun effortRoundTripsThroughJson() {
        val log = GatewayLog(effort = "high", model = "kimi-k3.2-flash-max")
        val restored = GatewayLog.fromJson(log.toJson())
        assertEquals("high", restored.effort)
        assertEquals("", GatewayLog.fromJson(org.json.JSONObject()).effort)
    }

    @Test
    fun effortColorMatchesRequiredLevels() {
        assertEquals(dark.red, effortColor("low", dark))
        assertEquals(dark.yellow, effortColor("medium", dark))
        assertEquals(dark.blue, effortColor("high", dark))
        assertEquals(dark.green, effortColor("xhigh", dark))
        assertEquals(dark.green, effortColor("extra_high", dark))
        assertEquals(dark.purple, effortColor("max", dark))
        assertEquals(dark.yellow, effortColor("", dark))
        assertEquals(dark.yellow, effortColor("unknown", dark))
        assertEquals(light.red, effortColor("LOW", light))
    }

    @Test
    fun effortLabelNormalizesAliases() {
        assertEquals("xhigh", effortLabel("extra_high"))
        assertEquals("high", effortLabel(" HIGH "))
        assertEquals("unknown", effortLabel("unknown"))
    }
}
