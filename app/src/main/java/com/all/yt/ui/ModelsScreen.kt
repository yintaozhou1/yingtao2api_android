package com.all.yt.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.all.yt.data.Account
import com.all.yt.data.Channel
import com.all.yt.data.ModelInfo
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*

@Composable
fun ModelsScreen(
    entryKey: Any,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    navScrollConnection: NestedScrollConnection?,
    accounts: List<Account>,
    models: List<ModelInfo>,
    whitelistOnly: Boolean,
    onToggleWhitelist: (Boolean) -> Unit,
    onSetModelEnabled: (String, Boolean) -> Unit,
    onSelectAll: (String?, Boolean) -> Unit,
    onInvert: (String?) -> Unit,
    onSync: (String) -> Unit,
) {
    PageList(
        entryKey = entryKey,
        title = "模型",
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
                            title = "仅使用白名单模型",
                            subtitle = "开启后网关只暴露已选模型；关闭后全部已获取模型可用",
                            systemName = "checkmark.shield",
                            showTopSeparator = false,
                            trailing = { GlasmioSwitch(checked = whitelistOnly, onCheckedChange = onToggleWhitelist) },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlasmioButton(
                            onClick = { onSelectAll(null, true) },
                            modifier = Modifier.weight(1f),
                            size = GlasmioButtonSize.Small,
                        ) { Text("全部全选") }
                        GlasmioButton(
                            onClick = { onInvert(null) },
                            modifier = Modifier.weight(1f),
                            size = GlasmioButtonSize.Small,
                        ) { Text("全部反选") }
                        GlasmioButton(
                            onClick = { onSelectAll(null, false) },
                            modifier = Modifier.weight(1f),
                            size = GlasmioButtonSize.Small,
                        ) { Text("全部取消") }
                    }
                }
            }
        }

        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = "已登录账号",
                        style = IosTypography.title3,
                        fontWeight = FontWeight.SemiBold,
                        color = GlasmioTheme.colors.content,
                        modifier = Modifier.padding(start = 20.dp, top = 18.dp, end = 20.dp, bottom = 4.dp),
                    )
                    GlasmioGroupedList(framed = false) {
                        Channel.entries.forEachIndexed { index, channel ->
                            val channelAccounts = accounts.filter {
                                it.channel == channel.id && !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
                            }
                            GlasmioListRow(
                                title = channel.displayName,
                                subtitle = if (channelAccounts.isEmpty()) "未登录" else channelAccounts.joinToString("、") { it.displayLabel },
                                detail = channelAccounts.size.toString(),
                                systemName = "person.fill",
                                showTopSeparator = index > 0,
                            )
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "上游模型与倍率",
                style = IosTypography.title3,
                fontWeight = FontWeight.SemiBold,
                color = GlasmioTheme.colors.content,
            )
        }

        items(Channel.entries.size) { index ->
            val channel = Channel.entries[index]
            val channelModels = models.filter { it.channel == channel.id }
            val channelAccounts = accounts.filter {
                it.channel == channel.id && !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
            }
            var expanded by rememberSaveable(channel.id) { mutableStateOf(false) }
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 18.dp, end = 16.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = channel.displayName,
                                style = IosTypography.title3,
                                fontWeight = FontWeight.SemiBold,
                                color = GlasmioTheme.colors.content,
                            )
                            Text(
                                text = "${channelModels.size} 个模型 · 已选 ${channelModels.count { it.enabled }} 个",
                                style = IosTypography.footnote,
                                color = GlasmioTheme.colors.secondaryContent,
                            )
                        }
                        GlasmioButton(
                            onClick = { onSync(channel.id) },
                            size = GlasmioButtonSize.Small,
                            enabled = channelAccounts.isNotEmpty(),
                        ) {
                            SfIcon("arrow.clockwise", contentDescription = null, size = 14.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("同步")
                        }
                        Spacer(Modifier.width(2.dp))
                        GlasmioIconButton(
                            onClick = { expanded = !expanded },
                            size = 34.dp,
                            enabled = channelModels.isNotEmpty(),
                        ) {
                            SfIcon(
                                systemName = if (expanded) "chevron.up" else "chevron.down",
                                contentDescription = if (expanded) "收起${channel.displayName}模型列表" else "展开${channel.displayName}模型列表",
                                size = 14.dp,
                                tint = GlasmioTheme.colors.secondaryContent,
                            )
                        }
                    }

                    if (channelModels.isEmpty()) {
                        Text(
                            text = if (channelAccounts.isEmpty()) "登录账号后自动获取模型" else "暂无模型，点击右上角同步",
                            style = IosTypography.footnote,
                            color = GlasmioTheme.colors.secondaryContent,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                    } else if (expanded) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            GlasmioButton(
                                onClick = { onSelectAll(channel.id, true) },
                                modifier = Modifier.weight(1f),
                                size = GlasmioButtonSize.Small,
                            ) { Text("全选") }
                            GlasmioButton(
                                onClick = { onInvert(channel.id) },
                                modifier = Modifier.weight(1f),
                                size = GlasmioButtonSize.Small,
                            ) { Text("反选") }
                        }
                        GlasmioGroupedList(framed = false) {
                            channelModels.forEachIndexed { idx, model ->
                                val subtitle = buildString {
                                    append("ID ").append(model.modelId)
                                    if (model.contextWindow > 0) append(" · 上下文 ").append(formatNumber(model.contextWindow.toLong()))
                                    append(" · 倍率 ").append(model.multiplierLabel)
                                    if (model.billingNote.isNotBlank()) append(" · ").append(model.billingNote)
                                }
                                GlasmioListRow(
                                    title = model.displayName,
                                    subtitle = subtitle,
                                    systemName = if (model.supportsImages) "photo" else "cube",
                                    showTopSeparator = idx > 0,
                                    trailing = {
                                        GlasmioSwitch(
                                            checked = model.enabled,
                                            onCheckedChange = { enabled -> onSetModelEnabled(model.key, enabled) },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (models.isEmpty()) {
            item {
                GlasmioCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text(
                            text = "还没有模型目录。先到「网关」页登录 WorkBuddy 国内/国际、TRAE 或 Raccoon，再点击同步。",
                            style = IosTypography.body,
                            color = GlasmioTheme.colors.secondaryContent,
                        )
                    }
                }
            }
        }
    }
}
