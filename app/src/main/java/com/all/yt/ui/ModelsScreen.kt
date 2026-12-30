package com.all.yt.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.all.yt.data.Account
import com.all.yt.data.Channel
import com.all.yt.data.ModelInfo
import com.all.yt.net.ModelProbeResult
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.core.LocalGlasmioShapes
import io.github.neoruaa.glasmio.core.segmentedControlBackground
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
    topBarBlurEnabled: Boolean = true,
    navScrollConnection: NestedScrollConnection?,
    accounts: List<Account>,
    models: List<ModelInfo>,
    syncingChannels: Set<String> = emptySet(),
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
    // 每个渠道各自的模型搜索关键词（不持久化，仅当前页面会话）。
    val modelQueries = remember { mutableStateMapOf<String, String>() }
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
        topBarBlurEnabled = topBarBlurEnabled,
        navScrollConnection = navScrollConnection,
        itemSpacing = 0.dp,
    ) {
        item(key = "upstream-models-title") {
            Text(
                text = "上游模型与倍率",
                modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
                style = IosTypography.title3,
                fontWeight = FontWeight.SemiBold,
                color = GlasmioTheme.colors.content,
            )
        }

        Channel.entries.forEach { channel ->
            val channelModels = modelsByChannel[channel.id].orEmpty()
            val hasActiveAccount = !activeAccountsByChannel[channel.id].isNullOrEmpty()
            val expanded = channel.id in expandedChannels && channelModels.isNotEmpty()
            val query = modelQueries[channel.id].orEmpty()
            val filteredModels = filterModelsByQuery(channelModels, query)
            item(key = "group:${channel.id}") {
                val background = GlasmioTheme.colors.elevatedBackground
                Column(
                    Modifier.fillMaxWidth().padding(top = 14.dp)
                        // 展开/收起时卡片高度用弹性动画过渡，不再硬切。
                        .animateContentSize(
                            spring(dampingRatio = 0.86f, stiffness = 420f),
                        )
                        .glasmioControlBackground(background, if (expanded) firstShape else cardShape),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = channelModels.isNotEmpty()) {
                                expandedChannels = ArrayList(expandedChannels).apply {
                                    if (!remove(channel.id)) add(channel.id)
                                }
                            }
                            .padding(start = 20.dp, top = 14.dp, end = 12.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(id = channel.iconRes),
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = channel.displayName,
                                style = IosTypography.title3,
                                fontWeight = FontWeight.SemiBold,
                                color = GlasmioTheme.colors.content,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (query.isNotBlank()) {
                                    "${filteredModels.size} 个匹配 / ${channelModels.size} 个 · 已选 ${channelModels.count { it.enabled }} 个"
                                } else {
                                    "${channelModels.size} 个模型 · 已选 ${channelModels.count { it.enabled }} 个"
                                },
                                style = IosTypography.footnote,
                                color = GlasmioTheme.colors.secondaryContent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val isSyncing = channel.id in syncingChannels
                        GlasmioIconButton(
                            onClick = { if (!isSyncing) onSync(channel.id) },
                            size = 40.dp,
                            enabled = hasActiveAccount && !isSyncing,
                        ) {
                            // 点击后立即切换为加载指示器并禁用按钮，给用户明确的「正在刷新」视觉反馈。
                            Crossfade(isSyncing, label = "channelSyncIcon") { busyState ->
                                if (busyState) {
                                    GlasmioActivityIndicator(size = 17.dp)
                                } else {
                                    SfIcon("arrow.clockwise", contentDescription = "同步${channel.displayName}模型", size = 17.dp)
                                }
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                        // 与设置页折叠分组一致：裸箭头，不再套玻璃圆钮。
                        Box(
                            modifier = Modifier.size(32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            RotatingChevron(
                                expanded = expanded,
                                contentDescription = if (expanded) "收起${channel.displayName}模型列表" else "展开${channel.displayName}模型列表",
                                tint = if (channelModels.isEmpty()) GlasmioTheme.colors.tertiaryContent else GlasmioTheme.colors.secondaryContent,
                            )
                        }
                    }

                    if (channelModels.isEmpty()) {
                        Text(
                            text = if (!hasActiveAccount) "登录账号后自动获取模型" else "暂无模型，点右上角刷新图标获取",
                            style = IosTypography.footnote,
                            color = GlasmioTheme.colors.secondaryContent,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                    } else if (expanded) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GlasmioButton(
                                onClick = { onSelectAll(channel.id, true) },
                                size = GlasmioButtonSize.Small,
                            ) { Text("全选") }
                            GlasmioButton(
                                onClick = { onInvert(channel.id) },
                                size = GlasmioButtonSize.Small,
                            ) { Text("反选") }
                            ModelSearchField(
                                query = query,
                                onQueryChange = { modelQueries[channel.id] = it },
                                placeholder = "搜索模型",
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            if (expanded) {
                // 模型行属于外层 LazyColumn；渠道展开不预先组合/测量整个目录。
                // animateItem 让新增的模型行淡入并从上方滑入，收起时淡出回位。
                if (filteredModels.isEmpty()) {
                    item(key = "empty:${channel.id}") {
                        Text(
                            text = "没有匹配「$query」的模型",
                            style = IosTypography.footnote,
                            color = GlasmioTheme.colors.secondaryContent,
                            modifier = Modifier
                                .animateItem(
                                    fadeInSpec = spring(dampingRatio = 0.9f, stiffness = 480f),
                                    fadeOutSpec = spring(dampingRatio = 0.96f, stiffness = 560f),
                                )
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                    }
                }
                itemsIndexed(
                    filteredModels,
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
                    val shape = if (index == filteredModels.lastIndex) lastShape else RectangleShape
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

/**
 * 模型搜索框：胶囊形输入框 + 放大镜 + 清除按钮，高度与全选/反选按钮（28dp）对齐。
 * 聚焦时边框/底色微微亮起，带清空按钮淡入动画。
 */
@Composable
private fun ModelSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val colors = GlasmioTheme.colors
    var focused by remember { mutableStateOf(false) }
    val pill = remember { RoundedCornerShape(50) }
    val borderColor by animateColorAsState(
        targetValue = if (focused) colors.accent.copy(alpha = 0.55f) else colors.separator,
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 520f),
        label = "modelSearchBorder",
    )
    val focusRequester = remember { FocusRequester() }
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .height(GlasmioButtonDefaults.SmallHeight)
            .focusRequester(focusRequester)
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "搜索模型" },
        singleLine = true,
        textStyle = IosTypography.subheadline.copy(color = colors.content),
        cursorBrush = SolidColor(colors.accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusRequester.requestFocus() }),
        decorationBox = { inner ->
            Row(
                Modifier
                    .fillMaxSize()
                    .clip(pill)
                    .background(colors.segmentedControlBackground)
                    .border(1.dp, borderColor, pill)
                    .padding(start = 9.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SfIcon(
                    systemName = "magnifyingglass",
                    contentDescription = null,
                    size = 14.dp,
                    tint = colors.secondaryContent,
                )
                Spacer(Modifier.width(5.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = IosTypography.subheadline,
                            color = colors.tertiaryContent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
                AnimatedVisibility(
                    visible = query.isNotEmpty(),
                    enter = fadeIn(animationSpec = tween(140)) + scaleIn(animationSpec = tween(140), initialScale = 0.6f),
                    exit = fadeOut(animationSpec = tween(120)) + scaleOut(animationSpec = tween(120), targetScale = 0.6f),
                ) {
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(pill)
                            .clickable(role = Role.Button, onClickLabel = "清空搜索") { onQueryChange("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        SfIcon(
                            systemName = "xmark.circle.fill",
                            contentDescription = "清空搜索",
                            size = 15.dp,
                            tint = colors.secondaryContent,
                        )
                    }
                }
            }
        },
    )
}

private fun ModelProbeResult.detailText(): String = when (this) {
    is ModelProbeResult.Success -> {
        val base = "${if (reasoningFirst) "首推理 Token" else "首文本 Token"}：$elapsedMs ms"
        if (switchedAccountCount > 0) "$base · 已换健康号" else base
    }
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
