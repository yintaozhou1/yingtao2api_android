package com.all.yt.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue

/**
 * 最小 RFC 6455 WebSocket 服务端实现，只覆盖 Responses API WebSocket 模式需要的部分：
 * 握手 accept key、文本帧收发（含分片重组）、Ping/Pong、Close。
 * 不做 permessage-deflate 协商（客户端提议了也按未压缩处理，Codex 的 tungstenite 会自动回退）。
 */
internal class WsConnection(private val input: InputStream, private val output: OutputStream) {
    private val writeLock = Any()
    @Volatile
    private var closed = false

    /** 写入失败（对端断开）或连接已关闭时为 true，供长循环提前终止。 */
    val isClosed: Boolean get() = closed

    data class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    fun markClosed() {
        closed = true
    }

    /** 发送文本帧；连接已关闭或写入失败时返回 false（并置 closed）。 */
    fun sendText(text: String): Boolean = sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    /** 回复 Pong；写入失败返回 false。 */
    fun sendPong(payload: ByteArray): Boolean = sendFrame(OPCODE_PONG, payload)

    fun sendClose(code: Int = 1000, reason: String = "") {
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code shr 8) and 0xff).toByte()
        payload[1] = (code and 0xff).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        synchronized(writeLock) {
            if (closed) return
            writeFrameLocked(OPCODE_CLOSE, payload)
            closed = true
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean = synchronized(writeLock) {
        if (closed) return false
        writeFrameLocked(opcode, payload)
    }

    /** 必须在持有 writeLock 时调用。 */
    private fun writeFrameLocked(opcode: Int, payload: ByteArray): Boolean {
        return try {
            val header = ByteArrayOutputStream(10)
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
            true
        } catch (_: IOException) {
            closed = true
            false
        }
    }

    /**
     * 读一条完整文本消息，同时立即处理控制帧：Ping→Pong、Close→回 Close 并结束。
     * 返回 null 表示连接结束。客户端帧必须带掩码（RFC 6455），无掩码也容忍。
     */
    fun readTextMessage(): String? {
        val chunks = ByteArrayOutputStream()
        var messageOpcode = -1
        while (true) {
            val frame = readFrame() ?: return null
            when (frame.opcode) {
                OPCODE_PING -> if (!sendPong(frame.payload)) return null
                OPCODE_PONG -> {}
                OPCODE_CLOSE -> {
                    sendClose()
                    return null
                }
                OPCODE_TEXT -> {
                    messageOpcode = OPCODE_TEXT
                    chunks.write(frame.payload)
                    if (frame.fin) return chunks.toString(Charsets.UTF_8.name())
                }
                OPCODE_BINARY -> {
                    // 客户端不会发二进制数据帧；丢弃该消息继续读下一帧。
                    chunks.reset()
                    messageOpcode = -1
                }
                OPCODE_CONTINUATION -> {
                    if (messageOpcode == OPCODE_TEXT) {
                        chunks.write(frame.payload)
                        if (frame.fin) return chunks.toString(Charsets.UTF_8.name())
                    } else if (frame.fin) {
                        chunks.reset()
                        messageOpcode = -1
                    }
                }
                else -> {}
            }
        }
    }

    /** 读一个完整帧；EOF 返回 null。 */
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

internal sealed interface WsInbound {
    data class Text(val text: String) : WsInbound
    data object Closed : WsInbound
}

/**
 * 独立读线程：持续读帧并即时回 Pong / 处理 Close，把完整文本消息放入队列。
 * 生成线程同步跑整轮响应时，Ping 也不会被阻塞而导致客户端 30s pong 超时。
 */
internal class WsReader(private val ws: WsConnection) {
    private val queue = LinkedBlockingQueue<WsInbound>()
    private var thread: Thread? = null

    fun start() {
        if (thread != null) return
        val t = Thread({
            try {
                while (true) {
                    val text = ws.readTextMessage() ?: break
                    queue.put(WsInbound.Text(text))
                }
            } catch (_: Throwable) {
            } finally {
                ws.markClosed()
                queue.offer(WsInbound.Closed)
            }
        }, "cherry-ws-reader")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun take(): WsInbound = queue.take()

    fun poll(timeoutMs: Long): WsInbound? = queue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    /** 唤醒等待队列的消费线程（Reader 卡在读帧上时由外部关 socket 解除）。 */
    fun wake() {
        queue.offer(WsInbound.Closed)
    }

    fun interrupt() {
        thread?.interrupt()
    }
}
