package com.all.yt.net

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * 最小 RFC 6455 WebSocket 服务端实现，只覆盖 Responses API WebSocket 模式需要的部分：
 * 握手 accept key、文本帧收发（含分片重组）、Ping/Pong、Close。
 * 不做 permessage-deflate 协商（客户端提议了也按未压缩处理，Codex 的 tungstenite 会自动回退）。
 */
internal class WsConnection(private val input: InputStream, private val output: OutputStream) {
    private val writeLock = Any()
    @Volatile
    private var closed = false

    /** 写入失败（对端断开）后为 true，供长循环提前终止。 */
    val isClosed: Boolean get() = closed

    data class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    fun sendText(text: String) = sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    fun sendPong(payload: ByteArray) = sendFrame(OPCODE_PONG, payload)

    fun sendClose(code: Int = 1000, reason: String = "") {
        if (closed) return
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code shr 8) and 0xff).toByte()
        payload[1] = (code and 0xff).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        sendFrame(OPCODE_CLOSE, payload)
        closed = true
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            if (closed && opcode != OPCODE_CLOSE) return
            try {
                val header = java.io.ByteArrayOutputStream(10)
                header.write(0x80 or (opcode and 0x0f))
                val len = payload.size
                when {
                    len < 126 -> header.write(len)
                    len < 65536 -> {
                        header.write(126)
                        header.write((len shr 8) and 0xff)
                        header.write(len and 0xff)
                    }
                    else -> {
                        header.write(127)
                        var v = len.toLong()
                        val bytes = ByteArray(8)
                        for (i in 7 downTo 0) {
                            bytes[i] = (v and 0xff).toByte()
                            v = v ushr 8
                        }
                        header.write(bytes)
                    }
                }
                output.write(header.toByteArray())
                output.write(payload)
                output.flush()
            } catch (_: IOException) {
                closed = true
            }
        }
    }

    /** 读一个完整帧；EOF 返回 null。客户端帧必须带掩码（RFC 6455），无掩码也容忍。 */
    fun readFrame(): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0f
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7f).toLong()
        if (len == 126L) {
            val hi = input.read()
            val lo = input.read()
            if (lo < 0) return null
            len = ((hi shl 8) or lo).toLong()
        } else if (len == 127L) {
            var v = 0L
            for (i in 0 until 8) {
                val b = input.read()
                if (b < 0) return null
                v = (v shl 8) or b.toLong()
            }
            len = v
        }
        if (len < 0 || len > MAX_FRAME_BYTES) throw IOException("websocket frame too large: $len")
        val mask = if (masked) readExactly(4) else null
        val payload = readExactly(len.toInt())
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return Frame(fin, opcode, payload)
    }

    private fun readExactly(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw IOException("unexpected EOF in websocket frame")
            off += r
        }
        return buf
    }

    companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_TEXT = 0x1
        const val OPCODE_BINARY = 0x2
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA
        private const val MAX_FRAME_BYTES = 64L * 1024 * 1024

        /** RFC 6455 Sec-WebSocket-Accept = base64(sha1(key + GUID))。 */
        fun acceptKey(clientKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
            val digest = sha1.digest((clientKey.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.ISO_8859_1))
            return Base64.getEncoder().encodeToString(digest)
        }

        fun handshakeResponse(clientKey: String): String =
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${acceptKey(clientKey)}\r\n" +
                "\r\n"
    }
}
