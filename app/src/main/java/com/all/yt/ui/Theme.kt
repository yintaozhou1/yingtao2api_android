package com.all.yt.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.all.yt.data.AppSettings
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.defaultGlassColors

/** 全局显示缩放：1.0 为系统默认，0.88 让整体排版更紧凑协调。 */
internal const val GLOBAL_SCALE = 0.88f

/** 底部导航栏单独使用的缩放：比页面略大一点（0.96），避免小屏上过小。 */
internal const val NAV_BAR_SCALE = 0.96f

/**
 * 按功能区分的彩色语义色板（不随用户选择变化，深浅色各一套）。
 * 主题色调整已移除：只保留深浅色切换，其余颜色按功能固定。
 */
@Immutable
data class CherryPalette(
    val accent: Color,
    val blue: Color,
    val green: Color,
    val orange: Color,
    val purple: Color,
    val teal: Color,
)

fun cherryPalette(isDark: Boolean): CherryPalette = if (isDark) {
    CherryPalette(
        accent = Color(0xFF8E8CFF),
        blue = Color(0xFF64A8FF),
        green = Color(0xFF30D158),
        orange = Color(0xFFFF9F0A),
        purple = Color(0xFFBF8CFF),
        teal = Color(0xFF40D8C8),
    )
} else {
    CherryPalette(
        accent = Color(0xFF5A5CE6),
        blue = Color(0xFF0A84FF),
        green = Color(0xFF34C759),
        orange = Color(0xFFFF9500),
        purple = Color(0xFFAF52DE),
        teal = Color(0xFF30B0C7),
    )
}

val LocalCherryPalette = staticCompositionLocalOf { cherryPalette(false) }

@Composable
fun CherryTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (settings.themeMode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    val palette = cherryPalette(dark)
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density = density.density * GLOBAL_SCALE, fontScale = density.fontScale),
        LocalCherryPalette provides palette,
    ) {
        GlasmioTheme(
            isDark = dark,
            colors = defaultGlassColors(dark, palette.accent),
            appearance = GlassAppearance(
                reduceTransparency = settings.reduceTransparency,
                glassDiffusion = settings.glassDiffusion,
            ),
            content = content,
        )
    }
}
