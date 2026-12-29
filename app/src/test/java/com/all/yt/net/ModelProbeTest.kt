package com.all.yt.net

import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class ModelProbeTest {
    @Test
    fun ignoresMetadataAndStopsAtFirstOutput() = runBlocking {
        var time = 10_000_000L
        var cleanedUp = false
        var readPastFirstToken = false
        val result = measureModelProbe({ time }) { request, emit ->
            assertEquals(1, request.messages.size)
            assertEquals("user", request.messages.single().role)
            assertEquals("none", request.toolChoice)
            assertTrue(request.tools.isEmpty())
            assertEquals(8, request.maxTokens)
            try {
                emit(ChatDelta(toolCallIndex = 0, toolCallName = "ignored"))
                emit(ChatDelta(finishReason = "stop"))
                time += 42_000_000L
                emit(ChatDelta(content = "O"))
                readPastFirstToken = true
                ChatResult(ok = false, error = "should not reach this result")
            } finally {
                cleanedUp = true
            }
        }
        assertEquals(ModelProbeResult.Success(42, reasoningFirst = false), result)
        assertFalse(readPastFirstToken)
        assertTrue(cleanedUp)
    }

    @Test
    fun reportsReasoningWhenItArrivesFirst() = runBlocking {
        val ticks = listOf(1_000_000L, 9_000_000L).iterator()
        val result = measureModelProbe({ ticks.next() }) { _, emit ->
            emit(ChatDelta(reasoning = "first"))
            error("stream was not stopped")
        }
        assertEquals(ModelProbeResult.Success(8, reasoningFirst = true), result)
    }

    @Test
    fun reportsUpstreamErrorWithoutEchoingCredentials() = runBlocking {
        val result = measureModelProbe({ 0L }, listOf("example-access", "example-refresh")) { _, _ ->
            throw ApiException(401, """{"error":{"message":"expired: example-access / example-refresh / Bearer other-secret"}}""")
        }
        assertEquals(ModelProbeResult.Failure("HTTP 401：expired: [已隐藏] / [已隐藏] / Bearer [已隐藏]"), result)
    }

    @Test
    fun distinguishesEmptyResponseAndTimeout() = runBlocking {
        assertEquals(
            ModelProbeResult.Failure("上游结束了响应，但未返回文本或推理 Token"),
            measureModelProbe({ 0L }) { _, _ -> ChatResult(ok = true) },
        )
        assertEquals(
            ModelProbeResult.Failure("连接或等待首 Token 超时"),
            measureModelProbe({ 0L }) { _, _ -> throw SocketTimeoutException() },
        )
    }

    @Test
    fun propagatesCancellation() = runBlocking {
        val cancelled = CancellationException("left the page")
        try {
            measureModelProbe({ 0L }) { _, _ -> throw cancelled }
            fail("cancellation must propagate")
        } catch (e: CancellationException) {
            assertSame(cancelled, e)
        }
    }

    @Test
    fun quotaZeroAndRateLimitAreAccountScopedSoProbeSwitchesAccount() {
        assertEquals(ProbeFailureKind.QuotaOrRateLimit, classifyProbeStatus(402, "Payment Required"))
        assertEquals(ProbeFailureKind.QuotaOrRateLimit, classifyProbeStatus(429, "Too Many Requests"))
        assertEquals(ProbeFailureKind.QuotaOrRateLimit, classifyProbeStatus(200, "积分不足，请充值"))
        assertEquals(ProbeFailureKind.QuotaOrRateLimit, classifyProbeStatus(403, "insufficient credits remaining"))
        assertEquals(ProbeFailureKind.Credential, classifyProbeStatus(401, "token expired"))
        assertEquals(ProbeFailureKind.TransientOrAccountBlocked, classifyProbeStatus(502, "Bad Gateway"))
    }

    @Test
    fun modelOrContentPolicyErrorsDoNotRotateHealthyAccounts() {
        assertEquals(ProbeFailureKind.ModelOrRequest, classifyProbeStatus(400, "model not found or unsupported"))
        assertEquals(ProbeFailureKind.ModelOrRequest, classifyProbeStatus(404, "Model Not Found"))
        assertEquals(ProbeFailureKind.ModelOrRequest, classifyProbeStatus(422, "invalid max_tokens"))
        assertEquals(ProbeFailureKind.ModelOrRequest, classifyProbeStatus(403, "11140 request illegal 安全审核"))
    }
}
