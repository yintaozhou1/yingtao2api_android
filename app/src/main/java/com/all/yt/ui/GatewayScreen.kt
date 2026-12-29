package com.all.yt.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.text.style.TextOverflow
import io.github.neoruaa.glasmio.core.LocalGlasmioShapes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.all.yt.data.Account
import com.all.yt.data.Channel
import com.all.yt.data.isCheckedInToday
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*

@Composable
fun GatewayScreen(
    entryKey: Any,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    navScrollConnection: NestedScrollConnection?,
    accounts: List<Account>,
    busy: Map<String, String>,
    channelStatus: Map<String, String>,
    onLogin: (Channel) -> Unit,
    onImportToken: (Channel, String) -> Unit,
    onSyncModels: (String) -> Unit,
    onRefreshAccount: (String) -> Unit,
    onRefreshChannel: (String) -> Unit,
    onCheckin: (String) -> Unit,
    onCheckinChannel: (String) -> Unit,
    onRaccoonClaim: (Account) -> Unit,
    onRaccoonDesktopGrant: (Account) -> Unit,
    onRemoveAccount: (String) -> Unit,
    onCopy: (String, String, Boolean) -> Unit,
) {
    var selectedAccountId by remember { mutableStateOf<String?>(null) }
    var tokenChannel by remember { mutableStateOf<Channel?>(null) }
    var tokenValue by remember { mutableStateOf("") }
    var deleteConfirmId by remember { mutableStateOf<String?>(null) }

    val accountsByChannel = remember(accounts) { accounts.groupBy { it.channel } }

    val selectedAccount = accounts.firstOrNull { it.id == selectedAccountId }

    PageList(
        entryKey = entryKey,
        title = "网关",
        padding = padding,
        bottomPadding = bottomPadding,
        onScrollState = onScrollState,
        navScrollConnection = navScrollConnection,
    ) {
        item {
            Text(
                text = "仅适配 WorkBuddy 国内/国际、TRAE 与 Raccoon（商汤）。登录成功后会自动拉取模型并参与网关路由。",
                style = IosTypography.footnote,
                color = GlasmioTheme.colors.secondaryContent,
            )
        }

        items(Channel.entries.size, key = { Channel.entries[it].id }) { index ->
            val channel = Channel.entries[index]
            val channelAccounts = accountsByChannel[channel.id].orEmpty()
            val refreshBusy = busy["refresh-channel:${channel.id}"]
            val checkinBusy = busy["checkin-channel:${channel.id}"]
            val cardBusy = refreshBusy ?: checkinBusy
            val accent = Color(android.graphics.Color.parseColor(channel.accentHex))
            val colors = GlasmioTheme.colors
            // 深色背景下把图标前景色调亮一档，避免深蓝图标压在深蓝底上看不清。
            val accentInk = if (colors.isDark) androidx.compose.ui.graphics.lerp(accent, Color.White, 0.28f) else accent
            val cardShape = LocalGlasmioShapes.current.medium
            // 四个渠道各自的浅色 tint 底色（基于 elevatedBackground 不透明化），
            // 同时用 glasmioControlBackground 让子级玻璃按钮采样到这张着色卡片本身。
            val cardBackground = remember(channel.id, colors.elevatedBackground, colors.isDark, colors.groupedBackground) {
                val tintAlpha = if (colors.isDark) 0.18f else 0.10f
                val base = colors.elevatedBackground.compositeOver(colors.groupedBackground.copy(alpha = 1f))
                accent.copy(alpha = tintAlpha).compositeOver(base)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .glasmioControlBackground(cardBackground, cardShape)
                    .clip(cardShape)
                    .border(0.5.dp, accent.copy(alpha = 0.28f), cardShape),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .background(accent.copy(alpha = 0.85f)),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 14.dp, end = 12.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(accent.copy(alpha = if (colors.isDark) 0.30f else 0.18f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            SfIcon(channel.iconName, contentDescription = null, size = 19.dp, tint = accentInk)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = channel.displayName,
                                style = IosTypography.title3,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.content,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (channelAccounts.isEmpty()) "未登录" else "已登录 ${channelAccounts.size} 个账号",
                                style = IosTypography.footnote,
                                color = colors.secondaryContent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        GlasmioButton(
                            onClick = { onCheckinChannel(channel.id) },
                            size = GlasmioButtonSize.Small,
                            enabled = channelAccounts.isNotEmpty() && checkinBusy == null && refreshBusy == null,
                            loading = checkinBusy != null,
                        ) {
                            SfIcon("checkmark.circle", contentDescription = null, size = 14.dp)
                            Spacer(Modifier.width(3.dp))
                            Text("签到")
                        }
                        Spacer(Modifier.width(4.dp))
                        GlasmioIconButton(
                            onClick = { onRefreshChannel(channel.id) },
                            size = 34.dp,
                            enabled = channelAccounts.isNotEmpty() && refreshBusy == null && checkinBusy == null,
                        ) {
                            SfIcon("arrow.clockwise", contentDescription = "刷新账号信息", size = 16.dp, tint = LocalCherryPalette.current.blue)
                        }
                    }

                    if (channelAccounts.isNotEmpty()) {
                        GlasmioGroupedList(framed = false) {
                            channelAccounts.forEachIndexed { idx, account ->
                                val status = buildString {
                                    append("额度 ").append(account.quotaText.ifBlank { "—" })
                                    append(" · UID ").append(account.userId.ifBlank { "—" })
                                    val checkinLine = account.checkinDetail.ifBlank { account.checkinStatus }
                                    append(" · 签到 ").append(checkinLine.ifBlank { "未查询" })
                                    if (account.disabled) append(" · 已禁用")
                                    if (account.needsRelogin) append(" · 需重新登录")
                                }
                                GlasmioListRow(
                                    title = account.displayLabel,
                                    subtitle = status,
                                    leading = {
                                        val accountTint = if (account.needsRelogin) colors.destructive else accentInk
                                        Box(
                                            Modifier
                                                .size(32.dp)
                                                .clip(CircleShape)
                                                .background(accountTint.copy(alpha = if (colors.isDark) 0.28f else 0.16f)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            SfIcon(
                                                if (account.needsRelogin) "exclamationmark.triangle" else channel.iconName,
                                                contentDescription = null,
                                                size = 16.dp,
                                                tint = accountTint,
                                            )
                                        }
                                    },
                                    showTopSeparator = idx > 0,
                                    trailing = {
                                        GlasmioIconButton(
                                            onClick = { selectedAccountId = account.id },
                                            size = 32.dp,
                                        ) {
                                            SfIcon("ellipsis", contentDescription = "账号操作", size = 16.dp, tint = GlasmioTheme.colors.secondaryContent)
                                        }
                                    },
                                )
                            }
                        }
                    } else {
                        Text(
                            text = when (channel) {
                                Channel.RACCOON -> "点击下方按钮用系统浏览器打开 Raccoon 本地登录页，支持微信扫码与手机号短信登录。"
                                Channel.TRAE -> "点击下方按钮用系统浏览器打开 TRAE 授权页；授权后浏览器回调本机回环地址并自动换取令牌。"
                                else -> "点击下方按钮用系统浏览器打开 WorkBuddy 授权页；授权完成后自动轮询令牌与账号信息。"
                            },
                            style = IosTypography.footnote,
                            color = GlasmioTheme.colors.secondaryContent,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                        )
                    }

                    val statusText = channelStatus[channel.id]
                    if (!statusText.isNullOrBlank()) {
                        val statusColor = when {
                            statusText.contains("失败") || statusText.contains("未登录") || statusText.contains("超时") ->
                                LocalCherryPalette.current.orange
                            statusText.contains("成功") -> LocalCherryPalette.current.green
                            else -> GlasmioTheme.colors.secondaryContent
                        }
                        Text(
                            text = statusText,
                            style = IosTypography.footnote,
                            color = statusColor,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                        )
                    }

                    if (cardBusy != null) {
                        Text(
                            text = cardBusy,
                            style = IosTypography.footnote,
                            color = LocalCherryPalette.current.orange,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlasmioButton(
                            onClick = { onLogin(channel) },
                            modifier = Modifier.weight(1f),
                            emphasis = GlassEmphasis.Prominent,
                            size = GlasmioButtonSize.Medium,
                        ) {
                            SfIcon("safari", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text(
                                when (channel) {
                                    Channel.RACCOON -> if (channelAccounts.isEmpty()) "打开登录页" else "添加账号"
                                    else -> if (channelAccounts.isEmpty()) "浏览器登录" else "添加账号"
                                }
                            )
                        }
                        // 上游 Raccoon 只提供本地登录页（微信扫码 / 手机号短信），没有 token 粘贴登录。
                        if (channel != Channel.RACCOON) {
                            GlasmioButton(
                                onClick = {
                                    tokenChannel = channel
                                    tokenValue = ""
                                },
                                modifier = Modifier.weight(1f),
                                emphasis = GlassEmphasis.Regular,
                                size = GlasmioButtonSize.Medium,
                            ) {
                                SfIcon("key", contentDescription = null, size = 16.dp)
                                Spacer(Modifier.width(4.dp))
                                Text("粘贴 Token")
                            }
                        }
                    }
                }
            }
        }

        item {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    Text("渠道备注", style = IosTypography.title3, fontWeight = FontWeight.SemiBold, color = GlasmioTheme.colors.content)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "WorkBuddy 国内版/国际版：系统浏览器授权（state 轮询），上游另支持国际版桌面端导入（Android 不适用）；支持粘贴凭据 JSON / JWT。\n" +
                            "TRAE：系统浏览器授权 + 本机回环回调；签到使用派生设备号，遇到 9074 自动换代重试；上游 README 另列设备码/桌面端导入（3.9.1 打包实现中只有回环授权）。\n" +
                            "Raccoon（商汤）：系统浏览器打开本地登录页，微信扫码或 +86 手机号短信登录（阿里云滑块）；每日 300 积分需滑块验证，一次性桌面登录奖励可单独领取。",
                        style = IosTypography.footnote,
                        color = GlasmioTheme.colors.secondaryContent,
                    )
                }
            }
        }
    }

    if (selectedAccount != null) {
        AccountDetailSheet(
            account = selectedAccount,
            busy = busy,
            onDismiss = { selectedAccountId = null },
            onRefresh = { onRefreshAccount(selectedAccount.id) },
            onSyncModels = { onSyncModels(selectedAccount.channel) },
            onCheckin = { onCheckin(selectedAccount.id) },
            onRaccoonClaim = { onRaccoonClaim(selectedAccount) },
            onRaccoonDesktopGrant = { onRaccoonDesktopGrant(selectedAccount) },
            onDelete = { deleteConfirmId = selectedAccount.id },
            onCopy = onCopy,
        )
    }

    tokenChannel?.let { channel ->
        val parsedToken = rememberParsedToken(tokenValue)
        GlasmioAlertDialog(
            onDismissRequest = { tokenChannel = null },
            title = "粘贴 ${channel.displayName} Token",
            message = "直接粘贴凭据 JSON（含 access_token / refresh_token）、两个 JWT 或单个 JWT，自动识别。Token 只保存在本机，并使用 Android Keystore 加密。",
            buttons = listOf(
                GlasmioAlertButtonSpec("取消", { tokenChannel = null }, GlasmioAlertButtonRole.Cancel),
                GlasmioAlertButtonSpec(
                    "导入",
                    {
                        val parsed = parsedToken
                        if (parsed?.importable == true) {
                            tokenChannel = null
                            onImportToken(channel, tokenValue)
                        }
                    },
                    GlasmioAlertButtonRole.Default,
                    enabled = parsedToken?.importable == true && busy["import:${channel.id}"] == null,
                ),
            ),
        ) {
            GlasmioTextField(
                value = tokenValue,
                onValueChange = { tokenValue = it },
                placeholder = "粘贴 JSON / access_token + refresh_token / JWT",
            )
            Text(
                text = parsedToken?.summary ?: "未识别到 Token",
                style = IosTypography.footnote,
                color = if (parsedToken?.importable == true) LocalCherryPalette.current.green else GlasmioTheme.colors.secondaryContent,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
    }

    deleteConfirmId?.let { id ->
        val account = accounts.firstOrNull { it.id == id }
        GlasmioAlertDialog(
            onDismissRequest = { deleteConfirmId = null },
            title = "删除账号？",
            message = "将删除 ${account?.displayLabel ?: "该账号"} 的本地登录态；若为该渠道最后一个账号，将同时清空该渠道的模型缓存。",
            buttons = listOf(
                GlasmioAlertButtonSpec("取消", { deleteConfirmId = null }, GlasmioAlertButtonRole.Cancel),
                GlasmioAlertButtonSpec(
                    "删除",
                    {
                        deleteConfirmId = null
                        selectedAccountId = null
                        onRemoveAccount(id)
                    },
                    GlasmioAlertButtonRole.Destructive,
                ),
            ),
        )
    }
}

@Composable
private fun AccountDetailSheet(
    account: Account,
    busy: Map<String, String>,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onSyncModels: () -> Unit,
    onCheckin: () -> Unit,
    onRaccoonClaim: () -> Unit,
    onRaccoonDesktopGrant: () -> Unit,
    onDelete: () -> Unit,
    onCopy: (String, String, Boolean) -> Unit,
) {
    val channel = Channel.fromId(account.channel)
    val checkinBusy = busy["checkin:${account.id}"]
    GlasmioBottomSheet(
        onDismissRequest = onDismiss,
        title = account.displayLabel,
    ) {
        GlasmioGroupedList {
            GlasmioListRow(title = "渠道", detail = channel?.displayName ?: account.channel, systemName = "square.stack", showTopSeparator = false)
            GlasmioListRow(title = "UID", detail = account.userId.ifBlank { "—" }, systemName = "number")
            if (account.nickname.isNotBlank()) GlasmioListRow(title = "用户名", detail = account.nickname, systemName = "person.fill")
            if (account.email.isNotBlank()) GlasmioListRow(title = "邮箱", detail = account.email, systemName = "envelope")
            if (account.phone.isNotBlank()) GlasmioListRow(title = "手机号", detail = account.phone, systemName = "phone")
            GlasmioListRow(
                title = "可用额度",
                subtitle = if (account.quotaText.isNotBlank() && account.quotaUpdatedAt > 0) {
                    "更新于 ${formatTime(account.quotaUpdatedAt)}"
                } else {
                    "点击下方「刷新账号信息」获取"
                },
                systemName = "creditcard",
                detail = account.quotaText.ifBlank { "—" },
            )
            GlasmioListRow(
                title = "登录态",
                subtitle = if (account.needsRelogin) "已失效，请重新登录" else if (account.expiresAt > 0) "到期时间 ${formatTime(account.expiresAt)}" else "未提供到期时间",
                systemName = if (account.needsRelogin) "exclamationmark.triangle" else "checkmark.shield",
                detail = if (account.needsRelogin) "需重登" else "已登录",
            )
            GlasmioListRow(
                title = "签到状态",
                subtitle = account.checkinDetail.ifBlank { account.checkinStatus.ifBlank { "尚未查询" } },
                systemName = "calendar",
                detail = account.checkinStatus.ifBlank { "未查询" },
            )
            if (account.totalCredits > 0 || account.dailyCredit > 0) {
                GlasmioListRow(
                    title = "积分",
                    subtitle = "每日 ${account.dailyCredit.toInt()} · 累计 ${account.totalCredits.toInt()} · 连续 ${account.streakDays} 天",
                    systemName = "star.fill",
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        GlasmioButton(
            onClick = onRefresh,
            modifier = Modifier.fillMaxWidth(),
            loading = busy["refresh:${account.id}"] != null,
        ) {
            SfIcon("arrow.clockwise", contentDescription = null, size = 16.dp)
            Spacer(Modifier.width(6.dp))
            Text("刷新账号信息")
        }
        Spacer(Modifier.height(8.dp))
        GlasmioButton(
            onClick = onSyncModels,
            modifier = Modifier.fillMaxWidth(),
            loading = busy["models:${account.channel}"] != null,
        ) {
            SfIcon("square.stack", contentDescription = null, size = 16.dp)
            Spacer(Modifier.width(6.dp))
            Text("同步模型目录")
        }
        Spacer(Modifier.height(8.dp))
        if (account.channel == Channel.RACCOON.id) {
            GlasmioButton(
                onClick = onRaccoonClaim,
                modifier = Modifier.fillMaxWidth(),
                emphasis = GlassEmphasis.Prominent,
                loading = checkinBusy != null,
            ) {
                SfIcon("star.fill", contentDescription = null, size = 16.dp)
                Spacer(Modifier.width(6.dp))
                Text("领取每日 300 积分")
            }
            Spacer(Modifier.height(8.dp))
            GlasmioButton(
                onClick = onRaccoonDesktopGrant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                SfIcon("gift", contentDescription = null, size = 16.dp)
                Spacer(Modifier.width(6.dp))
                Text("领取一次性桌面奖励")
            }
        } else {
            GlasmioButton(
                onClick = onCheckin,
                modifier = Modifier.fillMaxWidth(),
                emphasis = GlassEmphasis.Prominent,
                loading = checkinBusy != null,
            ) {
                SfIcon("checkmark.circle", contentDescription = null, size = 16.dp)
                Spacer(Modifier.width(6.dp))
                Text(if (account.isCheckedInToday()) "今日已签到" else "立即签到")
            }
        }
        Spacer(Modifier.height(8.dp))
        GlasmioButton(
            onClick = { onCopy("Token", account.accessToken, true) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            SfIcon("doc.on.doc", contentDescription = null, size = 16.dp)
            Spacer(Modifier.width(6.dp))
            Text("复制 Access Token")
        }
        Spacer(Modifier.height(8.dp))
        GlasmioButton(
            onClick = onDelete,
            modifier = Modifier.fillMaxWidth(),
            destructive = true,
        ) {
            SfIcon("trash", contentDescription = null, size = 16.dp)
            Spacer(Modifier.width(6.dp))
            Text("删除账号")
        }
        Spacer(Modifier.height(24.dp))
    }
}
