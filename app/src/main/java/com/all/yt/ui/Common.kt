package com.all.yt.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
    content: LazyListScope.() -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState, onScrollState) { onScrollState(listState) }
    val scrolled = remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val blurProgress: () -> Float = remember(scrolled) { { if (scrolled.value) 1f else 0f } }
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
    Text(
        text = text,
        style = IosTypography.title3,
        fontWeight = FontWeight.SemiBold,
        color = GlasmioTheme.colors.content,
        modifier = modifier.padding(top = 4.dp, bottom = 2.dp),
    )
}

/** 可折叠分组的标题卡片：整卡可点，折叠时展示一行摘要，展开时箭头向上。 */
@Composable
fun CollapsibleSectionHeader(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    GlasmioCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = onToggle,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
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
            SfIcon(
                systemName = if (expanded) "chevron.up" else "chevron.down",
                contentDescription = if (expanded) "收起" else "展开",
                size = 14.dp,
                tint = GlasmioTheme.colors.secondaryContent,
            )
        }
    }
}

@Composable
fun StatCard(
    title: String,
    value: String,
    subtitle: String = "",
    modifier: Modifier = Modifier,
    valueColor: Color = Color.Unspecified,
    icon: String? = null,
    iconTint: Color = Color.Unspecified,
) {
    GlasmioCard(modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (icon != null) {
                    SfIcon(
                        systemName = icon,
                        contentDescription = null,
                        size = 13.dp,
                        tint = if (iconTint != Color.Unspecified) iconTint else GlasmioTheme.colors.secondaryContent,
                    )
                }
                Text(
                    text = title,
                    style = IosTypography.footnote,
                    color = GlasmioTheme.colors.secondaryContent,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = value,
                style = IosTypography.title2,
                fontWeight = FontWeight.SemiBold,
                color = if (valueColor != Color.Unspecified) valueColor else GlasmioTheme.colors.content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = IosTypography.caption1,
                    color = GlasmioTheme.colors.secondaryContent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
