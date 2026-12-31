package com.all.yt.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

enum class Channel(
    val id: String,
    val displayName: String,
    val accentHex: String,
    val iconRes: Int,
) {
    WORKBUDDY_CN("buddy", "WorkBuddy 国内版", "#6C4DFF", com.all.yt.R.drawable.brand_wb_cn),
    WORKBUDDY_INTL("workbuddy", "WorkBuddy 国际版", "#0EC8A9", com.all.yt.R.drawable.brand_wb_intl),
    TRAE("trae", "TRAE", "#32F08C", com.all.yt.R.drawable.brand_trae),
    RACCOON("raccoon", "Raccoon 商汤", "#E86A33", com.all.yt.R.drawable.brand_raccoon);

    companion object {
        fun fromId(id: String): Channel? = entries.firstOrNull { it.id == id }
    }
}

data class Account(
    val id: String = UUID.randomUUID().toString(),
    val channel: String,
    val userId: String = "",
    val nickname: String = "",
    val phone: String = "",
    val email: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    val refreshExpiresAt: Long = 0L,
    val domain: String = "",
    val enterpriseId: String = "",
    val officeIdentity: String = "",
    val deviceId: String = "",
    val machineId: String = "",
    val apiHost: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = 0L,
    val disabled: Boolean = false,
    val needsRelogin: Boolean = false,
    val checkinStatus: String = "",
    val checkinDetail: String = "",
    val totalCredits: Double = 0.0,
    val dailyCredit: Double = 0.0,
    val streakDays: Int = 0,
    val todayCheckedIn: Boolean = false,
    val lastCheckinAt: Long = 0L,
    /**
     * 本地记录的上一次签到自然日（Asia/Shanghai，yyyy-MM-dd）。
     * 跨天后本地签到记录失效，避免拿昨天的“今日已签到”当今天的结论。
     */
    val lastCheckinDay: String = "",
    /**
     * 上游最近一次状态查询给出的“当前可签到”结论。
     * 与 [lastCheckinDay] 同步失效；用于决定是否需要再发一次签到请求。
     */
    val checkinClaimable: Boolean = false,
    /** 上游最近一次状态查询给出的“签到活动是否开启”。 */
    val checkinActive: Boolean = true,
    val useCount: Long = 0L,
    /** 上游账号可用额度（已格式化，如“1234 积分” / “12.3K tokens”）。 */
    val quotaText: String = "",
    val quotaUpdatedAt: Long = 0L,
    /** 最近一次成功读取的额度原始数值（用于签到前后变化计算；0 表示未知）。 */
    val quotaValue: Double = 0.0,
    /** 最近一次签到尝试观测到的积分变化与签到前后额度。 */
    val lastCheckinDelta: Double = 0.0,
    val lastCheckinBefore: Double = 0.0,
    val lastCheckinAfter: Double = 0.0,
    /** 原始密文仅在解密为空时用于原样写回，避免 Keystore 暂态故障抹掉旧密文。 */
    val accessTokenCipher: String = "",
    val refreshTokenCipher: String = "",
    /** 最近一次成功续期/登录写入的时间（用于无 expiresAt 的不透明令牌兜底续期）。 */
    val tokenRefreshedAt: Long = 0L,
    /** 最近一次自动恢复尝试时间（需重登账号定期回试，避免永久卡死）。 */
    val reloginCheckedAt: Long = 0L,
) {
    val displayLabel: String
        get() = nickname.ifBlank { email.ifBlank { phone.ifBlank { userId.ifBlank { "未命名账号" } } } }

    fun toJson(secret: SecretStore): JSONObject = JSONObject().apply {
        put("id", id)
        put("channel", channel)
        put("userId", userId)
        put("nickname", nickname)
        put("phone", phone)
        put("email", email)
        put("accessToken", if (accessToken.isNotEmpty()) secret.encrypt(accessToken) else accessTokenCipher)
        put("refreshToken", if (refreshToken.isNotEmpty()) secret.encrypt(refreshToken) else refreshTokenCipher)
        put("expiresAt", expiresAt)
        put("refreshExpiresAt", refreshExpiresAt)
        put("domain", domain)
        put("enterpriseId", enterpriseId)
        put("officeIdentity", officeIdentity)
        put("deviceId", deviceId)
        put("machineId", machineId)
        put("apiHost", apiHost)
        put("createdAt", createdAt)
        put("lastUsedAt", lastUsedAt)
        put("disabled", disabled)
        put("needsRelogin", needsRelogin)
        put("checkinStatus", checkinStatus)
        put("checkinDetail", checkinDetail)
        put("totalCredits", totalCredits)
        put("dailyCredit", dailyCredit)
        put("streakDays", streakDays)
        put("todayCheckedIn", todayCheckedIn)
        put("lastCheckinAt", lastCheckinAt)
        put("lastCheckinDay", lastCheckinDay)
        put("checkinClaimable", checkinClaimable)
        put("checkinActive", checkinActive)
        put("useCount", useCount)
        put("quotaText", quotaText)
        put("quotaUpdatedAt", quotaUpdatedAt)
        put("quotaValue", quotaValue)
        put("lastCheckinDelta", lastCheckinDelta)
        put("lastCheckinBefore", lastCheckinBefore)
        put("lastCheckinAfter", lastCheckinAfter)
        put("tokenRefreshedAt", tokenRefreshedAt)
        put("reloginCheckedAt", reloginCheckedAt)
    }

    companion object {
        fun fromJson(obj: JSONObject, secret: SecretStore): Account {
            val accessRaw = obj.optString("accessToken")
            val refreshRaw = obj.optString("refreshToken")
            val access = secret.decryptOrNull(accessRaw)
            val refresh = secret.decryptOrNull(refreshRaw)
            return Account(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                channel = obj.optString("channel"),
                userId = obj.optString("userId"),
                nickname = obj.optString("nickname"),
                phone = obj.optString("phone"),
                email = obj.optString("email"),
                accessToken = access.orEmpty(),
                refreshToken = refresh.orEmpty(),
                expiresAt = obj.optLong("expiresAt", 0L),
                refreshExpiresAt = obj.optLong("refreshExpiresAt", 0L),
                domain = obj.optString("domain"),
                enterpriseId = obj.optString("enterpriseId"),
                officeIdentity = obj.optString("officeIdentity"),
                deviceId = obj.optString("deviceId"),
                machineId = obj.optString("machineId"),
                apiHost = obj.optString("apiHost"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                lastUsedAt = obj.optLong("lastUsedAt", 0L),
                disabled = obj.optBoolean("disabled", false),
                // 密文解密失败（如开机未解锁时 Keystore 不可用）不得直接判死：
                // 保留原密文，下次读取时重新解密；只有上游明确 401/403 才会置 needsRelogin。
                needsRelogin = obj.optBoolean("needsRelogin", false),
                checkinStatus = obj.optString("checkinStatus"),
                checkinDetail = obj.optString("checkinDetail"),
                totalCredits = obj.optDouble("totalCredits", 0.0).takeIf { it.isFinite() } ?: 0.0,
                dailyCredit = obj.optDouble("dailyCredit", 0.0).takeIf { it.isFinite() } ?: 0.0,
                streakDays = obj.optInt("streakDays", 0),
                todayCheckedIn = obj.optBoolean("todayCheckedIn", false),
                lastCheckinAt = obj.optLong("lastCheckinAt", 0L),
                lastCheckinDay = obj.optString("lastCheckinDay"),
                checkinClaimable = obj.optBoolean("checkinClaimable", false),
                checkinActive = obj.optBoolean("checkinActive", true),
                useCount = obj.optLong("useCount", obj.optLong("usage7d", 0L)),
                quotaText = obj.optString("quotaText"),
                quotaUpdatedAt = obj.optLong("quotaUpdatedAt", 0L),
                quotaValue = obj.optDouble("quotaValue", 0.0).takeIf { it.isFinite() } ?: 0.0,
                lastCheckinDelta = obj.optDouble("lastCheckinDelta", 0.0).takeIf { it.isFinite() } ?: 0.0,
                lastCheckinBefore = obj.optDouble("lastCheckinBefore", 0.0).takeIf { it.isFinite() } ?: 0.0,
                lastCheckinAfter = obj.optDouble("lastCheckinAfter", 0.0).takeIf { it.isFinite() } ?: 0.0,
                accessTokenCipher = accessRaw,
                refreshTokenCipher = refreshRaw,
                tokenRefreshedAt = obj.optLong("tokenRefreshedAt", 0L),
                reloginCheckedAt = obj.optLong("reloginCheckedAt", 0L),
            )        }
    }
}

data class ModelInfo(
    val channel: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int = 0,
    val maxOutputTokens: Int = 0,
    val supportsImages: Boolean = false,
    val multiplier: Double = 1.0,
    val originalMultiplier: Double? = null,
    val billingNote: String = "",
    val reasoningEfforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
    val function: String = "",
    val configName: String = "",
    val maxMode: Boolean = false,
    val maxContextWindow: Int = 0,
    val maxModeOutputTokens: Int = 0,
    val enabled: Boolean = true,
    val fetchedAt: Long = System.currentTimeMillis(),
) {
    val key: String get() = "$channel/$modelId"
    val multiplierLabel: String
        get() = if (originalMultiplier != null && originalMultiplier > multiplier + 0.0001) {
            "x${fmt(originalMultiplier)}→x${fmt(multiplier)}"
        } else "x${fmt(multiplier)}"

    fun toJson(): JSONObject = JSONObject().apply {
        put("channel", channel)
        put("modelId", modelId)
        put("displayName", displayName)
        put("contextWindow", contextWindow)
        put("maxOutputTokens", maxOutputTokens)
        put("supportsImages", supportsImages)
        put("multiplier", multiplier)
        originalMultiplier?.let { put("originalMultiplier", it) }
        put("billingNote", billingNote)
        put("reasoningEfforts", JSONArray(reasoningEfforts))
        defaultEffort?.let { put("defaultEffort", it) }
        put("function", function)
        put("configName", configName)
        put("maxMode", maxMode)
        put("maxContextWindow", maxContextWindow)
        put("maxModeOutputTokens", maxModeOutputTokens)
        put("enabled", enabled)
        put("fetchedAt", fetchedAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): ModelInfo {
            val efforts = obj.optJSONArray("reasoningEfforts")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            return ModelInfo(
                channel = obj.optString("channel"),
                modelId = obj.optString("modelId"),
                displayName = obj.optString("displayName").ifBlank { obj.optString("modelId") },
                contextWindow = obj.optInt("contextWindow", 0),
                maxOutputTokens = obj.optInt("maxOutputTokens", 0),
                supportsImages = obj.optBoolean("supportsImages", false),
                multiplier = obj.optDouble("multiplier", 1.0).takeIf { it.isFinite() } ?: 1.0,
                originalMultiplier = if (obj.has("originalMultiplier")) obj.optDouble("originalMultiplier").takeIf { it.isFinite() } else null,
                billingNote = obj.optString("billingNote"),
                reasoningEfforts = efforts,
                defaultEffort = obj.optString("defaultEffort").takeIf(String::isNotBlank),
                function = obj.optString("function"),
                configName = obj.optString("configName"),
                maxMode = obj.optBoolean("maxMode", false),
                maxContextWindow = obj.optInt("maxContextWindow", 0),
                maxModeOutputTokens = obj.optInt("maxModeOutputTokens", 0),
                enabled = obj.optBoolean("enabled", true),
                fetchedAt = obj.optLong("fetchedAt", System.currentTimeMillis()),
            )
        }
    }
}

data class AppSettings(
    val gatewayPort: Int = 7799,
    val keyEnabled: Boolean = false,
    val localKey: String = "",
    val themeMode: String = "system",
    val reduceTransparency: Boolean = false,
    val glassDiffusion: Float = 0.5f,
    val loggingEnabled: Boolean = true,
    val logRetentionDays: Int = 7,
    val routingStrategy: String = "round_robin",
    val stickyEnabled: Boolean = true,
    val stickyTtlMinutes: Int = 30,
    val responseCacheEnabled: Boolean = true,
    val responseCacheTtlSeconds: Int = 300,
    val responseCacheMaxEntries: Int = 64,
    val requestTimeoutSeconds: Int = 120,
    /** 单次请求最多尝试的候选账号数（含首次），默认 6，保证多账号池能切到健康号。 */
    val maxRetries: Int = 6,
    val floatingWindowEnabled: Boolean = false,
    val whitelistOnly: Boolean = true,
    val fallbackModelsEnabled: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("gatewayPort", gatewayPort)
        put("keyEnabled", keyEnabled)
        put("localKey", localKey)
        put("themeMode", themeMode)
        put("reduceTransparency", reduceTransparency)
        put("glassDiffusion", glassDiffusion.toDouble())
        put("loggingEnabled", loggingEnabled)
        put("logRetentionDays", logRetentionDays)
        put("routingStrategy", routingStrategy)
        put("stickyEnabled", stickyEnabled)
        put("stickyTtlMinutes", stickyTtlMinutes)
        put("responseCacheEnabled", responseCacheEnabled)
        put("responseCacheTtlSeconds", responseCacheTtlSeconds)
        put("responseCacheMaxEntries", responseCacheMaxEntries)
        put("requestTimeoutSeconds", requestTimeoutSeconds)
        put("maxRetries", maxRetries)
        put("floatingWindowEnabled", floatingWindowEnabled)
        put("whitelistOnly", whitelistOnly)
        put("fallbackModelsEnabled", fallbackModelsEnabled)
    }

    companion object {
        fun fromJson(obj: JSONObject): AppSettings = AppSettings(
            gatewayPort = obj.optInt("gatewayPort", 7799).coerceIn(1024, 65535),
            keyEnabled = obj.optBoolean("keyEnabled", false),
            localKey = obj.optString("localKey"),
            themeMode = obj.optString("themeMode", "system"),
            reduceTransparency = obj.optBoolean("reduceTransparency", false),
            glassDiffusion = obj.optDouble("glassDiffusion", 0.5).toFloat().let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0.5f },
            loggingEnabled = obj.optBoolean("loggingEnabled", true),
            logRetentionDays = obj.optInt("logRetentionDays", 7).coerceIn(1, 90),
            routingStrategy = obj.optString("routingStrategy", "round_robin"),
            stickyEnabled = obj.optBoolean("stickyEnabled", true),
            stickyTtlMinutes = obj.optInt("stickyTtlMinutes", 30).coerceIn(1, 1440),
            responseCacheEnabled = obj.optBoolean("responseCacheEnabled", true),
            responseCacheTtlSeconds = obj.optInt("responseCacheTtlSeconds", 300).coerceIn(5, 86400),
            responseCacheMaxEntries = obj.optInt("responseCacheMaxEntries", 64).coerceIn(1, 512),
            requestTimeoutSeconds = obj.optInt("requestTimeoutSeconds", 120).coerceIn(10, 600),
            maxRetries = obj.optInt("maxRetries", 6).coerceIn(1, 12),
            floatingWindowEnabled = obj.optBoolean("floatingWindowEnabled", false),
            whitelistOnly = true,
            fallbackModelsEnabled = obj.optBoolean("fallbackModelsEnabled", true),
        )
    }
}

data class GatewayLog(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val endpoint: String = "",
    val channel: String = "",
    val model: String = "",
    val accountId: String = "",
    val ok: Boolean = true,
    val statusCode: Int = 200,
    val error: String = "",
    val message: String = "",
    val durationMs: Long = 0L,
    val ttftMs: Long = 0L,
    val tps: Double = 0.0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val cachedTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val cacheHitRate: Double = 0.0,
    val stream: Boolean = false,
    val kind: String = "call",
    val cacheHit: Boolean = false,
    /** 上游未提供任何缓存字段时为 true（显示“未知”而不是 0）。 */
    val cacheUnknown: Boolean = false,
    /** 本次调用实际使用的思考等级；客户端未指定且模型无默认档位时为空。 */
    val effort: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestamp", timestamp)
        put("endpoint", endpoint)
        put("channel", channel)
        put("model", model)
        put("accountId", accountId)
        put("ok", ok)
        put("statusCode", statusCode)
        put("error", error)
        put("message", message)
        put("durationMs", durationMs)
        put("ttftMs", ttftMs)
        put("tps", tps)
        put("promptTokens", promptTokens)
        put("completionTokens", completionTokens)
        put("totalTokens", totalTokens)
        put("cachedTokens", cachedTokens)
        put("cacheWriteTokens", cacheWriteTokens)
        put("reasoningTokens", reasoningTokens)
        put("cacheHitRate", cacheHitRate)
        put("stream", stream)
        put("kind", kind)
        put("cacheHit", cacheHit)
        put("cacheUnknown", cacheUnknown)
        put("effort", effort)
    }

    companion object {
        fun fromJson(obj: JSONObject): GatewayLog = GatewayLog(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
            timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
            endpoint = obj.optString("endpoint"),
            channel = obj.optString("channel"),
            model = obj.optString("model"),
            accountId = obj.optString("accountId"),
            ok = obj.optBoolean("ok", true),
            statusCode = obj.optInt("statusCode", 200),
            error = obj.optString("error"),
            message = obj.optString("message"),
            durationMs = obj.optLong("durationMs", 0L),
            ttftMs = obj.optLong("ttftMs", 0L),
            tps = obj.optDouble("tps", 0.0).takeIf { it.isFinite() } ?: 0.0,
            promptTokens = obj.optInt("promptTokens", 0),
            completionTokens = obj.optInt("completionTokens", 0),
            totalTokens = obj.optInt("totalTokens", 0),
            cachedTokens = obj.optInt("cachedTokens", 0),
            cacheWriteTokens = obj.optInt("cacheWriteTokens", 0),
            reasoningTokens = obj.optInt("reasoningTokens", 0),
            cacheHitRate = obj.optDouble("cacheHitRate", 0.0).takeIf { it.isFinite() } ?: 0.0,
            stream = obj.optBoolean("stream", false),
            kind = obj.optString("kind", "call"),
            cacheHit = obj.optBoolean("cacheHit", false),
            cacheUnknown = obj.optBoolean("cacheUnknown", false),
            effort = obj.optString("effort"),
        )
    }
}

data class QuotaConsumed(
    val channel: String,
    val amount: Double,
    val unit: String,
)

data class GatewayStats(
    val startedAt: Long = System.currentTimeMillis(),
    val totalRequests: Long = 0L,
    val successRequests: Long = 0L,
    val failedRequests: Long = 0L,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    /** 输入 token 中属于「上游未给出缓存读数（未知）」的部分；用于判定概览是否该显示未知。 */
    val cacheUnknownPromptTokens: Long = 0L,
    val totalDurationMs: Long = 0L,
    val totalTtftMs: Long = 0L,
    val ttftSamples: Long = 0L,
    /** 本次/上次网关会话按渠道统计的消耗额度（停止网关时结算写入）。 */
    val quotaConsumed: List<QuotaConsumed> = emptyList(),
    /** 停止网关时结算的本次会话时长（运行中由 startedAt 实时计算）。 */
    val sessionDurationMs: Long = 0L,
    /** 本次会话消耗额度是否已结算（停止网关后刷新额度成功写入为 true）。 */
    val quotaSettled: Boolean = false,
    /** 上一轮会话是否干净结束（停止时无未完成请求且额度已结算）；下次启动据此决定是否清零。 */
    val sessionClosed: Boolean = true,
) {
    val successRate: Double
        get() = if (totalRequests <= 0) 0.0 else successRequests.toDouble() / totalRequests
    val avgTtftMs: Long
        get() = if (ttftSamples <= 0) 0L else totalTtftMs / ttftSamples
    /** 缓存命中率：缓存命中 token / 已知缓存读数的输入 token（无已知输入时为 0）。 */
    val cacheHitRate: Double
        get() {
            val knownPrompt = (promptTokens - cacheUnknownPromptTokens).coerceAtLeast(0L)
            return if (knownPrompt <= 0L) 0.0 else cachedTokens.toDouble() / knownPrompt.toDouble()
        }
    /** 输入 token 全部来自未报告缓存的请求时为 true（此时概览应显示「未知」而不是 0%）。 */
    val cacheUnknown: Boolean
        get() = promptTokens > 0 && cacheUnknownPromptTokens >= promptTokens

    fun toJson(): JSONObject = JSONObject().apply {
        put("startedAt", startedAt)
        put("totalRequests", totalRequests)
        put("successRequests", successRequests)
        put("failedRequests", failedRequests)
        put("promptTokens", promptTokens)
        put("completionTokens", completionTokens)
        put("cachedTokens", cachedTokens)
        put("cacheUnknownPromptTokens", cacheUnknownPromptTokens)
        put("totalDurationMs", totalDurationMs)
        put("totalTtftMs", totalTtftMs)
        put("ttftSamples", ttftSamples)
        put("sessionDurationMs", sessionDurationMs)
        put("quotaSettled", quotaSettled)
        put("sessionClosed", sessionClosed)
        put(
            "quotaConsumed",
            JSONArray().apply {
                quotaConsumed.forEach { q ->
                    put(JSONObject().put("channel", q.channel).put("amount", q.amount).put("unit", q.unit))
                }
            },
        )
    }

    companion object {
        fun fromJson(obj: JSONObject): GatewayStats = GatewayStats(
            startedAt = obj.optLong("startedAt", System.currentTimeMillis()),
            totalRequests = obj.optLong("totalRequests", 0L),
            successRequests = obj.optLong("successRequests", 0L),
            failedRequests = obj.optLong("failedRequests", 0L),
            promptTokens = obj.optLong("promptTokens", 0L),
            completionTokens = obj.optLong("completionTokens", 0L),
            cachedTokens = obj.optLong("cachedTokens", 0L),
            cacheUnknownPromptTokens = obj.optLong("cacheUnknownPromptTokens", 0L),
            totalDurationMs = obj.optLong("totalDurationMs", 0L),
            totalTtftMs = obj.optLong("totalTtftMs", 0L),
            ttftSamples = obj.optLong("ttftSamples", 0L),
            sessionDurationMs = obj.optLong("sessionDurationMs", 0L),
            quotaSettled = obj.optBoolean("quotaSettled", false),
            sessionClosed = obj.optBoolean("sessionClosed", true),
            quotaConsumed = obj.optJSONArray("quotaConsumed")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val item = arr.optJSONObject(i) ?: return@mapNotNull null
                    val channel = item.optString("channel")
                    if (channel.isBlank()) return@mapNotNull null
                    QuotaConsumed(
                        channel = channel,
                        amount = item.optDouble("amount", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                        unit = item.optString("unit").ifBlank { "credits" },
                    )
                }
            }.orEmpty(),
        )
    }
}

data class AuthSession(
    val state: String = "",
    val authUrl: String = "",
    val machineId: String = "",
    val deviceId: String = "",
)

data class CheckinStatus(
    val active: Boolean = true,
    val todayCheckedIn: Boolean = false,
    val dailyCredit: Double = 0.0,
    val totalCredits: Double = 0.0,
    val streakDays: Int = 0,
    val message: String = "",
    val claimable: Boolean = false,
    val needsCaptcha: Boolean = false,
)

data class CheckinResult(
    val ok: Boolean,
    val alreadyCheckedIn: Boolean = false,
    val credit: Double = 0.0,
    val streakDays: Int = 0,
    val message: String = "",
    val needsCaptcha: Boolean = false,
)

data class ChatMessage(
    val role: String,
    val content: String = "",
    val reasoningContent: String = "",
    val toolCalls: List<ChatToolCall> = emptyList(),
    val toolCallId: String = "",
    val name: String = "",
    /** Raw JSON array for multimodal OpenAI content parts; null means use [content]. */
    val rawContentJson: String? = null,
)

data class ChatToolCall(
    val id: String = "",
    val name: String = "",
    val arguments: String = "{}",
)

data class ChatTool(
    val name: String,
    val description: String = "",
    val parametersJson: String = "{}",
)

data class ChatRequest(
    val messages: List<ChatMessage>,
    val tools: List<ChatTool> = emptyList(),
    val toolChoice: String? = null,
    val maxTokens: Int? = null,
    val temperature: Double? = null,
    val topP: Double? = null,
    val stop: List<String> = emptyList(),
    val reasoningEffort: String? = null,
    /** 路由会话标识；空串表示客户端未提供，不做粘性绑定。 */
    val sessionKey: String = "",
    val promptCacheKey: String? = null,
    /** 客户端显式给出的 parallel_tool_calls；null 表示未提供，不向上游下发该键。 */
    val parallelToolCalls: Boolean? = null,
)

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val cachedTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val reasoningTokens: Int = 0,
    /** 上游未给出缓存数据（或 TRAE 返回 0/0 且结算记录未能补回）时为 true。 */
    val cacheUnknown: Boolean = false,
) {
    val cacheHitRate: Double
        get() = if (promptTokens <= 0) 0.0 else cachedTokens.toDouble() / promptTokens.toDouble()
}

/** 渠道可用额度快照：原始数值 + 展示文本（格式化会舍入，不能反解）。 */
data class QuotaSnapshot(
    val amount: Double,
    val unit: String,
    val text: String,
)

data class ChatDelta(
    val content: String = "",
    val reasoning: String = "",
    val toolCallIndex: Int = -1,
    val toolCallId: String = "",
    val toolCallName: String = "",
    val toolArgumentsDelta: String = "",
    val finishReason: String? = null,
)

data class ChatResult(
    val ok: Boolean,
    val text: String = "",
    val reasoning: String = "",
    val toolCalls: List<ChatToolCall> = emptyList(),
    val finishReason: String = "stop",
    val usage: TokenUsage = TokenUsage(),
    val error: String = "",
    val statusCode: Int = 200,
    val retryAfterMs: Long? = null,
    val ttftMs: Long = 0L,
    val durationMs: Long = 0L,
    val channel: String = "",
    val model: String = "",
    val accountId: String = "",
)

data class WorkBuddyToken(
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    val refreshExpiresAt: Long = 0L,
    val domain: String = "",
)

fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

fun sha256Bytes(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

fun sha256Raw(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun fmt(value: Double): String {
    if (!value.isFinite()) return "1"
    val rounded = kotlin.math.round(value * 100.0) / 100.0
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
}

fun parseJwtPayload(token: String): JSONObject? {
    val parts = token.split('.')
    if (parts.size < 2) return null
    return try {
        val decoded = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        JSONObject(String(decoded, Charsets.UTF_8))
    } catch (_: Throwable) {
        null
    }
}

fun jwtExpMs(token: String): Long {
    val exp = parseJwtPayload(token)?.optLong("exp", 0L) ?: 0L
    return if (exp > 1_000_000_000_000L) exp else exp * 1000L
}

fun jwtIatMs(token: String): Long {
    val iat = parseJwtPayload(token)?.optLong("iat", 0L) ?: 0L
    return if (iat > 1_000_000_000_000L) iat else iat * 1000L
}

fun jwtSub(token: String): String = parseJwtPayload(token)?.optString("sub").orEmpty()

fun looksLikeJwt(text: String): Boolean {
    val parts = text.trim().split('.')
    return parts.size == 3 && parts.all { it.length >= 8 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
}
