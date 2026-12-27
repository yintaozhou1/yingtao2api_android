package com.all.yt

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.all.yt.data.Account
import com.all.yt.data.AppRepository
import com.all.yt.data.Channel
import com.all.yt.data.TokenImport
import com.all.yt.net.ChannelApi
import com.all.yt.net.LoopbackCallbackServer
import com.all.yt.net.RaccoonLoginServer
import com.all.yt.net.TraeApi
import com.all.yt.net.WorkBuddyApi
import com.all.yt.ui.CherryTheme
import com.all.yt.ui.LocalCherryPalette
import com.all.yt.ui.copyToClipboard
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class LoginActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val channel = Channel.fromId(intent.getStringExtra(EXTRA_CHANNEL).orEmpty())
        if (channel == null) {
            finish()
            return
        }
        setContent {
            val repo = AppRepository.instance
            val settings by repo.settings.collectAsState()
            CherryTheme(settings) {
                GlasmioBackdropHost(
                    sampledColor = GlasmioTheme.colors.groupedBackground,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    LoginScreen(channel)
                }
            }
        }
    }

    companion object {
        const val EXTRA_CHANNEL = "channel"
    }
}

private fun channelLoginHint(channel: Channel): String = when (channel) {
    Channel.WORKBUDDY_CN, Channel.WORKBUDDY_INTL ->
        "将跳转系统默认浏览器打开 WorkBuddy 授权页；授权完成后回到本应用会自动轮询并完成登录。"
    Channel.TRAE ->
        "将跳转系统默认浏览器打开 TRAE 授权页；授权后浏览器会回调本机回环地址，应用自动换取令牌。"
    Channel.RACCOON ->
        "将跳转系统默认浏览器打开 Raccoon 本地登录页，支持微信扫码与手机号短信登录；登录完成后返回本应用即可。"
}

@Composable
private fun LoginScreen(channel: Channel) {
    val context = LocalContext.current
    val repo = AppRepository.instance
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("正在准备登录…") }
    var importBusy by remember { mutableStateOf(false) }
    var finalizing by remember { mutableStateOf(false) }
    val busy = importBusy || finalizing
    var attempt by remember { mutableIntStateOf(0) }
    var browserSuspended by remember { mutableStateOf(false) }
    var authUrl by remember { mutableStateOf("") }
    var tokenDialog by remember { mutableStateOf(false) }
    var tokenInput by remember { mutableStateOf("") }
    var clipboardRaw by remember { mutableStateOf("") }
    var loginServer by remember { mutableStateOf<RaccoonLoginServer?>(null) }
    var callbackServer by remember { mutableStateOf<LoopbackCallbackServer?>(null) }

    val parsedInput = remember(tokenInput) { TokenImport.parse(tokenInput) }
    val parsedClipboard = remember(clipboardRaw) { TokenImport.parse(clipboardRaw) }

    fun openInBrowser(url: String): Boolean {
        if (url.isBlank()) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            context.startActivity(intent)
        }.isSuccess
    }

    suspend fun finishLogin(account: Account, message: String) {
        finalizing = true
        status = "正在同步账号与模型…"
        try {
            val info = try {
                withContext(Dispatchers.IO) { ChannelApi.fetchAccountWithQuota(account) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                account
            }
            val saved = repo.addOrUpdateAccount(info)
            val quotaNote = if (info.quotaText.isNotBlank()) "可用 ${info.quotaText}" else "额度暂未获取"
            val sync = withContext(Dispatchers.IO) {
                repo.syncModels(channel.id, source = "登录后", preferredAccountId = saved.id)
            }
            repo.addOperationLog(
                "/operations/accounts/login",
                "登录成功：${channel.displayName} · ${info.displayLabel} · $quotaNote",
                channel = channel.id,
                accountId = saved.id,
            )
            if (sync.isFailure) {
                repo.postNotice("$message，模型同步失败：${sync.exceptionOrNull()?.message}")
            } else {
                repo.postNotice("$message，已同步 ${sync.getOrNull() ?: 0} 个模型，$quotaNote")
            }
            (context as? ComponentActivity)?.finish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            repo.addOperationLog(
                "/operations/accounts/login",
                "登录失败：${channel.displayName}",
                ok = false,
                channel = channel.id,
                error = e.message.orEmpty(),
            )
            repo.postNotice("$message，但同步失败：${e.message}")
            (context as? ComponentActivity)?.finish()
        } finally {
            finalizing = false
        }
    }

    fun importToken(raw: String) {
        if (importBusy) return
        importBusy = true
        // Token 导入与浏览器授权互斥：取消可能仍在进行的浏览器授权尝试。
        browserSuspended = true
        attempt++
        authUrl = ""
        status = "正在导入 Token…"
        scope.launch {
            try {
                val account = withContext(Dispatchers.IO) { ChannelApi.accountFromPastedToken(channel, raw) }
                tokenDialog = false
                tokenInput = ""
                clipboardRaw = ""
                finishLogin(account, "${channel.displayName} Token 导入成功")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                status = "Token 导入失败：${e.message}"
                repo.postNotice("Token 导入失败：${e.message}")
            } finally {
                importBusy = false
            }
        }
    }

    LaunchedEffect(channel, attempt, browserSuspended) {
        if (browserSuspended) return@LaunchedEffect
        authUrl = ""
        val clipboard = runCatching {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        }.getOrDefault("")
        if (channel != Channel.RACCOON && TokenImport.parse(clipboard)?.importable == true) clipboardRaw = clipboard.trim()

        when (channel) {
            Channel.WORKBUDDY_CN, Channel.WORKBUDDY_INTL -> {
                try {
                    status = "正在获取 WorkBuddy 授权链接…"
                    val session = withContext(Dispatchers.IO) { WorkBuddyApi.startAuth(channel) }
                    authUrl = session.authUrl
                    status = if (openInBrowser(session.authUrl)) {
                        "已在系统浏览器打开授权页，请完成登录后返回本应用"
                    } else {
                        "未找到可用浏览器，请复制授权链接后在浏览器打开"
                    }
                    val token = withTimeoutOrNull(300_000L) {
                        var value = withContext(Dispatchers.IO) { WorkBuddyApi.pollToken(channel, session.state) }
                        while (value == null) {
                            delay(1000L)
                            value = withContext(Dispatchers.IO) { WorkBuddyApi.pollToken(channel, session.state) }
                        }
                        value
                    }
                    if (token == null) {
                        authUrl = ""
                        status = "登录超时，请点击「重新发起登录」重试"
                        return@LaunchedEffect
                    }
                    status = "授权成功，正在获取账号信息…"
                    val accountData = withTimeoutOrNull(300_000L) {
                        var value = withContext(Dispatchers.IO) { WorkBuddyApi.pollAccount(channel, session.state, token) }
                        while (value == null) {
                            delay(1000L)
                            value = withContext(Dispatchers.IO) { WorkBuddyApi.pollAccount(channel, session.state, token) }
                        }
                        value
                    }
                    val product = WorkBuddyApi.product(channel.id)!!
                    val account = Account(
                        channel = channel.id,
                        userId = accountData?.optString("uid").orEmpty(),
                        nickname = accountData?.optString("nickname").orEmpty(),
                        enterpriseId = accountData?.optString("enterpriseId").orEmpty(),
                        accessToken = token.accessToken,
                        refreshToken = token.refreshToken,
                        expiresAt = token.expiresAt,
                        refreshExpiresAt = token.refreshExpiresAt,
                        domain = token.domain.ifBlank { product.apiDomain },
                    )
                    finishLogin(account, "${channel.displayName} 登录成功")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    status = "登录失败：${e.message}"
                }
            }
            Channel.TRAE -> {
                var server: LoopbackCallbackServer? = null
                try {
                    callbackServer?.close()
                    callbackServer = null
                    status = "正在启动本机回环回调…"
                    val srv = LoopbackCallbackServer(
                        preferredPort = TraeApi.CALLBACK_PORT,
                        callbackPath = TraeApi.CALLBACK_PATH,
                        accept = { target ->
                            val uri = android.net.Uri.parse("http://127.0.0.1$target")
                            listOf("refreshToken", "userJwt", "code", "authCode").any {
                                !uri.getQueryParameter(it).isNullOrBlank()
                            }
                        },
                    )
                    server = srv
                    callbackServer = srv
                    val session = withContext(Dispatchers.IO) { TraeApi.startAuth(srv.port) }
                    authUrl = session.authUrl
                    status = if (openInBrowser(session.authUrl)) {
                        "已在系统浏览器打开 TRAE 授权页，授权后会自动回调本机"
                    } else {
                        "未找到可用浏览器，请复制授权链接后在浏览器打开"
                    }
                    val callbackUrl = withTimeoutOrNull(300_000L) { srv.await() }
                    if (callbackUrl == null) {
                        authUrl = ""
                        status = "登录超时，请点击「重新发起登录」重试"
                        return@LaunchedEffect
                    }
                    status = "收到 TRAE 授权回调，正在换取令牌…"
                    val result = withContext(Dispatchers.IO) {
                        TraeApi.completeCallback(callbackUrl, session.machineId, session.deviceId)
                    }
                    var account = Account(
                        channel = Channel.TRAE.id,
                        userId = result.userId,
                        nickname = result.nickname,
                        enterpriseId = result.enterpriseId,
                        accessToken = result.accessToken,
                        refreshToken = result.refreshToken,
                        expiresAt = result.expiresAt,
                        refreshExpiresAt = result.refreshExpiresAt,
                        machineId = result.machineId,
                        deviceId = result.deviceId,
                        apiHost = result.apiHost,
                    )
                    account = withContext(Dispatchers.IO) { TraeApi.fetchUserInfo(account) }
                    finishLogin(account, "TRAE 登录成功")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    status = "TRAE 登录失败：${e.message}"
                    repo.postNotice("TRAE 登录失败：${e.message}")
                } finally {
                    server?.close()
                    if (callbackServer === server) callbackServer = null
                }
            }
            Channel.RACCOON -> {
                var server: RaccoonLoginServer? = null
                try {
                    loginServer?.close()
                    loginServer = null
                    status = "正在启动 Raccoon 登录页…"
                    val srv = RaccoonLoginServer(context.applicationContext)
                    server = srv
                    loginServer = srv
                    withContext(Dispatchers.IO) { srv.start() }
                    authUrl = srv.loginUrl
                    status = if (openInBrowser(srv.loginUrl)) {
                        "已在系统浏览器打开 Raccoon 登录页，请扫码或使用手机号登录"
                    } else {
                        "未找到可用浏览器，请复制登录链接后在浏览器打开"
                    }
                    val account = withTimeoutOrNull(300_000L) {
                        withContext(Dispatchers.IO) { srv.awaitResult() }
                    }
                    if (account == null) {
                        authUrl = ""
                        status = "登录超时，请点击「重新发起登录」重试"
                        return@LaunchedEffect
                    }
                    finishLogin(account, "Raccoon 登录成功")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    status = "登录失败：${e.message}"
                } finally {
                    server?.close()
                    if (loginServer === server) loginServer = null
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            loginServer?.close()
            callbackServer?.close()
        }
    }

    Column(Modifier.fillMaxSize().background(GlasmioTheme.colors.groupedBackground)) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlasmioIconButton(onClick = { (context as? ComponentActivity)?.finish() ?: Unit }, size = 36.dp) {
                SfIcon("xmark", contentDescription = "关闭", size = 16.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = "${channel.displayName} 登录",
                    style = IosTypography.title3,
                    fontWeight = FontWeight.SemiBold,
                    color = GlasmioTheme.colors.content,
                )
                Text(
                    text = status,
                    style = IosTypography.caption1,
                    color = GlasmioTheme.colors.secondaryContent,
                    maxLines = 3,
                )
            }
            if (channel != Channel.RACCOON) {
                GlasmioButton(
                    onClick = { tokenDialog = true },
                    size = GlasmioButtonSize.Small,
                    enabled = !busy,
                ) {
                    SfIcon("key", contentDescription = null, size = 14.dp)
                    Spacer(Modifier.width(4.dp))
                    Text("粘贴 Token")
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlasmioCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = channelLoginHint(channel),
                        style = IosTypography.footnote,
                        color = GlasmioTheme.colors.secondaryContent,
                    )
                    if (authUrl.isNotBlank()) {
                        Text(
                            text = authUrl,
                            style = IosTypography.caption1,
                            color = GlasmioTheme.colors.secondaryContent,
                            maxLines = 3,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        GlasmioButton(
                            onClick = {
                                if (!openInBrowser(authUrl)) {
                                    status = "未找到可用浏览器，请复制授权链接后在浏览器打开"
                                }
                            },
                            modifier = Modifier.weight(1f),
                            size = GlasmioButtonSize.Small,
                            enabled = authUrl.isNotBlank() && !busy,
                            emphasis = GlassEmphasis.Prominent,
                        ) {
                            SfIcon("safari", contentDescription = null, size = 14.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("打开系统浏览器")
                        }
                        GlasmioButton(
                            onClick = { copyToClipboard(context, "授权链接", authUrl, sensitive = true) },
                            modifier = Modifier.weight(1f),
                            size = GlasmioButtonSize.Small,
                            enabled = authUrl.isNotBlank(),
                        ) {
                            SfIcon("doc.on.doc", contentDescription = null, size = 14.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("复制链接")
                        }
                    }
                    GlasmioButton(
                        onClick = {
                            if (!importBusy) {
                                browserSuspended = false
                                attempt++
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        size = GlasmioButtonSize.Small,
                        enabled = !busy,
                    ) {
                        SfIcon("arrow.clockwise", contentDescription = null, size = 14.dp)
                        Spacer(Modifier.width(4.dp))
                        Text("重新发起登录")
                    }
                }
            }

            if (channel != Channel.RACCOON && parsedClipboard?.importable == true && clipboardRaw.isNotBlank()) {
                GlasmioCard(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SfIcon("doc.on.clipboard", contentDescription = null, size = 18.dp, tint = LocalCherryPalette.current.teal)
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "检测到剪贴板中的 Token",
                                style = IosTypography.subheadline,
                                color = GlasmioTheme.colors.content,
                            )
                            Text(
                                text = parsedClipboard.summary,
                                style = IosTypography.caption1,
                                color = GlasmioTheme.colors.secondaryContent,
                            )
                        }
                        GlasmioButton(
                            onClick = { importToken(clipboardRaw) },
                            size = GlasmioButtonSize.Small,
                            emphasis = GlassEmphasis.Prominent,
                            enabled = !busy,
                        ) { Text("导入") }
                    }
                }
            }
        }
    }

    if (tokenDialog) {
        GlasmioAlertDialog(
            onDismissRequest = { tokenDialog = false },
            title = "粘贴 ${channel.displayName} Token",
            message = "直接粘贴凭据 JSON（含 access_token / refresh_token）、两个 JWT 或单个 JWT，自动识别。Token 仅保存在本机并使用 Android Keystore 加密。",
            buttons = listOf(
                GlasmioAlertButtonSpec("取消", { tokenDialog = false }, GlasmioAlertButtonRole.Cancel),
                GlasmioAlertButtonSpec(
                    "导入",
                    {
                        val parsed = parsedInput
                        if (parsed?.importable == true) importToken(tokenInput)
                    },
                    GlasmioAlertButtonRole.Default,
                    enabled = parsedInput?.importable == true && !busy,
                ),
            ),
        ) {
            GlasmioTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                placeholder = "粘贴 JSON / access_token + refresh_token / JWT",
            )
            Text(
                text = parsedInput?.summary ?: "未识别到 Token",
                style = IosTypography.footnote,
                color = if (parsedInput?.importable == true) LocalCherryPalette.current.green else GlasmioTheme.colors.secondaryContent,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
    }
}
