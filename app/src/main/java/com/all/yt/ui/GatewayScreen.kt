package com.all.yt.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color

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
    topBarBlurEnabled: Boolean = true,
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
    var revealedAccountIds by remember { mutableStateOf(emptySet<String>()) }

    val accountsByChannel = remember(accounts) { accounts.groupBy { it.channel } }

    val selectedAccount = accounts.firstOrNull { it.id == selectedAccountId }

    PageList(
        entryKey = entryKey,
        title = "网关",
        padding = padding,
        bottomPadding = bottomPadding,
        onScrollState = onScrollState,
        topBarBlurEnabled = topBarBlurEnabled,
        navScrollConnection = navScrollConnection,
    ) {
        items(Channel.entries.size, key = { Channel.entries[it].id }) { index ->
            val channel = Channel.entries[index]
            val channelAccounts = accountsByChannel[channel.id].orEmpty()
            val refreshBusy = busy["refresh-channel:${channel.id}"]
            val checkinBusy = busy["checkin-channel:${channel.id}"]
            val cardBusy = refreshBusy ?: checkinBusy
            val accent = Color(android.graphics.Color.parseColor(channel.accentHex))
            val colors = GlasmioTheme.colors
            val borderAccent = if (channel == Channel.TRAE) Color(0xFF1FBA6B) else accent
            // 只保留 Glasmio 原生卡片底色，用渠道强调色做边框区分；去掉顶条与色块铺底。
            val cardShape = LocalGlasmioShapes.current.medium
            val borderColor = borderAccent.copy(alpha = if (colors.isDark) 0.72f else 0.62f)
            val density = androidx.compose.ui.platform.LocalDensity.current
            val strokeWidthPx = with(density) { 1.2.dp.toPx() }
            val cornerRadiusPx = with(density) { 26.dp.toPx() }
            Box(
                Modifier
                    .fillMaxWidth()
                    // 在卡片内容绘制完成后再描边：不会被 GlasmioCard 的不透明底色盖住，四角圆弧完整。
                    .drawWithContent {
                        drawContent()
                        val inset = strokeWidthPx / 2f
                        drawRoundRect(
                            color = borderColor,
                            topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                            size = androidx.compose.ui.geometry.Size(size.width - inset * 2f, size.height - inset * 2f),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadiusPx - inset, cornerRadiusPx - inset),
                            style = Stroke(width = strokeWidthPx),
                        )
                    },
            ) {
              GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 14.dp, end = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 上游官方品牌 Logo（WorkBuddy 国内/国际官网 logo.svg、TRAE 官网绿色标志、Raccoon 官网浣熊标）
                        Box(
                            Modifier.size(38.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painter = painterResource(id = channel.iconRes),
                                contentDescription = "${channel.displayName} 图标",
                                modifier = Modifier.size(38.dp),
                            )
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
                        // 标题行与账号区之间的明确分隔线（与下方分组列表对齐）。
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 68.dp)
                                .height(0.5.dp)
                                .background(colors.separator),
                        )
                        GlasmioGroupedList(framed = false) {
                            channelAccounts.forEachIndexed { idx, account ->
                                val revealed = account.id in revealedAccountIds
                                val shownName = if (revealed) account.displayLabel else maskAccountName(account.displayLabel)
                                val shownUid = maskAccountUid(account.userId)
                                val status = "UID $shownUid · 可用额度 ${account.quotaText.ifBlank { "—" }}"
                                // 账号前缀统一用「账号头像」（person.crop.circle 圆形人头像），
                                // 不再复用渠道图标，避免与卡片标题的网关图标混淆。
                                GlasmioListRow(
                                    title = shownName,
                                    subtitle = status,
                                    leading = {
                                        Box(
                                            Modifier
                                                .size(32.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (account.needsRelogin) colors.destructive.copy(alpha = 0.12f)
                                                    else colors.secondaryContent.copy(alpha = if (colors.isDark) 0.16f else 0.10f),
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            SfIcon(
                                                if (account.needsRelogin) "exclamationmark.triangle" else "person.crop.circle",
                                                contentDescription = null,
                                                size = 19.dp,
                                                tint = if (account.needsRelogin) colors.destructive else colors.secondaryContent,
                                            )
                                        }
                                    },
                                    showTopSeparator = idx > 0,
                                    trailing = {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            GlasmioIconButton(
                                                onClick = {
                                                    revealedAccountIds = if (revealed) revealedAccountIds - account.id else revealedAccountIds + account.id
                                                },
                                                size = 32.dp,
                                            ) {
                                                SfIcon(
                                                    systemName = if (revealed) "eye.slash" else "eye",
                                                    contentDescription = if (revealed) "隐藏账号明文" else "显示账号明文",
                                                    size = 16.dp,
                                                    tint = if (revealed) LocalCherryPalette.current.blue else colors.secondaryContent,
                                                )
                                            }
                                            GlasmioIconButton(
                                                onClick = { selectedAccountId = account.id },
                                                size = 32.dp,
                                            ) {
                                                SfIcon("ellipsis", contentDescription = "账号操作", size = 16.dp, tint = colors.secondaryContent)
                                            }
                                        }
                                    },
                                )
                            }
                        }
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
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).padding(top = 4.dp),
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

/**
 * 账号名脱敏（昵称/邮箱/手机号通用）：
 * 1 位全遮蔽；2–3 位只留首字；4–5 位留首 1 尾 1；6 位及以上留首 2 尾 2，中间统一 ****。
 * 例如 "张三" -> "张*"，"张三丰" -> "张**"，"cherry" -> "ch****ry"。
 */
internal fun maskAccountName(raw: String): String {
    val value = raw.trim()
    return when {
        value.isEmpty() -> "未命名账号"
        value.length == 1 -> "*"
        value.length <= 3 -> "${value.take(1)}${"*".repeat(value.length - 1)}"
        value.length <= 5 -> "${value.take(1)}****${value.takeLast(1)}"
        else -> "${value.take(2)}****${value.takeLast(2)}"
    }
}

/**
 * 账号 UID 脱敏：
 * 长度 <= 4 时全遮蔽（首字符保留 1 位便于区分长度）；其余只保留首 2 位与末 2 位，中间用 **** 代替。
 * 例如 "1234567890" -> "12****90"，"u_987654321" -> "u_****21"。
 */
internal fun maskAccountUid(raw: String): String {
    val value = raw.trim()
    return when {
        value.isEmpty() -> "—"
        value.length <= 4 -> "${value.take(1)}***"
        else -> "${value.take(2)}****${value.takeLast(2)}"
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
        // 内容超过 sheet 可视高度时（需重登提示变长、按钮较多）必须可滚动，
        // 否则底部「删除账号」会被裁掉。
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
        GlasmioGroupedList {
            GlasmioListRow(title = "渠道", detail = channel?.displayName ?: account.channel, systemName = "square.stack", showTopSeparator = false)
            GlasmioListRow(title = "UID", detail = account.userId.ifBlank { "—" }, systemName = "number", trailing = {
                if (account.userId.isNotBlank()) {
                    CopyButton(onClick = { onCopy("UID", account.userId, true) }, description = "复制 UID")
                }
            })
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
}
