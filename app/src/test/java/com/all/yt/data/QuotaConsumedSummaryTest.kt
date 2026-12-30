package com.all.yt.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaConsumedSummaryTest {
    private val fmt: (Double, String) -> String = { amount, unit ->
        val n = if (amount == amount.toLong().toDouble()) amount.toLong().toString() else amount.toString()
        if (unit.contains("token", ignoreCase = true)) "$n tokens" else "$n 积分"
    }

    @Test
    fun emptyListShowsPlaceholder() {
        val out = summarizeQuotaConsumed(emptyList(), fmt)
        assertEquals("—", out.value)
        assertEquals("停止网关后结算", out.caption)
    }

    @Test
    fun singleChannelShowsNameAndQuota() {
        val out = summarizeQuotaConsumed(listOf(QuotaConsumed("buddy", 120.0, "credits")), fmt)
        assertEquals("120 积分", out.value)
        assertEquals("WorkBuddy 国内版 120 积分", out.caption)
    }

    @Test
    fun multipleChannelsSumAndListEach() {
        val out = summarizeQuotaConsumed(
            listOf(
                QuotaConsumed("buddy", 120.0, "credits"),
                QuotaConsumed("trae", 30.5, "credits"),
            ),
            fmt,
        )
        assertEquals("150.5 积分", out.value)
        assertEquals("WorkBuddy 国内版 120 积分 · TRAE 30.5 积分", out.caption)
    }

    @Test
    fun differentUnitsAreNotMixed() {
        val out = summarizeQuotaConsumed(
            listOf(
                QuotaConsumed("buddy", 100.0, "credits"),
                QuotaConsumed("raccoon", 2000.0, "tokens"),
            ),
            fmt,
        )
        assertTrue(out.value.contains("+"))
        assertTrue(out.value.contains("积分"))
        assertTrue(out.value.contains("tokens"))
    }
}
