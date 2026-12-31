package com.all.yt.net

import com.all.yt.data.Channel
import com.all.yt.data.ChatRequest
import com.all.yt.data.ModelInfo
import org.json.JSONObject

/** 读取请求体中的思考等级；JSON null / 非字符串一律忽略，避免 Android org.json 的 "null" 字面量。 */
private fun stringOrBlank(value: Any?): String = (value as? String)?.trim().orEmpty()

private fun firstNonBlank(obj: JSONObject?, keys: List<String>): String {
    if (obj == null) return ""
    for (key in keys) {
        val value = stringOrBlank(obj.opt(key))
        if (value.isNotEmpty()) return value
    }
    return ""
}

private val chatKeys = listOf(
    "reasoning_effort",
    "reasoning_effort_level",
    "reasoningEffort",
    "reasoningEffortLevel",
    "effort",
)

private val responsesKeys = listOf(
    "effort",
    "reasoning_effort",
    "reasoning_effort_level",
    "reasoningEffort",
    "reasoningEffortLevel",
)

private val nestedKeys = listOf("effort", "effort_level", "level")

/**
 * 兼容各客户端的思考等级写法：
 * - Chat Completions 优先 `reasoning_effort`，Responses 优先 `reasoning.effort`；
 * - 其余别名（`reasoning_effort_level`、`effort`、camelCase）互为回退；
 * - 也支持嵌套在 `reasoning` 对象中的写法。
 */
internal fun parseEffort(body: JSONObject, preferResponses: Boolean = false): String {
    val topKeys = if (preferResponses) responsesKeys else chatKeys
    return firstNonBlank(body, topKeys).ifBlank {
        firstNonBlank(body.optJSONObject("reasoning"), nestedKeys)
    }
}

/** 请求未显式指定时的默认档位，与渠道实际出站逻辑对齐。 */
internal fun resolveEffort(channel: String, model: ModelInfo, request: ChatRequest): String {
    val explicit = request.reasoningEffort?.trim().orEmpty()
    if (explicit.isNotEmpty()) return explicit
    val default = model.defaultEffort?.trim().orEmpty()
    if (default.isNotEmpty()) return default
    // TRAE v5 主通道在模型未声明默认档位时也会固定按 high 出站。
    return if (channel == Channel.TRAE.id) "high" else ""
}
