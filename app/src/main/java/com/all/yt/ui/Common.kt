package com.all.yt.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.scaffold.GlasmioPageBody
import io.github.neoruaa.glasmio.scaffold.GlasmioPageTitle
import io.github.neoruaa.glasmio.scaffold.rememberGlasmioFlingBehavior
import io.github.neoruaa.glasmio.ui.GlasmioCard
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import com.all.yt.data.ParsedToken
import com.all.yt.data.TokenImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PageList(
    entryKey: Any,
    title: String,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    navScrollConnection: NestedScrollConnection?,
    itemSpacing: Dp = 18.dp,
    topBarBlurEnabled: Boolean = true,
    content: LazyListScope.() -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState, onScrollState) { onScrollState(listState) }
    val scrolled = remember(listState) { derivedStateOf { listState.canScrollBackward } }
    // 非当前选中页（Pager 预组合但尚未露到顶栏的相邻页）不做顶栏模糊离屏捕获，
    // 避免同时录制 2~3 份离屏图层；当前激活页的顶栏模糊效果 100% 保留。
    val blurProgress: () -> Float = remember(scrolled, topBarBlurEnabled) {
        { if (topBarBlurEnabled && scrolled.value) 1f else 0f }
    }
    Box(Modifier.fillMaxSize()) {
        GlasmioPageBody(
            contentPadding = PaddingValues(
                start = 16.dp,
                top = padding.calculateTopPadding(),
                end = 16.dp,
                bottom = bottomPadding + 24.dp,
            ),
            scrollBarState = listState,
            topBarBlurProgress = blurProgress,
        ) { contentPadding ->
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize()
                    .then(if (navScrollConnection != null) Modifier.nestedScroll(navScrollConnection) else Modifier)
                    .consumeWindowInsets(contentPadding),
                contentPadding = contentPadding,
                flingBehavior = rememberGlasmioFlingBehavior(),
                verticalArrangement = Arrangement.spacedBy(itemSpacing),
            ) {
                item {
                    Text(
                        text = title,
                        style = IosTypography.largeTitle,
                        fontWeight = FontWeight.Bold,
                        color = GlasmioTheme.colors.content,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                    )
                }
                content()
            }
        }
        GlasmioPageTitle(entryKey)
    }
}

@Composable
internal fun rememberParsedToken(raw: String): ParsedToken? {
    // 输入变化时先失效旧结果，避免确认按钮提交上一次解析对应的凭据。
    val result = remember(raw) { mutableStateOf<ParsedToken?>(null) }
    LaunchedEffect(raw) {
        if (raw.isNotBlank()) result.value = withContext(Dispatchers.Default) { TokenImport.parse(raw) }
    }
    return result.value
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    // 参考系统分组列表的区段标题：小号、半粗、字距略宽，颜色降一档。
    Text(
        text = text,
        style = IosTypography.footnote.copy(letterSpacing = 0.4.sp),
        fontWeight = FontWeight.SemiBold,
        color = GlasmioTheme.colors.secondaryContent,
        modifier = modifier.padding(top = 6.dp, bottom = 0.dp),
    )
}

/**
 * 折叠分组的展开动画：高度与透明度同时过渡。
 * 用弹性位移代替硬切换，展开时内容从标题下方推出，收起时向上收回。
 */
@Composable
fun AnimatedSection(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically(
            animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f),
            expandFrom = Alignment.Top,
        ) + fadeIn(animationSpec = tween(durationMillis = 180)),
        exit = shrinkVertically(
            animationSpec = spring(dampingRatio = 0.94f, stiffness = 520f),
            shrinkTowards = Alignment.Top,
        ) + fadeOut(animationSpec = tween(durationMillis = 110)),
        modifier = modifier,
    ) {
        content()
    }
}

/**
 * 可折叠设置分组：标题与展开内容位于同一张卡片中。
 * 展开时标题行与首个功能项之间有一条明确的 0.5dp 分隔线，且首行 showTopSeparator=false 不重复画线。
 */
@Composable
fun CollapsibleSectionHeader(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable (() -> Unit)? = null,
) {
    GlasmioCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = IosTypography.title3,
                        fontWeight = FontWeight.SemiBold,
                        color = GlasmioTheme.colors.content,
                    )
                    if (!expanded && summary.isNotBlank()) {
                        Text(
                            text = summary,
                            style = IosTypography.footnote,
                            color = GlasmioTheme.colors.secondaryContent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                RotatingChevron(
                    expanded = expanded,
                    contentDescription = if (expanded) "收起" else "展开",
                )
            }
            if (content != null) {
                AnimatedSection(expanded = expanded) {
                    Column(Modifier.fillMaxWidth()) {
                        // 标题行下方明确分隔线（左右留白对齐分组列表标准分隔线）
                        Box(
                            Modifier.fillMaxWidth()
                                .padding(start = 20.dp)
                                .height(0.5.dp)
                                .background(GlasmioTheme.colors.separator),
                        )
                        Spacer(Modifier.height(4.dp))
                        content()
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
        }
    }
}

/** 折叠箭头：展开时旋转让「向下」变成「向上」，收起时反向旋回。 */
@Composable
fun RotatingChevron(
    expanded: Boolean,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    tint: Color = GlasmioTheme.colors.secondaryContent,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessLow),
        label = "chevronRotation",
    )
    SfIcon(
        systemName = "chevron.down",
        contentDescription = contentDescription,
        size = size,
        tint = tint,
        modifier = modifier.graphicsLayer { rotationZ = rotation },
    )
}

/**
 * 指标网格：一张卡片里用发丝线分隔若干指标格。
 * 参考系统 App 的数据面板排版，数值统一用内容色，图标只作为视觉锚点，不再给每个数字上色。
 */
@Composable
fun MetricGrid(
    columns: Int,
    modifier: Modifier = Modifier,
    cells: List<@Composable () -> Unit>,
) {
    val separator = GlasmioTheme.colors.separator
    GlasmioCard(modifier = modifier) {
        Column(Modifier.fillMaxWidth()) {
            cells.chunked(columns).forEachIndexed { rowIndex, row ->
                val cellCount = row.size
                Row(
                    Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            // 分隔线画在行容器上，高度就是整行高度，竖线与横线在格角处对齐。
                            val slot = size.width / cellCount
                            if (rowIndex > 0) {
                                drawLine(separator, Offset(0f, 0f), Offset(size.width, 0f), 0.5.dp.toPx())
                            }
                            for (index in 1 until cellCount) {
                                val x = slot * index
                                drawLine(separator, Offset(x, 0f), Offset(x, size.height), 0.5.dp.toPx())
                            }
                        },
                    verticalAlignment = Alignment.Top,
                ) {
                    row.forEach { cell ->
                        Box(Modifier.weight(1f)) { cell() }
                    }
                    repeat(columns - cellCount) { Box(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** 指标网格里的单个指标格：图标徽标 + 标签 + 数值 + 说明。 */
@Composable
fun MetricTile(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    caption: String = "",
    icon: String? = null,
    tint: Color = Color.Unspecified,
    valueColor: Color = Color.Unspecified,
) {
    val accent = if (tint != Color.Unspecified) tint else LocalCherryPalette.current.blue
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (icon != null) {
                Box(
                    Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    SfIcon(icon, contentDescription = null, size = 14.dp, tint = accent)
                }
            }
            Text(
                text = label,
                style = IosTypography.footnote,
                color = GlasmioTheme.colors.secondaryContent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = value,
            // 等宽数字：数值变化时宽度不跳，秒表与计数器读数不会左右抖动。
            style = IosTypography.title2.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold,
            color = if (valueColor != Color.Unspecified) valueColor else GlasmioTheme.colors.content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (caption.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = caption,
                style = IosTypography.caption1,
                color = GlasmioTheme.colors.secondaryContent,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun CopyButton(onClick: () -> Unit, description: String = "复制") {
    GlasmioIconButton(onClick = onClick, size = 32.dp) {
        SfIcon("doc.on.doc", contentDescription = description, size = 16.dp, tint = LocalCherryPalette.current.blue)
    }
}

fun copyToClipboard(context: Context, label: String, text: String, sensitive: Boolean = false) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText(label, text)
    if (sensitive) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    manager.setPrimaryClip(clip)
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}

fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        hours > 0 -> "%d:%02d:%02d".format(hours, minutes, seconds)
        else -> "%02d:%02d".format(minutes, seconds)
    }
}

fun formatMs(ms: Long): String = when {
    ms <= 0 -> "—"
    ms < 1000 -> "${ms} ms"
    else -> String.format(Locale.US, "%.2f s", ms / 1000.0)
}

fun formatNumber(value: Long): String = when {
    value >= 1_000_000 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
    value >= 1_000 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
    else -> value.toString()
}

fun formatPercent(value: Double): String = String.format(Locale.US, "%.1f%%", value * 100.0)

private val timeFormatter = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
}

fun formatTime(ts: Long): String = timeFormatter.get()?.format(Date(ts)) ?: ""

@Composable
fun StatusLine(ok: Boolean, text: String, modifier: Modifier = Modifier) {
    val color = if (ok) Color(0xFF34C759) else Color(0xFFFF453A)
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SfIcon(
            systemName = if (ok) "checkmark" else "exclamationmark.triangle",
            contentDescription = null,
            size = 16.dp,
            tint = color,
        )
        Text(text = text, style = IosTypography.subheadline, color = color)
    }
}
