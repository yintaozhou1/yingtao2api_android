package com.all.yt.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class WsPingTest {
    private fun clientFrame(opcode: Int, payload: ByteArray, fin: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0) or (opcode and 0x0f))
        val len = payload.size
        when {
            len < 126 -> out.write(0x80 or len)
            len < 65536 -> {
                out.write(0x80 or 126)
                out.write((len shr 8) and 0xff)
                out.write(len and 0xff)
            }
            else -> {
                out.write(0x80 or 127)
                for (i in 7 downTo 0) out.write(((len.toLong() shr (8 * i)) and 0xff).toInt())
            }
        }
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        out.write(mask)
        payload.forEachIndexed { i, b -> out.write((b.toInt() xor mask[i % 4].toInt()) and 0xff) }
        return out.toByteArray()
    }

    @Test
    fun readerAnswersPingWhileConsumerIsNotTakingMessages() {
        val clientIn = PipedInputStream(1 shl 16)
        val clientOut = PipedOutputStream(clientIn)
        val serverOut = ByteArrayOutputStream()
        val ws = WsConnection(clientIn, serverOut)
        val reader = WsReader(ws).also { it.start() }
        try {
            // 模拟生成线程正忙（没有调用 take()）：Ping 仍必须立刻得到同载荷 Pong。
            clientOut.write(clientFrame(WsConnection.OPCODE_PING, "hb".toByteArray()))
            clientOut.flush()
            var raw = ByteArray(0)
            val deadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < deadline) {
                raw = serverOut.toByteArray()
                if (raw.size >= 4) break
                Thread.sleep(5)
            }
            assertTrue("expected pong frame, got ${raw.size} bytes", raw.size >= 4)
            assertEquals(WsConnection.OPCODE_PONG, raw[0].toInt() and 0x0f)
            assertEquals(2, raw[1].toInt() and 0x7f)
            assertEquals("hb", String(raw, 2, 2, Charsets.UTF_8))

            // 随后的文本消息（可跨分片）正常入队。
            clientOut.write(clientFrame(WsConnection.OPCODE_TEXT, "hel".toByteArray(), fin = false))
            clientOut.write(clientFrame(WsConnection.OPCODE_CONTINUATION, "lo".toByteArray(), fin = true))
            clientOut.flush()
            val first = reader.poll(2_000)
            assertTrue(first is WsInbound.Text)
            assertEquals("hello", (first as WsInbound.Text).text)

            clientOut.close()
            val closed = reader.poll(2_000)
            assertNotNull(closed)
            assertTrue(closed === WsInbound.Closed)
            assertTrue(ws.isClosed)
        } finally {
            reader.interrupt()
            runCatching { clientOut.close() }
            runCatching { clientIn.close() }
        }
    }

    @Test
    fun closeIsSingleAndBlocksFurtherWrites() {
        val out = ByteArrayOutputStream()
        val ws = WsConnection(ByteArrayInputStream(ByteArray(0)), out)
        assertTrue(ws.sendText("a"))
        ws.sendClose()
        ws.sendClose()
        assertFalse(ws.sendText("b"))
        assertFalse(ws.sendPong(byteArrayOf(1)))
        // 帧序：文本帧 + 唯一 Close 帧
        val raw = out.toByteArray()
        assertEquals(WsConnection.OPCODE_TEXT, raw[0].toInt() and 0x0f)
        assertEquals(WsConnection.OPCODE_CLOSE, raw[3].toInt() and 0x0f)
        assertEquals(2 + 1 + 2 + 2, raw.size)
    }
}
