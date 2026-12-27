package com.all.yt.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.all.yt.data.GatewayLog
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*

@Composable
fun LogsScreen(
    entryKey: Any,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    navScrollConnection: NestedScrollConnection?,
    logs: List<GatewayLog>,
    loggingEnabled: Boolean,
    retentionDays: Int,
    onToggleLogging: (Boolean) -> Unit,
    onSetRetentionDays: (Int) -> Unit,
    onClearLogs: () -> Unit,
) {
    var typeFilter by remember { mutableStateOf("all") }
    var channelFilter by remember { mutableStateOf("all") }
    var selectedLog by remember { mutableStateOf<GatewayLog?>(null) }
    var clearConfirm by remember { mutableStateOf(false) }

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
                val isCallKind = log.kind == "call" || log.kind == "error"
                GlasmioCard(Modifier.fillMaxWidth(), onClick = { selectedLog = log }) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        SfIcon(
                            systemName = if (log.ok) "checkmark.circle" else "exclamationmark.triangle",
                            contentDescription = null,
                            size = 20.dp,
                            tint = if (log.ok) androidx.compose.ui.graphics.Color(0xFF34C759) else GlasmioTheme.colors.destructive,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = if (isCallKind) "${log.endpoint.ifBlank { "—" }} · ${log.model.ifBlank { "—" }}" else log.message.ifBlank { log.endpoint.ifBlank { "—" } },
                                style = IosTypography.subheadline,
                                fontWeight = FontWeight.Medium,
                                color = GlasmioTheme.colors.content,
                                maxLines = if (isCallKind) 1 else 2,
                            )
                            Text(
                                text = if (isCallKind) {
                                    "${formatTime(log.timestamp)} · ${channelLabel(log.channel)} · ${formatMs(log.durationMs)} · TTFT ${formatMs(log.ttftMs)}"
                                } else {
                                    "${formatTime(log.timestamp)} · ${kindLabel(log.kind)} · ${channelLabel(log.channel)}"
                                },
                                style = IosTypography.caption1,
                                color = GlasmioTheme.colors.secondaryContent,
                                maxLines = 1,
                            )
                            if (isCallKind && log.message.isNotBlank()) {
                                Text(
                                    text = log.message,
                                    style = IosTypography.caption1,
                                    color = GlasmioTheme.colors.secondaryContent,
                                    maxLines = 2,
                                )
                            }
                            if (!log.ok && log.error.isNotBlank()) {
                                Text(
                                    text = log.error,
                                    style = IosTypography.caption1,
                                    color = GlasmioTheme.colors.destructive,
                                    maxLines = 2,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                log.statusCode > 0 -> log.statusCode.toString()
                                isCallKind -> "—"
                                log.ok -> "正常"
                                else -> "失败"
                            },
                            style = IosTypography.subheadline,
                            fontWeight = FontWeight.SemiBold,
                            color = if (log.ok) GlasmioTheme.colors.secondaryContent else GlasmioTheme.colors.destructive,
                        )
                    }
                }
            }
        }
    }

    selectedLog?.let { log ->
        val isCallKind = log.kind == "call" || log.kind == "error"
        GlasmioBottomSheet(
            onDismissRequest = { selectedLog = null },
            title = when (log.kind) {
                "call", "error" -> "调用详情"
                "operation" -> "操作详情"
                "system" -> "系统详情"
                else -> "日志详情"
            },
        ) {
            GlasmioGroupedList {
                GlasmioListRow(title = "时间", detail = formatTime(log.timestamp), systemName = "clock", showTopSeparator = false)
                GlasmioListRow(title = "类型", detail = kindLabel(log.kind), systemName = "tag")
                GlasmioListRow(title = "端点", detail = log.endpoint.ifBlank { "—" }, systemName = "network")
                GlasmioListRow(title = "渠道", detail = channelLabel(log.channel), systemName = "square.stack")
                if (isCallKind) {
                    GlasmioListRow(title = "模型", detail = log.model.ifBlank { "—" }, systemName = "cube")
                    GlasmioListRow(title = "账号", detail = log.accountId.ifBlank { "—" }, systemName = "person.fill")
                } else if (log.accountId.isNotBlank()) {
                    GlasmioListRow(title = "账号", detail = log.accountId, systemName = "person.fill")
                }
                GlasmioListRow(
                    title = "状态",
                    detail = when {
                        log.ok -> if (log.statusCode > 0) "成功 (${log.statusCode})" else "成功"
                        else -> if (log.statusCode > 0) "失败 (${log.statusCode})" else "失败"
                    },
                    systemName = if (log.ok) "checkmark.circle" else "exclamationmark.triangle",
                )
                if (log.message.isNotBlank()) GlasmioListRow(title = "消息", detail = log.message, systemName = "info.circle")
                if (log.error.isNotBlank()) GlasmioListRow(title = "错误", detail = log.error, systemName = "exclamationmark.triangle")
                if (log.durationMs > 0) GlasmioListRow(title = "总耗时", detail = formatMs(log.durationMs), systemName = "timer")
                if (isCallKind) {
                    GlasmioListRow(title = "首字延迟", detail = formatMs(log.ttftMs), systemName = "bolt")
                    GlasmioListRow(title = "TPS", detail = if (log.tps > 0) String.format("%.1f tok/s", log.tps) else "—", systemName = "speedometer")
                    GlasmioListRow(title = "输入 Token", detail = log.promptTokens.toString(), systemName = "arrow.down")
                    GlasmioListRow(title = "输出 Token", detail = log.completionTokens.toString(), systemName = "arrow.up")
                    GlasmioListRow(title = "缓存 Token", detail = if (log.cacheUnknown) "未知" else log.cachedTokens.toString(), systemName = "archivebox")
                    GlasmioListRow(title = "缓存写入", detail = if (log.cacheUnknown) "未知" else log.cacheWriteTokens.toString(), systemName = "archivebox.fill")
                    GlasmioListRow(title = "推理 Token", detail = log.reasoningTokens.toString(), systemName = "brain")
                    GlasmioListRow(
                        title = "缓存命中率",
                        detail = when {
                            log.cacheUnknown -> "未知"
                            log.promptTokens > 0 -> formatPercent(log.cacheHitRate)
                            else -> "—"
                        },
                        systemName = "percent",
                    )
                    GlasmioListRow(title = "流式", detail = if (log.stream) "是" else "否", systemName = "waveform")
                    GlasmioListRow(title = "本地缓存命中", detail = if (log.cacheHit) "是" else "否", systemName = "internaldrive")
                }
            }
            Spacer(Modifier.height(24.dp))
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

private fun kindLabel(kind: String): String = when (kind) {
    "call" -> "调用"
    "error" -> "错误"
    "system" -> "系统"
    "operation" -> "操作"
    else -> kind.ifBlank { "—" }
}

private fun channelLabel(channel: String): String = when (channel) {
    "buddy" -> "WB 国内"
    "workbuddy" -> "WB 国际"
    "trae" -> "TRAE"
    "raccoon" -> "商汤"
    "" -> "—"
    else -> channel
}
