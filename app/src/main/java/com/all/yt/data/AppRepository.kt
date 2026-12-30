package com.all.yt.data

import android.content.Context
import android.util.Log
import com.all.yt.net.ApiException
import com.all.yt.net.ChannelApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.random.Random

class AppRepository private constructor() {
    private lateinit var appContext: Context
    lateinit var secret: SecretStore
        private set

    private val prefs by lazy { appContext.getSharedPreferences("cherry_gateway_prefs", Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistMutex = Mutex()
    private val logsMutex = Mutex()

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _accounts = MutableStateFlow<List<Account>>(emptyList())
    val accounts: StateFlow<List<Account>> = _accounts.asStateFlow()

    private val _models = MutableStateFlow<List<ModelInfo>>(emptyList())
    val models: StateFlow<List<ModelInfo>> = _models.asStateFlow()

    private val _logs = MutableStateFlow<List<GatewayLog>>(emptyList())
    val logs: StateFlow<List<GatewayLog>> = _logs.asStateFlow()

    private val _stats = MutableStateFlow(GatewayStats())
    val stats: StateFlow<GatewayStats> = _stats.asStateFlow()

    private val _gatewayRunning = MutableStateFlow(false)
    val gatewayRunning: StateFlow<Boolean> = _gatewayRunning.asStateFlow()

    private val _gatewayPort = MutableStateFlow(0)
    val gatewayPort: StateFlow<Int> = _gatewayPort.asStateFlow()

    private val _gatewayError = MutableStateFlow("")
    val gatewayError: StateFlow<String> = _gatewayError.asStateFlow()

    private val _gatewayStartedAt = MutableStateFlow(0L)
    val gatewayStartedAt: StateFlow<Long> = _gatewayStartedAt.asStateFlow()

    private val _busy = MutableStateFlow<Map<String, String>>(emptyMap())
    val busy: StateFlow<Map<String, String>> = _busy.asStateFlow()

    private val _channelActionStatus = MutableStateFlow<Map<String, String>>(emptyMap())
    val channelActionStatus: StateFlow<Map<String, String>> = _channelActionStatus.asStateFlow()

    private val startupQuotaRefreshStarted = AtomicBoolean(false)
    private val tokenMaintenanceStarted = AtomicBoolean(false)
    /** 启动后等待首次请求才执行概览清零（避免启动网关但未消耗时把上一轮概览清掉）。 */
    private val statsResetPending = AtomicBoolean(false)
    /** 本轮启动后是否已产生过请求。 */
    private val statsSessionHadRequest = AtomicBoolean(false)
    /** 本轮启动时刻，用于懒清零时写入 startedAt。 */
    private val statsSessionStartedAt = AtomicLong(0L)
    private val dataGeneration = AtomicLong(0)
    /** 账号表待写标记：用于合并连续的整表写入。 */
    private val accountsDirty = AtomicBoolean(false)
    /** 日志待写标记：用于合并连续的日志落盘。 */
    private val logsDirty = AtomicBoolean(false)
    /**
     * 刷新与同步锁改为定长条纹锁。
     *
     * 原来的按键 Map 会随历史账号 ID 无限累积（账号删了锁还留着），且没有单项移除。
     * 条纹锁数量固定，键再多也只会落到固定的槽位上。
     */
    private val refreshLocks = StripedLocks(LOCK_STRIPES)
    private val syncLocks = StripedLocks(LOCK_STRIPES)

    private val _notice = MutableStateFlow("")
    val notice: StateFlow<String> = _notice.asStateFlow()

    private val sticky = ConcurrentHashMap<String, StickyEntry>()
    private val roundRobin = ConcurrentHashMap<String, AtomicInteger>()
    /** 账号级限流/额度冷却：accountId -> 解封时间戳（跨模型共享，账号被限流时换号不烧池）。 */
    private val accountCooldownUntil = ConcurrentHashMap<String, Long>()
    /** 账号×模型级冷却："accountId|modelId" -> 解封时间戳（如单模型限流、套餐不含该模型）。 */
    private val modelCooldownUntil = ConcurrentHashMap<String, Long>()
    data class StickyEntry(val accountId: String, val expiresAt: Long)

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        secret = SecretStore(appContext)
        loadAll()
    }

    private fun loadAll() {
        val loadedSettings = prefs.getString(KEY_SETTINGS, null)?.let { raw ->
            runCatching { AppSettings.fromJson(JSONObject(raw)) }.getOrNull()
        } ?: AppSettings()
        var settingsValue = loadedSettings
        if (settingsValue.localKey.length != 7) {
            settingsValue = settingsValue.copy(localKey = randomKey())
        }
        // 白名单模式固定开启（模型页顶部开关已移除），旧设置里的 false 在启动时归一化。
        if (!settingsValue.whitelistOnly) {
            settingsValue = settingsValue.copy(whitelistOnly = true)
        }
        _settings.value = settingsValue

        val accountArr = prefs.getString(KEY_ACCOUNTS, null)?.let { raw ->
            runCatching { JSONArray(raw) }.getOrNull()
        }
        _accounts.value = if (accountArr == null) emptyList() else {
            (0 until accountArr.length()).mapNotNull { i ->
                runCatching { accountArr.optJSONObject(i)?.let { Account.fromJson(it, secret) } }.getOrNull()
            }.map { healStaleCheckin(it) }
        }
        // 旧版本在密文解密失败（如开机未解锁）时会把好号标为 needsRelogin，
        // 启动时把有 refresh_token 的这类账号的标记时间清零，交给后台续期维护首轮回试。
        if (_accounts.value.any { it.needsRelogin && it.refreshToken.isNotBlank() }) {
            _accounts.value = _accounts.value.map {
                if (it.needsRelogin && it.refreshToken.isNotBlank()) it.copy(reloginCheckedAt = 0L) else it
            }
        }
        // 旧版本遗留的明文 token 在下一次持久化时迁移为密文。
        if (_accounts.value.any { account ->
                (account.accessTokenCipher.isNotBlank() && !account.accessTokenCipher.startsWith("enc:")) ||
                    (account.refreshTokenCipher.isNotBlank() && !account.refreshTokenCipher.startsWith("enc:"))
            }
        ) {
            persistAccounts()
        }

        val modelArr = prefs.getString(KEY_MODELS, null)?.let { raw ->
            runCatching { JSONArray(raw) }.getOrNull()
        }
        _models.value = if (modelArr == null) emptyList() else {
            (0 until modelArr.length()).mapNotNull { i ->
                runCatching { modelArr.optJSONObject(i)?.let { ModelInfo.fromJson(it) } }.getOrNull()
            }.distinctBy { it.key }
        }

        _stats.value = prefs.getString(KEY_STATS, null)?.let { raw ->
            runCatching { GatewayStats.fromJson(JSONObject(raw)) }.getOrNull()
        } ?: GatewayStats()

        _logs.value = loadLogs()
        pruneLogs()
        if (settingsValue != loadedSettings) writeSettings(settingsValue)
    }

    /** 修正旧版本遗留的“已签到但显示签到成功 +N（余额 A → A）”数据。 */
    private fun healStaleCheckin(account: Account): Account {
        // 旧版本没有记录签到自然日，只能按最后签到时间回填。
        // 回填到哪一天决定了它今天是否还有效：昨天签的今天就该失效。
        val day = account.lastCheckinDay.ifBlank {
            if (account.lastCheckinAt > 0L) CheckinClock.dayOf(account.lastCheckinAt) else ""
        }
        val healed = if (day.isNotBlank() && day != account.lastCheckinDay) {
            account.copy(lastCheckinDay = day)
        } else account
        if (healed.todayCheckedIn && healed.lastCheckinDelta > 0.0 &&
            healed.lastCheckinBefore > 0.0 && healed.lastCheckinAfter > 0.0 &&
            healed.lastCheckinAfter <= healed.lastCheckinBefore && healed.checkinDetail.contains("签到成功")
        ) {
            val detail = "今日已签到" + if (healed.quotaText.isNotBlank()) " · 可用 ${healed.quotaText}" else ""
            return healed.copy(
                lastCheckinDelta = 0.0,
                checkinStatus = "今日已签",
                checkinDetail = detail,
            )
        }
        return healed
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        _settings.update(transform)
        persistSettings()
    }

    fun setBusy(key: String, label: String?) {
        _busy.update { current ->
            if (label == null) current - key else current + (key to label)
        }
    }

    fun setChannelActionStatus(channel: String, text: String) {
        _channelActionStatus.update { current -> current + (channel to text) }
    }

    /** 操作日志（登录/删号/刷新账号/同步模型/白名单/选模型/签到等），与调用日志同存一处。 */
    fun addOperationLog(
        endpoint: String,
        message: String,
        ok: Boolean = true,
        channel: String = "",
        accountId: String = "",
        model: String = "",
        error: String = "",
        durationMs: Long = 0L,
    ) {
        addLog(
            GatewayLog(
                endpoint = endpoint,
                channel = channel,
                model = model,
                accountId = accountId,
                ok = ok,
                statusCode = 0,
                error = error,
                message = message,
                durationMs = durationMs,
                kind = "operation",
            ),
        )
    }

    fun postNotice(message: String) {
        _notice.value = message
    }

    fun clearNotice() {
        _notice.value = ""
    }

    fun addOrUpdateAccount(account: Account): Account {
        var savedId = account.id
        _accounts.update { current ->
            var index = current.indexOfFirst { it.id == account.id }
            if (index < 0 && account.userId.isNotBlank()) {
                index = current.indexOfFirst { it.channel == account.channel && it.userId == account.userId }
            }
            if (index < 0) {
                val inserted = if (account.accessToken.isNotEmpty() && account.tokenRefreshedAt <= 0L) {
                    account.copy(tokenRefreshedAt = System.currentTimeMillis())
                } else account
                savedId = inserted.id
                return@update current + inserted
            }
            val existing = current[index]
            val incomingQuotaFresh = account.quotaUpdatedAt > 0L &&
                account.quotaUpdatedAt >= existing.quotaUpdatedAt &&
                (account.quotaText.isNotBlank() || account.quotaValue > 0.0)
            val incomingCheckinFresh = account.lastCheckinAt > 0L && account.lastCheckinAt >= existing.lastCheckinAt
            val merged = account.copy(
                id = existing.id,
                createdAt = existing.createdAt,
                disabled = existing.disabled || account.disabled,
                lastUsedAt = maxOf(account.lastUsedAt, existing.lastUsedAt),
                useCount = maxOf(account.useCount, existing.useCount),
                refreshToken = account.refreshToken.ifBlank { existing.refreshToken },
                refreshExpiresAt = if (account.refreshToken.isBlank()) existing.refreshExpiresAt else account.refreshExpiresAt,
                accessTokenCipher = if (account.accessToken.isNotEmpty()) account.accessTokenCipher else existing.accessTokenCipher,
                refreshTokenCipher = if (account.refreshToken.isNotEmpty()) account.refreshTokenCipher else existing.refreshTokenCipher,
                expiresAt = if (account.accessToken.isNotEmpty()) account.expiresAt else existing.expiresAt,
                tokenRefreshedAt = when {
                    // 只有真正换了 accessToken（续期/重登）才刷新续期时间；重复写入同一 token 不重置。
                    account.accessToken.isNotEmpty() && account.accessToken != existing.accessToken ->
                        account.tokenRefreshedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    account.tokenRefreshedAt > existing.tokenRefreshedAt -> account.tokenRefreshedAt
                    else -> existing.tokenRefreshedAt
                },
                reloginCheckedAt = maxOf(account.reloginCheckedAt, existing.reloginCheckedAt),
                quotaText = if (incomingQuotaFresh) account.quotaText else existing.quotaText,
                quotaValue = if (incomingQuotaFresh) account.quotaValue else existing.quotaValue,
                quotaUpdatedAt = if (incomingQuotaFresh) account.quotaUpdatedAt else existing.quotaUpdatedAt,
                checkinStatus = if (incomingCheckinFresh) account.checkinStatus else existing.checkinStatus,
                checkinDetail = if (incomingCheckinFresh) account.checkinDetail else existing.checkinDetail,
                // 签到状态按自然日合并：不同日的记录不能相互覆盖。
                todayCheckedIn = if (incomingCheckinFresh) account.todayCheckedIn else existing.todayCheckedIn,
                dailyCredit = if (incomingCheckinFresh) account.dailyCredit else existing.dailyCredit,
                totalCredits = maxOf(account.totalCredits, existing.totalCredits),
                streakDays = if (incomingCheckinFresh) account.streakDays else existing.streakDays,
                lastCheckinAt = maxOf(account.lastCheckinAt, existing.lastCheckinAt),
                lastCheckinDelta = if (incomingCheckinFresh) account.lastCheckinDelta else existing.lastCheckinDelta,
                lastCheckinBefore = if (incomingCheckinFresh) account.lastCheckinBefore else existing.lastCheckinBefore,
                lastCheckinAfter = if (incomingCheckinFresh) account.lastCheckinAfter else existing.lastCheckinAfter,
                // 签到记录按自然日合并：更新的记录胜出，旧日的结论不覆盖新一天。
                lastCheckinDay = if (incomingCheckinFresh) account.lastCheckinDay else existing.lastCheckinDay,
                checkinClaimable = if (incomingCheckinFresh) account.checkinClaimable else existing.checkinClaimable,
                checkinActive = if (incomingCheckinFresh) account.checkinActive else existing.checkinActive,
            )
            savedId = merged.id
            current.toMutableList().also { it[index] = merged }
        }
        persistAccounts()
        return _accounts.value.firstOrNull { it.id == savedId } ?: account
    }

    fun updateAccount(id: String, transform: (Account) -> Account) {
        _accounts.update { current -> current.map { if (it.id == id) transform(it) else it } }
        persistAccounts()
    }

    fun removeAccount(id: String) {
        val account = accountById(id)
        _accounts.update { accounts -> accounts.filterNot { it.id == id } }
        persistAccounts()
        if (account != null) {
            addOperationLog(
                "/operations/accounts/remove",
                "删除账号：${account.displayLabel}（${Channel.fromId(account.channel)?.displayName ?: account.channel}）",
                channel = account.channel,
                accountId = id,
            )
        }
    }

    fun accountsForChannel(channel: String): List<Account> =
        _accounts.value.filter { it.channel == channel }

    fun accountById(id: String): Account? = _accounts.value.firstOrNull { it.id == id }

    fun modelByKey(key: String): ModelInfo? = _models.value.firstOrNull { it.key == key }

    fun enabledModels(): List<ModelInfo> {
        return _models.value.filter { model ->
            val hasAccount = _accounts.value.any { it.channel == model.channel && !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank() }
            hasAccount && model.enabled
        }
    }

    fun setModelEnabled(key: String, enabled: Boolean) {
        val target = _models.value.firstOrNull { it.key == key } ?: return
        if (target.enabled == enabled) return
        _models.update { list -> list.map { if (it.key == key) it.copy(enabled = enabled) else it } }
        persistModels()
        addOperationLog(
            "/operations/models/select",
            "${if (enabled) "启用" else "停用"}模型 ${target.displayName}（${target.key}）",
            channel = target.channel,
            model = target.modelId,
        )
    }

    fun setAllModelsEnabled(channel: String?, enabled: Boolean) {
        val targets = _models.value.filter { channel == null || it.channel == channel }
        if (targets.isEmpty()) return
        _models.update { list ->
            list.map { if (channel == null || it.channel == channel) it.copy(enabled = enabled) else it }
        }
        persistModels()
        val label = channel?.let { Channel.fromId(it)?.displayName } ?: "全部渠道"
        addOperationLog(
            "/operations/models/select-all",
            "${if (enabled) "全选" else "取消全选"}模型 $label：${targets.size} 个",
            channel = channel.orEmpty(),
        )
    }

    fun invertModels(channel: String?) {
        val targets = _models.value.filter { channel == null || it.channel == channel }
        if (targets.isEmpty()) return
        _models.update { list ->
            list.map { if (channel == null || it.channel == channel) it.copy(enabled = !it.enabled) else it }
        }
        persistModels()
        val label = channel?.let { Channel.fromId(it)?.displayName } ?: "全部渠道"
        addOperationLog("/operations/models/invert", "反选模型 $label：${targets.size} 个", channel = channel.orEmpty())
    }

    /** 返回最终生效的渠道模型数（兜底列表不会覆盖已有线上目录）。 */
    fun replaceModels(channel: String, incoming: List<ModelInfo>): Int {
        val unique = incoming.distinctBy { it.modelId }
        val incomingAllFallback = unique.isNotEmpty() && unique.all { it.billingNote == FALLBACK_NOTE }
        while (true) {
            val current = _models.value
            val oldForChannel = current.filter { it.channel == channel }
            if (incomingAllFallback && oldForChannel.any { it.billingNote != FALLBACK_NOTE }) return oldForChannel.size
            val oldEnabled = oldForChannel.associate { it.modelId to it.enabled }
            val merged = unique.map { it.copy(enabled = oldEnabled[it.modelId] ?: it.enabled) }
            if (_models.compareAndSet(current, current.filterNot { it.channel == channel } + merged)) {
                persistModels()
                return merged.size
            }
        }
    }

    fun addLog(log: GatewayLog) {
        if (!_settings.value.loggingEnabled && log.kind == "call") return
        val cutoff = System.currentTimeMillis() - _settings.value.logRetentionDays * 86_400_000L
        _logs.update { current -> (listOf(log) + current).filter { it.timestamp >= cutoff }.take(MAX_LOGS) }
        persistLogs()
    }

    fun clearLogs() {
        _logs.value = emptyList()
        persistLogs()
    }

    fun pruneLogs() {
        val cutoff = System.currentTimeMillis() - _settings.value.logRetentionDays * 86_400_000L
        var changed = false
        _logs.update { current ->
            val next = current.filter { it.timestamp >= cutoff }
            if (next.size != current.size) changed = true
            next
        }
        if (changed) persistLogs()
    }

    fun recordStats(ok: Boolean, usage: TokenUsage, durationMs: Long, ttftMs: Long) {
        // 懒重置：启动后第一条请求才清零重计（启动后未产生任何请求/消耗时保留上一轮概览）。
        statsSessionHadRequest.set(true)
        if (statsResetPending.compareAndSet(true, false)) {
            _stats.value = GatewayStats(
                startedAt = statsSessionStartedAt.get().takeIf { it > 0L } ?: System.currentTimeMillis(),
                sessionClosed = false,
            )
        }
        _stats.update { s ->
            s.copy(
                totalRequests = s.totalRequests + 1,
                successRequests = s.successRequests + if (ok) 1 else 0,
                failedRequests = s.failedRequests + if (ok) 0 else 1,
                promptTokens = s.promptTokens + usage.promptTokens,
                completionTokens = s.completionTokens + usage.completionTokens,
                cachedTokens = s.cachedTokens + usage.cachedTokens,
                // 未给出缓存读数（cacheUnknown）的请求输入 token 单独累计，供概览判定是否显示「未知」。
                cacheUnknownPromptTokens = s.cacheUnknownPromptTokens + if (usage.cacheUnknown) usage.promptTokens.toLong() else 0L,
                totalDurationMs = s.totalDurationMs + max(0L, durationMs),
                totalTtftMs = s.totalTtftMs + if (ttftMs > 0) ttftMs else 0,
                ttftSamples = s.ttftSamples + if (ttftMs > 0) 1 else 0,
                // 有新请求计入后，本次会话不再是「可清零」状态。
                sessionClosed = false,
            )
        }
        persistStats()
    }

    /** 启动网关时调用：标记本轮会话，首次请求到达时才清零概览并重计。 */
    fun beginStatsSession() {
        statsSessionHadRequest.set(false)
        statsResetPending.set(true)
        statsSessionStartedAt.set(System.currentTimeMillis())
        captureQuotaBaseline()
    }

    /** 本轮启动后是否已经产生过请求（未产生则停止时保留上一轮概览，不清零）。 */
    fun statsSessionActive(): Boolean = statsSessionHadRequest.get()

    /** 停止网关时结算：记录本次会话时长；clean=true（无未完成请求）才允许下次启动清零。 */
    fun sealStatsSession(durationMs: Long, clean: Boolean = true) {
        _stats.update { s ->
            s.copy(
                sessionDurationMs = durationMs.coerceAtLeast(0L),
                sessionClosed = clean,
            )
        }
        persistStats()
    }

    /** 停止网关后刷新额度并写入本次会话消耗（amount = 停止前余额 - 停止后余额，按渠道汇总）。 */
    fun settleQuotaConsumed(consumed: List<QuotaConsumed>) {
        _stats.update { s ->
            s.copy(
                quotaConsumed = consumed.filter { it.amount > 0.0 },
                quotaSettled = true,
                // 已结算仍视为干净会话；有新请求时 recordStats 会重新置 false。
                sessionClosed = true,
            )
        }
        persistStats()
    }

    /** 停止后无法完成额度结算（无基准或拉取失败）：保留数据，下次启动不自动清零。 */
    fun markSessionUnsettled() {
        _stats.update { s -> s.copy(quotaSettled = false, sessionClosed = false) }
        persistStats()
    }

    /** 本轮启动后未产生请求时丢弃额度基准（保留上一轮概览不动）。 */
    fun discardQuotaBaseline() {
        quotaBaseline.clear()
    }

    /** 会话开始时的各账号额度基准：accountId -> (channel, quotaValue)。 */
    private val quotaBaseline = ConcurrentHashMap<String, Pair<String, Double>>()

    /** 网关启动时捕获额度基准，供停止后作差计算本次会话消耗。 */
    fun captureQuotaBaseline() {
        quotaBaseline.clear()
        _accounts.value.forEach { acc ->
            if (!acc.disabled && acc.quotaUpdatedAt > 0L && acc.quotaValue >= 0.0) {
                quotaBaseline[acc.id] = acc.channel to acc.quotaValue
            }
        }
    }

    fun setGatewayState(running: Boolean, port: Int, error: String = "") {
        _gatewayRunning.value = running
        _gatewayPort.value = port
        _gatewayError.value = error
        _gatewayStartedAt.value = if (running) {
            if (_gatewayStartedAt.value > 0) _gatewayStartedAt.value else System.currentTimeMillis()
        } else 0L
    }

    fun randomizeKey() {
        updateSettings { it.copy(localKey = randomKey()) }
    }

    fun randomKey(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..7).map { alphabet[Random.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun normalizeStickyKey(channel: String, sessionKey: String): String? {
        val clean = sessionKey.trim()
        // 客户端未给会话标识时不粘到全局 "shared"：匿名请求按轮询/最少使用分摊到不同账号。
        if (clean.isEmpty() || clean == "shared") return null
        return "$channel|${sha256Hex(clean.take(256))}"
    }

    private fun cooldownActive(accountId: String, modelId: String?, now: Long): Boolean {
        val accountUntil = accountCooldownUntil[accountId] ?: 0L
        if (accountUntil > now) return true
        if (!modelId.isNullOrBlank()) {
            val modelUntil = modelCooldownUntil["$accountId|$modelId"] ?: 0L
            if (modelUntil > now) return true
        }
        return false
    }

    private fun healthyCandidates(channel: String, modelId: String? = null): List<Account> {
        val now = System.currentTimeMillis()
        val base = _accounts.value.filter {
            it.channel == channel && !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
        }
        // 冷却中的账号放到队尾而非直接丢弃：全部冷却时仍能降级重试，避免误报「无可用账号」。
        val healthy = base.filter { !cooldownActive(it.id, modelId, now) }
        return healthy + base.filter { cooldownActive(it.id, modelId, now) }
    }

    fun pickAccount(channel: String, sessionKey: String, modelId: String? = null): Account? {
        val candidates = healthyCandidates(channel, modelId)
        if (candidates.isEmpty()) return null
        val s = _settings.value
        val now = System.currentTimeMillis()
        val stickyKey = normalizeStickyKey(channel, sessionKey)
        if (s.stickyEnabled && stickyKey != null) {
            evictSticky(now)
            val entry = sticky[stickyKey]
            if (entry != null) {
                candidates.firstOrNull { it.id == entry.accountId && !cooldownActive(it.id, modelId, now) }?.let { return it }
            }
        }
        val selected = if (s.routingStrategy == "least_used") {
            candidates.minWithOrNull(compareBy<Account> { cooldownActive(it.id, modelId, now) }
                .thenBy { it.useCount }.thenBy { it.lastUsedAt })
        } else {
            // 轮询优先在健康账号间轮转，避免冷号污染轮询序列。
            val healthyOnly = candidates.filter { !cooldownActive(it.id, modelId, now) }.ifEmpty { candidates }
            val counter = roundRobin.getOrPut(channel) { AtomicInteger(0) }
            healthyOnly[Math.floorMod(counter.getAndIncrement(), healthyOnly.size)]
        } ?: candidates.first()
        if (s.stickyEnabled && stickyKey != null) {
            sticky[stickyKey] = StickyEntry(selected.id, now + s.stickyTtlMinutes * 60_000L)
            evictSticky(now)
        }
        return selected
    }

    /** 请求成功后提交真实服务的账号：后备账号成功时把会话粘性迁移到它并续期。 */
    fun commitStickyAccount(channel: String, sessionKey: String, accountId: String) {
        val stickyKey = normalizeStickyKey(channel, sessionKey) ?: return
        if (!_settings.value.stickyEnabled) return
        val now = System.currentTimeMillis()
        sticky[stickyKey] = StickyEntry(accountId, now + _settings.value.stickyTtlMinutes * 60_000L)
        evictSticky(now)
    }

    /** 账号发生故障时使其粘性绑定失效（避免坏号继续被选中）。 */
    fun invalidateStickyAccount(accountId: String) {
        sticky.entries.removeIf { it.value.accountId == accountId }
    }

    /** 为指定账号写入冷却（优先 Retry-After；按业务类型区分时长与模型粒度）。 */
    fun coolDownAccount(
        accountId: String,
        modelId: String,
        durationMs: Long,
        modelScoped: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        val until = now + durationMs.coerceIn(1_000L, 24 * 3600_000L)
        if (modelScoped) {
            val key = "$accountId|$modelId"
            modelCooldownUntil[key] = maxOf(modelCooldownUntil[key] ?: 0L, until)
            if (modelCooldownUntil.size > 512) {
                modelCooldownUntil.entries.removeIf { it.value <= now }
            }
        } else {
            accountCooldownUntil[accountId] = maxOf(accountCooldownUntil[accountId] ?: 0L, until)
        }
    }

    fun clearCooldownsForAccount(accountId: String) {
        accountCooldownUntil.remove(accountId)
        modelCooldownUntil.keys.removeIf { it.startsWith("$accountId|") }
    }

    /**
     * 清理过期的粘滞条目，并在条目过多时淘汰最早写入的。
     *
     * 只靠 TTL 不够：TTL 内可以写入无限多不同会话，所以还要有硬上限。
     */
    private fun evictSticky(now: Long) {
        sticky.entries.removeIf { it.value.expiresAt <= now }
        if (sticky.size <= STICKY_MAX_ENTRIES) return
        val excess = sticky.size - STICKY_MAX_ENTRIES
        sticky.entries
            .sortedBy { it.value.expiresAt }
            .take(excess)
            .forEach { sticky.remove(it.key, it.value) }
    }

    fun candidateAccounts(channel: String, sessionKey: String, modelId: String? = null): List<Account> {
        val candidates = healthyCandidates(channel, modelId)
        if (candidates.isEmpty()) return emptyList()
        val first = pickAccount(channel, sessionKey, modelId)
        return listOfNotNull(first) + candidates.filter { it.id != first?.id }
    }

    fun recordUsage(accountId: String) {
        updateAccount(accountId) {
            it.copy(lastUsedAt = System.currentTimeMillis(), useCount = it.useCount + 1)
        }
    }

    private fun isCredentialFailure(error: Throwable): Boolean =
        error is ApiException && (error.statusCode == 401 || error.statusCode == 403)

    /** 仅当账号当前仍使用失败请求时的同一 token 才标为需重登，避免陈旧失败覆盖新登录态。 */
    fun markNeedsReloginIfToken(accountId: String, accessToken: String) {
        val now = System.currentTimeMillis()
        updateAccount(accountId) { account ->
            if (account.accessToken == accessToken) {
                account.copy(needsRelogin = true, reloginCheckedAt = now)
            } else account
        }
        invalidateStickyAccount(accountId)
    }

    /**
     * 上游 401 后的强制续期：仅当账号当前 accessToken 仍是失败请求用的那个时才发续期，
     * 避免并发请求重复刷同一个 refresh_token。续期成功返回新账号，失败返回 null。
     */
    suspend fun refreshAfterUnauthorized(accountId: String, failedAccessToken: String): Account? {
        val latest = accountById(accountId) ?: return null
        if (latest.accessToken != failedAccessToken) return latest
        if (latest.refreshToken.isBlank()) return null
        return ensureFreshToken(latest, force = true, forceForToken = failedAccessToken)
    }

    /**
     * 后台续期维护：每 15 分钟扫描一次可续期账号，
     * 把即将过期/不透明令牌的账号提前续期，并低频回试被标需重登但仍有 refresh_token 的账号。
     * 只启动一次，进程退出自然结束。
     */
    fun startTokenMaintenance() {
        if (!tokenMaintenanceStarted.compareAndSet(false, true)) return
        scope.launch {
            // 启动后先跑一次：立即恢复上次被误标需重登的账号。
            runTokenMaintenancePass(recoverSuspended = true)
            while (true) {
                delay(TOKEN_MAINTENANCE_INTERVAL_MS)
                runTokenMaintenancePass(recoverSuspended = false)
            }
        }
    }

    private suspend fun runTokenMaintenancePass(recoverSuspended: Boolean) {
        val generation = dataGeneration.get()
        val snapshot = _accounts.value.filter {
            !it.disabled && it.refreshToken.isNotBlank() && (it.accessToken.isNotBlank() || it.accessTokenCipher.isNotBlank())
        }
        for (account in snapshot) {
            if (dataGeneration.get() != generation) return
            val current = accountById(account.id) ?: continue
            val now = System.currentTimeMillis()
            // 启动首轮：对上次被标需重登的账号立即回试一次（修正旧版本误标死）。
            val forceRecover = recoverSuspended && current.needsRelogin
            val due = TokenRefreshPolicy.needsRefresh(
                now = now,
                accessToken = current.accessToken,
                refreshToken = current.refreshToken,
                expiresAt = current.expiresAt,
                tokenRefreshedAt = current.tokenRefreshedAt,
            ) || forceRecover || (current.needsRelogin &&
                now - current.reloginCheckedAt >= TokenRefreshPolicy.RELOGIN_RECOVERY_INTERVAL_MS)
            if (!due) continue
            runCatching { ensureFreshToken(current, force = forceRecover) }
        }
    }

    /**
     * 确保拿到可用 token。
     *
     * 触发条件（[TokenRefreshPolicy]）：
     *  - 距 expiresAt 不足 10 分钟，或 token 已过期；
     *  - 不透明令牌（expiresAt 未知）距上次续期/登录超过 30 分钟；
     *  - accessToken 为空但 refreshToken 还在；
     *  - force=true（上游 401 后强制续期重试）；
     *  - 账号被标为需重登但 refreshToken 还在且超过 30 分钟未回试（自动恢复，避免误标死）。
     *
     * 续期成功会清除 needsRelogin 与该账号冷却；只有 refresh_token 被上游 401/403 拒绝时才标需重登。
     */
    suspend fun ensureFreshToken(account: Account, force: Boolean = false, forceForToken: String? = null): Account? {
        val id = account.id
        val current = accountById(id) ?: return null
        val now = System.currentTimeMillis()
        val due = TokenRefreshPolicy.needsRefresh(
            now = now,
            accessToken = current.accessToken,
            refreshToken = current.refreshToken,
            expiresAt = current.expiresAt,
            tokenRefreshedAt = current.tokenRefreshedAt,
            force = force && (forceForToken == null || current.accessToken == forceForToken),
        )
        val recoverRelogin = current.needsRelogin && current.refreshToken.isNotBlank() &&
            (force || now - current.reloginCheckedAt >= TokenRefreshPolicy.RELOGIN_RECOVERY_INTERVAL_MS)
        if (!due && !recoverRelogin) return current
        val lock = refreshLocks.forKey(id)
        return lock.withLock {
            val latest = accountById(id) ?: return@withLock null
            val now2 = System.currentTimeMillis()
            val due2 = TokenRefreshPolicy.needsRefresh(
                now = now2,
                accessToken = latest.accessToken,
                refreshToken = latest.refreshToken,
                expiresAt = latest.expiresAt,
                tokenRefreshedAt = latest.tokenRefreshedAt,
                // 并发 401 场景：另一个请求已经续期换掉了失败 token 时，本次不再重复刷 refresh_token。
                force = force && (forceForToken == null || latest.accessToken == forceForToken),
            )
            val recover2 = latest.needsRelogin && latest.refreshToken.isNotBlank() &&
                (force || now2 - latest.reloginCheckedAt >= TokenRefreshPolicy.RELOGIN_RECOVERY_INTERVAL_MS)
            if (!due2 && !recover2) return@withLock latest
            if (latest.refreshToken.isBlank()) {
                // 密文仍在但本次解密为空（Keystore 暂态不可用）：不标死，留给下次重试。
                if (latest.accessToken.isBlank() && latest.accessTokenCipher.isNotBlank()) return@withLock null
                updateAccount(id) { it.copy(needsRelogin = true, reloginCheckedAt = now2) }
                invalidateStickyAccount(id)
                return@withLock null
            }
            try {
                val refreshed = ChannelApi.refreshAccount(latest)
                if (accountById(id) == null) return@withLock null
                val saved = addOrUpdateAccount(
                    refreshed.copy(
                        needsRelogin = false,
                        tokenRefreshedAt = now2,
                        reloginCheckedAt = 0L,
                    ),
                )
                clearCooldownsForAccount(id)
                saved
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "refresh failed: ${e.message}")
                // 确认 refresh_token 被拒（401/403）才标重登；瞬时网络失败不标死，由调用方切到下一个候选账号。
                if (isCredentialFailure(e)) {
                    updateAccount(id) {
                        if (it.accessToken == latest.accessToken) {
                            it.copy(needsRelogin = true, reloginCheckedAt = now2)
                        } else it
                    }
                    invalidateStickyAccount(id)
                } else {
                    // 临时刷新失败：短冷却 30s，防止下一轮又选它撞刷新；回试账号也记一次时间避免重锤。
                    coolDownAccount(id, "", 30_000L)
                    if (recover2) updateAccount(id) { it.copy(reloginCheckedAt = now2) }
                }
                null
            }
        }
    }

    /**
     * 登录/导入成功并先落盘账号后调用：在后台并发执行「补全账号资料与额度」和「同步模型目录」，
     * 不阻塞登录页返回。调用方界面关闭/协程取消后任务仍在仓库的 IO scope 中继续完成。
     */
    fun enrichAccountAndSyncModels(accountId: String, channel: String, source: String) {
        val generation = dataGeneration.get()
        scope.launch {
            val initial = accountById(accountId) ?: return@launch
            // 并行补全昵称/UID/邮箱与额度（互不依赖），先回写落盘，再触发模型同步。
            val infoDeferred = asyncSafe { ChannelApi.fetchAccountWithQuota(initial) }
            val info = infoDeferred ?: initial
            if (accountById(accountId) != null && dataGeneration.get() == generation) {
                val merged = addOrUpdateAccount(
                    info.copy(
                        id = accountId,
                        accessToken = info.accessToken.ifBlank { initial.accessToken },
                        refreshToken = info.refreshToken.ifBlank { initial.refreshToken },
                    ),
                )
                val result = syncModels(channel, source = source, preferredAccountId = merged.id)
                result.onFailure { e ->
                    if (e !is ModelSyncInProgressException) {
                        postNotice("${Channel.fromId(channel)?.displayName ?: channel} 账号已保存，模型同步稍后重试：${e.message.orEmpty()}")
                    }
                }
            }
        }
    }

    private suspend fun <T> asyncSafe(block: suspend () -> T): T? = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun syncModels(
        channel: String,
        source: String = "manual",
        preferredAccountId: String? = null,
    ): Result<Int> {
        val name = Channel.fromId(channel)?.displayName ?: channel
        val lock = syncLocks.forKey(channel)
        // 非阻塞抢占同步槽：同一渠道正在同步时直接失败返回「正在同步中」，
        // 不在锁队列里排队（旧实现连续点 N 次会排队执行 N 次并弹出 N 个结果弹窗）。
        if (!lock.tryLock()) {
            return Result.failure(ModelSyncInProgressException("$name 模型正在同步中，请稍候"))
        }
        // 注意：tryLock() 成功后不能再调 lock.withLock —— Kotlin Mutex 不可重入，
        // 同协程二次加锁会永久挂起（这就是刚才全渠道刷新卡死的原因）。
        // 这里直接执行同步体，由 finally 统一释放 busy 与锁。
        setBusy("models:$channel", "同步模型…")
        return try {
            val account = preferredAccountId?.let { accountById(it) }?.takeIf {
                it.channel == channel && !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
            } ?: pickAccount(channel, "sync")
            if (account == null) {
                addOperationLog(
                    "/operations/models/sync",
                    "同步模型失败：$name 未登录",
                    ok = false,
                    channel = channel,
                    error = "未登录账号",
                )
                return Result.failure(IllegalStateException("请先登录 $name"))
            }
            val generation = dataGeneration.get()
            try {
                val fresh = ensureFreshToken(account) ?: error("登录态已失效，请重新登录")
                val list = ChannelApi.fetchModels(fresh, _settings.value.fallbackModelsEnabled)
                if (dataGeneration.get() != generation) error("本地数据已清除")
                val existing = _models.value.filter { it.channel == channel }
                if (list.isEmpty() && existing.isNotEmpty()) error("未获取到模型目录")
                val applied = replaceModels(channel, list)
                updateAccount(fresh.id) { it.copy(lastUsedAt = System.currentTimeMillis()) }
                val sourceNote = if (source.isNotBlank() && source != "manual") "（$source）" else ""
                addOperationLog(
                    "/operations/models/sync",
                    "同步模型完成：$name $applied 个$sourceNote",
                    channel = channel,
                    accountId = fresh.id,
                )
                Result.success(applied)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                addOperationLog(
                    "/operations/models/sync",
                    "同步模型失败：$name",
                    ok = false,
                    channel = channel,
                    accountId = account.id,
                    error = e.message.orEmpty(),
                )
                Result.failure(e)
            }
        } finally {
            setBusy("models:$channel", null)
            lock.unlock()
        }
    }

    class ModelSyncInProgressException(message: String) : IllegalStateException(message)

    private fun quotaUnitOf(text: String): String =
        if (text.contains("token", ignoreCase = true)) "tokens" else "credits"

    private fun buildCheckinDetail(
        result: CheckinResult,
        delta: Double,
        before: Double,
        after: Double,
        afterText: String,
        unit: String,
    ): String {
        val quotaNote = when {
            before > 0.0 && after > before ->
                "（${ChannelApi.formatQuota(before, unit)} → ${ChannelApi.formatQuota(after, unit)}）"
            afterText.isNotBlank() -> " · 可用 $afterText"
            else -> ""
        }
        if (result.alreadyCheckedIn) return "今日已签到$quotaNote"
        if (!result.ok) return "签到失败：${result.message.ifBlank { "上游未返回原因" }}"
        return when {
            delta > 0.0 -> "签到成功 +${ChannelApi.formatQuota(delta, unit)}$quotaNote"
            else -> "签到成功$quotaNote"
        }
    }

    suspend fun checkin(accountId: String): Result<CheckinResult> {
        val account = accountById(accountId) ?: return Result.failure(IllegalStateException("账号不存在"))
        // 本地已记录今天签到过：直接返回，不再打上游。
        // 这是签到请求的主要节省点——手动签到、渠道批量签到都走这里。
        if (account.isCheckedInToday()) {
            return Result.success(
                CheckinResult(
                    ok = true,
                    alreadyCheckedIn = true,
                    credit = 0.0,
                    streakDays = account.streakDays,
                    message = "今日已签到",
                ),
            )
        }
        setBusy("checkin:$accountId", "签到中…")
        return try {
            val fresh = ensureFreshToken(account) ?: error("登录态已失效，请重新登录")
            var beforeValue = fresh.quotaValue
            var beforeText = fresh.quotaText
            // 签到前总是取一次实时余额，避免用旧缓存作差或用“今天奖励额”代替实际变化。
            val preSnapshot = try {
                ChannelApi.fetchQuotaSnapshot(fresh)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (preSnapshot != null) {
                beforeValue = preSnapshot.amount
                beforeText = preSnapshot.text
            }
            val wasCheckedIn = fresh.checkedInOn(CheckinClock.today())
            // 查一次今日状态，再把结果传给适配器，适配器不会重查。
            //
            // WorkBuddy 之前是「这里查一次 + 适配器里又查一次」，重复请求已消除。
            // Raccoon 例外：它的状态查询要打一串 web 活动接口（5 个请求），且领取本身依赖
            // 状态结论，所以仍由适配器内部查一次，不在仓库层重复。
            val statusBefore = if (account.channel != Channel.RACCOON.id) {
                try {
                    ChannelApi.checkinStatus(fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } else null
            val result = if (statusBefore?.todayCheckedIn == true) {
                CheckinResult(
                    ok = true,
                    alreadyCheckedIn = true,
                    credit = 0.0,
                    streakDays = statusBefore.streakDays,
                    message = "今日已签到",
                )
            } else {
                // 把已知状态传给适配器，避免适配器再查一次。
                ChannelApi.checkin(fresh, statusBefore)
            }
            val snapshot = if (result.ok || result.alreadyCheckedIn || result.needsCaptcha) {
                try {
                    ChannelApi.fetchQuotaSnapshot(fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            } else null
            val afterValue = snapshot?.amount ?: beforeValue
            val afterText = snapshot?.text ?: beforeText
            val quotaObserved = preSnapshot != null && snapshot != null
            // 已拿到签到前后两次真实余额时，以余额变化为准；余额未涨不能再拿上游的“今日奖励额”当本次增量。
            val delta = when {
                result.alreadyCheckedIn || result.needsCaptcha -> 0.0
                quotaObserved -> (afterValue - beforeValue).coerceAtLeast(0.0)
                result.ok && result.credit > 0.0 -> result.credit
                else -> 0.0
            }
            val normalized = if (result.ok && !result.alreadyCheckedIn && (
                    (quotaObserved && afterValue <= beforeValue) || (wasCheckedIn && !quotaObserved)
                )
            ) {
                result.copy(alreadyCheckedIn = true, credit = 0.0, message = "今日已签到")
            } else result
            val pendingCaptcha = normalized.needsCaptcha
            val unit = quotaUnitOf(afterText.ifBlank { beforeText })
            val detail = if (pendingCaptcha) {
                normalized.message.ifBlank { "待滑块验证后领取" }
            } else {
                buildCheckinDetail(normalized, delta, beforeValue, afterValue, afterText, unit)
            }
            val now = System.currentTimeMillis()
            val day = CheckinClock.today()
            val statusLabel = when {
                pendingCaptcha -> "待领取"
                normalized.alreadyCheckedIn -> "今日已签"
                normalized.ok -> if (account.channel == Channel.RACCOON.id) "已领取" else "已签到"
                else -> if (account.checkedInOn(day)) "今日已签" else "签到失败"
            }
            updateAccount(accountId) {
                val signedToday = normalized.ok || normalized.alreadyCheckedIn
                it.copy(
                    // 跨天后重新计数：只看当天是否已签，不让昨天的 true 活到今天。
                    todayCheckedIn = if (signedToday) true else it.checkedInOn(day),
                    checkinStatus = statusLabel,
                    checkinDetail = detail,
                    dailyCredit = when {
                        delta > 0.0 -> delta
                        normalized.credit > 0.0 && !normalized.alreadyCheckedIn -> normalized.credit
                        else -> it.dailyCredit
                    },
                    totalCredits = if (delta > 0.0) it.totalCredits + delta else it.totalCredits,
                    streakDays = if (normalized.streakDays > 0) normalized.streakDays else it.streakDays,
                    lastCheckinAt = if (signedToday) now else it.lastCheckinAt,
                    // 记下自然日，跨天后本地签到记录自动失效。
                    lastCheckinDay = if (signedToday) day else it.lastCheckinDay,
                    // 上游状态查询结果一并落到本地，供下一次判断用。
                    checkinClaimable = if (signedToday) false else it.checkinClaimable,
                    checkinActive = it.checkinActive,
                    quotaText = if (snapshot != null) afterText else it.quotaText,
                    quotaValue = if (snapshot != null) afterValue else it.quotaValue,
                    quotaUpdatedAt = if (snapshot != null) now else it.quotaUpdatedAt,
                    lastCheckinDelta = delta,
                    lastCheckinBefore = if (beforeValue > 0.0) beforeValue else it.lastCheckinBefore,
                    lastCheckinAfter = if (snapshot != null) afterValue else it.lastCheckinAfter,
                )
            }
            val okForLog = normalized.ok || normalized.alreadyCheckedIn || pendingCaptcha
            addOperationLog(
                "/operations/accounts/checkin",
                "签到 ${account.displayLabel}：$detail",
                ok = okForLog,
                channel = account.channel,
                accountId = accountId,
                error = if (!okForLog) normalized.message.ifBlank { "签到失败" } else "",
            )
            Result.success(normalized.copy(message = detail, credit = delta))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            updateAccount(accountId) {
                it.copy(
                    checkinStatus = if (it.checkedInOn(CheckinClock.today())) "今日已签" else "签到失败",
                    checkinDetail = "签到失败：${e.message ?: "网络错误"}",
                )
            }
            addOperationLog(
                "/operations/accounts/checkin",
                "签到 ${account.displayLabel} 失败",
                ok = false,
                channel = account.channel,
                accountId = accountId,
                error = e.message.orEmpty(),
            )
            Result.failure(e)
        } finally {
            setBusy("checkin:$accountId", null)
        }
    }

    suspend fun checkinChannel(channelId: String): String {
        val accounts = accountsForChannel(channelId).filter { !it.disabled }
        if (accounts.isEmpty()) return "未登录账号"
        var ok = 0
        var already = 0
        var pending = 0
        var failed = 0
        for (account in accounts) {
            val result = checkin(account.id).getOrNull()
            when {
                result == null -> failed++
                result.alreadyCheckedIn -> already++
                result.needsCaptcha -> pending++
                result.ok -> ok++
                else -> failed++
            }
        }
        val name = Channel.fromId(channelId)?.displayName ?: channelId
        addOperationLog(
            "/operations/accounts/checkin-channel",
            "批量签到 $name：成功 $ok，已签到 $already，待验证 $pending，失败 $failed",
            ok = failed == 0,
            channel = channelId,
            error = if (failed > 0) "$failed 个账号签到失败" else "",
        )
        val summary = summarizeChannelCheckin(channelId)
        setChannelActionStatus(channelId, summary)
        return summary
    }

    fun summarizeChannelCheckin(channelId: String): String {
        val accounts = accountsForChannel(channelId)
        if (accounts.isEmpty()) return "未登录账号"
        return accounts.joinToString("\n") { account ->
            val detail = account.checkinDetail.ifBlank { account.checkinStatus.ifBlank { "尚未签到" } }
            "${account.displayLabel}：$detail"
        }
    }

    suspend fun completeRaccoonDailyClaim(accountId: String, result: CheckinResult): String {
        val account = accountById(accountId) ?: return result.message
        val before = account.quotaValue
        val beforeText = account.quotaText
        val snapshot = try {
            ChannelApi.fetchQuotaSnapshot(account)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val after = snapshot?.amount ?: before
        val afterText = snapshot?.text ?: beforeText
        val delta = when {
            result.alreadyCheckedIn || !result.ok -> 0.0
            before > 0.0 && snapshot != null && after > before -> after - before
            result.ok && result.credit > 0.0 -> result.credit
            else -> 0.0
        }
        val unit = quotaUnitOf(afterText.ifBlank { beforeText })
        val detail = buildCheckinDetail(result, delta, before, after, afterText, unit)
        val now = System.currentTimeMillis()
        val day = CheckinClock.today()
        val statusLabel = when {
            result.ok && !result.alreadyCheckedIn -> "已领取"
            result.ok || result.alreadyCheckedIn -> "今日已签"
            else -> "领取失败"
        }
        val signedToday = result.ok || result.alreadyCheckedIn
        updateAccount(accountId) {
            it.copy(
                todayCheckedIn = if (signedToday) true else it.checkedInOn(day),
                checkinStatus = statusLabel,
                checkinDetail = detail,
                dailyCredit = if (delta > 0.0) delta else if (result.ok && !result.alreadyCheckedIn && result.credit > 0.0) result.credit else it.dailyCredit,
                totalCredits = if (delta > 0.0) it.totalCredits + delta else it.totalCredits,
                streakDays = if (result.streakDays > 0) result.streakDays else it.streakDays,
                lastCheckinAt = if (signedToday) now else it.lastCheckinAt,
                lastCheckinDay = if (signedToday) day else it.lastCheckinDay,
                checkinClaimable = if (signedToday) false else it.checkinClaimable,
                quotaText = if (snapshot != null) afterText else it.quotaText,
                quotaValue = if (snapshot != null) after else it.quotaValue,
                quotaUpdatedAt = if (snapshot != null) now else it.quotaUpdatedAt,
                lastCheckinDelta = delta,
                lastCheckinBefore = if (before > 0.0) before else it.lastCheckinBefore,
                lastCheckinAfter = if (snapshot != null) after else it.lastCheckinAfter,
            )
        }
        addOperationLog(
            "/operations/accounts/checkin",
            "领取每日积分 ${account.displayLabel}：$detail",
            ok = result.ok || result.alreadyCheckedIn,
            channel = account.channel,
            accountId = accountId,
            error = if (!result.ok && !result.alreadyCheckedIn) result.message.orEmpty() else "",
        )
        try {
            refreshCheckinStatus(accountId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
        // 回查状态可能因为上游缓存滞后仍返回“未签到”，这里用本次领取结果覆盖回去，
        // 否则刚领完积分的账号会被回查改回“未签到”，本地记录也就失效了。
        updateAccount(accountId) {
            it.copy(
                checkinStatus = statusLabel,
                checkinDetail = detail,
                todayCheckedIn = if (signedToday) true else it.todayCheckedIn,
                lastCheckinDay = if (signedToday) day else it.lastCheckinDay,
                checkinClaimable = if (signedToday) false else it.checkinClaimable,
            )
        }
        setChannelActionStatus("raccoon", summarizeChannelCheckin("raccoon"))
        return detail
    }

    suspend fun refreshCheckinStatus(accountId: String): Result<CheckinStatus> {
        val account = accountById(accountId) ?: return Result.failure(IllegalStateException("账号不存在"))
        return try {
            val fresh = ensureFreshToken(account) ?: error("登录态已失效，请重新登录")
            val status = ChannelApi.checkinStatus(fresh)
            val day = CheckinClock.today()
            updateAccount(accountId) {
                it.copy(
                    // 上游说没签到就以它为准（可能是在别的设备上签的）。
                    todayCheckedIn = status.todayCheckedIn,
                    dailyCredit = if (status.dailyCredit > 0.0) status.dailyCredit else it.dailyCredit,
                    totalCredits = if (status.totalCredits > 0.0) status.totalCredits else it.totalCredits,
                    streakDays = if (status.streakDays > 0) status.streakDays else it.streakDays,
                    checkinStatus = if (status.todayCheckedIn) "今日已签" else if (status.claimable) "可领取" else if (status.active) "未签到" else "无活动",
                    checkinDetail = status.message.ifBlank { it.checkinDetail },
                    // 记录今天的查询结果，供下一次签到直接复用。
                    lastCheckinDay = day,
                    checkinClaimable = status.claimable,
                    checkinActive = status.active,
                )
            }
            Result.success(status)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun refreshAccountInfo(accountId: String): Result<Account> {
        val account = accountById(accountId) ?: return Result.failure(IllegalStateException("账号不存在"))
        return try {
            val generation = dataGeneration.get()
            val fresh = ensureFreshToken(account) ?: error("登录态已失效，请重新登录")
            val updated = ChannelApi.fetchAccountInfo(fresh)
            val snapshot = try {
                ChannelApi.fetchQuotaSnapshot(updated)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (dataGeneration.get() != generation || accountById(accountId) == null) {
                error("账号已删除或本地数据已清除")
            }
            val now = System.currentTimeMillis()
            updateAccount(accountId) { existing ->
                existing.copy(
                    userId = updated.userId.ifBlank { existing.userId },
                    nickname = updated.nickname.ifBlank { existing.nickname },
                    phone = updated.phone.ifBlank { existing.phone },
                    email = updated.email.ifBlank { existing.email },
                    enterpriseId = updated.enterpriseId.ifBlank { existing.enterpriseId },
                    quotaText = snapshot?.text ?: existing.quotaText,
                    quotaValue = snapshot?.amount ?: existing.quotaValue,
                    quotaUpdatedAt = if (snapshot != null) now else existing.quotaUpdatedAt,
                )
            }
            val merged = accountById(accountId) ?: error("账号已删除")
            addOperationLog(
                "/operations/accounts/refresh",
                "刷新账号：${merged.displayLabel} · 可用 ${merged.quotaText.ifBlank { "未获取" }}",
                channel = account.channel,
                accountId = accountId,
            )
            Result.success(merged)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            addOperationLog(
                "/operations/accounts/refresh",
                "刷新账号失败：${account.displayLabel}",
                ok = false,
                channel = account.channel,
                accountId = accountId,
                error = e.message.orEmpty(),
            )
            Result.failure(e)
        }
    }

    suspend fun refreshChannelAccounts(channelId: String): Pair<Int, Int> {
        val ids = accountsForChannel(channelId).map { it.id }
        if (ids.isEmpty()) return 0 to 0
        var ok = 0
        for (id in ids) {
            if (refreshAccountInfo(id).isSuccess) ok++
        }
        val name = Channel.fromId(channelId)?.displayName ?: channelId
        addOperationLog(
            "/operations/accounts/refresh-channel",
            "批量刷新账号信息 $name：成功 $ok/${ids.size}",
            ok = ok == ids.size,
            channel = channelId,
            error = if (ok < ids.size) "${ids.size - ok} 个账号刷新失败" else "",
        )
        return ok to ids.size
    }

    suspend fun refreshQuota(accountId: String): Result<QuotaSnapshot> {
        val account = accountById(accountId) ?: return Result.failure(IllegalStateException("账号不存在"))
        return try {
            val generation = dataGeneration.get()
            val fresh = ensureFreshToken(account) ?: error("登录态已失效，请重新登录")
            val snapshot = ChannelApi.fetchQuotaSnapshot(fresh) ?: error("额度接口未返回数据")
            if (dataGeneration.get() != generation || accountById(accountId) == null) {
                error("账号已删除或本地数据已清除")
            }
            val now = System.currentTimeMillis()
            updateAccount(accountId) {
                it.copy(quotaText = snapshot.text, quotaValue = snapshot.amount, quotaUpdatedAt = now)
            }
            Result.success(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    /**
     * 停止网关后的额度结算：
     * 用停止前各账号的余额快照与停止后重新拉取的余额作差，按渠道汇总消耗额度并写入 stats。
     * 拿不到任一账号的新余额时不覆盖旧消耗（quotaSettled 保持 false，下次启动不自动清零）。
     */
    fun scheduleQuotaSettlementAfterStop() {
        val generation = dataGeneration.get()
        // 取启动时捕获的额度基准（不再拿停止前的最新余额当基准，避免已刷新的账号重复扣除）。
        val before = HashMap<String, Pair<String, Double>>()
        quotaBaseline.forEach { (id, pair) -> before[id] = pair }
        quotaBaseline.clear()
        if (before.isEmpty()) {
            // 无额度基准（账号从未刷过额度）：无法归因消耗，不阻塞下次启动清零。
            settleQuotaConsumed(emptyList())
            return
        }
        scope.launch {
            val consumed = LinkedHashMap<String, QuotaConsumed>()
            var fetchedAny = false
            for ((id, pair) in before) {
                if (dataGeneration.get() != generation) return@launch
                val current = accountById(id) ?: continue
                val snapshot = try {
                    val fresh = ensureFreshToken(current) ?: continue
                    ChannelApi.fetchQuotaSnapshot(fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                } ?: continue
                fetchedAny = true
                val now = System.currentTimeMillis()
                updateAccount(id) {
                    it.copy(quotaText = snapshot.text, quotaValue = snapshot.amount, quotaUpdatedAt = now)
                }
                val delta = (pair.second - snapshot.amount).coerceAtLeast(0.0)
                if (delta > 0.0) {
                    val (channel, _) = pair
                    val unit = snapshot.unit.ifBlank { "credits" }
                    val prev = consumed[channel]
                    consumed[channel] = if (prev == null) {
                        QuotaConsumed(channel, delta, unit)
                    } else prev.copy(amount = prev.amount + delta)
                }
            }
            if (dataGeneration.get() != generation) return@launch
            if (!fetchedAny) {
                markSessionUnsettled()
                return@launch
            }
            settleQuotaConsumed(consumed.values.toList())
            addOperationLog(
                "/operations/accounts/quota-settle",
                "停止网关后结算消耗：${consumed.size} 个渠道",
                ok = true,
                error = "",
            )
        }
    }

    /** 进程冷启动时为可用账号各刷新一次额度。 */
    fun scheduleStartupQuotaRefresh() {
        if (!startupQuotaRefreshStarted.compareAndSet(false, true)) return
        scope.launch {
            val generation = dataGeneration.get()
            val accounts = _accounts.value.filter { !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank() }
            if (accounts.isEmpty()) return@launch
            var ok = 0
            for (account in accounts) {
                if (dataGeneration.get() != generation) return@launch
                if (refreshQuota(account.id).isSuccess) ok++
            }
            if (dataGeneration.get() != generation) return@launch
            addOperationLog(
                "/operations/accounts/quota-startup",
                "冷启动刷新额度：成功 $ok/${accounts.size} 个账号",
                ok = ok == accounts.size,
                error = if (ok < accounts.size) "${accounts.size - ok} 个账号额度刷新失败" else "",
            )
        }
    }

    private fun persistSettings() {
        scope.launch { persistMutex.withLock { writeSettings(_settings.value) } }
    }

    private fun writeSettings(value: AppSettings) {
        prefs.edit().putString(KEY_SETTINGS, value.toJson().toString()).apply()
    }

    /**
     * 账号表写入去抖。
     *
     * 原来每次 [updateAccount] 都会排一个完整的序列化 + 写盘任务；连续刷新几十个账号时，
     * 队列会堆积大量重复的整表写入。这里只保留一个待写信号，由单个协程把最新快照写下去。
     *
     * 标记必须在读快照之前清掉：否则写盘期间发生的更新会被当成“已在写”而丢掉。
     */
    private fun persistAccounts() {
        if (!accountsDirty.compareAndSet(false, true)) return
        val generation = dataGeneration.get()
        scope.launch {
            try {
                persistMutex.withLock {
                    // 先清标记再读快照：读快照之后发生的更新会看到标记为 false，
                    // 重新排一个写任务，不会被本次写覆盖掉。
                    accountsDirty.set(false)
                    if (dataGeneration.get() != generation) return@withLock
                    runCatching {
                        val arr = JSONArray()
                        _accounts.value.forEach { arr.put(it.toJson(secret)) }
                        prefs.edit().putString(KEY_ACCOUNTS, arr.toString()).apply()
                    }.onFailure { Log.w(TAG, "persist accounts failed: ${it.message}") }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "persist accounts failed: ${e.message}")
            }
        }
    }

    private fun persistModels() {
        scope.launch {
            persistMutex.withLock {
                runCatching {
                    val arr = JSONArray()
                    _models.value.forEach { arr.put(it.toJson()) }
                    prefs.edit().putString(KEY_MODELS, arr.toString()).apply()
                }.onFailure { Log.w(TAG, "persist models failed: ${it.message}") }
            }
        }
    }

    private fun persistStats() {
        scope.launch {
            persistMutex.withLock {
                runCatching {
                    prefs.edit().putString(KEY_STATS, _stats.value.toJson().toString()).apply()
                }.onFailure { Log.w(TAG, "persist stats failed: ${it.message}") }
            }
        }
    }

    private fun loadLogs(): List<GatewayLog> {
        val file = File(appContext.filesDir, LOG_FILE)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                runCatching { arr.optJSONObject(i)?.let { GatewayLog.fromJson(it) } }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 日志写入去抖。
     *
     * 原来每条日志都会排一个任务，把整份日志序列化后写文件并 fsync；持续请求时队列会堆积。
     * 这里合并成单个待写信号，写入时取最新快照。
     */
    private fun persistLogs() {
        if (!logsDirty.compareAndSet(false, true)) return
        val generation = dataGeneration.get()
        scope.launch {
            try {
                logsMutex.withLock {
                    logsDirty.set(false)
                    // 本地数据被清除后就不该再把旧日志写回去。
                    if (dataGeneration.get() != generation) return@withLock
                    runCatching {
                        val arr = JSONArray()
                        _logs.value.forEach { arr.put(it.toJson()) }
                        val file = File(appContext.filesDir, LOG_FILE)
                        val tmp = File(appContext.filesDir, "$LOG_FILE.tmp")
                        FileOutputStream(tmp).use { out ->
                            out.write(arr.toString().toByteArray(Charsets.UTF_8))
                            out.fd.sync()
                        }
                        try {
                            Files.move(
                                tmp.toPath(),
                                file.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE,
                            )
                        } catch (_: AtomicMoveNotSupportedException) {
                            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        }
                    }.onFailure { Log.w(TAG, "persist logs failed: ${it.message}") }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "persist logs failed: ${e.message}")
            }
        }
    }

    suspend fun wipeLocalData() = withContext(Dispatchers.IO) {
        persistMutex.withLock {
            logsMutex.withLock {
                val reset = AppSettings(localKey = randomKey())
                dataGeneration.incrementAndGet()
                _accounts.value = emptyList()
                _models.value = emptyList()
                _logs.value = emptyList()
                _stats.value = GatewayStats()
                _channelActionStatus.value = emptyMap()
                _busy.value = emptyMap()
                _notice.value = ""
                _gatewayError.value = ""
                sticky.clear()
                roundRobin.clear()
                accountCooldownUntil.clear()
                modelCooldownUntil.clear()
                _settings.value = reset
                check(prefs.edit().clear().putString(KEY_SETTINGS, reset.toJson().toString()).commit()) {
                    "无法清除本地设置"
                }
                Files.deleteIfExists(File(appContext.filesDir, LOG_FILE).toPath())
                Files.deleteIfExists(File(appContext.filesDir, "$LOG_FILE.tmp").toPath())
                secret.clearKey()
            }
        }
        Unit
    }

    companion object {
        private const val TAG = "AppRepository"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_ACCOUNTS = "accounts"
        private const val KEY_MODELS = "models"
        private const val KEY_STATS = "stats"
        private const val LOG_FILE = "gateway_logs.json"
        private const val MAX_LOGS = 1000
        /** 条纹锁槽位数：足够让不同账号并行，又不会无限增长。 */
        private const val LOCK_STRIPES = 64
        /** 粘滞表条目上限：超过就淘汰最早的。 */
        private const val STICKY_MAX_ENTRIES = 512
        /** 后台续期扫描间隔：15 分钟。 */
        private const val TOKEN_MAINTENANCE_INTERVAL_MS = 15 * 60_000L
        const val FALLBACK_NOTE = "内置兜底"

        val instance: AppRepository by lazy { AppRepository() }
    }
}

/**
 * 定长条纹锁：把任意字符串 key 映射到固定数量的 [Mutex] 上。
 *
 * 相比按 key 建 Map，条数固定、不会因为历史 key 累积而泄漏。
 * 代价是不同 key 可能共用一把锁，但签到与模型同步都是低频操作，这个串行化可以接受。
 */
private class StripedLocks(private val stripes: Int) {
    private val locks = Array(stripes) { Mutex() }

    fun forKey(key: String): Mutex {
        // 字符串散列不用 String.hashCode：它对短字符串分布不均，容易把锁挤到少数槽位。
        var hash = 0
        for (element in key) hash = 31 * hash + element.code
        val index = (hash and 0x7fffffff) % locks.size
        return locks[index]
    }
}
