package com.all.yt.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.all.yt.data.Account
import com.all.yt.data.AppSettings
import com.all.yt.data.GatewayStats
import com.all.yt.data.ModelInfo
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*
import kotlinx.coroutines.delay

/**
 * 主页排版参考系统 App 的数据面板：
 * 一张状态卡交代「网关是否在跑」，一张指标网格用发丝线分格呈现四个核心指标，
 * 再用分组列表承接接入信息。指标值统一用内容色，语义色只留给状态本身。
 */
@Composable
fun HomeScreen(
    entryKey: Any,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    navScrollConnection: NestedScrollConnection?,
    settings: AppSettings,
    stats: GatewayStats,
    running: Boolean,
    port: Int,
    gatewayError: String,
    startedAt: Long,
    accounts: List<Account>,
    models: List<ModelInfo>,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCopy: (String, String, Boolean) -> Unit,
) {
    val actualPort = if (running && port > 0) port else settings.gatewayPort
    val baseUrl = "http://127.0.0.1:$actualPort/v1"
    val keyText = if (settings.keyEnabled) settings.localKey else "未启用（无需密钥）"
    val activeChannels = remember(accounts) {
        accounts.filter { !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank() }
            .mapTo(mutableSetOf()) { it.channel }
    }
    val enabledModels = remember(models, activeChannels, settings.whitelistOnly) {
        models.count { it.channel in activeChannels && (!settings.whitelistOnly || it.enabled) }
    }
    val activeAccounts = remember(accounts) { accounts.count { !it.needsRelogin && !it.disabled } }
    val palette = LocalCherryPalette.current

    PageList(
        entryKey = entryKey,
        title = "主页",
        padding = padding,
        bottomPadding = bottomPadding,
        onScrollState = onScrollState,
        navScrollConnection = navScrollConnection,
    ) {
        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusLine(ok = running, text = if (running) "网关运行中" else "网关未运行")
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = "127.0.0.1:$actualPort",
                            style = IosTypography.subheadline,
                            color = GlasmioTheme.colors.secondaryContent,
                        )
                    }
                    if (gatewayError.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = gatewayError,
                            style = IosTypography.footnote,
                            color = GlasmioTheme.colors.destructive,
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    GlasmioButton(
                        onClick = if (running) onStop else onStart,
                        modifier = Modifier.fillMaxWidth(),
                        emphasis = if (running) GlassEmphasis.Regular else GlassEmphasis.Prominent,
                        size = GlasmioButtonSize.Large,
                        destructive = running,
                    ) {
                        SfIcon(
                            symbol = if (running) io.github.neoruaa.glasmio.icons.SfSymbol.PauseFilled else io.github.neoruaa.glasmio.icons.SfSymbol.PlayFilled,
                            contentDescription = null,
                            size = 18.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (running) "停止网关" else "启动网关")
                    }
                }
            }
        }

        item {
            SectionTitle("运行概览")
        }

        item {
            MetricGrid(
                columns = 2,
                modifier = Modifier.fillMaxWidth(),
                cells = listOf(
                    { GatewayUptimeTile(running = running, startedAt = startedAt) },
                    {
                        MetricTile(
                            label = "成功率",
                            value = if (stats.totalRequests > 0) formatPercent(stats.successRate) else "—",
                            caption = "${stats.successRequests}/${stats.totalRequests} 次请求",
                            icon = "checkmark.circle",
                            tint = palette.green,
                        )
                    },
                    {
                        MetricTile(
                            label = "平均首字延迟",
                            value = if (stats.avgTtftMs > 0) formatMs(stats.avgTtftMs) else "—",
                            caption = "${stats.ttftSamples} 个样本",
                            icon = "hourglass",
                        )
                    },
                    {
                        MetricTile(
                            label = "Token 总量",
                            value = formatNumber(stats.promptTokens + stats.completionTokens),
                            caption = "输入 ${formatNumber(stats.promptTokens)} · 输出 ${formatNumber(stats.completionTokens)}",
                            icon = "number",
                        )
                    },
                ),
            )
        }

        item {
            SectionTitle("接入信息")
        }

        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    GlasmioGroupedList(framed = false) {
                        GlasmioListRow(
                            title = "Base URL",
                            subtitle = baseUrl,
                            systemName = "network",
                            showTopSeparator = false,
                            trailing = { CopyButton(onClick = { onCopy("Base URL", baseUrl, false) }) },
                        )
                        GlasmioListRow(
                            title = "本地密钥",
                            subtitle = keyText,
                            systemName = "key",
                            trailing = if (settings.keyEnabled) {
                                { CopyButton(onClick = { onCopy("本地密钥", settings.localKey, true) }) }
                            } else null,
                        )
                        GlasmioListRow(
                            title = "Chat Completions",
                            subtitle = "$baseUrl/chat/completions",
                            systemName = "bubble.left.and.text.bubble.right",
                        )
                        GlasmioListRow(
                            title = "Responses",
                            subtitle = "$baseUrl/responses",
                            systemName = "text.bubble",
                        )
                    }
                    GlasmioButton(
                        onClick = {
                            val text = buildString {
                                append("Base URL: ").append(baseUrl).append('\n')
                                append("API Key: ").append(if (settings.keyEnabled) settings.localKey else "未启用")
                            }
                            onCopy("接入信息", text, true)
                        },
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                        emphasis = GlassEmphasis.Regular,
                        size = GlasmioButtonSize.Medium,
                    ) {
                        SfIcon("doc.on.doc", contentDescription = null, size = 16.dp)
                        Spacer(Modifier.width(6.dp))
                        Text("复制 Base URL + Key")
                    }
                }
            }
        }

        item {
            SectionTitle("资源概况")
        }

        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    GlasmioGroupedList(framed = false) {
                        GlasmioListRow(
                            title = "已登录账号",
                            subtitle = if (accounts.isEmpty()) "尚未登录任何渠道账号" else "共 ${accounts.size} 个账号",
                            systemName = "person.fill",
                            showTopSeparator = false,
                            detail = activeAccounts.toString(),
                        )
                        GlasmioListRow(
                            title = "可用模型",
                            subtitle = if (models.isEmpty()) "登录后自动获取模型目录" else "共 ${models.size} 个模型",
                            systemName = "square.stack",
                            detail = enabledModels.toString(),
                        )
                    }
                    Text(
                        text = "兼容 OpenAI Chat Completions 与 Responses API；仅监听本机回环地址，不会对外网开放。",
                        style = IosTypography.footnote,
                        color = GlasmioTheme.colors.secondaryContent,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                    )
                }
            }
        }
    }
}

/** 运行时长指标格：计时只在本网格内部自更新，不触发整页重组。 */
@Composable
private fun GatewayUptimeTile(running: Boolean, startedAt: Long) {
    val uptime by produceState(gatewayUptime(running, startedAt), running, startedAt) {
        value = gatewayUptime(running, startedAt)
        while (running && startedAt > 0) {
            delay(1000L)
            value = gatewayUptime(running, startedAt)
        }
    }
    MetricTile(
        label = "本次运行时长",
        value = formatDuration(if (running) uptime else 0L),
        caption = if (running) "本次已运行" else "启动后开始计时",
        icon = "clock",
    )
}

private fun gatewayUptime(running: Boolean, startedAt: Long): Long =
    if (running && startedAt > 0) (System.currentTimeMillis() - startedAt).coerceAtLeast(0) else 0L
