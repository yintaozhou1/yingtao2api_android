package com.all.yt.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.all.yt.BuildConfig
import com.all.yt.data.AppRepository
import com.all.yt.data.AppSettings
import com.all.yt.service.GatewayService
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    entryKey: Any,
    padding: PaddingValues,
    bottomPadding: Dp,
    onScrollState: (LazyListState) -> Unit,
    navScrollConnection: NestedScrollConnection?,
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onClearLogs: () -> Unit,
) {
    val repo = AppRepository.instance
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var portText by remember { mutableStateOf(settings.gatewayPort.toString()) }
    var keyText by remember { mutableStateOf(settings.localKey) }
    var keyError by remember { mutableStateOf("") }
    var clearConfirm by remember { mutableStateOf(false) }
    var diffusion by remember(settings.glassDiffusion) { mutableFloatStateOf(settings.glassDiffusion) }
    var routingExpanded by rememberSaveable { mutableStateOf(false) }
    var logsExpanded by rememberSaveable { mutableStateOf(false) }
    var themeExpanded by rememberSaveable { mutableStateOf(false) }
    var keepAliveExpanded by rememberSaveable { mutableStateOf(false) }
    var aboutExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(settings.gatewayPort) { portText = settings.gatewayPort.toString() }
    LaunchedEffect(settings.localKey) { keyText = settings.localKey }

    val notificationGranted = remember(resumeTick) {
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val overlayGranted = remember(resumeTick) { Settings.canDrawOverlays(context) }
    val batteryIgnoring = remember(resumeTick) {
        val power = context.getSystemService(PowerManager::class.java)
        power?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        resumeTick++
        if (!granted) repo.postNotice("通知权限未授予，前台服务仍可运行，但状态栏不会显示常驻通知。")
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        resumeTick++
        if (Settings.canDrawOverlays(context) && repo.gatewayRunning.value && settings.floatingWindowEnabled) {
            GatewayService.refreshOverlay(context)
        }
    }

    PageList(
        entryKey = entryKey,
        title = "设置",
        padding = padding,
        bottomPadding = bottomPadding,
        onScrollState = onScrollState,
        navScrollConnection = navScrollConnection,
    ) {
        item {
            SectionTitle("网关")
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    GlasmioGroupedList(framed = false) {
                        GlasmioListRow(
                            title = "网关端口",
                            subtitle = "监听 127.0.0.1，修改后需重启网关",
                            systemName = "network",
                            showTopSeparator = false,
                        )
                        GlasmioTextField(
                            value = portText,
                            onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                            placeholder = "1024 - 65535",
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        GlasmioListRow(
                            title = "启用本地密钥",
                            subtitle = "长度固定 7 位；关闭时客户端无需 Authorization",
                            systemName = "key",
                            trailing = {
                                GlasmioSwitch(
                                    checked = settings.keyEnabled,
                                    onCheckedChange = { enabled ->
                                        if (enabled && keyText.length != 7) {
                                            keyError = "密钥必须为 7 位"
                                        } else {
                                            keyError = ""
                                            onUpdate {
                                                if (enabled) it.copy(keyEnabled = true, localKey = keyText)
                                                else it.copy(keyEnabled = false)
                                            }
                                        }
                                    },
                                )
                            },
                        )
                        GlasmioTextField(
                            value = keyText,
                            onValueChange = {
                                keyText = it.filter { c -> c.isLetterOrDigit() }.take(7)
                                keyError = ""
                            },
                            placeholder = "7 位本地密钥",
                            trailing = { CopyButton(onClick = { copyToClipboard(context, "本地密钥", keyText, sensitive = true) }) },
                        )
                    }
                    if (keyError.isNotBlank()) {
                        Text(keyError, style = IosTypography.footnote, color = GlasmioTheme.colors.destructive, modifier = Modifier.padding(horizontal = 20.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlasmioButton(
                            onClick = {
                                val port = portText.toIntOrNull()
                                if (port == null || port !in 1024..65535) {
                                    repo.postNotice("端口必须是 1024 - 65535 之间的整数")
                                } else {
                                    onUpdate { it.copy(gatewayPort = port) }
                                    repo.postNotice("端口已保存为 $port，重启网关后生效")
                                }
                            },
                            modifier = Modifier.weight(1f),
                            emphasis = GlassEmphasis.Prominent,
                        ) {
                            SfIcon("checkmark", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("保存端口")
                        }
                        GlasmioButton(
                            onClick = { repo.randomizeKey() },
                            modifier = Modifier.weight(1f),
                        ) {
                            SfIcon("arrow.clockwise", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("随机密钥")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 0.dp, bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlasmioButton(
                            onClick = {
                                if (keyText.length != 7) {
                                    keyError = "密钥必须为 7 位"
                                } else {
                                    keyError = ""
                                    onUpdate { it.copy(localKey = keyText) }
                                    repo.postNotice("本地密钥已保存")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            SfIcon("key", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("保存密钥")
                        }
                        GlasmioButton(
                            onClick = {
                                keyText = repo.randomKey()
                                keyError = ""
                                onUpdate { it.copy(localKey = keyText, keyEnabled = true) }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            SfIcon("die.face.5", contentDescription = null, size = 16.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("生成并启用")
                        }
                    }
                }
            }
        }

        item(key = "settings:routingExpanded") {
            CollapsibleSectionHeader(
                title = "模型分流与缓存粘性",
                summary = buildString {
                    append(if (settings.routingStrategy == "least_used") "最少使用" else "轮询")
                    append(if (settings.stickyEnabled) " · 粘性开" else " · 粘性关")
                    append(if (settings.responseCacheEnabled) " · 缓存开" else " · 缓存关")
                },
                expanded = routingExpanded,
                onToggle = { routingExpanded = !routingExpanded },
            )
            AnimatedSection(expanded = routingExpanded) {
                Spacer(Modifier.height(10.dp))
                GlasmioCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        GlasmioGroupedList(framed = false) {
                            GlasmioListRow(
                                title = "路由策略",
                                subtitle = "同一渠道多账号时的选择方式",
                                systemName = "arrow.triangle.branch",
                                showTopSeparator = false,
                            )
                        }
                        GlasmioSegmentedControl(
                            items = listOf("round_robin" to "轮询", "least_used" to "最少使用"),
                            selected = settings.routingStrategy,
                            onSelected = { value -> onUpdate { it.copy(routingStrategy = value) } },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        GlasmioGroupedList(framed = false) {
                            GlasmioListRow(
                                title = "缓存粘性",
                                subtitle = "同一会话固定到同一账号，并发送 prompt_cache_key",
                                systemName = "pin",
                                trailing = { GlasmioSwitch(checked = settings.stickyEnabled, onCheckedChange = { v -> onUpdate { it.copy(stickyEnabled = v) } }) },
                            )
                            GlasmioListRow(
                                title = "粘性有效期",
                                subtitle = "默认 30 分钟；同一会话固定到同一账号的时长",
                                systemName = "clock",
                                trailing = {
                                    val options = remember(settings.stickyTtlMinutes) {
                                        (listOf(5, 10, 30, 60, 120, 240, 480, 1440) + settings.stickyTtlMinutes).distinct().sorted()
                                    }
                                    GlasmioPopUpButton(
                                        selected = settings.stickyTtlMinutes,
                                        items = options,
                                        onSelected = { v -> onUpdate { it.copy(stickyTtlMinutes = v.coerceIn(1, 1440)) } },
                                        label = { v -> minutesLabel(v) },
                                    )
                                },
                            )
                            GlasmioListRow(
                                title = "本地响应缓存",
                                subtitle = "对完全相同的非流式请求复用上游结果",
                                systemName = "archivebox",
                                trailing = { GlasmioSwitch(checked = settings.responseCacheEnabled, onCheckedChange = { v -> onUpdate { it.copy(responseCacheEnabled = v) } }) },
                            )
                            GlasmioListRow(
                                title = "缓存有效期",
                                subtitle = "默认 300 秒（5 分钟）",
                                systemName = "timer",
                                trailing = {
                                    val options = remember(settings.responseCacheTtlSeconds) {
                                        (listOf(5, 30, 60, 300, 900, 1800, 3600, 21600, 86400) + settings.responseCacheTtlSeconds).distinct().sorted()
                                    }
                                    GlasmioPopUpButton(
                                        selected = settings.responseCacheTtlSeconds,
                                        items = options,
                                        onSelected = { v -> onUpdate { it.copy(responseCacheTtlSeconds = v.coerceIn(5, 86400)) } },
                                        label = { v -> secondsLabel(v) },
                                    )
                                },
                            )
                            GlasmioListRow(
                                title = "缓存条目上限",
                                subtitle = "默认 64 条",
                                systemName = "list.number",
                                trailing = {
                                    val options = remember(settings.responseCacheMaxEntries) {
                                        (listOf(8, 16, 32, 64, 128, 256, 512) + settings.responseCacheMaxEntries).distinct().sorted()
                                    }
                                    GlasmioPopUpButton(
                                        selected = settings.responseCacheMaxEntries,
                                        items = options,
                                        onSelected = { v -> onUpdate { it.copy(responseCacheMaxEntries = v.coerceIn(1, 512)) } },
                                        label = { v -> "$v 条" },
                                    )
                                },
                            )
                            GlasmioListRow(
                                title = "请求超时",
                                subtitle = "默认 120 秒",
                                systemName = "hourglass",
                                trailing = {
                                    val options = remember(settings.requestTimeoutSeconds) {
                                        (listOf(10, 30, 60, 120, 180, 300, 600) + settings.requestTimeoutSeconds).distinct().sorted()
                                    }
                                    GlasmioPopUpButton(
                                        selected = settings.requestTimeoutSeconds,
                                        items = options,
                                        onSelected = { v -> onUpdate { it.copy(requestTimeoutSeconds = v.coerceIn(10, 600)) } },
                                        label = { v -> "$v 秒" },
                                    )
                                },
                            )
                            GlasmioListRow(
                                title = "最大重试次数",
                                subtitle = "按账号池轮换；最多尝试次数（含首次），默认 3 次，已输出流式内容后不重试",
                                systemName = "arrow.clockwise",
                                trailing = {
                                    val options = remember(settings.maxRetries) {
                                        (listOf(1, 2, 3, 4, 5, 6) + settings.maxRetries).distinct().sorted()
                                    }
                                    GlasmioPopUpButton(
                                        selected = settings.maxRetries,
                                        items = options,
                                        onSelected = { v -> onUpdate { it.copy(maxRetries = v.coerceIn(0, 6)) } },
                                        label = { v -> "$v 次" },
                                    )
                                },
                            )
                            GlasmioListRow(
                                title = "上游失败时使用内置模型清单",
                                subtitle = "目录拉取失败时保留 fallback 模型，便于先跑通",
                                systemName = "list.bullet",
                                trailing = { GlasmioSwitch(checked = settings.fallbackModelsEnabled, onCheckedChange = { v -> onUpdate { it.copy(fallbackModelsEnabled = v) } }) },
                            )
                        }
                    }
                }
            }
        }

        item(key = "settings:logsExpanded") {
            CollapsibleSectionHeader(
                title = "日志",
                summary = if (settings.loggingEnabled) "调用日志开 · 保留 ${settings.logRetentionDays} 天" else "调用日志关",
                expanded = logsExpanded,
                onToggle = { logsExpanded = !logsExpanded },
            )
            AnimatedSection(expanded = logsExpanded) {
                Spacer(Modifier.height(10.dp))
                GlasmioCard(Modifier.fillMaxWidth()) {
                    GlasmioGroupedList(framed = false) {
                        GlasmioListRow(
                            title = "记录调用日志",
                            subtitle = "默认开启并持久化到应用私有目录",
                            systemName = "doc.text",
                            showTopSeparator = false,
                            trailing = { GlasmioSwitch(checked = settings.loggingEnabled, onCheckedChange = { v -> onUpdate { it.copy(loggingEnabled = v) } }) },
                        )
                        GlasmioListRow(
                            title = "最长保留天数",
                            subtitle = "默认 7 天；当前 ${settings.logRetentionDays} 天",
                            systemName = "clock",
                            trailing = {
                                val options = remember(settings.logRetentionDays) {
                                    (listOf(1, 3, 7, 14, 30, 90) + settings.logRetentionDays).distinct().sorted()
                                }
                                GlasmioPopUpButton(
                                    selected = settings.logRetentionDays,
                                    items = options,
                                    onSelected = { v ->
                                        val days = v.coerceIn(1, 90)
                                        onUpdate { it.copy(logRetentionDays = days) }
                                        repo.pruneLogs()
                                    },
                                    label = { v -> "$v 天" },
                                )
                            },
                        )
                    }
                }
            }
        }

        item {
            CollapsibleSectionHeader(
                title = "Android 保活与悬浮窗",
                summary = buildString {
                    append(if (settings.floatingWindowEnabled) "悬浮窗开" else "悬浮窗关")
                    if (settings.autoCheckinEnabled) append(" · 自动签到开")
                },
                expanded = keepAliveExpanded,
                onToggle = { keepAliveExpanded = !keepAliveExpanded },
            )
            AnimatedSection(expanded = keepAliveExpanded) {
                Spacer(Modifier.height(10.dp))
                GlasmioCard(Modifier.fillMaxWidth()) {
                GlasmioGroupedList(framed = false) {
                    GlasmioListRow(
                        title = "通知权限",
                        subtitle = if (notificationGranted) "已授权" else "点击请求 POST_NOTIFICATIONS",
                        systemName = "bell.badge",
                        showTopSeparator = false,
                        onClick = {
                            if (Build.VERSION.SDK_INT >= 33) notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                    )
                    GlasmioListRow(
                        title = "电池无限制",
                        subtitle = if (batteryIgnoring) "已忽略电池优化" else "未设置，系统可能在后台杀进程",
                        systemName = "battery.100",
                        onClick = {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                            runCatching { settingsLauncher.launch(intent) }.onFailure {
                                settingsLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        },
                    )
                    GlasmioListRow(
                        title = "悬浮窗权限",
                        subtitle = if (overlayGranted) "已授权" else "未授权，无法显示悬浮窗",
                        systemName = "macwindow",
                        onClick = {
                            settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                        },
                    )
                    GlasmioListRow(
                        title = "显示悬浮窗",
                        subtitle = "显示 127.0.0.1:端口 与运行状态，可拖动",
                        systemName = "pip",
                        trailing = {
                            GlasmioSwitch(
                                checked = settings.floatingWindowEnabled,
                                onCheckedChange = { v ->
                                    if (v && !Settings.canDrawOverlays(context)) {
                                        repo.postNotice("请先授予悬浮窗权限")
                                        settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                                    } else {
                                        onUpdate { it.copy(floatingWindowEnabled = v) }
                                    }
                                },
                            )
                        },
                    )
                    GlasmioListRow(
                        title = "自动签到",
                        subtitle = "前台服务运行时，每天 10:05 后自动执行已开启自动签到的账号",
                        systemName = "calendar",
                        trailing = { GlasmioSwitch(checked = settings.autoCheckinEnabled, onCheckedChange = { v -> onUpdate { it.copy(autoCheckinEnabled = v) } }) },
                    )
                }
                }
            }
        }

        item {
            CollapsibleSectionHeader(
                title = "主题与外观",
                summary = themeModeLabel(settings.themeMode),
                expanded = themeExpanded,
                onToggle = { themeExpanded = !themeExpanded },
            )
            AnimatedSection(expanded = themeExpanded) {
                Spacer(Modifier.height(10.dp))
                GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    GlasmioSegmentedControl(
                        items = listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色"),
                        selected = settings.themeMode,
                        onSelected = { v -> onUpdate { it.copy(themeMode = v) } },
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    )
                    GlasmioGroupedList(framed = false) {
                        GlasmioListRow(
                            title = "降低透明度",
                            subtitle = "关闭玻璃采样与折射，提升低端设备性能",
                            systemName = "eye.slash",
                            trailing = { GlasmioSwitch(checked = settings.reduceTransparency, onCheckedChange = { v -> onUpdate { it.copy(reduceTransparency = v) } }) },
                        )
                        GlasmioListRow(
                            title = "玻璃扩散",
                            subtitle = "当前 ${(diffusion * 100).toInt()}%",
                            systemName = "drop",
                            adjustment = {
                                GlasmioSlider(
                                    value = diffusion,
                                    onValueChange = { diffusion = it },
                                    onValueChangeFinished = { onUpdate { it.copy(glassDiffusion = diffusion) } },
                                    valueRange = 0f..1f,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                )
                            },
                        )
                    }
                }
                }
            }
        }

        item {
            CollapsibleSectionHeader(
                title = "数据与关于",
                summary = "版本 ${BuildConfig.VERSION_NAME} · GPL-3.0",
                expanded = aboutExpanded,
                onToggle = { aboutExpanded = !aboutExpanded },
            )
            AnimatedSection(expanded = aboutExpanded) {
                Spacer(Modifier.height(10.dp))
                GlasmioCard(Modifier.fillMaxWidth()) {
                GlasmioGroupedList(framed = false) {
                    GlasmioListRow(title = "版本", detail = BuildConfig.VERSION_NAME, systemName = "info.circle", showTopSeparator = false)
                    GlasmioListRow(title = "包名", detail = context.packageName, systemName = "shippingbox")
                    GlasmioListRow(title = "开源协议", detail = "GPL-3.0", systemName = "doc.text")
                    GlasmioListRow(title = "UI 组件库", detail = "Glasmio 0.1.7", systemName = "square.stack.3d.up", onClick = { uriHandler.openUri("https://github.com/NEORUAA/Glasmio") })
                    GlasmioListRow(title = "开源地址", detail = "yingtao2api_android", systemName = "link", onClick = { uriHandler.openUri("https://github.com/yintaozhou1/yingtao2api_android") })
                    GlasmioListRow(title = "清空日志", detail = "保留设置与账号", systemName = "trash", onClick = onClearLogs)
                    GlasmioListRow(title = "清除全部本地数据", detail = "账号、模型、日志与设置", systemName = "trash.fill", onClick = { clearConfirm = true })
                }
                }
            }
        }
    }

    if (clearConfirm) {
        GlasmioAlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = "清除全部本地数据？",
            message = "将删除所有登录态、模型缓存、日志与设置，并销毁本机加密密钥。此操作不可撤销。",
            buttons = listOf(
                GlasmioAlertButtonSpec("取消", { clearConfirm = false }, GlasmioAlertButtonRole.Cancel),
                GlasmioAlertButtonSpec(
                    "清除",
                    {
                        clearConfirm = false
                        scope.launch {
                            try {
                                GatewayService.stopAndAwait(context)
                                repo.wipeLocalData()
                                repo.postNotice("本地数据已清除")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                repo.postNotice("清除本地数据失败：${e.message.orEmpty()}")
                            }
                        }
                    },
                    GlasmioAlertButtonRole.Destructive,
                ),
            ),
        )
    }
}

private fun themeModeLabel(mode: String): String = when (mode) {
    "light" -> "浅色"
    "dark" -> "深色"
    else -> "跟随系统"
}

private fun minutesLabel(minutes: Int): String = when {
    minutes >= 1440 && minutes % 1440 == 0 -> "${minutes / 1440} 天"
    minutes >= 60 && minutes % 60 == 0 -> "${minutes / 60} 小时"
    else -> "$minutes 分钟"
}

private fun secondsLabel(seconds: Int): String = when {
    seconds >= 86400 && seconds % 86400 == 0 -> "${seconds / 86400} 天"
    seconds >= 3600 && seconds % 3600 == 0 -> "${seconds / 3600} 小时"
    seconds >= 60 && seconds % 60 == 0 -> "${seconds / 60} 分钟"
    else -> "$seconds 秒"
}
