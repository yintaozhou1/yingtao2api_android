package com.all.yt.net

import com.all.yt.data.Account
import com.all.yt.data.Channel
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.CheckinResult
import com.all.yt.data.CheckinStatus
import com.all.yt.data.ModelInfo
import com.all.yt.data.QuotaSnapshot
import com.all.yt.data.jwtExpMs
import kotlinx.coroutines.CancellationException

object ChannelApi {
    suspend fun refreshAccount(account: Account): Account = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.refresh(account)
        Channel.TRAE.id -> TraeApi.refresh(account)
        Channel.RACCOON.id -> RaccoonApi.refresh(account)
        else -> throw IllegalArgumentException("不支持的渠道 ${account.channel}")
    }

    suspend fun fetchAccountInfo(account: Account): Account = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.fetchAccountInfo(account)
        Channel.TRAE.id -> TraeApi.fetchUserInfo(account)
        Channel.RACCOON.id -> RaccoonApi.fetchUserInfo(account)
        else -> account
    }

    suspend fun fetchModels(account: Account, includeFallback: Boolean): List<ModelInfo> = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.fetchModels(account, includeFallback)
        Channel.TRAE.id -> TraeApi.fetchModels(account, includeFallback)
        Channel.RACCOON.id -> RaccoonApi.fetchModels(account, includeFallback)
        else -> emptyList()
    }

    suspend fun checkinStatus(account: Account): CheckinStatus = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.checkinStatus(account)
        Channel.TRAE.id -> TraeApi.checkinStatus(account)
        Channel.RACCOON.id -> RaccoonApi.checkinStatus(account)
        else -> CheckinStatus()
    }

    /**
     * 发起签到。
     *
     * [knownStatus] 是调用方已经拿到的今日上游状态（可能是本地缓存，也可能是刚查过的）。
     * 传入后适配器不会再重复查询一次状态，直接用它决定是否发签到请求。
     * WorkBuddy / TRAE 的适配器都支持这个短路；Raccoon 用它避开那组昂贵的 web 活动查询。
     */
    suspend fun checkin(account: Account, knownStatus: CheckinStatus? = null): CheckinResult = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.checkin(account, knownStatus)
        Channel.TRAE.id -> TraeApi.checkin(account, knownStatus)
        Channel.RACCOON.id -> RaccoonApi.checkin(account, knownStatus)
        else -> CheckinResult(false, message = "不支持的渠道")
    }

    /** 账号当前可用额度快照（原始数值 + 展示文本）；失败返回 null。 */
    suspend fun fetchQuotaSnapshot(account: Account): QuotaSnapshot? = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.fetchQuotaSnapshot(account)
        Channel.TRAE.id -> TraeApi.fetchQuotaSnapshot(account)
        Channel.RACCOON.id -> RaccoonApi.fetchQuotaSnapshot(account)
        else -> null
    }

    /** 拉账号信息并顺带刷新可用额度。 */
    suspend fun fetchAccountWithQuota(account: Account): Account {
        val info = try {
            fetchAccountInfo(account)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            account
        }
        val snapshot = try {
            fetchQuotaSnapshot(info)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        return if (snapshot != null && snapshot.text.isNotBlank()) {
            info.copy(
                quotaText = snapshot.text,
                quotaValue = snapshot.amount,
                quotaUpdatedAt = System.currentTimeMillis(),
            )
        } else info
    }

    fun formatQuota(value: Double, unit: String): String {
        if (!value.isFinite() || value < 0.0) return ""
        val u = unit.trim().lowercase()
        if (u.contains("token")) {
            val text = when {
                value >= 1_000_000 -> String.format(java.util.Locale.US, "%.2fM", value / 1_000_000.0)
                value >= 1_000 -> String.format(java.util.Locale.US, "%.2fK", value / 1_000.0)
                else -> kotlin.math.round(value).toLong().toString()
            }
            return "$text tokens"
        }
        val rounded = kotlin.math.round(value * 100.0) / 100.0
        val text = if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
        return "$text 积分"
    }

    suspend fun chat(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult = when (account.channel) {
        Channel.WORKBUDDY_CN.id, Channel.WORKBUDDY_INTL.id -> WorkBuddyApi.chat(account, model, request, timeoutMs, onDelta, idleTimeoutMs)
        Channel.TRAE.id -> TraeApi.chat(account, model, request, timeoutMs, onDelta, idleTimeoutMs)
        Channel.RACCOON.id -> RaccoonApi.chat(account, model, request, timeoutMs, onDelta, idleTimeoutMs)
        else -> ChatResult(ok = false, error = "不支持的渠道", statusCode = 400)
    }

    /**
     * 从粘贴的任意文本（凭据 JSON / access_token=... 查询串 / key: value 行 / 两个 JWT / 单个 JWT）
     * 自动识别出 access_token 与 refresh_token 并构建账号。
     */
    suspend fun accountFromPastedToken(channel: Channel, rawInput: String): Account {
        val account = accountFromTokenLocal(channel, rawInput)
        return try {
            kotlinx.coroutines.withTimeout(10_000L) { fetchAccountInfo(account) }
        } catch (_: Throwable) {
            account
        }
    }

    /** 纯本地解析 Token 并构建账号（零网络请求，毫秒级），供先保存登录态后后台补资料使用。 */
    fun accountFromTokenLocal(channel: Channel, rawInput: String): Account {
        val parsed = com.all.yt.data.TokenImport.parse(rawInput)
            ?: error("未识别到 Token：请粘贴 access_token / refresh_token 的 JSON、两个 JWT 或单个 JWT")
        if (parsed.accessToken.isBlank()) {
            error("只识别到 refresh_token，缺少 access_token")
        }
        val token = parsed.accessToken.trim()
        val refresh = parsed.refreshToken.trim()
        val account = when (channel) {
            Channel.WORKBUDDY_CN, Channel.WORKBUDDY_INTL -> {
                val product = WorkBuddyApi.product(channel.id)!!
                Account(
                    channel = channel.id,
                    accessToken = token,
                    refreshToken = refresh,
                    expiresAt = parsed.expiresAt.takeIf { it > 0 } ?: jwtExpMs(token),
                    refreshExpiresAt = parsed.refreshExpiresAt.takeIf { it > 0 } ?: jwtExpMs(refresh),
                    domain = parsed.domain.ifBlank { product.apiDomain },
                    userId = parsed.userId.ifBlank { com.all.yt.data.jwtSub(token) },
                    nickname = parsed.nickname,
                    email = parsed.email,
                    phone = parsed.phone,
                    enterpriseId = parsed.enterpriseId,
                )
            }
            Channel.TRAE -> {
                val auth = TraeApi.startAuth()
                Account(
                    channel = channel.id,
                    accessToken = token,
                    refreshToken = refresh,
                    expiresAt = parsed.expiresAt.takeIf { it > 0 } ?: jwtExpMs(token),
                    refreshExpiresAt = parsed.refreshExpiresAt.takeIf { it > 0 } ?: jwtExpMs(refresh),
                    apiHost = TraeApi.OAUTH_HOST,
                    userId = parsed.userId.ifBlank { com.all.yt.data.jwtSub(token) },
                    nickname = parsed.nickname,
                    email = parsed.email,
                    phone = parsed.phone,
                    enterpriseId = parsed.enterpriseId,
                    machineId = parsed.machineId.ifBlank { auth.machineId },
                    deviceId = parsed.deviceId.ifBlank { auth.deviceId },
                )
            }
            Channel.RACCOON -> Account(
                channel = channel.id,
                accessToken = token,
                refreshToken = refresh,
                expiresAt = parsed.expiresAt.takeIf { it > 0 } ?: jwtExpMs(token),
                refreshExpiresAt = parsed.refreshExpiresAt.takeIf { it > 0 } ?: jwtExpMs(refresh),
                userId = parsed.userId.ifBlank { com.all.yt.data.jwtSub(token) },
                nickname = parsed.nickname,
                email = parsed.email,
                phone = parsed.phone,
                officeIdentity = parsed.officeIdentity,
            )
        }
        return account
    }
}
