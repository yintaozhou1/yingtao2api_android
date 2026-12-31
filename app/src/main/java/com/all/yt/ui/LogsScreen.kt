package com.all.yt.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.all.yt.data.Account
import com.all.yt.data.GatewayLog
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*
import java.util.Locale

@Composable
fun LogsScreen(
    entryKey: Any,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    topBarBlurEnabled: Boolean = true,
    navScrollConnection: NestedScrollConnection?,
    logs: List<GatewayLog>,
    accounts: List<Account> = emptyList(),
    loggingEnabled: Boolean,
    retentionDays: Int,
    onToggleLogging: (Boolean) -> Unit,
    onSetRetentionDays: (Int) -> Unit,
    onClearLogs: () -> Unit,
) {
    var typeFilter by remember { mutableStateOf("all") }
    var channelFilter by remember { mutableStateOf("all") }
    var clearConfirm by remember { mutableStateOf(false) }

    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val filtered = remember(logs, typeFilter, channelFilter) {
        logs.filter { log ->
            val typeOk = when (typeFilter) {
                "call" -> log.kind == "call" && log.ok
                "error" -> !log.ok || log.kind == "error"
                "operation" -> log.kind == "operation"
                "system" -> log.kind == "system"
                else -> true
            }
            val channelOk = channelFilter == "all" || log.channel == channelFilter
            typeOk && channelOk
        }
    }

    PageList(
        entryKey = entryKey,
        title = "日志",
        padding = padding,
        bottomPadding = bottomPadding,
        onScrollState = onScrollState,
        topBarBlurEnabled = topBarBlurEnabled,
        navScrollConnection = navScrollConnection,
    ) {
        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    GlasmioGroupedList(framed = false) {
                        GlasmioListRow(
                            title = "记录调用日志",
                            subtitle = "关闭后不再写入新的调用日志；错误与系统日志仍会保留",
                            systemName = "doc.text",
                            showTopSeparator = false,
                            trailing = { GlasmioSwitch(checked = loggingEnabled, onCheckedChange = onToggleLogging) },
                        )
                        GlasmioListRow(
                            title = "最长保留天数",
                            subtitle = "当前 $retentionDays 天（默认 7 天），超期日志会自动清理",
                            systemName = "clock",
                            trailing = {
                                val options = remember(retentionDays) {
                                    (listOf(1, 3, 7, 14, 30, 90) + retentionDays).distinct().sorted()
                                }
                                GlasmioPopUpButton(
                                    selected = retentionDays,
                                    items = options,
                                    onSelected = onSetRetentionDays,
                                    label = { days -> "$days 天" },
                                )
                            },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlasmioButton(
                            onClick = { clearConfirm = true },
                            modifier = Modifier.weight(1f),
                            destructive = true,
                            enabled = logs.isNotEmpty(),
                        ) {
                            SfIcon("trash", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("清空日志")
                        }
                        GlasmioButton(
                            onClick = { onSetRetentionDays(retentionDays) },
                            modifier = Modifier.weight(1f),
                        ) {
                            SfIcon("arrow.clockwise", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("立即清理过期")
                        }
                    }
                }
            }
        }

        item {
            GlasmioSegmentedControl(
                items = listOf(
                    "all" to "全部",
                    "call" to "调用",
                    "operation" to "操作",
                    "error" to "错误",
                    "system" to "系统",
                ),
                selected = typeFilter,
                onSelected = { typeFilter = it },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item {
            GlasmioSegmentedControl(
                items = listOf(
                    "all" to "全部渠道",
                    "buddy" to "WB 国内",
                    "workbuddy" to "WB 国际",
                    "trae" to "TRAE",
                    "raccoon" to "商汤",
                ),
                selected = channelFilter,
                onSelected = { channelFilter = it },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item {
            Text(
                text = "共 ${filtered.size} 条日志 · 最多显示 200 条",
                style = IosTypography.footnote,
                color = GlasmioTheme.colors.secondaryContent,
            )
        }

        if (filtered.isEmpty()) {
            item {
                GlasmioCard(Modifier.fillMaxWidth()) {
                    Text(
                        text = if (logs.isEmpty()) {
                            "暂无日志。启动网关并发送请求后，这里会显示调用、操作与系统日志。"
                        } else {
                            "当前筛选条件下没有日志，试试切换类型或渠道筛选。"
                        },
                        style = IosTypography.body,
                        color = GlasmioTheme.colors.secondaryContent,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
        } else {
            val shown = filtered.take(200)
            items(shown, key = { it.id }) { log ->
                LogEntryCard(log = log, account = accountsById[log.accountId])
            }
        }
    }

    if (clearConfirm) {
        GlasmioAlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = "清空全部日志？",
            message = "将删除本机持久化的调用日志、操作日志、错误日志与系统日志，此操作不可撤销。",
            buttons = listOf(
                GlasmioAlertButtonSpec("取消", { clearConfirm = false }, GlasmioAlertButtonRole.Cancel),
                GlasmioAlertButtonSpec(
                    "清空",
                    {
                        clearConfirm = false
                        onClearLogs()
                    },
                    GlasmioAlertButtonRole.Destructive,
                ),
            ),
        )
    }
}

@Composable
private fun LogEntryCard(log: GatewayLog, account: Account?) {
    val colors = GlasmioTheme.colors
    val palette = LocalCherryPalette.current
    val isCallKind = log.kind == "call" || log.kind == "error"
    val statusColor = if (log.ok) palette.green else colors.destructive
    val statusText = when {
        log.statusCode > 0 && log.ok -> "HTTP ${log.statusCode} 成功"
        log.statusCode > 0 -> "HTTP ${log.statusCode} 失败"
        log.ok -> "成功"
        else -> "失败"
    }

    GlasmioCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            if (isCallKind) {
                // 标题：调用的网关（渠道）+ 使用的账号 ID + 响应状态。
                // 账号 ID 与网关列表一致脱敏显示，取不到回退到本地短码。
                val gatewayName = gatewayTitle(log)
                val accountIdText = account?.userId?.takeIf { it.isNotBlank() }?.let(::maskAccountUid)
                    ?: log.accountId.takeIf { it.isNotBlank() }?.let { it.take(8) + "…" }
                    ?: "—"
                val effortText = log.effort.trim()
                val effortColor = effortColor(effortText, palette)
                val effortDisplay = if (effortText.isEmpty()) "未匹配" else effortLabel(effortText)
                val title = buildAnnotatedString {
                    withStyle(SpanStyle(color = statusColor, fontWeight = FontWeight.SemiBold)) {
                        append("$gatewayName · 账号 $accountIdText · $statusText")
                    }
                    withStyle(SpanStyle(color = effortColor, fontWeight = FontWeight.SemiBold)) {
                        append(" · effort $effortDisplay")
                    }
                }
                Text(
                    text = title,
                    style = IosTypography.subheadline,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                val endpointLabel = log.endpoint.ifBlank { if (log.stream) "/v1/chat/completions" else "—" }
                Text(
                    text = "$endpointLabel · ${log.model.ifBlank { "—" }} · ${formatTime(log.timestamp)}${if (log.stream) " · 流式" else ""}",
                    style = IosTypography.caption1,
                    color = colors.secondaryContent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Spacer(Modifier.height(12.dp))
                LogMetricsGrid(log = log)
                if (log.message.isNotBlank()) {
                    Text(
                        text = log.message,
                        style = IosTypography.caption1,
                        color = colors.secondaryContent,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                if (log.error.isNotBlank()) {
                    Text(
                        text = log.error,
                        style = IosTypography.caption1,
                        color = colors.destructive,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    SfIcon(
                        systemName = if (log.ok) "checkmark.circle" else "exclamationmark.triangle",
                        contentDescription = null,
                        size = 20.dp,
                        tint = statusColor,
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = log.message.ifBlank { log.endpoint.ifBlank { kindLabel(log.kind) } },
                            style = IosTypography.subheadline,
                            fontWeight = FontWeight.Medium,
                            color = colors.content,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${formatTime(log.timestamp)} · ${kindLabel(log.kind)} · ${channelLabel(log.channel)} · $statusText",
                            style = IosTypography.caption1,
                            color = colors.secondaryContent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        if (log.error.isNotBlank()) {
                            Text(
                                text = log.error,
                                style = IosTypography.caption1,
                                color = colors.destructive,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 调用指标直接平铺在卡片里，固定 2 列 × 3 行：
 * 窄屏、大字体与 RTL 下都不需要横向滚动，也不会和右侧状态挤在一起。
 */
@Composable
private fun LogMetricsGrid(log: GatewayLog) {
    val palette = LocalCherryPalette.current
    val secondary = GlasmioTheme.colors.secondaryContent

    val hasTtft = log.ttftMs > 0L
    val ttftColor = when {
        !hasTtft -> secondary
        log.ttftMs <= 3_000L -> palette.green
        log.ttftMs <= 6_000L -> palette.yellow
        else -> GlasmioTheme.colors.destructive
    }

    val hasCacheRate = !log.cacheUnknown && log.promptTokens > 0
    // 用整数交叉相乘判定阈值，避免 19/20 之类比例在浮点乘 100 后出现 94.999… 误判。
    val cachedLong = log.cachedTokens.toLong()
    val promptLong = log.promptTokens.toLong()
    val cacheColor = when {
        !hasCacheRate -> secondary
        cachedLong * 100L >= promptLong * 95L -> palette.green
        cachedLong * 100L >= promptLong * 85L -> palette.yellow
        else -> GlasmioTheme.colors.destructive
    }

    val cacheRateText = when {
        log.cacheUnknown -> "未知"
        log.promptTokens > 0 -> formatPercent(log.cacheHitRate)
        else -> "—"
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LogMetricCell("首字延迟", if (hasTtft) formatMs(log.ttftMs) else "—", ttftColor, Modifier.weight(1f))
            LogMetricCell("缓存命中率", cacheRateText, cacheColor, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LogMetricCell("输入 Token", log.promptTokens.toString(), GlasmioTheme.colors.content, Modifier.weight(1f))
            LogMetricCell("输出 Token", log.completionTokens.toString(), GlasmioTheme.colors.content, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LogMetricCell("总耗时", formatMs(log.durationMs), GlasmioTheme.colors.content, Modifier.weight(1f))
            LogMetricCell(
                "TPS",
                if (log.tps > 0.0) String.format(Locale.US, "%.1f tok/s", log.tps) else "—",
                GlasmioTheme.colors.content,
                Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun LogMetricCell(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            text = label,
            style = IosTypography.caption1,
            color = GlasmioTheme.colors.secondaryContent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = IosTypography.subheadline.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

internal fun effortLabel(raw: String): String = when (raw.trim().lowercase()) {
    "low" -> "low"
    "medium" -> "medium"
    "high" -> "high"
    "xhigh", "extra_high" -> "xhigh"
    "max" -> "max"
    "" -> "未匹配"
    else -> raw.trim()
}

internal fun effortColor(raw: String, palette: CherryPalette): Color = when (raw.trim().lowercase()) {
    "low" -> palette.red
    "medium" -> palette.yellow
    "high" -> palette.blue
    "xhigh", "extra_high" -> palette.green
    "max" -> palette.purple
    else -> palette.yellow
}

private fun gatewayTitle(log: GatewayLog): String {
    if (log.channel.isNotBlank()) return channelLabel(log.channel)
    return when (log.endpoint) {
        "/v1/chat/completions" -> "Chat Completions"
        "/v1/responses" -> "Responses"
        else -> log.endpoint.ifBlank { "未知网关" }
    }
}

private fun kindLabel(kind: String): String = when (kind) {
    "call" -> "调用"
    "error" -> "错误"
    "system" -> "系统"
    "operation" -> "操作"
    else -> kind.ifBlank { "—" }
}

private fun channelLabel(channel: String): String = when (channel) {
    "buddy" -> "WorkBuddy 国内版"
    "workbuddy" -> "WorkBuddy 国际版"
    "trae" -> "TRAE"
    "raccoon" -> "Raccoon 商汤"
    "" -> "网关"
    else -> channel
}
