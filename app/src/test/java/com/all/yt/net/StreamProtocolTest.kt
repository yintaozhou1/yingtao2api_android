package com.all.yt.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class StreamProtocolTest {
    @Test
    fun stopsAfterDoneWithoutWaitingForEof() {
        val lines = listOf("data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}", "", "data: [DONE]", "").iterator()
        val reader = object : BufferedReader(StringReader("")) {
            override fun readLine(): String = if (lines.hasNext()) lines.next() else error("read after terminal frame")
        }
        val acc = OpenAiSseAccumulator()
        SseReader.read(reader) { frame -> acc.feed(frame); !acc.isTerminal }
        val result = acc.result(0, "test", "model", "account")
        assertTrue(result.ok)
        assertEquals("hello", result.text)
    }

    @Test
    fun finishReasonDoesNotDropLaterUsage() {
        val reader = StringReader("""
            data: {"choices":[{"finish_reason":"length"}]}

            data: {"usage":{"prompt_tokens":4,"completion_tokens":2}}

            data: [DONE]

        """.trimIndent()).buffered()
        val acc = OpenAiSseAccumulator()
        SseReader.read(reader) { frame -> acc.feed(frame); !acc.isTerminal }
        val result = acc.result(0, "test", "model", "account")
        assertTrue(result.ok)
        assertEquals("length", result.finishReason)
        assertEquals(6, result.usage.totalTokens)
        assertEquals("max_output_tokens", responsesIncompleteReason(result.finishReason))
        assertEquals("content_filter", responsesIncompleteReason("content_filter"))
        assertNull(responsesIncompleteReason("stop"))
    }

    @Test
    fun rejectsTruncatedAndEmptyStreams() {
        val acc = OpenAiSseAccumulator()
        assertFalse(acc.result(0, "test", "model", "account").ok)
        acc.feed("""{"choices":[{"delta":{"content":"part"}}]}""")
        val truncated = acc.result(0, "test", "model", "account")
        assertFalse(truncated.ok)
        assertEquals("part", truncated.text)
        assertEquals(502, truncated.statusCode)
    }

    @Test
    fun joinsDataLinesAndHandlesFinalFrame() {
        val reader = StringReader(": heartbeat\r\ndata: first\r\ndata:  second\r\n\r\ndata: tail").buffered()
        val frames = mutableListOf<String>()
        SseReader.read(reader) { frames.add(it) }
        assertEquals(listOf("first\n second", "tail"), frames)
    }

    @Test
    fun traeUsageAcceptsAliasOnlyAndSkipsFractionalTokenCounts() {
        val aliasOnly = TraeUsage.parse(JSONObject("""{"cached_tokens":12,"cache_write_tokens":3}"""))!!
        assertEquals(12, aliasOnly.cachedTokens)
        assertEquals(3, aliasOnly.cacheWriteTokens)
        assertFalse(aliasOnly.cacheUnknown)
        val conflict = TraeUsage.parse(JSONObject("""{"prompt_tokens":1.5,"input_tokens":10,"output_tokens":2}"""))!!
        assertEquals(12, conflict.totalTokens)
    }

    @Test
    fun http200BusinessErrorIsClassifiedInsteadOfIgnored() {
        val acc = OpenAiSseAccumulator()
        acc.feed("""{"code":6004,"message":"频率限制，请稍后再试"}""")
        val failed = acc.result(0L, "buddy", "m", "a1")
        assertFalse(failed.ok)
        assertEquals(429, failed.statusCode)

        val auth = OpenAiSseAccumulator()
        auth.feed("""{"error":{"code":"401","message":"invalid token"}}""")
        assertEquals(401, auth.result(0L, "buddy", "m", "a1").statusCode)
    }

    @Test
    fun retryAfterAndErrorMessageParsing() {
        assertEquals(5_000L, parseRetryAfterMs("5"))
        assertEquals("code=6004 请求过快", Http.extractErrorMessage("""{"code":6004,"message":"请求过快"}"""))
    }
}
