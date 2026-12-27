package com.all.yt.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.text.font.FontWeight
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GatewayUptimeCard(running, startedAt, Modifier.weight(1f))
                StatCard(
                    title = "成功率",
                    value = if (stats.totalRequests > 0) formatPercent(stats.successRate) else "—",
                    subtitle = "${stats.successRequests}/${stats.totalRequests} 次请求",
                    modifier = Modifier.weight(1f),
                    valueColor = LocalCherryPalette.current.green,
                    icon = "checkmark.circle",
                    iconTint = LocalCherryPalette.current.green,
                )
            }
        }

        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    title = "平均首字延迟",
                    value = if (stats.avgTtftMs > 0) formatMs(stats.avgTtftMs) else "—",
                    subtitle = "${stats.ttftSamples} 个样本",
                    modifier = Modifier.weight(1f),
                    valueColor = LocalCherryPalette.current.orange,
                    icon = "hourglass",
                    iconTint = LocalCherryPalette.current.orange,
                )
                StatCard(
                    title = "Token 总量",
                    value = formatNumber(stats.promptTokens + stats.completionTokens),
                    subtitle = "输入 ${formatNumber(stats.promptTokens)} · 输出 ${formatNumber(stats.completionTokens)}",
                    modifier = Modifier.weight(1f),
                    valueColor = LocalCherryPalette.current.purple,
                    icon = "number",
                    iconTint = LocalCherryPalette.current.purple,
                )
            }
        }

        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = "接入信息",
                        style = IosTypography.title3,
                        fontWeight = FontWeight.SemiBold,
                        color = GlasmioTheme.colors.content,
                        modifier = Modifier.padding(start = 20.dp, top = 18.dp, end = 20.dp, bottom = 4.dp),
                    )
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
                            trailing = { CopyButton(onClick = { onCopy("Chat 端点", "$baseUrl/chat/completions", false) }) },
                        )
                        GlasmioListRow(
                            title = "Responses",
                            subtitle = "$baseUrl/responses",
                            systemName = "text.bubble",
                            trailing = { CopyButton(onClick = { onCopy("Responses 端点", "$baseUrl/responses", false) }) },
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
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    Text(
                        text = "当前接入概况",
                        style = IosTypography.title3,
                        fontWeight = FontWeight.SemiBold,
                        color = GlasmioTheme.colors.content,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatCard(
                            title = "已登录账号",
                            value = activeAccounts.toString(),
                            subtitle = "共 ${accounts.size} 个账号",
                            modifier = Modifier.weight(1f),
                        )
                        StatCard(
                            title = "可用模型",
                            value = enabledModels.toString(),
                            subtitle = "共 ${models.size} 个模型",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "兼容 OpenAI Chat Completions 与 Responses API；仅监听本机回环地址，不会对外网开放。",
                        style = IosTypography.footnote,
                        color = GlasmioTheme.colors.secondaryContent,
                    )
                }
            }
        }
    }
}

@Composable
private fun GatewayUptimeCard(running: Boolean, startedAt: Long, modifier: Modifier) {
    val uptime by produceState(gatewayUptime(running, startedAt), running, startedAt) {
        value = gatewayUptime(running, startedAt)
        while (running && startedAt > 0) {
            delay(1000L)
            value = gatewayUptime(running, startedAt)
        }
    }
    val tint = LocalCherryPalette.current.blue
    StatCard(
        title = "本次运行时长",
        value = formatDuration(if (running) uptime else 0L),
        subtitle = if (running) "本次已运行" else "启动后开始计时",
        modifier = modifier,
        valueColor = tint,
        icon = "clock",
        iconTint = tint,
    )
}

private fun gatewayUptime(running: Boolean, startedAt: Long): Long =
    if (running && startedAt > 0) (System.currentTimeMillis() - startedAt).coerceAtLeast(0) else 0L
