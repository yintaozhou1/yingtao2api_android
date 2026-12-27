package com.all.yt.net

import com.all.yt.data.TokenUsage
import org.json.JSONObject

/**
 * TRAE token_usage 解析（v3 legacy 与 v5 共用）。
 *
 * TRAE 的 token_usage 使用 Anthropic 风格的缓存字段：
 * `cache_read_input_tokens` / `cache_creation_input_tokens`。
 * 同时兼容 OpenAI 风格的 `prompt_tokens_details.cached_tokens` 等别名；
 * 每个字段按优先级取第一个「存在且为合法非负整数」的值（显式 0 有效）。
 */
internal object TraeUsage {
    fun nonNegInt(source: JSONObject?, key: String): Int? {
        if (source == null || !source.has(key) || source.isNull(key)) return null
        return when (val value = source.opt(key)) {
            null -> null
            is Number -> value.toDouble()
                .takeIf { it.isFinite() && it >= 0 && it % 1.0 == 0.0 }
                ?.toLong()
                ?.coerceAtMost(Int.MAX_VALUE.toLong())
                ?.toInt()
            is String -> value.trim().toLongOrNull()
                ?.takeIf { it >= 0 }
                ?.coerceAtMost(Int.MAX_VALUE.toLong())
                ?.toInt()
            else -> null
        }
    }

    fun parse(u: JSONObject): TokenUsage? {
        val known = listOf(
            "prompt_tokens", "input_tokens", "completion_tokens", "output_tokens", "total_tokens",
            "cache_read_input_tokens", "cache_creation_input_tokens", "reasoning_tokens",
            "cache_read_tokens", "prompt_cache_hit_tokens", "cached_tokens", "cache_write_tokens",
            "prompt_tokens_details", "input_tokens_details", "completion_tokens_details", "output_tokens_details",
        )
        if (known.none { u.has(it) && !u.isNull(it) }) return null
        val prompt = nonNegInt(u, "prompt_tokens") ?: nonNegInt(u, "input_tokens") ?: 0
        val completion = nonNegInt(u, "completion_tokens") ?: nonNegInt(u, "output_tokens") ?: 0
        val total = nonNegInt(u, "total_tokens") ?: (prompt.toLong() + completion).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val promptDetails = u.optJSONObject("prompt_tokens_details")
        val inputDetails = u.optJSONObject("input_tokens_details")
        val cached = nonNegInt(u, "cache_read_input_tokens")
            ?: nonNegInt(promptDetails, "cached_tokens")
            ?: nonNegInt(inputDetails, "cached_tokens")
            ?: nonNegInt(u, "cache_read_tokens")
            ?: nonNegInt(u, "prompt_cache_hit_tokens")
            ?: nonNegInt(u, "cached_tokens")
            ?: 0
        val cacheWrite = nonNegInt(u, "cache_creation_input_tokens")
            ?: nonNegInt(promptDetails, "cache_write_tokens")
            ?: nonNegInt(inputDetails, "cache_write_tokens")
            ?: nonNegInt(u, "cache_write_tokens")
            ?: 0
        val completionDetails = u.optJSONObject("completion_tokens_details")
        val outputDetails = u.optJSONObject("output_tokens_details")
        val reasoning = nonNegInt(u, "reasoning_tokens")
            ?: nonNegInt(completionDetails, "reasoning_tokens")
            ?: nonNegInt(outputDetails, "reasoning_tokens")
            ?: 0
        return TokenUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = total,
            cachedTokens = cached,
            cacheWriteTokens = cacheWrite,
            reasoningTokens = reasoning,
            // TRAE 给出 0/0 时表示缓存未知（实测上游按缓存价计费但 token_usage 报 0）。
            cacheUnknown = cached == 0 && cacheWrite == 0,
        )
    }
}
