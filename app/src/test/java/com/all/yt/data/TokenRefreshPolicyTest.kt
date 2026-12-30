package com.all.yt.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenRefreshPolicyTest {
    private val now = 1_000_000_000_000L

    @Test
    fun refreshesWhenExpiryWithinTenMinutes() {
        assertTrue(
            TokenRefreshPolicy.needsRefresh(
                now = now,
                accessToken = "a",
                refreshToken = "r",
                expiresAt = now + 9 * 60_000L,
                tokenRefreshedAt = 0L,
            ),
        )
        assertFalse(
            TokenRefreshPolicy.needsRefresh(
                now = now,
                accessToken = "a",
                refreshToken = "r",
                expiresAt = now + 11 * 60_000L,
                tokenRefreshedAt = 0L,
            ),
        )
    }

    @Test
    fun refreshesExpiredOrEmptyAccessToken() {
        assertTrue(TokenRefreshPolicy.needsRefresh(now, "a", "r", expiresAt = now - 1, tokenRefreshedAt = 0L))
        assertTrue(TokenRefreshPolicy.needsRefresh(now, "", "r", expiresAt = now + 3_600_000L, tokenRefreshedAt = now))
    }

    @Test
    fun opaqueTokenRefreshesOnFallbackInterval() {
        // expiresAt 未知（0）：登录后 30 分钟内不续期，超过后兜底续期一次。
        assertFalse(TokenRefreshPolicy.needsRefresh(now, "opaque", "r", expiresAt = 0L, tokenRefreshedAt = now - 29 * 60_000L))
        assertTrue(TokenRefreshPolicy.needsRefresh(now, "opaque", "r", expiresAt = 0L, tokenRefreshedAt = now - 31 * 60_000L))
        assertTrue(TokenRefreshPolicy.needsRefresh(now, "opaque", "r", expiresAt = 0L, tokenRefreshedAt = 0L))
    }

    @Test
    fun noRefreshWithoutRefreshTokenAndForceWins() {
        assertFalse(TokenRefreshPolicy.needsRefresh(now, "a", "", expiresAt = now - 1, tokenRefreshedAt = 0L))
        assertFalse(TokenRefreshPolicy.needsRefresh(now, "a", "", expiresAt = now - 1, tokenRefreshedAt = 0L, force = true))
        assertTrue(TokenRefreshPolicy.needsRefresh(now, "a", "r", expiresAt = now + 3_600_000L, tokenRefreshedAt = now, force = true))
    }
}
