package com.all.yt

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.all.yt.data.AppRepository
import com.all.yt.ui.CherryTheme
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import java.util.concurrent.atomic.AtomicBoolean

class RaccoonClaimActivity : ComponentActivity() {
    internal var bridgeError by mutableStateOf("")
    private val completed = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val repo = AppRepository.instance
            val settings by repo.settings.collectAsState()
            CherryTheme(settings) {
                GlasmioBackdropHost(
                    sampledColor = GlasmioTheme.colors.groupedBackground,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CaptchaScreen()
                }
            }
        }
    }

    inner class CaptchaBridge {
        @JavascriptInterface
        fun onCaptcha(param: String) {
            if (param.isBlank()) {
                onError("未获取到滑块验证参数")
                return
            }
            if (!completed.compareAndSet(false, true)) return
            runOnUiThread {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_CAPTCHA, param))
                finish()
            }
        }

        @JavascriptInterface
        fun onError(message: String) {
            runOnUiThread {
                bridgeError = message.ifBlank { "滑块验证失败" }
            }
        }
    }

    companion object {
        const val EXTRA_CAPTCHA = "captcha"
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CaptchaScreen() {
    val context = LocalContext.current
    val activity = context as? RaccoonClaimActivity
    val bridgeError = activity?.bridgeError.orEmpty()
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .background(GlasmioTheme.colors.groupedBackground)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlasmioIconButton(onClick = { activity?.finish() }, size = 36.dp) {
                SfIcon("xmark", contentDescription = "关闭", size = 16.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Raccoon 滑块验证",
                    style = IosTypography.title3,
                    fontWeight = FontWeight.SemiBold,
                    color = GlasmioTheme.colors.content,
                )
                Text(
                    text = "完成验证后自动领取每日 300 积分",
                    style = IosTypography.caption1,
                    color = GlasmioTheme.colors.secondaryContent,
                )
            }
        }
        if (bridgeError.isNotBlank()) {
            Text(
                text = bridgeError,
                style = IosTypography.footnote,
                color = GlasmioTheme.colors.destructive,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    settings.setSupportZoom(false)
                    settings.builtInZoomControls = false
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                    if (activity != null) {
                        addJavascriptInterface(activity.CaptchaBridge(), "AndroidBridge")
                    }
                    val html = runCatching { ctx.assets.open("raccoon_captcha.html").bufferedReader(Charsets.UTF_8).use { it.readText() } }
                        .getOrDefault("<html><body>无法读取验证页面</body></html>")
                    loadDataWithBaseURL("https://xiaohuanxiong.com/", html, "text/html", "utf-8", null)
                }
            },
            onRelease = { webView ->
                webView.removeJavascriptInterface("AndroidBridge")
                webView.stopLoading()
                webView.destroy()
            },
        )
    }
}
