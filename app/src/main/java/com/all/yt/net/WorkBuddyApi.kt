package com.all.yt.net

import android.net.Uri
import com.all.yt.data.Account
import com.all.yt.data.AppRepository
import com.all.yt.data.AuthSession
import com.all.yt.data.Channel
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.CheckinResult
import com.all.yt.data.CheckinStatus
import com.all.yt.data.ModelInfo
import com.all.yt.data.QuotaSnapshot
import com.all.yt.data.WorkBuddyToken
import com.all.yt.data.jwtExpMs
import com.all.yt.data.jwtIatMs
import com.all.yt.data.sha256Hex
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

data class WorkBuddyProduct(
    val channel: Channel,
    val endpoint: String,
    val apiDomain: String,
    val productCode: String,
    val attributionName: String,
    val userAgent: String,
    val clientVersion: String,
    val pluginVersion: String,
    val platform: String,
    val appendSessionParams: Boolean,
)

object WorkBuddyApi {
    private val CN = WorkBuddyProduct(
        channel = Channel.WORKBUDDY_CN,
        endpoint = "https://copilot.tencent.com",
        apiDomain = "copilot.tencent.com",
        productCode = "codebuddy",
        attributionName = "CodeBuddy",
        userAgent = "CodeBuddyIDE/1.106.1",
        clientVersion = "1.106.1",
        pluginVersion = "",
        platform = "ide",
        appendSessionParams = false,
    )

    private val INTL = WorkBuddyProduct(
        channel = Channel.WORKBUDDY_INTL,
        endpoint = "https://www.workbuddy.ai",
        apiDomain = "www.workbuddy.ai",
        productCode = "workbuddy",
        attributionName = "WorkBuddy",
        userAgent = "WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/5.5.2",
        clientVersion = "5.5.2",
        pluginVersion = "5.5.2",
        platform = "workbuddy-ai",
        appendSessionParams = true,
    )

    fun product(channel: String): WorkBuddyProduct? = when (channel) {
        Channel.WORKBUDDY_CN.id -> CN
        Channel.WORKBUDDY_INTL.id -> INTL
        else -> null
    }

    private const val AUTH_STATE_PATH = "/v2/plugin/auth/state"
    private const val AUTH_TOKEN_PATH = "/v2/plugin/auth/token"
    private const val LOGIN_ACCOUNT_PATH = "/v2/plugin/login/account"
    private const val AUTH_REFRESH_PATH = "/v2/plugin/auth/token/refresh"
    private const val CONFIG_PATH = "/v3/config"
    private const val CHAT_PATH = "/v2/chat/completions"
    private const val CODE_TOKEN_NOT_READY = 11217
    private const val CODE_ACCOUNT_NOT_READY = 12151

    suspend fun startAuth(channel: Channel): AuthSession {
        val p = product(channel.id) ?: error("不支持的 WorkBuddy 渠道")
        val headers = mapOf(
            "X-Domain" to p.apiDomain,
            "X-No-Authorization" to "true",
            "X-No-User-Id" to "true",
            "X-No-Enterprise-Id" to "true",
            "X-No-Department-Info" to "true",
            "User-Agent" to p.userAgent,
            "Accept" to "application/json",
        )
        val result = Http.request("POST", "${p.endpoint}$AUTH_STATE_PATH?platform=${Http.encode(p.platform)}", headers, "", 10_000, 10_000)
        if (result.code != 200) throw ApiException(result.code, result.body, "获取授权链接失败（HTTP ${result.code}）")
        val root = JSONObject(result.body)
        val data = root.optJSONObject("data") ?: error("授权响应缺少 data")
        val state = data.optString("state")
        var authUrl = data.optString("authUrl")
        if (state.isBlank() || authUrl.isBlank()) error("授权响应缺少 state 或 authUrl")
        if (p.appendSessionParams) {
            authUrl = runCatching {
                val builder = Uri.parse(authUrl).buildUpon()
                if (p.pluginVersion.isNotBlank()) builder.appendQueryParameter("version", p.pluginVersion)
                builder.appendQueryParameter("loginSessionId", UUID.randomUUID().toString())
                builder.build().toString()
            }.getOrDefault(authUrl)
        }
        return AuthSession(state = state, authUrl = authUrl)
    }

    suspend fun pollToken(channel: Channel, state: String): WorkBuddyToken? {
        val p = product(channel.id) ?: error("不支持的 WorkBuddy 渠道")
        val headers = mapOf(
            "X-No-Authorization" to "true",
            "User-Agent" to p.userAgent,
            "Accept" to "application/json",
        )
        val url = "${p.endpoint}$AUTH_TOKEN_PATH?state=${Http.encode(state)}"
        val result = Http.request("GET", url, headers, null, 10_000, 60_000)
        val root = runCatching { JSONObject(result.body) }.getOrNull()
        val code = root?.optInt("code", 0) ?: 0
        if (code == CODE_TOKEN_NOT_READY) return null
        if (result.code != 200 || root == null) {
            throw ApiException(result.code, result.body, "轮询登录状态失败（HTTP ${result.code}）")
        }
        if (code != 0 && code != 200) {
            throw ApiException(result.code, result.body, root.optString("message").ifBlank { "登录失败 code=$code" })
        }
        val data = root.optJSONObject("data") ?: return null
        return parseToken(data)
    }

    suspend fun pollAccount(channel: Channel, state: String, token: WorkBuddyToken): JSONObject? {
        val p = product(channel.id) ?: error("不支持的 WorkBuddy 渠道")
        val headers = mapOf(
            "X-Domain" to token.domain.ifBlank { p.apiDomain },
            "Authorization" to "Bearer ${token.accessToken}",
            "X-No-User-Id" to "true",
            "X-No-Enterprise-Id" to "true",
            "User-Agent" to p.userAgent,
            "Accept" to "application/json",
        )
        val url = "${p.endpoint}$LOGIN_ACCOUNT_PATH?state=${Http.encode(state)}"
        val result = Http.request("GET", url, headers, null, 10_000, 60_000)
        val root = runCatching { JSONObject(result.body) }.getOrNull()
        val code = root?.optInt("code", 0) ?: 0
        if (code == CODE_ACCOUNT_NOT_READY) return null
        if (result.code != 200 || root == null) return null
        if (code != 0 && code != 200) return null
        return root.optJSONObject("data")
    }

    suspend fun refresh(account: Account): Account {
        val p = product(account.channel) ?: error("不支持的 WorkBuddy 渠道")
        if (account.refreshToken.isBlank()) throw ApiException(401, "", "缺少 refresh_token，请重新登录")
        val headers = mutableMapOf(
            "X-Domain" to account.domain.ifBlank { p.apiDomain },
            "User-Agent" to p.userAgent,
            "Authorization" to "Bearer ${account.accessToken}",
            "X-Refresh-Token" to account.refreshToken,
            "X-Auth-Refresh-Source" to "ide-main",
            "Accept" to "application/json",
        )
        headers.putAll(identityHeaders(account))
        if (account.enterpriseId.isNotBlank()) {
            headers["X-Enterprise-Id"] = account.enterpriseId
            headers["X-Tenant-Id"] = account.enterpriseId
        }
        val result = Http.request("POST", "${p.endpoint}$AUTH_REFRESH_PATH", headers, "", 15_000, 60_000)
        val root = runCatching { JSONObject(result.body) }.getOrNull()
        val code = root?.optInt("code", 0) ?: 0
        val message = root?.optString("message").orEmpty()
        if (result.code == 401 || result.code == 403 || code == 401 || code == 403) {
            throw ApiException(401, result.body, "登录态已过期，请重新登录")
        }
        if (result.code != 200 || root == null || (code != 0 && code != 200)) {
            throw ApiException(result.code, result.body, message.ifBlank { "刷新令牌失败（HTTP ${result.code}）" })
        }
        val data = root.optJSONObject("data") ?: throw ApiException(result.code, result.body, "刷新响应缺少 data")
        val token = parseToken(data)
        return account.copy(
            accessToken = token.accessToken,
            refreshToken = token.refreshToken.ifBlank { account.refreshToken },
            expiresAt = token.expiresAt,
            refreshExpiresAt = token.refreshExpiresAt.takeIf { it > 0 } ?: account.refreshExpiresAt,
            domain = token.domain.ifBlank { account.domain.ifBlank { p.apiDomain } },
            needsRelogin = false,
        )
    }

    suspend fun fetchAccountInfo(account: Account): Account {
        val p = product(account.channel) ?: return account
        val result = Http.get("${p.endpoint}$LOGIN_ACCOUNT_PATH?state=", authHeaders(account))
        val root = runCatching { JSONObject(result.body) }.getOrNull() ?: return account
        val data = root.optJSONObject("data") ?: return account
        return account.copy(
            userId = data.optString("uid").ifBlank { data.optString("userId").ifBlank { account.userId } },
            nickname = data.optString("nickname").ifBlank { account.nickname },
            enterpriseId = data.optString("enterpriseId").ifBlank { account.enterpriseId },
        )
    }

    suspend fun fetchModels(account: Account, includeFallback: Boolean): List<ModelInfo> {
        val p = product(account.channel) ?: error("不支持的 WorkBuddy 渠道")
        val baseHeaders = authHeaders(account) + mapOf(
            "X-Product" to "SaaS",
            "X-Product-Code" to p.productCode,
        )
        val scopedRoot = runCatching {
            val result = Http.get("${p.endpoint}/console/enterprises/personal/models", baseHeaders)
            if (result.code == 200) JSONObject(result.body) else null
        }.getOrNull()
        val configRoot = runCatching {
            val result = Http.get("${p.endpoint}$CONFIG_PATH", authHeaders(account))
            if (result.code == 200) JSONObject(result.body) else null
        }.getOrNull()
        val online = parseModelsFromConfigs(account.channel, listOfNotNull(scopedRoot, configRoot))
        if (online.isNotEmpty()) return online
        return if (includeFallback) fallbackModels(account.channel) else emptyList()
    }

    suspend fun checkinStatus(account: Account): CheckinStatus {
        val p = product(account.channel) ?: error("不支持的 WorkBuddy 渠道")
        val result = Http.postJson(
            "${p.endpoint}/v2/billing/meter/checkin-activity-status",
            authHeaders(account) + mapOf("X-Product" to "SaaS", "X-Product-Code" to p.productCode),
            "{}",
            30_000,
        )
        val root = runCatching { JSONObject(result.body) }.getOrNull()
            ?: throw ApiException(result.code, result.body, "签到状态响应不是 JSON（HTTP ${result.code}）")
        val code = root.optInt("code", -1)
        if (result.code != 200 || code != 0) {
            throw ApiException(result.code, result.body, root.optString("message").ifBlank { "查询签到状态失败" })
        }
        val data = root.optJSONObject("data")
            ?: throw ApiException(result.code, result.body, "签到状态响应缺少 data")
        val active = data.optBoolean("active", true)
        val todayCheckedIn = data.optBoolean("today_checked_in", false)
        return CheckinStatus(
            active = active,
            todayCheckedIn = todayCheckedIn,
            dailyCredit = data.optDouble("daily_credit", data.optDouble("today_credit", 0.0)).takeIf { it.isFinite() } ?: 0.0,
            totalCredits = data.optDouble("total_credits", 0.0).takeIf { it.isFinite() } ?: 0.0,
            streakDays = data.optInt("streak_days", 0),
            claimable = active && !todayCheckedIn,
            message = when {
                !active -> "签到活动未开启"
                todayCheckedIn -> "今日已签到"
                else -> data.optString("activity_name").ifBlank { "可签到" }
            },
        )
    }

    suspend fun checkin(account: Account, knownStatus: CheckinStatus? = null): CheckinResult {
        val p = product(account.channel) ?: error("不支持的 WorkBuddy 渠道")
        // 调用方已经查过今日状态时直接用，不再多打一次状态请求。
        if (knownStatus?.todayCheckedIn == true) {
            return CheckinResult(
                ok = true,
                alreadyCheckedIn = true,
                credit = 0.0,
                streakDays = knownStatus.streakDays,
                message = "今日已签到",
            )
        }
        val result = Http.postJson(
            "${p.endpoint}/v2/billing/meter/daily-checkin",
            authHeaders(account) + mapOf("X-Product" to "SaaS", "X-Product-Code" to p.productCode),
            "{}",
            30_000,
        )
        val root = runCatching { JSONObject(result.body) }.getOrNull()
            ?: return CheckinResult(false, message = "签到响应不是 JSON（HTTP ${result.code}）")
        if (result.code !in 200..299) {
            return CheckinResult(false, message = root.optString("message").ifBlank { "签到失败（HTTP ${result.code}）" })
        }
        val code = root.optInt("code", -1)
        val message = root.optString("message").ifBlank { root.optString("msg") }
        val data = root.optJSONObject("data")
        return when (code) {
            0 -> {
                if (data == null) {
                    CheckinResult(false, message = "签到响应缺少 data")
                } else {
                    CheckinResult(
                        ok = true,
                        credit = data.optDouble("credit", Double.NaN).takeIf { it.isFinite() }
                            ?: data.optDouble("today_credit", 0.0).takeIf { it.isFinite() } ?: 0.0,
                        streakDays = data.optInt("streak_days", 0),
                        message = data.optString("message").ifBlank { message.ifBlank { "签到成功" } },
                    )
                }
            }
            10001, 1001 -> CheckinResult(true, alreadyCheckedIn = true, message = message.ifBlank { "今日已签到" })
            1002 -> CheckinResult(false, message = message.ifBlank { "当前账号没有签到资格" })
            1003 -> CheckinResult(false, message = message.ifBlank { "签到活动已结束" })
            else -> CheckinResult(false, message = message.ifBlank { "签到失败 code=$code" })
        }
    }

    suspend fun chat(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult {
        val p = product(account.channel) ?: error("不支持的 WorkBuddy 渠道")
        val started = System.currentTimeMillis()
        val conversationSeed = (request.promptCacheKey ?: request.sessionKey).trim()
        val headers = chatHeaders(account, model.modelId, conversationSeed)
        val body = buildChatBody(model, request, p)
        val accumulator = OpenAiSseAccumulator(onDelta)
        try {
            Http.withSse(
                "${p.endpoint}$CHAT_PATH",
                headers,
                body.toString(),
                15_000,
                readTimeoutMs = timeoutMs,
            ) { connection ->
                // 按 socket 字节到达刷新空闲计时：只发心跳不给正文时也能断开并触发切号；
                // 收到 [DONE] 立即停止，不等上游迟迟关闭 TCP。
                val watchdog = Http.IdleWatchdog(idleTimeoutMs.toLong().coerceAtLeast(10_000L)) {
                    runCatching { connection.disconnect() }
                }
                try {
                    watchdog.start()
                    SseReader.read(watchdog.wrap(connection.inputStream)) { frame ->
                        accumulator.feed(frame)
                        !accumulator.isTerminal
                    }
                    if (watchdog.timedOut && !resultTerminated(accumulator)) {
                        throw java.net.SocketTimeoutException("上游 SSE 空闲超过 ${idleTimeoutMs / 1000}s 未产出新数据")
                    }
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: ApiException) {
            val classified = OpenAiSseAccumulator.classifyUpstreamFailure(
                runCatching { JSONObject(e.responseBody).opt("code") }.getOrNull(),
                e.responseBody,
                e.statusCode,
            )
            val detailMessage = e.message
            if (classified != e.statusCode || detailMessage.isNullOrBlank() || detailMessage.startsWith("上游 HTTP")) {
                throw ApiException(classified, e.responseBody, detailMessage ?: Http.extractErrorMessage(e.responseBody), e.retryAfterMs)
            }
            throw e
        }
        val result = accumulator.result(started, account.channel, model.modelId, account.id)
        if (!accumulator.sawAnyFrame) {
            return result.copy(ok = false, error = "上游返回空响应", statusCode = 502)
        }
        return result
    }

    private fun resultTerminated(acc: OpenAiSseAccumulator): Boolean = acc.isTerminal

    /** 账号可用额度：POST /v2/billing/meter/get-user-resource，汇总未过期资源包的剩余量。 */
    suspend fun fetchQuotaSnapshot(account: Account): QuotaSnapshot? {
        val p = product(account.channel) ?: return null
        val result = runCatching {
            Http.postJson(
                "${p.endpoint}/v2/billing/meter/get-user-resource",
                authHeaders(account) + mapOf("X-Product" to "SaaS", "X-Product-Code" to p.productCode),
                "{}",
                30_000,
            )
        }.getOrNull() ?: return null
        if (result.code != 200) return null
        val root = runCatching { JSONObject(result.body) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val accounts = root.optJSONObject("data")?.optJSONObject("Response")?.optJSONObject("Data")?.optJSONArray("Accounts") ?: return null
        val totals = LinkedHashMap<String, Double>()
        var sawAny = false
        val now = System.currentTimeMillis()
        for (i in 0 until accounts.length()) {
            val item = accounts.optJSONObject(i) ?: continue
            sawAny = true
            val status = item.optInt("Status", 0)
            val expiredAt = parseTime(item.optString("ExpiredTime"))
            val deductionEnd = item.optLong("DeductionEndTime", 0L)
            val active = status != 3 && (expiredAt == 0L || now < expiredAt) && (deductionEnd <= 0L || now < deductionEnd)
            if (!active) continue
            val u = item.optString("CapacityUnit").ifBlank { item.optString("OriginUnit") }
            val normalizedUnit = if (u.contains("token", ignoreCase = true)) "tokens" else "credits"
            totals[normalizedUnit] = (totals[normalizedUnit] ?: 0.0) + readPreciseNumber(item, "CycleCapacityRemain")
        }
        if (!sawAny) return null
        if (totals.isEmpty()) return QuotaSnapshot(0.0, "credits", ChannelApi.formatQuota(0.0, "credits"))
        val primaryUnit = if (totals.containsKey("credits")) "credits" else "tokens"
        val primaryAmount = totals[primaryUnit] ?: 0.0
        val text = buildString {
            append(ChannelApi.formatQuota(primaryAmount, primaryUnit))
            for ((unit, amount) in totals) {
                if (unit == primaryUnit || amount <= 0.0) continue
                append(" + ").append(ChannelApi.formatQuota(amount, unit))
            }
        }
        return QuotaSnapshot(primaryAmount, primaryUnit, text)
    }

    private fun readPreciseNumber(source: JSONObject, baseKey: String): Double {
        val precise = source.opt("${baseKey}Precise")
        when (precise) {
            is Number -> if (precise.toDouble().isFinite()) return precise.toDouble()
            is String -> precise.toDoubleOrNull()?.let { if (it.isFinite()) return it }
        }
        return source.optDouble(baseKey, 0.0).takeIf { it.isFinite() } ?: 0.0
    }

    private fun parseToken(data: JSONObject): WorkBuddyToken {
        val access = data.optString("accessToken").ifBlank { data.optString("access_token") }
        if (access.isBlank()) error("令牌响应缺少 accessToken")
        val refresh = data.optString("refreshToken").ifBlank { data.optString("refresh_token") }
        var expires = parseTime(data.opt("expiresAt"))
        if (expires <= 0L) {
            val expiresIn = data.optLong("expiresIn", data.optLong("expires_in", 0L))
            if (expiresIn > 0) {
                val base = jwtIatMs(access).takeIf { it > 0 } ?: System.currentTimeMillis()
                expires = base + expiresIn * 1000L
            }
        }
        if (expires <= 0L) expires = jwtExpMs(access)
        var refreshExpires = parseTime(data.opt("refreshExpiresAt"))
        if (refreshExpires <= 0L) {
            val refreshIn = data.optLong("refreshExpiresIn", data.optLong("refresh_expires_in", 0L))
            if (refreshIn > 0) refreshExpires = System.currentTimeMillis() + refreshIn * 1000L
        }
        return WorkBuddyToken(
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expires,
            refreshExpiresAt = refreshExpires,
            domain = data.optString("domain"),
        )
    }

    private fun parseTime(value: Any?): Long = when (value) {
        null -> 0L
        is Number -> {
            val n = value.toLong()
            if (n > 1_000_000_000_000L) n else n * 1000L
        }
        is String -> {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) 0L
            else trimmed.toLongOrNull()?.let { if (it > 1_000_000_000_000L) it else it * 1000L }
                ?: runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()
                ?: runCatching {
                    LocalDateTime.parse(trimmed.replace(" ", "T"))
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }.getOrNull()
                ?: 0L
        }
        else -> 0L
    }

    private fun identityHeaders(account: Account): Map<String, String> {
        val uid = account.userId
        val headers = mutableMapOf<String, String>()
        if (uid.isNotBlank()) {
            headers["X-User-Id"] = uid
            headers["X-Machine-ID"] = sha256Hex("wb2a:machine:$uid").take(36)
            headers["X-Session-ID"] = sha256Hex("wb2a:session:$uid").take(36)
        }
        return headers
    }

    private fun authHeaders(account: Account): Map<String, String> {
        val p = product(account.channel) ?: return emptyMap()
        val headers = mutableMapOf(
            "Authorization" to "Bearer ${account.accessToken}",
            "X-Domain" to account.domain.ifBlank { p.apiDomain },
            "X-Product-Code" to p.productCode,
            "User-Agent" to p.userAgent,
            "Accept" to "application/json",
        )
        if (account.userId.isNotBlank()) headers["X-User-Id"] = account.userId
        if (account.enterpriseId.isNotBlank()) {
            headers["X-Enterprise-Id"] = account.enterpriseId
            headers["X-Tenant-Id"] = account.enterpriseId
        }
        return headers
    }

    private fun userAgentForModel(account: Account, modelId: String): String {
        val p = product(account.channel) ?: return ""
        if (p.channel == Channel.WORKBUDDY_INTL) {
            return when {
                modelId.startsWith("gpt-") || modelId.startsWith("gemini-") || modelId.startsWith("claude-") ->
                    "WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/5.5.2"
                modelId.startsWith("glm-") || modelId.startsWith("hy") || modelId.startsWith("kimi-") || modelId.startsWith("minimax-") ->
                    "WorkBuddy/5.5.2 WorkBuddy/5.5.2 CLI/5.5.2"
                else -> p.userAgent
            }
        }
        return p.userAgent
    }

    private fun chatHeaders(account: Account, modelId: String, conversationSeed: String = ""): Map<String, String> {
        val p = product(account.channel) ?: error("不支持的 WorkBuddy 渠道")
        val headers = mutableMapOf(
            "Authorization" to "Bearer ${account.accessToken}",
            "X-Domain" to account.domain.ifBlank { p.apiDomain },
            "X-Product-Code" to p.productCode,
            "X-Agent-Purpose" to "conversation",
            "X-IDE-Name" to p.attributionName,
            "X-IDE-Type" to p.attributionName,
            "X-IDE-Version" to p.clientVersion,
            "X-Product" to p.attributionName,
            "User-Agent" to userAgentForModel(account, modelId),
            "Accept" to "text/event-stream",
        )
        headers.putAll(identityHeaders(account))
        // 会话 ID 由 prompt_cache_key / 会话种子稳定派生：同一对话跨轮不变，
        // 不再像旧实现那样每次请求生成新的 X-Conversation-ID 打断上游会话与缓存。
        val conversationId = if (conversationSeed.isNotBlank()) canonicalUuid(conversationSeed) else UUID.randomUUID().toString()
        if (p.channel == Channel.WORKBUDDY_INTL) {
            val messageId = UUID.randomUUID().toString()
            val requestId = UUID.randomUUID().toString().replace("-", "")
            val traceId = randomHex(32)
            val spanId = randomHex(16)
            val parentSpanId = randomHex(16)
            headers.putAll(
                mapOf(
                    "Origin" to "https://www.workbuddy.ai",
                    "Referer" to "https://www.workbuddy.ai/",
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-CodeBuddy-Request" to "1",
                    "X-Agent-Intent" to "craft",
                    "X-Agent-Type" to "main",
                    "X-Agent-Runtime" to "local-agent",
                    "X-Private-Data" to "true",
                    "X-Conversation-ID" to conversationId,
                    "X-Conversation-Message-ID" to messageId,
                    "X-Conversation-Request-ID" to messageId,
                    "X-Request-ID" to requestId,
                    "X-Root-Request-ID" to messageId,
                    "X-Trace-ID" to traceId,
                    "traceparent" to "00-$traceId-$spanId-01",
                    "b3" to "$traceId-$spanId-1-$parentSpanId",
                    "X-B3-TraceId" to traceId,
                    "X-B3-SpanId" to spanId,
                    "X-B3-ParentSpanId" to parentSpanId,
                    "X-B3-Sampled" to "1",
                ),
            )
        } else {
            // 对齐上游 Node channel-pack：国内版同样默认携带稳定的 X-Conversation-ID。
            headers["X-Conversation-ID"] = conversationId
            headers["X-Conversation-Message-ID"] = UUID.randomUUID().toString()
            headers["X-Conversation-Request-ID"] = UUID.randomUUID().toString()
        }
        return headers
    }

    private fun canonicalUuid(seed: String): String {
        val trimmed = seed.trim()
        if (trimmed.matches(Regex("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) {
            return trimmed.lowercase()
        }
        val h = sha256Hex("wb-conv:$trimmed")
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-4${h.substring(13, 16)}-a${h.substring(17, 20)}-${h.substring(20, 32)}"
    }

    private fun buildChatBody(model: ModelInfo, request: ChatRequest, p: WorkBuddyProduct): JSONObject {
        val messages = JSONArray()
        // 国际版上游硬性要求首条为 system prompt，否则 400 code=11128 "first message is not system prompt"（已用真实 token 实测）。
        if (p.channel == Channel.WORKBUDDY_INTL && (request.messages.isEmpty() || request.messages.first().role != "system")) {
            messages.put(JSONObject().put("role", "system").put("content", "You are a helpful assistant."))
        }
        request.messages.forEach { msg ->
            val obj = JSONObject()
            obj.put("role", msg.role)
            if (msg.rawContentJson != null) {
                obj.put("content", JSONArray(msg.rawContentJson))
            } else {
                obj.put("content", msg.content)
            }
            if (msg.reasoningContent.isNotBlank()) obj.put("reasoning_content", msg.reasoningContent)
            if (msg.toolCalls.isNotEmpty()) {
                val calls = JSONArray()
                msg.toolCalls.forEach { call ->
                    calls.put(
                        JSONObject()
                            .put("id", call.id)
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject().put("name", call.name).put("arguments", call.arguments),
                            ),
                    )
                }
                obj.put("tool_calls", calls)
            }
            if (msg.toolCallId.isNotBlank()) obj.put("tool_call_id", msg.toolCallId)
            if (msg.name.isNotBlank()) obj.put("name", msg.name)
            messages.put(obj)
        }
        val body = JSONObject()
        body.put("model", model.modelId)
        body.put("messages", messages)
        body.put("stream", true)
        val cacheKey = (request.promptCacheKey ?: request.sessionKey).trim()
        if (cacheKey.isNotEmpty()) body.put("prompt_cache_key", cacheKey)
        val sendTools = request.toolChoice != "none"
        if (sendTools && request.tools.isNotEmpty()) {
            val tools = JSONArray()
            request.tools.forEach { tool ->
                val parameters = runCatching { JSONObject(tool.parametersJson) }.getOrElse { JSONObject("{\"type\":\"object\",\"properties\":{}}") }
                tools.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", tool.name)
                                .put("description", tool.description)
                                .put("parameters", parameters),
                        ),
                )
            }
            body.put("tools", tools)
            request.toolChoice?.takeIf { it == "auto" || it == "required" }?.let { body.put("tool_choice", it) }
            request.parallelToolCalls?.let { body.put("parallel_tool_calls", it) }
        }
        request.temperature?.let { body.put("temperature", it) }
        request.topP?.let { body.put("top_p", it) }
        request.maxTokens?.let { body.put("max_tokens", it) }
        if (request.stop.isNotEmpty()) body.put("stop", JSONArray(request.stop))
        val efforts = model.reasoningEfforts
        val effort = request.reasoningEffort?.takeIf { it.isNotBlank() }
            ?: model.defaultEffort
        if (!effort.isNullOrBlank() && (efforts.isEmpty() || efforts.contains(effort))) {
            body.put("reasoning_effort", effort)
        }
        if (model.modelId.startsWith("deepseek-") || model.modelId.contains("deepseek", true)) {
            body.put("thinking", JSONObject().put("type", "enabled"))
        }
        return body
    }

    private fun parseModelsFromConfigs(channel: String, roots: List<JSONObject>): List<ModelInfo> {
        val metaById = LinkedHashMap<String, JSONObject>()
        val promotions = HashMap<String, Double>()
        val preferredIds = LinkedHashSet<String>()
        val bannerIds = LinkedHashSet<String>()
        for (root in roots) {
            val data = root.optJSONObject("data") ?: continue
            data.optJSONArray("models")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isNotBlank() && !metaById.containsKey(id)) metaById[id] = obj
                }
            }
            promotions.putAll(parsePromotions(data))
            data.optJSONArray("agents")?.let { agents ->
                for (i in 0 until agents.length()) {
                    val agent = agents.optJSONObject(i) ?: continue
                    val name = agent.optString("name")
                    if (name != "cli" && name != "craft") continue
                    val models = agent.optJSONArray("models") ?: continue
                    for (j in 0 until models.length()) {
                        val id = models.optString(j)
                        if (id.isNotBlank()) preferredIds.add(id)
                    }
                }
            }
            data.optJSONObject("productFeaturesConfig")
                ?.optJSONObject("ModelTrialBanner")
                ?.optJSONArray("banners")
                ?.let { banners ->
                    for (i in 0 until banners.length()) {
                        val target = banners.optJSONObject(i)?.optString("targetModelId").orEmpty()
                        if (target.isNotBlank()) bannerIds.add(target)
                    }
                }
        }
        val result = LinkedHashMap<String, ModelInfo>()
        fun push(id: String) {
            if (id.isBlank() || id == "auto" || id == "default" || result.containsKey(id)) return
            val meta = metaById[id]
            if (!isChatModel(id, meta)) return
            val baseRate = parseRate(meta?.opt("credits"))
            val promo = promotions[id]
            val effectiveRate = promo ?: baseRate ?: 1.0
            val contextWindow = meta?.optInt("maxInputTokens", 0) ?: 0
            val maxOutput = meta?.optInt("maxOutputTokens", 0) ?: 0
            val reasoning = meta?.optJSONObject("reasoning")
            val efforts = reasoning?.optJSONArray("supportedEfforts")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val defaultEffort = reasoning?.optString("defaultEffort")?.takeIf { it.isNotBlank() }
            result[id] = ModelInfo(
                channel = channel,
                modelId = id,
                displayName = meta?.optString("name")?.ifBlank { null } ?: id,
                contextWindow = contextWindow,
                maxOutputTokens = maxOutput,
                supportsImages = meta?.optBoolean("supportsImages", false) ?: false,
                multiplier = effectiveRate,
                originalMultiplier = if (promo != null && baseRate != null && baseRate > promo + 0.0001) baseRate else null,
                reasoningEfforts = efforts,
                defaultEffort = defaultEffort,
                fetchedAt = System.currentTimeMillis(),
            )
        }
        preferredIds.forEach { push(it) }
        metaById.keys.forEach { push(it) }
        bannerIds.forEach { push(it) }
        return result.values.toList()
    }

    private fun isChatModel(id: String, meta: JSONObject?): Boolean {
        if (id.startsWith("nes-") || id.startsWith("completion-") || id.startsWith("codewise-")) return false
        if (meta?.optBoolean("supportsExtra", false) == true) return false
        val maxOutput = meta?.optInt("maxOutputTokens", 0) ?: 0
        if (maxOutput in 1..256) return false
        val tags = meta?.optJSONArray("tags")
        if (tags != null) {
            for (i in 0 until tags.length()) if (tags.optString(i) == "text-to-image") return false
        }
        return true
    }

    private fun parsePromotions(data: JSONObject): Map<String, Double> {
        val result = HashMap<String, Double>()
        val promotions = data.optJSONArray("modelPromotions") ?: return result
        for (i in 0 until promotions.length()) {
            val promo = promotions.optJSONObject(i) ?: continue
            if (promo.optBoolean("enabled", true).not()) continue
            val discount = promo.optJSONObject("discount") ?: continue
            val factor = if (discount.has("factor")) discount.optDouble("factor", 1.0) else null
            val rate = if (factor == 0.0) 0.0 else parseRate(discount.opt("discountedCredits")) ?: continue
            if (rate == 0.0 && factor != 0.0) continue
            val ids = promo.optJSONArray("modelIds") ?: continue
            for (j in 0 until ids.length()) {
                val id = ids.optString(j)
                if (id.isNotBlank()) result[id] = rate
            }
        }
        return result
    }

    private fun parseRate(value: Any?): Double? {
        if (value is Number) return value.toDouble().takeIf { it.isFinite() && it >= 0 }
        if (value !is String) return null
        val text = value.trim()
        val m = Regex("^(?:x(\\d+(?:\\.\\d+)?))", RegexOption.IGNORE_CASE).find(text)
            ?: Regex("^(\\d+(?:\\.\\d+)?)x", RegexOption.IGNORE_CASE).find(text)
            ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    private fun fallbackModels(channel: String): List<ModelInfo> = FALLBACK.map { m ->
        ModelInfo(
            channel = channel,
            modelId = m.id,
            displayName = m.name,
            contextWindow = m.contextWindow,
            maxOutputTokens = m.maxOutputTokens,
            supportsImages = true,
            multiplier = 1.0,
            reasoningEfforts = m.efforts,
            defaultEffort = m.defaultEffort,
            billingNote = AppRepository.FALLBACK_NOTE,
            fetchedAt = System.currentTimeMillis(),
        )
    }

    private data class FallbackModel(
        val id: String,
        val name: String,
        val contextWindow: Int,
        val maxOutputTokens: Int,
        val efforts: List<String> = emptyList(),
        val defaultEffort: String? = null,
    )

    private val FALLBACK = listOf(
        FallbackModel("default-model", "Auto", 176000, 24000),
        FallbackModel("fast-model", "Fast", 200000, 32000, listOf("medium")),
        FallbackModel("balanced-model", "Balanced", 256000, 32000, listOf("medium")),
        FallbackModel("primary-model", "Primary", 272000, 72000, listOf("high")),
        FallbackModel("deep-model", "Deep", 176000, 24000),
        FallbackModel("hy4std", "Hy4", 960000, 64000, listOf("high"), "high"),
        FallbackModel("hy4flash-free", "Hy4 flash", 960000, 64000, listOf("high"), "high"),
        FallbackModel("hy4flash", "Hy4 flash", 960000, 64000, listOf("high"), "high"),
        FallbackModel("hy4-preview-f", "Hy4 preview", 1000000, 64000, listOf("high"), "high"),
        FallbackModel("hy4-preview", "Hy4 preview", 1000000, 64000, listOf("high"), "high"),
        FallbackModel("hy3", "Hy3", 192000, 64000, listOf("low", "high"), "high"),
        FallbackModel("deepseek-v4.1-flash", "Deepseek-V4.1-Flash", 1000000, 128000, listOf("high"), "high"),
        FallbackModel("deepseek-v4.1-flash-sg", "Deepseek-V4.1-Flash", 1000000, 128000, listOf("high"), "high"),
        FallbackModel("gpt-6-astra", "GPT-6-Astra", 1000000, 128000, listOf("low", "medium", "high", "xhigh", "max"), "high"),
        FallbackModel("gpt-5.6-sol", "GPT-5.6-Sol", 1000000, 128000, listOf("low", "medium", "high", "xhigh", "max"), "high"),
        FallbackModel("gpt-5.6-terra", "GPT-5.6-Terra", 1000000, 128000, listOf("low", "medium", "high", "xhigh", "max"), "high"),
        FallbackModel("gpt-5.6-luna", "GPT-5.6-Luna", 1000000, 128000, listOf("low", "medium", "high", "xhigh", "max"), "high"),
        FallbackModel("gpt-5.5", "GPT-5.5", 1000000, 128000, listOf("low", "medium", "high", "xhigh"), "high"),
        FallbackModel("gpt-5.4", "GPT-5.4", 272000, 72000, listOf("low", "medium", "high", "xhigh"), "high"),
        FallbackModel("gpt-5.3-codex", "GPT-5.3-Codex", 272000, 0, listOf("medium")),
        FallbackModel("gemini-3.5-flash", "Gemini-3.5-Flash", 1000000, 65536, listOf("medium")),
        FallbackModel("glm-5.3", "GLM-5.3", 1000000, 48000, listOf("low", "high", "max"), "high"),
        FallbackModel("glm-5.2", "GLM-5.2", 1000000, 48000, listOf("high", "xhigh"), "high"),
        FallbackModel("kimi-k3", "Kimi-K3", 1000000, 32000, listOf("medium")),
        FallbackModel("kimi-k2.8-preview", "Kimi-K2.8-Preview", 1000000, 32000, listOf("low", "high", "max"), "high"),
        FallbackModel("kimi-k2.6", "Kimi-K2.6", 256000, 32000, listOf("medium")),
    )

    private fun randomHex(length: Int): String {
        val bytes = ByteArray((length + 1) / 2)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }.take(length)
    }
}
