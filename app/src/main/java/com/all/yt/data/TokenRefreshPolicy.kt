package com.all.yt.data

/**
 * Token 续期时机判定（纯逻辑，可单测）。
 *
 * 三种输入形态：
 *  - access/refresh 都齐全且有 expiresAt（JWT 或上游返回的到期时间）：到期前 [LEAD_MS] 开始续期；
 *  - 到期时间未知（不透明令牌，expiresAt = 0）：按上次续期时间每 [OPAQUE_REFRESH_INTERVAL_MS] 兜底续期一次；
 *  - accessToken 为空但 refreshToken 还在：立即续期。
 */
internal object TokenRefreshPolicy {
    /** 到期前多久开始续期：10 分钟。 */
    const val LEAD_MS = 10 * 60_000L
    /** 不透明令牌（无 expiresAt）的兜底续期间隔：30 分钟。 */
    const val OPAQUE_REFRESH_INTERVAL_MS = 30 * 60_000L
    /** 需重登账号自动恢复的最小间隔：30 分钟（与 15 分钟维护扫描对齐，每 2 轮回试一次）。 */
    const val RELOGIN_RECOVERY_INTERVAL_MS = 30 * 60_000L

    fun needsRefresh(
        now: Long,
        accessToken: String,
        refreshToken: String,
        expiresAt: Long,
        tokenRefreshedAt: Long,
        force: Boolean = false,
    ): Boolean {
        if (refreshToken.isBlank()) return false
        if (force) return true
        if (accessToken.isBlank()) return true
        if (expiresAt > 0L) return expiresAt <= now + LEAD_MS
        // 到期时间未知：按上次续期/登录时间做低频兜底续期。
        return tokenRefreshedAt <= 0L || now - tokenRefreshedAt >= OPAQUE_REFRESH_INTERVAL_MS
    }
}
