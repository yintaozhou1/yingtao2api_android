package com.all.yt.data

/** 首页「消耗额度」指标格的展示文本（value = 合计，caption = 网关名 + 额度）。 */
internal data class QuotaConsumedDisplay(val value: String, val caption: String)

/**
 * 把按渠道统计的消耗额度汇总成两行展示文本。
 *
 * - 合计按单位分组（credits / tokens 不混加），同单位直接相加；
 * - caption 逐条列出「渠道显示名 + 额度」，多个渠道用「 · 」分隔；
 * - 列表为空时返回占位符。
 */
internal fun summarizeQuotaConsumed(
    list: List<QuotaConsumed>,
    format: (Double, String) -> String,
): QuotaConsumedDisplay {
    if (list.isEmpty()) return QuotaConsumedDisplay("—", "停止网关后结算")
    val byUnit = LinkedHashMap<String, Double>()
    list.forEach { q -> byUnit[q.unit] = (byUnit[q.unit] ?: 0.0) + q.amount }
    val value = byUnit.entries.joinToString(" + ") { (unit, amount) -> format(amount, unit) }
    val caption = list.joinToString(" · ") { q ->
        val name = Channel.fromId(q.channel)?.displayName ?: q.channel
        "$name ${format(q.amount, q.unit)}"
    }
    return QuotaConsumedDisplay(value, caption)
}
