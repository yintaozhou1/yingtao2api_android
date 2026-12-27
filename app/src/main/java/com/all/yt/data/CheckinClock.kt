package com.all.yt.data

import java.time.Instant
import java.time.ZoneId

/**
 * 签到自然日。
 *
 * 四渠道的上游活动都按北京时间（Asia/Shanghai）翻天，本地记录必须用同一时区，
 * 否则在 UTC 机器上跨天判断会偏 8 小时。
 */
internal object CheckinClock {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 进程内缓存当前自然日，最多 60 秒后过期，兼顾跨天准确性与读取开销。 */
    @Volatile private var cachedDay: String = ""
    @Volatile private var cachedAt: Long = 0L

    fun today(): String {
        val now = System.currentTimeMillis()
        val cached = cachedDay
        if (cached.isNotEmpty() && now - cachedAt < 60_000L) return cached
        val day = dayOf(now)
        cachedDay = day
        cachedAt = now
        return day
    }

    // LocalDate.ofInstant 需要 API 34，本应用 minSdk 是 33；
    // Instant.atZone 从 API 26 起可用，效果相同。
    fun dayOf(millis: Long): String =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toString()
}

/** 本地记录的签到状态所属自然日。 */
internal fun Account.checkinDay(): String = CheckinClock.today()

/**
 * 账号是否已在 [day] 当天签到。
 *
 * 必须同时看 [lastCheckinDay]：只存 [Account.todayCheckedIn] 一个布尔值时，
 * 昨天的“已签到”会被当成今天的结论，跨天后就再也不会去签到。
 */
internal fun Account.checkedInOn(day: String): Boolean =
    todayCheckedIn && lastCheckinDay == day

/** 账号当天是否已经签到（按当前自然日判定）。 */
internal fun Account.isCheckedInToday(): Boolean = checkedInOn(CheckinClock.today())

/**
 * 当天是否已经拿到过一次上游签到状态。
 *
 * 有记录就说明今天已经查过上游，可以直接复用，不必再发状态查询。
 */
internal fun Account.hasCheckinStatusToday(): Boolean = lastCheckinDay == CheckinClock.today()
