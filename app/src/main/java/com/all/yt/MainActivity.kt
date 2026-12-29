package com.all.yt

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.all.yt.data.Account
import com.all.yt.data.AppRepository
import com.all.yt.data.Channel
import com.all.yt.data.isCheckedInToday
import com.all.yt.net.ChannelApi
import com.all.yt.net.ModelProbe
import com.all.yt.net.RaccoonApi
import com.all.yt.service.GatewayService
import com.all.yt.ui.*
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.glass.render.backdrops.rememberLayerBackdrop
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.scaffold.*
import io.github.neoruaa.glasmio.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private data class TabSpec(
    val key: String,
    val label: String,
    val symbol: SfSymbol,
)

private val tabs = listOf(
    TabSpec("home", "主页", SfSymbol.House),
    TabSpec("gateway", "网关", SfSymbol.RadioWaves),
    TabSpec("models", "模型", SfSymbol.Layers),
    TabSpec("logs", "日志", SfSymbol.Clock),
    TabSpec("settings", "设置", SfSymbol.Gearshape),
)

private val navigationItems = tabs.map { GlasmioTabItem(it.key, it.label, it.symbol) }

/**
 * 页签切换过渡：淡入淡出，时长 220ms 并用 FastOutSlowInEasing 缓动。
 * 比默认 150ms 的线性淡入淡出更柔和，消除硬切感；不加缩放，避免重内容页在过渡帧多一层重绘。
 */
private const val TAB_TRANSITION_MILLIS = 220

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CherryTheme {
                GlasmioBackdropHost(
                    sampledColor = GlasmioTheme.colors.groupedBackground,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CherryRoot()
                }
            }
        }
    }
}

@Composable
private fun CherryRoot() {
    val repo = AppRepository.instance
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selected by rememberSaveable { mutableStateOf("home") }
    val initialPage = remember { tabs.indexOfFirst { it.key == selected }.coerceAtLeast(0) }
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(
        initialPage = initialPage,
        pageCount = { tabs.size },
    )
    val rootView = androidx.compose.ui.platform.LocalView.current
    val tabRects = remember { mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>() }
    var lensController by remember { mutableStateOf<BottomLensController?>(null) }
    var lensDragging by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        repeat(20) {
            kotlinx.coroutines.delay(100)
            if (lensController == null) {
                lensController = findBottomLensController(rootView)
            } else return@LaunchedEffect
        }
    }
    val scrollByTab = remember { mutableStateMapOf<String, LazyListState>() }
    val activeScroll = scrollByTab[selected]
    val navScroll = rememberGlasmioNavigationScrollState(scrollState = activeScroll, enabled = activeScroll != null)
    val backdrop = rememberLayerBackdrop()
    // 顶栏标题注册需要 from/to 两个端点 key：始终发布 Pager 当前露出页与稳定页，
    // 使并排露出时两页各自的 GlasmioPageTitle 都能取到各自的标题 spec（各自随本页平移，不重叠）。
    val pagerHeaderFrame = remember {
        androidx.compose.runtime.mutableStateOf(
            io.github.neoruaa.glasmio.scaffold.GlasmioNavigationFrame(0L, selected, selected)
        )
    }
    LaunchedEffect(pagerState) {
        androidx.compose.runtime.snapshotFlow {
            val pos = pagerState.currentPage + pagerState.currentPageOffsetFraction
            val a = kotlin.math.floor(pos).toInt().coerceIn(0, tabs.lastIndex)
            val b = kotlin.math.ceil(pos).toInt().coerceIn(0, tabs.lastIndex)
            Triple(a, b, !pagerState.isScrollInProgress to pagerState.settledPage)
        }.collect { (a, b, stopPair) ->
            val (isStopped, settledIdx) = stopPair
            val prev = pagerHeaderFrame.value
            // 只要相邻页露出任意像素就注册其标题 spec，并排平移时两页各自标题都能随本页显示，不串位。
            if (prev.fromEntryKey != tabs[a].key || prev.toEntryKey != tabs[b].key || prev.phase != io.github.neoruaa.glasmio.scaffold.GlasmioNavigationPhase.Idle) {
                pagerHeaderFrame.value = io.github.neoruaa.glasmio.scaffold.GlasmioNavigationFrame(
                    transitionId = prev.transitionId + 1,
                    fromEntryKey = tabs[a].key,
                    toEntryKey = tabs[b].key,
                    operation = GlasmioNavigationOperation.Tab,
                    phase = io.github.neoruaa.glasmio.scaffold.GlasmioNavigationPhase.Idle,
                )
            }
            val settledKey = tabs[settledIdx.coerceIn(0, tabs.lastIndex)].key
            // 页面吸附停稳后再提交底部导航栏选中态与文字颜色，避免「手指未松、字先变色」。
            if (isStopped && selected != settledKey) {
                selected = settledKey
            }
        }
    }
    val motion = remember {
        object : io.github.neoruaa.glasmio.scaffold.GlasmioHeaderMotion {
            override val frame: androidx.compose.runtime.State<io.github.neoruaa.glasmio.scaffold.GlasmioNavigationFrame>
                get() = pagerHeaderFrame
        }
    }
    // 底栏原生选中透镜与 Pager 连续位置同步：
    // - 手指拖动 / 吸附动画过程中（offset != 0）：抬起透镜并按 Pager 小数位置实时滑向目标槽位（不改 selected，文字颜色不提前变）；
    // - 吸附停稳后：透镜正好落在目标槽位中心，同步 selected 并 release() 回落成默认扁胶囊。
    LaunchedEffect(pagerState, lensController) {
        val ctrl = lensController
        // 固定槽位锚点中心：index -> 该页签透镜的精确静止中心（仅在非跟手静止时校准，跟手时绝不重写）
        val anchorCenters = mutableMapOf<Int, Float>()
        var lastStepPx: Float? = null
        androidx.compose.runtime.snapshotFlow {
            Triple(
                pagerState.currentPage,
                pagerState.currentPageOffsetFraction,
                pagerState.isScrollInProgress,
            )
        }.collect { (curPage, fraction, inProgress) ->
            if (ctrl == null) {
                if (!inProgress) {
                    val settledKey = tabs[pagerState.settledPage.coerceIn(0, tabs.lastIndex)].key
                    if (selected != settledKey) selected = settledKey
                }
                return@collect
            }
            val settledIdx0 = pagerState.settledPage.coerceIn(0, tabs.lastIndex)
            // 非跟手时透镜处在静止选中位置，记录该整数页索引的精确中心作为固定基准。
            if (!lensDragging) {
                anchorCenters[settledIdx0] = runCatching { ctrl.getCenterPx() }.getOrDefault(0f)
            }
            val b0 = tabRects[tabs[0].key]
            val bLast = tabRects[tabs[tabs.lastIndex].key]
            if (b0 != null && bLast != null && bLast.left > b0.left) {
                lastStepPx = (bLast.left - b0.left) / (tabs.size - 1)
            }
            val widthPx = runCatching { ctrl.getWidthPx() }.getOrDefault(70f).coerceAtLeast(1f)
            val stepPx = lastStepPx ?: (widthPx + 12f)

            // Pager 连续位置是绝对索引坐标（0..4），不是增量。
            // 映射到距离该位置最近的已校准锚点，lensTargetCenter 为绝对屏幕坐标（幂等：同输入永远算同值，不叠加）。
            val clampedPos = (curPage + fraction).coerceIn(0f, tabs.lastIndex.toFloat())
            val anchorIdx = anchorCenters.keys.minByOrNull { kotlin.math.abs(clampedPos - it) } ?: settledIdx0
            val baseCenter = anchorCenters[anchorIdx] ?: runCatching { ctrl.getCenterPx() }.getOrDefault(0f)
            val lensTargetCenter = baseCenter + (clampedPos - anchorIdx) * stepPx

            val isAtRest = !inProgress && kotlin.math.abs(clampedPos - kotlin.math.round(clampedPos)) < 0.002f
            if (!isAtRest) {
                if (!lensDragging) {
                    runCatching { ctrl.press() }
                    lensDragging = true
                }
                runCatching { ctrl.moveTo(lensTargetCenter, widthPx, true) }
            } else {
                if (lensDragging) {
                    lensDragging = false
                    runCatching { ctrl.release() }
                }
                val settledKey = tabs[settledIdx0].key
                if (selected != settledKey) selected = settledKey
            }
        }
    }
    val bottomSafeInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom))
    // 底栏玻璃与系统手势条之间固定留出 10dp 物理间距：库里的 glasmioNavigationBarBottomMargin
    // 只保证不压住系统栏（系统 inset ≥ 20dp 时返回 0），玻璃会紧贴手势条，视觉上偏下。
    // 这里按物理 dp 折算成页面 dp，保证页面留白与底栏位置同步抬高。
    val bottomMargin = maxOf(
        glasmioNavigationBarBottomMargin(bottomSafeInsets),
        10.dp / GLOBAL_SCALE,
    )
    // 底部导航栏单独用 0.96 的密度（页面 0.88）：高度按实际像素换算，
    // 页面底部留白跟着增加，两侧 gutter 保持原物理宽度，避免错位/穿模。
    val pageDensity = LocalDensity.current
    val barDensity = remember(pageDensity) {
        Density(pageDensity.density * (NAV_BAR_SCALE / GLOBAL_SCALE), pageDensity.fontScale)
    }
    val navHeightPageDp = NavigationBarSurfaceHeight * (NAV_BAR_SCALE / GLOBAL_SCALE)
    val bottomPadding = bottomSafeInsets.asPaddingValues().calculateBottomPadding() + navHeightPageDp + bottomMargin
    val barBottomMargin = bottomMargin * (GLOBAL_SCALE / NAV_BAR_SCALE)
    val barSidePadding = 20.dp * (GLOBAL_SCALE / NAV_BAR_SCALE)

    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    var pendingClaim by remember { mutableStateOf<Triple<Account, String, Double>?>(null) }
    var raccoonQueue by remember { mutableStateOf<List<String>>(emptyList()) }
    var raccoonClaimingId by remember { mutableStateOf<String?>(null) }
    var raccoonBatchBusy by remember { mutableStateOf(false) }

    fun updateRaccoonSummary(noticeWhenDone: Boolean = false) {
        val summary = repo.summarizeChannelCheckin(Channel.RACCOON.id)
        repo.setChannelActionStatus(Channel.RACCOON.id, summary)
        if (noticeWhenDone) repo.postNotice(summary)
    }

    fun finishRaccoonItem(accountId: String) {
        raccoonQueue = raccoonQueue.filterNot { it == accountId }
        raccoonClaimingId = null
        repo.setBusy("checkin:$accountId", null)
        if (raccoonQueue.isEmpty()) {
            val wasBatch = raccoonBatchBusy
            if (wasBatch) {
                raccoonBatchBusy = false
                repo.setBusy("checkin-channel:${Channel.RACCOON.id}", null)
            }
            updateRaccoonSummary(noticeWhenDone = wasBatch)
        }
    }

    val captchaLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = pendingClaim
        pendingClaim = null
        if (pending != null) {
            val (account, token, points) = pending
            val captcha = if (result.resultCode == android.app.Activity.RESULT_OK) {
                result.data?.getStringExtra(RaccoonClaimActivity.EXTRA_CAPTCHA).orEmpty()
            } else ""
            if (captcha.isBlank()) {
                scope.launch {
                    repo.addOperationLog(
                        "/operations/accounts/checkin",
                        "已取消 Raccoon 滑块验证：${account.displayLabel}",
                        channel = account.channel,
                        accountId = account.id,
                    )
                    finishRaccoonItem(account.id)
                }
            } else {
                scope.launch {
                    repo.setBusy("checkin:${account.id}", "领取中…")
                    try {
                        val claim = RaccoonApi.claimDaily(account, token, captcha, points)
                        val detail = repo.completeRaccoonDailyClaim(account.id, claim)
                        repo.postNotice(detail)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        repo.postNotice("领取失败：${e.message}")
                        repo.addOperationLog(
                            "/operations/accounts/checkin",
                            "领取每日积分失败：${account.displayLabel}",
                            ok = false,
                            channel = account.channel,
                            accountId = account.id,
                            error = e.message.orEmpty(),
                        )
                    } finally {
                        finishRaccoonItem(account.id)
                    }
                }
            }
        } else if (result.resultCode == android.app.Activity.RESULT_OK) {
            repo.postNotice("领取页面已重建，请重新发起 Raccoon 领取")
        }
    }

    fun startRaccoonClaim(accountId: String) {
        if (raccoonClaimingId != null || pendingClaim != null) return
        val account = repo.accountById(accountId)
        if (account == null) {
            finishRaccoonItem(accountId)
            return
        }
        raccoonClaimingId = accountId
        repo.setBusy("checkin:$accountId", "准备领取…")
        scope.launch {
            try {
                val fresh = repo.ensureFreshToken(account) ?: error("登录态已失效，请重新登录")
                val prepared = RaccoonApi.prepareDailyClaim(fresh)
                pendingClaim = Triple(fresh, prepared.claimToken, prepared.points)
                captchaLauncher.launch(Intent(context, RaccoonClaimActivity::class.java))
            } catch (e: CancellationException) {
                // 协程被取消（页面销毁）时必须清掉 busy 标记，
                // 否则这个账号会永久显示「准备领取…」并且再也发起不了领取。
                finishRaccoonItem(accountId)
                throw e
            } catch (e: Throwable) {
                repo.postNotice("准备领取失败：${e.message}")
                repo.addOperationLog(
                    "/operations/accounts/checkin",
                    "准备领取失败：${account.displayLabel}",
                    ok = false,
                    channel = account.channel,
                    accountId = accountId,
                    error = e.message.orEmpty(),
                )
                finishRaccoonItem(accountId)
            }
        }
    }

    // Raccoon 渠道批量签到：逐个账号弹出滑块验证，一次只占用一个验证槽。
    LaunchedEffect(raccoonQueue, raccoonClaimingId, pendingClaim) {
        if (raccoonQueue.isEmpty() || raccoonClaimingId != null || pendingClaim != null) return@LaunchedEffect
        val id = raccoonQueue.first()
        if (repo.accountById(id) == null) {
            finishRaccoonItem(id)
            return@LaunchedEffect
        }
        startRaccoonClaim(id)
    }

    // 页面销毁时清理领取会话：等待滑块验证期间 Activity 被重建，
    // 旧的 pendingClaim 与 busy 标记会留在仓库里，账号再也发不起领取。
    DisposableEffect(Unit) {
        onDispose {
            pendingClaim = null
            raccoonClaimingId?.let { repo.setBusy("checkin:$it", null) }
            raccoonClaimingId = null
            raccoonQueue = emptyList()
            raccoonBatchBusy = false
            repo.setBusy("checkin-channel:${Channel.RACCOON.id}", null)
        }
    }

    fun startGateway() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        GatewayService.start(context)
    }

    fun importToken(channel: Channel, raw: String) {
        // 网关页粘贴 Token：先本地解析并立即保存，再后台补全资料/额度与模型目录，
        // 不用等上游资料接口与模型接口返回才提示成功。
        scope.launch {
            repo.setBusy("import:${channel.id}", "导入中…")
            try {
                val account = withContext(Dispatchers.IO) { ChannelApi.accountFromTokenLocal(channel, raw) }
                val saved = repo.addOrUpdateAccount(account)
                repo.addOperationLog(
                    "/operations/accounts/import",
                    "Token 导入成功：${channel.displayName} · ${account.displayLabel}",
                    channel = channel.id,
                    accountId = saved.id,
                )
                repo.enrichAccountAndSyncModels(saved.id, channel.id, source = "Token 导入")
                repo.postNotice("${channel.displayName} 导入成功，模型正在后台同步")
            } catch (e: Throwable) {
                repo.addOperationLog(
                    "/operations/accounts/import",
                    "Token 导入失败：${channel.displayName}",
                    ok = false,
                    channel = channel.id,
                    error = e.message.orEmpty(),
                )
                repo.postNotice("导入失败：${e.message}")
            } finally {
                repo.setBusy("import:${channel.id}", null)
            }
        }
    }

    fun refreshAccount(id: String) {
        scope.launch {
            repo.setBusy("refresh:$id", "刷新中…")
            try {
                repo.refreshAccountInfo(id).onFailure { repo.postNotice("刷新失败：${it.message}") }
            } finally {
                repo.setBusy("refresh:$id", null)
            }
        }
    }

    fun refreshChannel(channelId: String) {
        if (repo.busy.value.containsKey("refresh-channel:$channelId")) return
        scope.launch {
            repo.setBusy("refresh-channel:$channelId", "刷新账号中…")
            try {
                val (ok, total) = repo.refreshChannelAccounts(channelId)
                repo.setChannelActionStatus(
                    channelId,
                    when {
                        total == 0 -> "未登录账号"
                        ok == total -> "刷新账号信息：成功 $ok/$total"
                        else -> "刷新账号信息：成功 $ok/$total，失败 ${total - ok}"
                    },
                )
                if (ok < total) {
                    val name = Channel.fromId(channelId)?.displayName ?: channelId
                    repo.postNotice("$name 刷新账号信息：成功 $ok/$total，失败 ${total - ok}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                repo.postNotice("刷新账号失败：${e.message}")
            } finally {
                repo.setBusy("refresh-channel:$channelId", null)
            }
        }
    }

    fun checkin(id: String) {
        scope.launch {
            repo.checkin(id)
                .onSuccess {
                    val channel = repo.accountById(id)?.channel
                    if (channel != null) repo.setChannelActionStatus(channel, repo.summarizeChannelCheckin(channel))
                    repo.postNotice(it.message)
                }
                .onFailure { repo.postNotice("签到失败：${it.message}") }
        }
    }

    fun checkinRaccoonChannel() {
        if (repo.busy.value.containsKey("checkin-channel:raccoon") || raccoonQueue.isNotEmpty() || raccoonBatchBusy) return
        scope.launch {
            repo.setBusy("checkin-channel:raccoon", "查询签到状态…")
            var keepBusy = false
            try {
                val accounts = repo.accountsForChannel(Channel.RACCOON.id).filter { !it.disabled }
                if (accounts.isEmpty()) {
                    repo.setChannelActionStatus(Channel.RACCOON.id, "未登录账号")
                    return@launch
                }
                val pending = ArrayList<String>()
                var queryFailed = 0
                for (account in accounts) {
                    // 本地已记录今天领过：直接跳过，不再查上游。
                    if (account.isCheckedInToday()) continue
                    val status = repo.refreshCheckinStatus(account.id).getOrNull()
                    when {
                        status == null -> queryFailed++
                        !status.todayCheckedIn && status.claimable -> pending.add(account.id)
                    }
                }
                val summary = repo.summarizeChannelCheckin(Channel.RACCOON.id)
                repo.setChannelActionStatus(Channel.RACCOON.id, summary)
                repo.addOperationLog(
                    "/operations/accounts/checkin-channel",
                    "批量签到 Raccoon 商汤：待滑块领取 ${pending.size} 个" +
                        if (queryFailed > 0) "，状态查询失败 $queryFailed 个" else "",
                    ok = queryFailed == 0,
                    channel = Channel.RACCOON.id,
                    error = if (queryFailed > 0) "$queryFailed 个账号状态查询失败" else "",
                )
                if (pending.isEmpty()) {
                    repo.postNotice(if (queryFailed > 0) "$summary\n状态查询失败 $queryFailed 个" else summary)
                } else {
                    raccoonBatchBusy = true
                    keepBusy = true
                    repo.setBusy("checkin-channel:raccoon", "等待滑块验证（${pending.size}）")
                    raccoonQueue = pending
                }
            } catch (e: CancellationException) {
                repo.setBusy("checkin-channel:raccoon", null)
                throw e
            } catch (e: Throwable) {
                repo.postNotice("查询 Raccoon 签到状态失败：${e.message}")
            } finally {
                if (!keepBusy) repo.setBusy("checkin-channel:raccoon", null)
            }
        }
    }

    fun checkinChannel(channelId: String) {
        if (channelId == Channel.RACCOON.id) {
            checkinRaccoonChannel()
            return
        }
        if (repo.busy.value.containsKey("checkin-channel:$channelId")) return
        scope.launch {
            repo.setBusy("checkin-channel:$channelId", "签到中…")
            try {
                val summary = repo.checkinChannel(channelId)
                repo.setChannelActionStatus(channelId, summary)
                repo.postNotice(summary)
            } catch (e: Throwable) {
                repo.postNotice("签到失败：${e.message}")
            } finally {
                repo.setBusy("checkin-channel:$channelId", null)
            }
        }
    }

    fun raccoonClaim(account: Account) {
        if (raccoonBatchBusy) {
            repo.postNotice("正在批量签到中，请等待队列完成")
            return
        }
        if (raccoonClaimingId != null || pendingClaim != null) {
            repo.postNotice("已有 Raccoon 领取正在进行")
            return
        }
        startRaccoonClaim(account.id)
    }

    fun raccoonDesktopGrant(account: Account) {
        if (repo.busy.value.containsKey("checkin:${account.id}")) return
        scope.launch {
            repo.setBusy("checkin:${account.id}", "领取中…")
            try {
                val result = RaccoonApi.grantDesktopLogin(account)
                repo.postNotice(result.message)
                if (result.ok) {
                    if (result.credit > 0 && !result.alreadyCheckedIn) {
                        repo.updateAccount(account.id) { it.copy(totalCredits = it.totalCredits + result.credit) }
                    }
                    if (!result.alreadyCheckedIn) repo.refreshQuota(account.id)
                    repo.addOperationLog(
                        "/operations/accounts/desktop-grant",
                        if (result.alreadyCheckedIn) {
                            "一次性桌面奖励已领取过：${account.displayLabel}"
                        } else {
                            "领取一次性桌面奖励：${account.displayLabel}${if (result.credit > 0) " +${result.credit.toInt()} 积分" else ""}"
                        },
                        channel = account.channel,
                        accountId = account.id,
                    )
                } else {
                    repo.addOperationLog(
                        "/operations/accounts/desktop-grant",
                        "领取一次性桌面奖励失败：${account.displayLabel}",
                        ok = false,
                        channel = account.channel,
                        accountId = account.id,
                        error = result.message,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                repo.postNotice("领取失败：${e.message}")
                repo.addOperationLog(
                    "/operations/accounts/desktop-grant",
                    "领取一次性桌面奖励失败：${account.displayLabel}",
                    ok = false,
                    channel = account.channel,
                    accountId = account.id,
                    error = e.message.orEmpty(),
                )
            } finally {
                repo.setBusy("checkin:${account.id}", null)
            }
        }
    }

    fun removeAccount(id: String) {
        val account = repo.accounts.value.firstOrNull { it.id == id } ?: return
        if (pendingClaim?.first?.id == id) pendingClaim = null
        val hadQueued = raccoonQueue.any { it == id }
        if (hadQueued) raccoonQueue = raccoonQueue.filterNot { it == id }
        if (raccoonClaimingId == id) raccoonClaimingId = null
        repo.setBusy("checkin:$id", null)
        repo.removeAccount(id)
        if (hadQueued && raccoonQueue.isEmpty() && raccoonBatchBusy) {
            raccoonBatchBusy = false
            repo.setBusy("checkin-channel:${Channel.RACCOON.id}", null)
            updateRaccoonSummary()
        }
        if (repo.accountsForChannel(account.channel).isEmpty()) {
            repo.replaceModels(account.channel, emptyList())
        }
    }

    val currentBottomPadding = rememberUpdatedState(bottomPadding)
    GlasmioNavigationScaffold(
        motion = motion,
        contentBackdrop = backdrop,
        header = { key ->
            val spec = tabs.firstOrNull { it.key == key } ?: tabs.first()
            val listState = scrollByTab[key as String]
            GlasmioHeaderSpec(
                title = spec.label,
                scrollState = GlasmioHeaderScrollState(
                    collapseProgress = {
                        if (listState == null || listState.canScrollBackward) 1f else 0f
                    },
                ),
            )
        },
        bottomBar = {
            CompositionLocalProvider(LocalDensity provides barDensity) {
                GlasmioNavigationBar(
                    items = navigationItems,
                    selectedKey = selected,
                    onItemBoundsChanged = { tabKey, rect -> tabRects[tabKey] = rect },
                    onSelected = { key ->
                        val targetIdx = tabs.indexOfFirst { it.key == key }
                        if (targetIdx >= 0 && targetIdx != pagerState.currentPage) {
                            scope.launch { pagerState.animateScrollToPage(targetIdx) }
                        }
                    },
                    onReselect = { key ->
                        scrollByTab[key]?.let { state -> scope.launch { state.animateScrollToItem(0) } }
                    },
                    onExpand = navScroll::expand,
                    compactProgress = navScroll.compactProgress,
                    compactSize = 48.dp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = barSidePadding, end = barSidePadding, bottom = barBottomMargin)
                        .glasmioNavigationScrollHint(navScroll.scrollHintProgress)
                        .windowInsetsPadding(bottomSafeInsets),
                    backdrop = backdrop,
                )
            }
        },
    ) { padding ->
        val currentPadding = rememberUpdatedState(padding)
        androidx.compose.foundation.pager.HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            pageSpacing = 0.dp,
            overscrollEffect = null,
            key = { index -> tabs[index].key },
        ) { page ->
            val pageKey = tabs[page].key
            // 每个页独占自身列表状态与 KeyedComposition：Pager 并排移动两页时，页面与大标题、小标题各自整体平移。
            androidx.compose.runtime.key(pageKey) {

                    // NavEntry 会缓存内容闭包；在页面内读取最新布局参数，只订阅本页使用的状态。
                    val onScrollState: (LazyListState) -> Unit = remember(pageKey) { { state -> scrollByTab[pageKey] = state } }
                    when (pageKey) {
                        "home" -> {
                            val settings by repo.settings.collectAsState()
                            val stats by repo.stats.collectAsState()
                            val running by repo.gatewayRunning.collectAsState()
                            val port by repo.gatewayPort.collectAsState()
                            val gatewayError by repo.gatewayError.collectAsState()
                            val startedAt by repo.gatewayStartedAt.collectAsState()
                            val accounts by repo.accounts.collectAsState()
                            val models by repo.models.collectAsState()
                            HomeScreen(
                                entryKey = pageKey,
                                padding = currentPadding.value,
                                bottomPadding = currentBottomPadding.value,
                                onScrollState = onScrollState,
                                navScrollConnection = if (pageKey == selected) navScroll.nestedScrollConnection else null,
                                settings = settings,
                                stats = stats,
                                running = running,
                                port = port,
                                gatewayError = gatewayError,
                                startedAt = startedAt,
                                accounts = accounts,
                                models = models,
                                onStart = ::startGateway,
                                onStop = { GatewayService.stop(context) },
                                onCopy = { label, text, sensitive -> copyToClipboard(context, label, text, sensitive) },
                                onUpdate = { transform -> repo.updateSettings(transform) },
                                onGenerateKey = { repo.randomKey() },
                                onNotify = { message -> repo.postNotice(message) },
                            )
                        }
                        "gateway" -> {
                            val accounts by repo.accounts.collectAsState()
                            val busy by repo.busy.collectAsState()
                            val channelStatus by repo.channelActionStatus.collectAsState()
                            GatewayScreen(
                                entryKey = pageKey,
                                padding = currentPadding.value,
                                bottomPadding = currentBottomPadding.value,
                                onScrollState = onScrollState,
                                navScrollConnection = if (pageKey == selected) navScroll.nestedScrollConnection else null,
                                accounts = accounts,
                                busy = busy,
                                channelStatus = channelStatus,
                                onLogin = { channel ->
                                    context.startActivity(Intent(context, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_CHANNEL, channel.id))
                                },
                                onImportToken = ::importToken,
                                onSyncModels = { channel ->
                                    scope.launch {
                                        repo.syncModels(channel)
                                            .onSuccess { repo.postNotice("模型同步完成：$it 个") }
                                            .onFailure { repo.postNotice("模型同步失败：${it.message}") }
                                    }
                                },
                                onRefreshAccount = ::refreshAccount,
                                onRefreshChannel = ::refreshChannel,
                                onCheckin = ::checkin,
                                onCheckinChannel = ::checkinChannel,
                                onRaccoonClaim = ::raccoonClaim,
                                onRaccoonDesktopGrant = ::raccoonDesktopGrant,
                                onRemoveAccount = ::removeAccount,
                                onCopy = { label, text, sensitive -> copyToClipboard(context, label, text, sensitive) },
                            )
                        }
                        "models" -> {
                            val accounts by repo.accounts.collectAsState()
                            val models by repo.models.collectAsState()
                            val busy by repo.busy.collectAsState()
                            ModelsScreen(
                                entryKey = pageKey,
                                padding = currentPadding.value,
                                bottomPadding = currentBottomPadding.value,
                                onScrollState = onScrollState,
                                navScrollConnection = if (pageKey == selected) navScroll.nestedScrollConnection else null,
                                accounts = accounts,
                                models = models,
                                syncingChannels = busy.keys
                                    .filter { it.startsWith("models:") }
                                    .mapTo(HashSet()) { it.removePrefix("models:") },
                                onSetModelEnabled = { modelKey, enabled -> repo.setModelEnabled(modelKey, enabled) },
                                onSelectAll = { channel, enabled -> repo.setAllModelsEnabled(channel, enabled) },
                                onInvert = { channel -> repo.invertModels(channel) },
                                onProbe = { model -> ModelProbe.run(repo, model) },
                                onSync = { channel ->
                                    // 双重防误触：busy 检查在点击瞬间完成（不等 Compose 重组），
                                    // repo.syncModels 内部再用 tryLock 保证不会并发或排队执行。
                                    val key = "models:$channel"
                                    if (!repo.busy.value.containsKey(key)) {
                                        repo.setBusy(key, "同步模型…")
                                        scope.launch {
                                            try {
                                                repo.syncModels(channel)
                                                    .onSuccess { repo.postNotice("模型同步完成：$it 个") }
                                                    .onFailure { e ->
                                                        if (e !is AppRepository.ModelSyncInProgressException) {
                                                            repo.postNotice("模型同步失败：${e.message}")
                                                        }
                                                    }
                                            } finally {
                                                repo.setBusy(key, null)
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        "logs" -> {
                            val settings by repo.settings.collectAsState()
                            val logs by repo.logs.collectAsState()
                            val accounts by repo.accounts.collectAsState()
                            LogsScreen(
                                entryKey = pageKey,
                                padding = currentPadding.value,
                                bottomPadding = currentBottomPadding.value,
                                onScrollState = onScrollState,
                                navScrollConnection = if (pageKey == selected) navScroll.nestedScrollConnection else null,
                                logs = logs,
                                accounts = accounts,
                                loggingEnabled = settings.loggingEnabled,
                                retentionDays = settings.logRetentionDays,
                                onToggleLogging = { value -> repo.updateSettings { it.copy(loggingEnabled = value) } },
                                onSetRetentionDays = { days ->
                                    repo.updateSettings { it.copy(logRetentionDays = days.coerceIn(1, 90)) }
                                    repo.pruneLogs()
                                },
                                onClearLogs = { repo.clearLogs() },
                            )
                        }
                        "settings" -> {
                            val settings by repo.settings.collectAsState()
                            SettingsScreen(
                                entryKey = pageKey,
                                padding = currentPadding.value,
                                bottomPadding = currentBottomPadding.value,
                                onScrollState = onScrollState,
                                navScrollConnection = if (pageKey == selected) navScroll.nestedScrollConnection else null,
                                settings = settings,
                                onUpdate = { transform -> repo.updateSettings(transform) },
                                onClearLogs = { repo.clearLogs() },
                            )
                        }
                    }

            }
        }

    }

    RepositoryNotice(repo)
}

@Composable
private fun RepositoryNotice(repo: AppRepository) {
    val notice by repo.notice.collectAsState()
    if (notice.isNotBlank()) {
        GlasmioAlertDialog(
            onDismissRequest = { repo.clearNotice() },
            title = "提示",
            message = notice,
            buttons = listOf(
                GlasmioAlertButtonSpec("好", { repo.clearNotice() }),
            ),
        )
    }
}

/** 封装原版 GlasmioNavigationBar 内部 selectionMotion 的原生方法（仅调用公开 JVM 方法驱动透镜，不注入触摸）。 */
private class BottomLensController(private val target: Any) {
    private val pressM = target.javaClass.getMethod("press")
    private val releaseM = target.javaClass.getMethod("release")
    private val moveToM = target.javaClass.getMethod(
        "moveTo",
        Float::class.javaPrimitiveType,
        Float::class.javaPrimitiveType,
        Boolean::class.javaPrimitiveType,
    )
    private val centerGetter = target.javaClass.getMethod("getCenterPx")
    private val widthGetter = target.javaClass.getMethod("getWidthPx")
    private val targetCenterField = runCatching {
        target.javaClass.getDeclaredField("targetCenter").apply { isAccessible = true }
    }.getOrNull()

    fun press() { runCatching { pressM.invoke(target) } }
    fun release() { runCatching { releaseM.invoke(target) } }
    fun moveTo(centerPx: Float, widthPx: Float, tracking: Boolean) {
        runCatching { moveToM.invoke(target, centerPx, widthPx, tracking) }
    }
    fun getCenterPx(): Float = runCatching { (centerGetter.invoke(target) as Float) }.getOrDefault(0f)
    fun getWidthPx(): Float = runCatching { (widthGetter.invoke(target) as Float) }.getOrDefault(60f)
    fun getTargetCenterPx(): Float = runCatching {
        (targetCenterField?.getFloat(target) as Float?) ?: getCenterPx()
    }.getOrDefault(getCenterPx())
}

private fun findBottomLensController(rootView: android.view.View): BottomLensController? {
    val rootLayoutNode = runCatching {
        rootView.javaClass.getMethod("getRoot").invoke(rootView)
    }.getOrNull() ?: return null
    val queue = ArrayDeque<Any>()
    queue.add(rootLayoutNode)
    val visitedLayout = HashSet<Any>()
    while (queue.isNotEmpty()) {
        val ln = queue.removeFirst()
        if (!visitedLayout.add(ln)) continue
        runCatching {
            val chain = ln.javaClass.getMethod("getNodes\$ui").invoke(ln)
            val head = chain.javaClass.getMethod("getHead\$ui").invoke(chain) as? androidx.compose.ui.Modifier.Node
            val nodeQueue = ArrayDeque<androidx.compose.ui.Modifier.Node>()
            val visitedNodes = HashSet<androidx.compose.ui.Modifier.Node>()
            if (head != null) nodeQueue.add(head)
            while (nodeQueue.isNotEmpty()) {
                val node = nodeQueue.removeFirst()
                if (!visitedNodes.add(node)) continue
                if (node.javaClass.name.contains("SuspendingPointerInput")) {
                    val keysField = runCatching { node.javaClass.getDeclaredField("keys").apply { isAccessible = true } }.getOrNull()
                    val keysArr = runCatching { keysField?.get(node) as? Array<*> }.getOrNull()
                    val key1 = runCatching {
                        node.javaClass.getDeclaredField("key1").apply { isAccessible = true }.get(node)
                    }.getOrNull()
                    for (cand in listOfNotNull(keysArr?.firstOrNull(), key1)) {
                        if (cand.javaClass.name == "io.github.neoruaa.glasmio.ui.NavigationTabMotion") {
                            val isTop = runCatching {
                                cand.javaClass.getDeclaredField("isTopBar").apply { isAccessible = true }.getBoolean(cand)
                            }.getOrDefault(false)
                            if (!isTop && isBottomBarNode(node, rootView.height.toFloat())) {
                                return BottomLensController(cand)
                            }
                        }
                    }
                }
                runCatching {
                    val next = node.javaClass.getMethod("getChild\$ui").invoke(node) as? androidx.compose.ui.Modifier.Node
                    if (next != null && next !== node && next !in visitedNodes) nodeQueue.add(next)
                }
                runCatching {
                    val f = androidx.compose.ui.Modifier.Node::class.java.getDeclaredField("child").apply { isAccessible = true }
                    val next = f.get(node) as? androidx.compose.ui.Modifier.Node
                    if (next != null && next !== node && next !in visitedNodes) nodeQueue.add(next)
                }
            }
        }
        runCatching {
            val list = ln.javaClass.getMethod("getChildren\$ui").invoke(ln) as? List<*>
            list?.forEach { child -> if (child != null) queue.add(child) }
        }
    }
    return null
}

private fun isBottomBarNode(node: androidx.compose.ui.Modifier.Node, rootHeightPx: Float): Boolean {
    return runCatching {
        val coordField = androidx.compose.ui.Modifier.Node::class.java.getDeclaredField("coordinator").apply { isAccessible = true }
        val coord = coordField.get(node) as androidx.compose.ui.layout.LayoutCoordinates
        val cls = Class.forName("androidx.compose.ui.layout.LayoutCoordinatesKt")
        val rect = cls.getMethod("boundsInWindow", androidx.compose.ui.layout.LayoutCoordinates::class.java).invoke(null, coord) as androidx.compose.ui.geometry.Rect
        rect.top > rootHeightPx * 0.7f && rect.top < rootHeightPx * 0.98f
    }.getOrDefault(true)
}
