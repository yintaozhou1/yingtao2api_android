package com.all.yt.net

import android.os.SystemClock
import com.all.yt.data.AppRepository
import com.all.yt.data.Channel
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ModelInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException

internal sealed interface ModelProbeResult {
    data class Success(
        val elapsedMs: Long,
        val reasoningFirst: Boolean,
        val switchedAccountCount: Int = 0,
    ) : ModelProbeResult
    data class Failure(val message: String) : ModelProbeResult
}

/** 单次探测失败归类：账号自身异常（换号） vs 模型/请求异常（换号也无效）。 */
internal enum class ProbeFailureKind {
    /** Token 过期/失效（401）：标需重登并换下一个账号。 */
    Credential,
    /** 额度为 0 / 积分不足 / 402 / 限流 429：冷却该账号并换下一个账号。 */
    QuotaOrRateLimit,
    /** 权限拒绝（403 非内容安全）或上游 5xx / 网络超时：短冷却并换下一个账号。 */
    TransientOrAccountBlocked,
    /** 内容安全审核（11140 等）、参数错误 400/404/422：与具体账号无关，直接终止不再换号。 */
    ModelOrRequest,
}

internal data class ProbeAttemptOutcome(
    val result: ModelProbeResult,
    val kind: ProbeFailureKind?,
    val retryAfterMs: Long? = null,
    /** 本次探测实际使用的账号（401 后已强制续期时为新账号）。 */
    val account: com.all.yt.data.Account? = null,
)

private val perDayRegex = Regex("per.?day|daily|每天|今日|当日|每日", RegexOption.IGNORE_CASE)
private val quotaExhaustedRegex = Regex(
    "积分不足|余额不足|额度不足|insufficient[_\\s]+(points|balance|credits|quota)|exceeded the quota|4008|quota[_\\s]+exceeded|balance[_\\s]+is[_\\s]+0",
    RegexOption.IGNORE_CASE,
)
private val rateLimitRegex = Regex("rate.?limit|RPM|TPM|频率限制|请求过快|频繁|too many requests", RegexOption.IGNORE_CASE)
private val contentPolicyRegex = Regex("11140|request illegal|安全审核|safety review|content[_\\s]+policy|敏感内容", RegexOption.IGNORE_CASE)

internal fun classifyProbeStatus(status: Int, rawMessage: String): ProbeFailureKind {
    val msg = rawMessage
    if (status == 401) return ProbeFailureKind.Credential
    if (contentPolicyRegex.containsMatchIn(msg)) return ProbeFailureKind.ModelOrRequest
    if (status == 402) return ProbeFailureKind.QuotaOrRateLimit
    if (quotaExhaustedRegex.containsMatchIn(msg) && (status !in 400..499 || status == 429 || status == 402 || status == 403 || status == 200)) {
        return ProbeFailureKind.QuotaOrRateLimit
    }
    if (status == 429) return ProbeFailureKind.QuotaOrRateLimit
    if (status == 403) {
        // access_rejected / 4011 属于账号权限被拒，允许换号短冷却；其余 403 若无内容安全词则按权限异常换号。
        return ProbeFailureKind.TransientOrAccountBlocked
    }
    if (status in 400..499 && status !in listOf(408)) {
        // 400 / 404 / 422 等参数/模型不支持：换号无意义，不冷却健康账号。
        return ProbeFailureKind.ModelOrRequest
    }
    return ProbeFailureKind.TransientOrAccountBlocked
}

internal object ModelProbe {
    private const val PerAccountTimeoutMs = 10_000
    private const val MaxAccountsToTry = 4

    suspend fun run(repo: AppRepository, model: ModelInfo): ModelProbeResult = withContext(Dispatchers.IO) {
        val allBase = repo.accountsForChannel(model.channel).filter {
            !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
        }
        if (allBase.isEmpty()) {
            val hasRelogin = repo.accountsForChannel(model.channel).any { it.needsRelogin }
            return@withContext ModelProbeResult.Failure(
                if (hasRelogin) "该渠道已登录账号均需重新登录，请先处理异常账号" else "该渠道没有可用账号，请先登录"
            )
        }
        val gatewayOrder = repo.candidateAccounts(model.channel, "model-probe:${model.key}", model.modelId)
        val gatewayIds = gatewayOrder.mapTo(HashSet()) { it.id }
        val ordered = (
            gatewayOrder.filter { !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank() } +
                allBase.filter { it.id !in gatewayIds }
            ).distinctBy { it.id }
            .sortedBy { it.quotaValue == 0.0 && it.quotaText.isNotBlank() }

        val tried = mutableListOf<String>()
        val toTry = ordered.take(MaxAccountsToTry)
        for ((idx, candidate) in toTry.withIndex()) {
            val outcome = probeOneAccount(repo, model, candidate)
            when (val result = outcome.result) {
                is ModelProbeResult.Success -> {
                    return@withContext if (idx > 0) {
                        result.copy(switchedAccountCount = idx)
                    } else result
                }
                is ModelProbeResult.Failure -> {
                    tried += result.message
                    applyProbeFailureHealth(repo, model, outcome.account ?: candidate, outcome)
                    if (outcome.kind == ProbeFailureKind.ModelOrRequest) {
                        return@withContext result
                    }
                }
            }
        }

        ModelProbeResult.Failure(summarizeProbeFailures(tried))
    }

    private fun summarizeProbeFailures(failures: List<String>): String {
        if (failures.isEmpty()) return "检测失败，请稍后重试"
        if (failures.size == 1) return failures.first()
        // 多条失败合并为简洁摘要，不抛一长串冗余报错
        val joined = failures.joinToString("；")
        val reasons = buildList {
            val q = failures.count { quotaExhaustedRegex.containsMatchIn(it) || it.startsWith("HTTP 402") || it.startsWith("HTTP 429") }
            val c = failures.count { it.startsWith("HTTP 401") || it.contains("登录态") }
            val t = failures.size - q - c
            if (q > 0) add("${q} 个账号额度不足或限流")
            if (c > 0) add("${c} 个账号登录态失效")
            if (t > 0) add("${t} 个账号响应超时或上游异常")
        }
        return if (reasons.isNotEmpty()) {
            "已自动尝试 ${failures.size} 个账号均不可用：" + reasons.joinToString("，")
        } else {
            "已尝试 ${failures.size} 个账号均失败：$joined"
        }
    }

    private suspend fun probeOneAccount(
        repo: AppRepository,
        model: ModelInfo,
        account: com.all.yt.data.Account,
    ): ProbeAttemptOutcome {
        val perAttemptTimeout = PerAccountTimeoutMs.toLong()
        var accountAfterRefresh: com.all.yt.data.Account = account
        val outcomeOrNull: ProbeAttemptOutcome? = withTimeoutOrNull(perAttemptTimeout) {
            val ready = repo.ensureFreshToken(account)?.takeIf {
                !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
            }
            if (ready == null) {
                ProbeAttemptOutcome(ModelProbeResult.Failure("登录态不可用，请重新登录"), ProbeFailureKind.Credential)
            } else {
                var capturedKind: ProbeFailureKind? = null
                var capturedRetry: Long? = null
                val res = measureModelProbe(SystemClock::elapsedRealtimeNanos, listOf(ready.accessToken, ready.refreshToken)) { request, onDelta ->
                    try {
                        val chatRes = ChannelApi.chat(ready, model, request, perAttemptTimeout.toInt(), onDelta)
                        if (!chatRes.ok) {
                            val effStatus = OpenAiSseAccumulator.classifyUpstreamFailure(null, chatRes.error, chatRes.statusCode)
                            capturedKind = classifyProbeStatus(effStatus, chatRes.error)
                            capturedRetry = chatRes.retryAfterMs
                        }
                        chatRes
                    } catch (e: ApiException) {
                        val bodyMsg = runCatching {
                            JSONObject(e.responseBody).optString("message").ifBlank { e.responseBody }
                        }.getOrDefault(e.responseBody)
                        val effStatus = OpenAiSseAccumulator.classifyUpstreamFailure(null, bodyMsg, e.statusCode)
                        capturedKind = classifyProbeStatus(effStatus, bodyMsg)
                        capturedRetry = e.retryAfterMs
                        throw e
                    }
                }
                if (res is ModelProbeResult.Failure) {
                    val kind = capturedKind ?: classifyProbeStatus(extractHttpStatusFromText(res.message), res.message)
                    // 401 且尚未被标记重登：先强制续期一次再探测（与网关一致），
                    // 避免 access token 过期被误判为「登录态失效」而把好号标死。
                    if (kind == ProbeFailureKind.Credential && ready.refreshToken.isNotBlank() && !ready.needsRelogin) {
                        val refreshed = runCatching {
                            repo.refreshAfterUnauthorized(ready.id, ready.accessToken)
                        }.getOrNull()
                        if (refreshed != null && !refreshed.needsRelogin && refreshed.accessToken.isNotBlank()) {
                            accountAfterRefresh = refreshed
                            var retryKind: ProbeFailureKind? = null
                            val retry = measureModelProbe(
                                SystemClock::elapsedRealtimeNanos,
                                listOf(refreshed.accessToken, refreshed.refreshToken),
                            ) { request, onDelta ->
                                try {
                                    val chatRes = ChannelApi.chat(refreshed, model, request, perAttemptTimeout.toInt(), onDelta)
                                    if (!chatRes.ok) {
                                        val effStatus = OpenAiSseAccumulator.classifyUpstreamFailure(null, chatRes.error, chatRes.statusCode)
                                        retryKind = classifyProbeStatus(effStatus, chatRes.error)
                                    }
                                    chatRes
                                } catch (e: ApiException) {
                                    val bodyMsg = runCatching {
                                        JSONObject(e.responseBody).optString("message").ifBlank { e.responseBody }
                                    }.getOrDefault(e.responseBody)
                                    val effStatus = OpenAiSseAccumulator.classifyUpstreamFailure(null, bodyMsg, e.statusCode)
                                    retryKind = classifyProbeStatus(effStatus, bodyMsg)
                                    throw e
                                }
                            }
                            if (retry is ModelProbeResult.Success) {
                                return@withTimeoutOrNull ProbeAttemptOutcome(retry, null, account = refreshed)
                            }
                            val retryFailure = retry as? ModelProbeResult.Failure
                            if (retryFailure != null) {
                                return@withTimeoutOrNull ProbeAttemptOutcome(
                                    retryFailure,
                                    retryKind ?: classifyProbeStatus(extractHttpStatusFromText(retryFailure.message), retryFailure.message),
                                    capturedRetry,
                                    account = refreshed,
                                )
                            }
                        }
                    }
                    ProbeAttemptOutcome(res, kind, capturedRetry, account = accountAfterRefresh)
                } else {
                    ProbeAttemptOutcome(res, null, account = accountAfterRefresh)
                }
            }
        }
        return outcomeOrNull ?: ProbeAttemptOutcome(
            ModelProbeResult.Failure("检测超时，10 秒内未收到首 Token"),
            ProbeFailureKind.TransientOrAccountBlocked,
        )
    }

    private fun extractHttpStatusFromText(msg: String): Int =
        Regex("HTTP\\s+(\\d{3})").find(msg)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun applyProbeFailureHealth(
        repo: AppRepository,
        model: ModelInfo,
        account: com.all.yt.data.Account,
        outcome: ProbeAttemptOutcome,
    ) {
        runCatching {
            when (outcome.kind) {
                ProbeFailureKind.Credential -> {
                    // 401 后已强制续期仍失败：只有仓库已把账号置为 needsRelogin（refresh_token 被拒）才标死；
                    // 瞬时网络失败导致的续期失败不标死，只短冷却。
                    val latest = repo.accountById(account.id)
                    if (latest != null && latest.needsRelogin) {
                        repo.markNeedsReloginIfToken(account.id, account.accessToken)
                    } else {
                        repo.coolDownAccount(account.id, model.modelId, 30_000L)
                    }
                    repo.invalidateStickyAccount(account.id)
                }
                ProbeFailureKind.QuotaOrRateLimit -> {
                    val msg = outcome.result.let { (it as? ModelProbeResult.Failure)?.message.orEmpty() }
                    val perDay = perDayRegex.containsMatchIn(msg)
                    val quotaZero = quotaExhaustedRegex.containsMatchIn(msg) || msg.startsWith("HTTP 402")
                    val duration = when {
                        outcome.retryAfterMs != null -> outcome.retryAfterMs!!.coerceAtLeast(10_000L)
                        perDay || (quotaZero && account.channel != Channel.TRAE.id) -> 30 * 60_000L
                        else -> 120_000L
                    }
                    val modelScoped = !quotaZero && rateLimitRegex.containsMatchIn(msg) && !perDay
                    repo.coolDownAccount(account.id, model.modelId, duration, modelScoped = modelScoped)
                    repo.invalidateStickyAccount(account.id)
                }
                ProbeFailureKind.TransientOrAccountBlocked -> {
                    repo.coolDownAccount(account.id, model.modelId, outcome.retryAfterMs ?: 10_000L)
                    repo.invalidateStickyAccount(account.id)
                }
                else -> Unit
            }
        }
    }
}

// Throwing from the delta callback unwinds the channel's stream reader and its connection cleanup.
private class FirstProbeToken(val result: ModelProbeResult.Success) : IOException()

internal suspend fun measureModelProbe(
    monotonicNanos: () -> Long,
    secrets: List<String> = emptyList(),
    chat: suspend (ChatRequest, (ChatDelta) -> Unit) -> ChatResult,
): ModelProbeResult {
    val request = ChatRequest(
        messages = listOf(ChatMessage(role = "user", content = "只回复 OK")),
        toolChoice = "none",
        maxTokens = 8,
    )
    val context = currentCoroutineContext()
    val started = monotonicNanos()
    return try {
        val response = chat(request) { delta ->
            context.ensureActive()
            if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty()) {
                val elapsedMs = ((monotonicNanos() - started) / 1_000_000).coerceAtLeast(0)
                throw FirstProbeToken(ModelProbeResult.Success(elapsedMs, delta.content.isEmpty()))
            }
        }
        if (response.ok) ModelProbeResult.Failure("上游结束了响应，但未返回文本或推理 Token")
        else ModelProbeResult.Failure(probeError(response.statusCode, response.error, secrets))
    } catch (e: FirstProbeToken) {
        e.result
    } catch (e: CancellationException) {
        throw e
    } catch (_: SocketTimeoutException) {
        ModelProbeResult.Failure("连接或等待首 Token 超时")
    } catch (e: ApiException) {
        val body = runCatching { JSONObject(e.responseBody) }.getOrNull()
        val message = body?.optJSONObject("error")?.optString("message").orEmpty()
            .ifBlank { body?.optString("message").orEmpty() }
        ModelProbeResult.Failure(probeError(e.statusCode, message, secrets))
    } catch (_: IOException) {
        ModelProbeResult.Failure("连接上游失败，请检查网络或稍后重试")
    } catch (_: Exception) {
        ModelProbeResult.Failure("检测请求失败，请检查渠道配置")
    }
}

private val bearerValue = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/-]+=*")
private val whitespace = Regex("\\s+")

private fun probeError(status: Int, message: String, secrets: List<String>): String {
    val prefix = if (status in 400..599) "HTTP $status" else "上游返回错误"
    var safe = message
    secrets.filter(String::isNotBlank).forEach { safe = safe.replace(it, "[已隐藏]") }
    safe = safe.replace(bearerValue, "Bearer [已隐藏]").replace(whitespace, " ").trim().take(180)
    if (safe.isBlank() || safe == prefix) return prefix
    return if (safe.startsWith("$prefix ") || safe.startsWith("$prefix：")) safe else "$prefix：$safe"
}
