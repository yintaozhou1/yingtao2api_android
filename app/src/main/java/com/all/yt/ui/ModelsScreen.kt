package com.all.yt.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.all.yt.data.Account
import com.all.yt.data.Channel
import com.all.yt.data.ModelInfo
import com.all.yt.net.ModelProbeResult
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.core.LocalGlasmioShapes
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*
import kotlinx.coroutines.launch

private val ModelActionTouchSize = (48f / GLOBAL_SCALE).dp

private data class ProbeDetails(val modelName: String, val message: String, val modelKey: String)

@Composable
internal fun ModelsScreen(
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
    onProbe: suspend (ModelInfo) -> ModelProbeResult,
) {
    val scope = rememberCoroutineScope()
    val probeResults = remember { mutableStateMapOf<String, ModelProbeResult>() }
    var probingKey by remember { mutableStateOf<String?>(null) }
    var details by remember { mutableStateOf<ProbeDetails?>(null) }
    var detailsVisible by remember { mutableStateOf(false) }
    val currentModels by rememberUpdatedState(models)
    val currentProbe by rememberUpdatedState(onProbe)

    fun runProbe(model: ModelInfo) {
        if (probingKey != null) return
        probingKey = model.key
        probeResults.remove(model.key)
        scope.launch {
            try {
                val result = currentProbe(model)
                if (currentModels.any { it.key == model.key }) probeResults[model.key] = result
            } finally {
                probingKey = null
            }
        }
    }

    LaunchedEffect(models) {
        if (probeResults.isNotEmpty()) {
            val currentKeys = models.mapTo(HashSet()) { it.key }
            (probeResults.keys - currentKeys).forEach { probeResults.remove(it) }
        }
        if (detailsVisible && models.none { it.key == details?.modelKey }) detailsVisible = false
    }

    val modelsByChannel = remember(models) { models.groupBy { it.channel } }
    val activeAccountsByChannel = remember(accounts) {
        accounts.filter { !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank() }.groupBy { it.channel }
    }
    var expandedChannels by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val cardShape = LocalGlasmioShapes.current.medium
    val square = CornerSize(0.dp)
    val firstShape = remember(cardShape) { cardShape.copy(bottomStart = square, bottomEnd = square) }
    val lastShape = remember(cardShape) { cardShape.copy(topStart = square, topEnd = square) }
    PageList(
        entryKey = entryKey,
        title = "模型",
        padding = padding,
        bottomPadding = bottomPadding,
        onScrollState = onScrollState,
        navScrollConnection = navScrollConnection,
        itemSpacing = 0.dp,
    ) {
        item {
            GlasmioCard(Modifier.fillMaxWidth().padding(top = 18.dp)) {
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
            GlasmioCard(Modifier.fillMaxWidth().padding(top = 18.dp)) {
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
                            val channelAccounts = activeAccountsByChannel[channel.id].orEmpty()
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
                modifier = Modifier.padding(top = 18.dp),
                style = IosTypography.title3,
                fontWeight = FontWeight.SemiBold,
                color = GlasmioTheme.colors.content,
            )
        }

        Channel.entries.forEach { channel ->
            val channelModels = modelsByChannel[channel.id].orEmpty()
            val hasActiveAccount = !activeAccountsByChannel[channel.id].isNullOrEmpty()
            val expanded = channel.id in expandedChannels && channelModels.isNotEmpty()
            item(key = "group:${channel.id}") {
                val background = GlasmioTheme.colors.elevatedBackground
                Column(
                    Modifier.fillMaxWidth().padding(top = 18.dp)
                        // 展开/收起时卡片高度用弹性动画过渡，不再硬切。
                        .animateContentSize(
                            spring(dampingRatio = 0.86f, stiffness = 420f),
                        )
                        .glasmioControlBackground(background, if (expanded) firstShape else cardShape),
                ) {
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
                            enabled = hasActiveAccount,
                        ) {
                            SfIcon("arrow.clockwise", contentDescription = null, size = 14.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("同步")
                        }
                        Spacer(Modifier.width(2.dp))
                        GlasmioIconButton(
                            onClick = {
                                expandedChannels = ArrayList(expandedChannels).apply {
                                    if (!remove(channel.id)) add(channel.id)
                                }
                            },
                            size = 34.dp,
                            enabled = channelModels.isNotEmpty(),
                        ) {
                            RotatingChevron(
                                expanded = expanded,
                                contentDescription = if (expanded) "收起${channel.displayName}模型列表" else "展开${channel.displayName}模型列表",
                            )
                        }
                    }

                    if (channelModels.isEmpty()) {
                        Text(
                            text = if (!hasActiveAccount) "登录账号后自动获取模型" else "暂无模型，点击同步",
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
                    }
                }
            }
            if (expanded) {
                // 模型行属于外层 LazyColumn；渠道展开不预先组合/测量整个目录。
                // animateItem 让新增的模型行淡入并从上方滑入，收起时淡出回位。
                itemsIndexed(
                    channelModels,
                    key = { _, model -> "model:${model.key}" },
                ) { index, model ->
                    val subtitle = remember(model) {
                        buildString {
                            append("ID ").append(model.modelId)
                            if (model.contextWindow > 0) append(" · 上下文 ").append(formatNumber(model.contextWindow.toLong()))
                            append(" · 倍率 ").append(model.multiplierLabel)
                            if (model.billingNote.isNotBlank()) append(" · ").append(model.billingNote)
                        }
                    }
                    val background = GlasmioTheme.colors.elevatedBackground
                    val shape = if (index == channelModels.lastIndex) lastShape else RectangleShape
                    GlasmioGroupedList(
                        modifier = Modifier
                            .animateItem(
                                fadeInSpec = spring(dampingRatio = 0.9f, stiffness = 480f),
                                placementSpec = spring(dampingRatio = 0.9f, stiffness = 480f),
                                fadeOutSpec = spring(dampingRatio = 0.96f, stiffness = 560f),
                            )
                            .glasmioControlBackground(background, shape),
                        framed = false,
                    ) {
                        val result = probeResults[model.key]
                        val running = probingKey == model.key
                        ModelCatalogRow(
                            model = model,
                            subtitle = subtitle,
                            showTopSeparator = index > 0,
                            result = result,
                            running = running,
                            canStart = probingKey == null,
                            onProbeClick = {
                                if (result == null) {
                                    runProbe(model)
                                } else {
                                    details = ProbeDetails(model.displayName, result.detailText(), model.key)
                                    detailsVisible = true
                                }
                            },
                            onCheckedChange = { onSetModelEnabled(model.key, it) },
                        )
                    }
                }
            }
        }

        if (models.isEmpty()) {
            item {
                GlasmioCard(Modifier.fillMaxWidth().padding(top = 18.dp)) {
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

    // Keep the dialog composed during exit so its glass surface can finish animating.
    details?.let { selected ->
        GlasmioAlertDialog(
            title = "模型检测",
            visible = detailsVisible,
            onDismissRequest = { detailsVisible = false },
            buttons = listOf(
                GlasmioAlertButtonSpec("关闭", { detailsVisible = false }, GlasmioAlertButtonRole.Cancel),
                GlasmioAlertButtonSpec("重测", {
                    detailsVisible = false
                    currentModels.firstOrNull { it.key == selected.modelKey }?.let(::runProbe)
                }, enabled = probingKey == null),
            ),
        ) {
            Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(selected.modelName, style = IosTypography.subheadline, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(selected.message, style = IosTypography.footnote, maxLines = 8, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun ModelProbeResult.detailText(): String = when (this) {
    is ModelProbeResult.Success -> "${if (reasoningFirst) "首推理 Token" else "首文本 Token"}：$elapsedMs ms"
    is ModelProbeResult.Failure -> message
}

private enum class ProbeIcon { Idle, Running, Success, Failure }

@Composable
private fun ModelCatalogRow(
    model: ModelInfo,
    subtitle: String,
    showTopSeparator: Boolean,
    result: ModelProbeResult?,
    running: Boolean,
    canStart: Boolean,
    onProbeClick: () -> Unit,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = GlasmioTheme.colors
    val palette = LocalCherryPalette.current
    val statusText = when {
        running -> "检测中…"
        result is ModelProbeResult.Success -> result.detailText()
        result is ModelProbeResult.Failure -> "检测失败 · 查看详情"
        else -> "点按闪电检测首 Token"
    }
    val icon = when {
        running -> ProbeIcon.Running
        result is ModelProbeResult.Success -> ProbeIcon.Success
        result is ModelProbeResult.Failure -> ProbeIcon.Failure
        else -> ProbeIcon.Idle
    }
    val actionLabel = when {
        running -> "正在检测 ${model.displayName}"
        result != null -> "查看 ${model.displayName} 的检测结果"
        else -> "检测 ${model.displayName} 的首 Token 延迟"
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 345.dp || LocalDensity.current.fontScale >= 1.5f
        val probeAction: @Composable () -> Unit = {
            GlasmioIconButton(
                onClick = onProbeClick,
                size = ModelActionTouchSize,
                enabled = !running && (canStart || result != null),
                modifier = Modifier.semantics { contentDescription = actionLabel },
            ) {
                Crossfade(icon, label = "Model probe icon") { state ->
                    when (state) {
                        ProbeIcon.Running -> GlasmioActivityIndicator(size = 16.dp)
                        ProbeIcon.Idle -> SfIcon("bolt", contentDescription = null, size = 18.dp, tint = colors.content)
                        ProbeIcon.Success -> SfIcon("checkmark.circle", contentDescription = null, size = 18.dp, tint = palette.green)
                        ProbeIcon.Failure -> SfIcon("exclamationmark.triangle", contentDescription = null, size = 18.dp, tint = colors.destructive)
                    }
                }
            }
        }
        GlasmioListRow(
            titleContent = {
                Text(model.displayName, style = IosTypography.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            subtitleContent = {
                Column(Modifier.fillMaxWidth().padding(end = 8.dp)) {
                    Text(subtitle, style = IosTypography.footnote, color = colors.secondaryContent, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(
                        statusText,
                        modifier = Modifier.semantics { if (running || result != null) liveRegion = LiveRegionMode.Polite },
                        style = IosTypography.caption1,
                        color = when (result) {
                            is ModelProbeResult.Success -> palette.green
                            is ModelProbeResult.Failure -> colors.destructive
                            null -> colors.secondaryContent
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            systemName = if (stacked) null else if (model.supportsImages) "photo" else "cube",
            showTopSeparator = showTopSeparator,
            trailing = {
                val whitelistSwitch: @Composable () -> Unit = {
                    GlasmioSwitch(
                        checked = model.enabled,
                        onCheckedChange = onCheckedChange,
                        modifier = Modifier.heightIn(min = ModelActionTouchSize)
                            .semantics { contentDescription = "${model.displayName} 白名单" },
                    )
                }
                if (stacked) {
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        probeAction()
                        whitelistSwitch()
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        probeAction()
                        whitelistSwitch()
                    }
                }
            },
        )
    }
}
