package com.all.yt.ui

import com.all.yt.data.ModelInfo

/**
 * 模型搜索过滤：按空白拆成多个关键字（AND 语义），大小写不敏感，
 * 匹配展示名、模型 ID（modelId / key）与倍率备注。
 * 空白查询返回原列表。
 */
internal fun filterModelsByQuery(models: List<ModelInfo>, query: String): List<ModelInfo> {
    val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return models
    return models.filter { model ->
        val haystack = buildString {
            append(model.displayName.lowercase()).append(' ')
            append(model.modelId.lowercase()).append(' ')
            append(model.key.lowercase()).append(' ')
            append(model.billingNote.lowercase())
        }
        tokens.all { it in haystack }
    }
}
