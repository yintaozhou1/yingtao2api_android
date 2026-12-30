package com.all.yt.net

import com.all.yt.data.Account
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * TRAE v5 回合的结算记录查询：`POST /api/v1/commercial/get_session_usage`。
 *
 * 2026-12-27 实测（magpie-community/plugins#3038）：v5 的 token_usage 里
 * `cache_read_input_tokens` 恒为 0，真实缓存读取在按 `turn.user_message_id`
 * 命名的结算记录 `user_usage_group_by_session.extra_info.cache_read_token` 里；
 * 记录通常在回答结束后 1 秒左右落库，所以带 3 秒有界轮询。
 */
internal object TraeBilling {
    private const val HOST = "https://api5-normal.mchost.guru"
    private const val PATH = "/api/v1/commercial/get_session_usage"
    private const val WAIT_MS = 3_000L
    private const val REQUEST_TIMEOUT_MS = 1_500L
    private const val LAST_RESERVE_MS = 250L
    private val SETTLE_PAUSES = longArrayOf(150L, 300L, 550L, 800L, 900L)

    data class Settled(
        val cacheRead: Int?,
        val cacheWrite: Int?,
        val input: Int?,
        val output: Int?,
        val credits: Double?,
    )

    suspend fun settle(account: Account, sessionId: String): Settled? {
        if (sessionId.isBlank() || account.accessToken.isBlank()) return null
        return withTimeoutOrNull(WAIT_MS) {
            val deadline = System.currentTimeMillis() + WAIT_MS
            var last: Settled? = null
            var attempt = 0
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val result = try {
                    Http.request(
                        "POST",
                        "$HOST$PATH",
                        mapOf(
                            "Content-Type" to "application/json",
                            "Authorization" to "Cloud-IDE-JWT ${account.accessToken}",
                        ),
                        JSONObject().put("session_id", sessionId).toString(),
                        1_500,
                        minOf(REQUEST_TIMEOUT_MS, remaining.coerceAtLeast(200L)).toInt(),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (result != null) {
                    if (result.code in 400..499 && result.code != 429) return@withTimeoutOrNull null
                    if (result.code in 200..299) {
                        val parsed = parse(result.body)
                        if (parsed != null) {
                            last = parsed
                            val cacheHit = (parsed.cacheRead ?: 0) > 0 || (parsed.cacheWrite ?: 0) > 0
                            val hasCredit = (parsed.credits ?: 0.0) > 0.0
                            if (cacheHit || hasCredit) return@withTimeoutOrNull parsed
                        } else {
                            // code 非 0 的结算记录不会再变，直接结束。
                            val rejected = runCatching { JSONObject(result.body) }.getOrNull()
                            val data = rejected?.optJSONObject("data") ?: rejected
                            val code = (data?.opt("code") ?: rejected?.opt("code"))?.toString()
                            if (code != null && code != "0") return@withTimeoutOrNull null
                        }
                    }
                }
                val left = deadline - System.currentTimeMillis() - LAST_RESERVE_MS
                if (left <= 0) break
                val pause = SETTLE_PAUSES[minOf(attempt, SETTLE_PAUSES.size - 1)]
                delay(minOf(left, pause))
                attempt++
            }
            // 记录已带 input/output 但 cache 为 0 也视为已结算（可信的 0）。
            last?.takeIf { (it.input ?: 0) > 0 || (it.output ?: 0) > 0 }
        }
    }

    private fun parse(body: String): Settled? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val code = (data.opt("code") ?: root.opt("code"))?.toString()
        if (code != null && code != "0") return null
        val bill = data.optJSONObject("user_usage_group_by_session")
            ?: data.optJSONObject("userUsageGroupBySession")
            ?: data
        val info = bill.optJSONObject("extra_info") ?: bill.optJSONObject("extraInfo") ?: JSONObject()
        val cacheRead = TraeUsage.nonNegInt(info, "cache_read_token")
            ?: TraeUsage.nonNegInt(info, "cacheReadToken")
            ?: TraeUsage.nonNegInt(info, "cache_read_tokens")
            ?: TraeUsage.nonNegInt(info, "cached_tokens")
            ?: TraeUsage.nonNegInt(info, "prompt_cache_hit_tokens")
        val cacheWrite = TraeUsage.nonNegInt(info, "cache_write_token")
            ?: TraeUsage.nonNegInt(info, "cacheWriteToken")
            ?: TraeUsage.nonNegInt(info, "cache_creation_input_tokens")
            ?: TraeUsage.nonNegInt(info, "cacheCreationInputTokens")
        val input = TraeUsage.nonNegInt(info, "input_token") ?: TraeUsage.nonNegInt(info, "inputToken")
        val output = TraeUsage.nonNegInt(info, "output_token") ?: TraeUsage.nonNegInt(info, "outputToken")
        val credits = readCredits(bill)
        val hasAny = (cacheRead ?: 0) > 0 || (cacheWrite ?: 0) > 0 || (input ?: 0) > 0 ||
            (output ?: 0) > 0 || (credits ?: 0.0) > 0.0
        if (!hasAny) return null
        return Settled(cacheRead, cacheWrite, input, output, credits)
    }

    private fun readCredits(bill: JSONObject): Double? {
        val bySource = bill.optJSONObject("credits_by_source") ?: bill.optJSONObject("creditsBySource")
        if (bySource != null) {
            var sum = 0.0
            var any = false
            val keys = bySource.keys()
            while (keys.hasNext()) {
                val value = bySource.opt(keys.next())
                val number = when (value) {
                    null -> null
                    is Number -> value.toDouble()
                    is String -> value.trim().toDoubleOrNull()
                    else -> null
                }
                if (number != null && number.isFinite()) {
                    sum += number
                    any = true
                }
            }
            if (any) return sum
        }
        for (key in listOf("credits_float", "creditsFloat", "credits_consumed", "consumed_credits", "credit_cost", "credits_cost", "amount_float", "amountFloat")) {
            val value = bill.opt(key)
            val number = when (value) {
                null -> null
                is Number -> value.toDouble()
                is String -> value.trim().toDoubleOrNull()
                else -> null
            }
            if (number != null && number.isFinite()) return number
        }
        return null
    }
}
