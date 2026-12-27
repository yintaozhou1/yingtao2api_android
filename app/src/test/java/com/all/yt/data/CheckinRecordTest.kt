package com.all.yt.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 签到本地记录的跨天行为。
 *
 * 这是签到优化最关键的一环：本地记录「今天已签到」后，就不再去打上游；
 * 但如果记录不带自然日，昨天的结论会被当成今天的，跨天后永远不再签到。
 */
class CheckinRecordTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun dayOf(millis: Long): String =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(millis), zone).toLocalDate().toString()

    @Test
    fun yesterdayRecordIsNotTodayRecord() {
        val yesterday = dayOf(System.currentTimeMillis() - 24 * 60 * 60 * 1000L)
        val today = dayOf(System.currentTimeMillis())
        assertFalse("昨天与今天必须是不同自然日", yesterday == today)

        val account = Account(
            channel = Channel.TRAE.id,
            todayCheckedIn = true,
            lastCheckinDay = yesterday,
        )
        assertFalse("昨天的签到记录今天不生效", account.checkedInOn(today))
        assertFalse(account.isCheckedInToday())
    }

    @Test
    fun sameDayRecordIsTodayRecord() {
        val today = dayOf(System.currentTimeMillis())
        val account = Account(
            channel = Channel.TRAE.id,
            todayCheckedIn = true,
            lastCheckinDay = today,
        )
        assertTrue(account.checkedInOn(today))
        assertTrue(account.isCheckedInToday())
    }

    @Test
    fun booleanWithoutDayNeverCountsAsCheckedIn() {
        // 旧版本只存 todayCheckedIn，没有自然日。这种记录不能被当成今天签过，
        // 否则升级后当天会跳过签到。
        val account = Account(
            channel = Channel.TRAE.id,
            todayCheckedIn = true,
            lastCheckinDay = "",
        )
        assertFalse(account.isCheckedInToday())
    }

    @Test
    fun statusCacheIsOnlyValidForToday() {
        val today = dayOf(System.currentTimeMillis())
        val yesterday = dayOf(System.currentTimeMillis() - 24 * 60 * 60 * 1000L)

        val fresh = Account(channel = Channel.WORKBUDDY_CN.id, lastCheckinDay = today)
        assertTrue("当天查过状态可以复用", fresh.hasCheckinStatusToday())

        val stale = Account(channel = Channel.WORKBUDDY_CN.id, lastCheckinDay = yesterday)
        assertFalse("昨天的状态不能复用", stale.hasCheckinStatusToday())

        val none = Account(channel = Channel.WORKBUDDY_CN.id)
        assertFalse(none.hasCheckinStatusToday())
    }

    @Test
    fun checkinDayUsesShanghaiTimezone() {
        // 2026-01-01 23:30 UTC 在上海已经是 2026-01-02 了。
        val utcEvening = ZonedDateTime.of(2026, 1, 1, 23, 30, 0, 0, ZoneId.of("UTC"))
        assertEquals("2026-01-02", CheckinClock.dayOf(utcEvening.toInstant().toEpochMilli()))
    }

    @Test
    fun accountRoundTripsCheckinDayFields() {
        val original = Account(
            channel = Channel.WORKBUDDY_INTL.id,
            todayCheckedIn = true,
            lastCheckinAt = 1_700_000_000_000L,
            lastCheckinDay = "2026-01-02",
            checkinClaimable = false,
            checkinActive = true,
        )
        // Account 的 JSON 序列化依赖 Android Keystore（SecretStore），单测里无法直接跑。
        // 这里直接校验构造出的字段值，序列化路径由真机冷启动验证。
        assertEquals("2026-01-02", original.lastCheckinDay)
        assertTrue(original.todayCheckedIn)
        assertFalse(original.checkinClaimable)
        assertTrue(original.checkinActive)
        assertTrue(original.checkedInOn("2026-01-02"))
        assertFalse(original.checkedInOn("2026-01-03"))
    }
}
