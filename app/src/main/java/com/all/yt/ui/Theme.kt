package com.all.yt.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.all.yt.CherryApp
import com.all.yt.data.AppRepository
import com.all.yt.data.AppSettings
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.defaultGlassColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** 全局显示缩放：1.0 为系统默认，0.88 让整体排版更紧凑协调。 */
internal const val GLOBAL_SCALE = 0.88f

/** 底部导航栏单独使用的缩放：比页面略大一点（0.96），避免小屏上过小。 */
internal const val NAV_BAR_SCALE = 0.96f

/** 按功能区分的语义色板，深浅色各一套。 */
@Immutable
data class CherryPalette(
    val accent: Color,
    val red: Color,
    val blue: Color,
    val green: Color,
    val yellow: Color,
    val orange: Color,
    val purple: Color,
    val teal: Color,
)

fun cherryPalette(isDark: Boolean): CherryPalette = if (isDark) {
    CherryPalette(
        accent = Color(0xFF8E8CFF),
        red = Color(0xFFFF453A),
        blue = Color(0xFF64A8FF),
        green = Color(0xFF30D158),
        yellow = Color(0xFFFFD60A),
        orange = Color(0xFFFF9F0A),
        purple = Color(0xFFBF8CFF),
        teal = Color(0xFF40D8C8),
    )
} else {
    CherryPalette(
        accent = Color(0xFF5A5CE6),
        red = Color(0xFFFF3B30),
        blue = Color(0xFF0A84FF),
        green = Color(0xFF34C759),
        yellow = Color(0xFFB86B00),
        orange = Color(0xFFFF9500),
        purple = Color(0xFFAF52DE),
        teal = Color(0xFF30B0C7),
    )
}

val LocalCherryPalette = staticCompositionLocalOf { cherryPalette(false) }

@Immutable
private data class ThemeSettings(val mode: String, val reduceTransparency: Boolean, val diffusion: Float)

private fun AppSettings.themeSettings() = ThemeSettings(themeMode, reduceTransparency, glassDiffusion)

@Composable
fun CherryTheme(content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext as CherryApp
    val startup by app.startup.collectAsState()
    val flow = AppRepository.instance.settings
    val themeFlow = remember(flow) { flow.map { it.themeSettings() }.distinctUntilChanged() }
    val loadedSettings by themeFlow.collectAsState(initial = null)
    val settings = loadedSettings ?: ThemeSettings("system", false, 0.5f)
    // 默认跟随系统；仅当用户主动选过 "dark"/"light" 时才固定深浅色。
    val systemDark = isSystemInDarkTheme()
    val dark = when (settings.mode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    val palette = remember(dark) { cherryPalette(dark) }
    val density = LocalDensity.current
    val scaledDensity = remember(density) { Density(density.density * GLOBAL_SCALE, density.fontScale) }
    val colors = remember(dark, palette) { defaultGlassColors(dark, palette.accent) }
    val appearance = remember(settings) { GlassAppearance(reduceTransparency = settings.reduceTransparency, glassDiffusion = settings.diffusion) }
    CompositionLocalProvider(LocalDensity provides scaledDensity, LocalCherryPalette provides palette) {
        GlasmioTheme(isDark = dark, colors = colors, appearance = appearance) {
            if (startup == CherryApp.Startup.Ready && loadedSettings != null) {
                content()
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (startup == CherryApp.Startup.Failed) "读取本地数据失败，请重新启动应用" else "正在读取本地数据…",
                        color = GlasmioTheme.colors.content,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            }
        }
    }
}
