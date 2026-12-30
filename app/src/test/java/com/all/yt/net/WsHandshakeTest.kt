package com.all.yt.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WsHandshakeTest {
    @Test
    fun acceptKeyMatchesRfc6455Example() {
        // RFC 6455 §1.3 示例：key -> accept
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsConnection.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun handshakeResponseHasRequiredHeaders() {
        val resp = WsConnection.handshakeResponse("dGhlIHNhbXBsZSBub25jZQ==")
        assertTrue(resp.startsWith("HTTP/1.1 101 Switching Protocols\r\n"))
        assertTrue(resp.contains("Upgrade: websocket\r\n"))
        assertTrue(resp.contains("Connection: Upgrade\r\n"))
        assertTrue(resp.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"))
        assertTrue(resp.endsWith("\r\n\r\n"))
    }

    @Test
    fun readsMaskedClientTextFrameAndWritesServerFrame() {
        // 客户端帧：FIN=1, opcode=1, MASK=1, len=5, mask=0x01020304, payload="hello"
        val payload = "hello".toByteArray(Charsets.UTF_8)
        val mask = byteArrayOf(1, 2, 3, 4)
        val out = java.io.ByteArrayOutputStream()
        out.write(0x81)
        out.write(0x80 or payload.size)
        out.write(mask)
        for (i in payload.indices) out.write(payload[i].toInt() xor mask[i % 4].toInt())
        val serverOut = java.io.ByteArrayOutputStream()
        val ws = WsConnection(out.toByteArray().inputStream(), serverOut)
        val frame = ws.readFrame()
        assertEquals(WsConnection.OPCODE_TEXT, frame!!.opcode)
        assertEquals("hello", String(frame.payload, Charsets.UTF_8))
        ws.sendText("ok")
        val bytes = serverOut.toByteArray()
        // 服务端帧不掩码：0x81 0x02 'o' 'k'
        assertEquals(0x81, bytes[0].toInt() and 0xff)
        assertEquals(2, bytes[1].toInt() and 0xff)
        assertEquals("ok", String(bytes, 2, 2, Charsets.UTF_8))
    }
}
