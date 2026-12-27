package com.all.yt.net

import android.os.SystemClock
import com.all.yt.data.AppRepository
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatMessage
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ModelInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException

internal sealed interface ModelProbeResult {
    data class Success(val elapsedMs: Long, val reasoningFirst: Boolean) : ModelProbeResult
    data class Failure(val message: String) : ModelProbeResult
}

internal object ModelProbe {
    private const val TimeoutMs = 30_000

    suspend fun run(repo: AppRepository, model: ModelInfo): ModelProbeResult = withContext(Dispatchers.IO) {
        val account = repo.accountsForChannel(model.channel).firstOrNull {
            !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
        } ?: return@withContext ModelProbeResult.Failure("该渠道没有可用账号，请先登录")
        withTimeoutOrNull(TimeoutMs.toLong()) {
            val ready = repo.ensureFreshToken(account)?.takeIf {
                !it.disabled && !it.needsRelogin && it.accessToken.isNotBlank()
            } ?: return@withTimeoutOrNull ModelProbeResult.Failure("该渠道登录态不可用，请检查账号")
            measureModelProbe(SystemClock::elapsedRealtimeNanos, listOf(ready.accessToken, ready.refreshToken)) { request, onDelta ->
                ChannelApi.chat(ready, model, request, TimeoutMs, onDelta)
            }
        } ?: ModelProbeResult.Failure("检测超时，未收到首 Token")
    }
}

// Throwing from the delta callback unwinds the channel's stream reader and its connection cleanup.
private class FirstProbeToken(val result: ModelProbeResult.Success) : IOException()

internal suspend fun measureModelProbe(
    monotonicNanos: () -> Long,
    secrets: List<String> = emptyList(),
    chat: suspend (ChatRequest, (ChatDelta) -> Unit) -> ChatResult,
): ModelProbeResult {
    val request = ChatRequest(
        messages = listOf(ChatMessage(role = "user", content = "只回复 OK")),
        toolChoice = "none",
        maxTokens = 8,
    )
    val context = currentCoroutineContext()
    val started = monotonicNanos()
    return try {
        val response = chat(request) { delta ->
            context.ensureActive()
            if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty()) {
                val elapsedMs = ((monotonicNanos() - started) / 1_000_000).coerceAtLeast(0)
                throw FirstProbeToken(ModelProbeResult.Success(elapsedMs, delta.content.isEmpty()))
            }
        }
        if (response.ok) ModelProbeResult.Failure("上游结束了响应，但未返回文本或推理 Token")
        else ModelProbeResult.Failure(probeError(response.statusCode, response.error, secrets))
    } catch (e: FirstProbeToken) {
        e.result
    } catch (e: CancellationException) {
        throw e
    } catch (_: SocketTimeoutException) {
        ModelProbeResult.Failure("连接或等待首 Token 超时")
    } catch (e: ApiException) {
        val body = runCatching { JSONObject(e.responseBody) }.getOrNull()
        val message = body?.optJSONObject("error")?.optString("message").orEmpty()
            .ifBlank { body?.optString("message").orEmpty() }
        ModelProbeResult.Failure(probeError(e.statusCode, message, secrets))
    } catch (_: IOException) {
        ModelProbeResult.Failure("连接上游失败，请检查网络或稍后重试")
    } catch (_: Exception) {
        ModelProbeResult.Failure("检测请求失败，请检查渠道配置")
    }
}

private val bearerValue = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/-]+=*")
private val whitespace = Regex("\\s+")

private fun probeError(status: Int, message: String, secrets: List<String>): String {
    val prefix = if (status in 400..599) "HTTP $status" else "上游返回错误"
    var safe = message
    secrets.filter(String::isNotBlank).forEach { safe = safe.replace(it, "[已隐藏]") }
    safe = safe.replace(bearerValue, "Bearer [已隐藏]").replace(whitespace, " ").trim().take(180)
    if (safe.isBlank() || safe == prefix) return prefix
    return if (safe.startsWith("$prefix ") || safe.startsWith("$prefix：")) safe else "$prefix：$safe"
}
