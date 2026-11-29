package ru.ratnext.mobile.net

import ru.ratnext.mobile.proto.MuxDecoder
import ru.ratnext.mobile.proto.MuxFrame
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Клиент relay-сервера Rat Next.
 *
 * Рукопожатие — построчный текст (`bins/relay/src/core.rs`):
 * `CONNECT <id>` → `OK` (или `ERR OFFLINE`), затем сырой поток mux-кадров.
 * Данные сессии relay не читает и не расшифровывает (шифрования в текущей
 * версии протокола нет — см. README).
 */
class RelayClient(
    private val host: String,
    private val port: Int,
    private val deviceId: String,
    private val events: Events,
) {
    interface Events {
        fun onConnected()
        fun onFrame(frame: MuxFrame)
        fun onClosed(reason: String)
        fun onBytesReceived(count: Int)
    }

    @Volatile
    private var running = false

    @Volatile
    private var socket: Socket? = null

    private val sendQueue = LinkedBlockingQueue<ByteArray>()
    private var readerThread: Thread? = null

    fun start() {
        if (running) return
        running = true
        readerThread = Thread({ runSession() }, "rat-read").apply {
            isDaemon = true
            start()
        }
    }

    fun send(bytes: ByteArray) {
        if (!running || bytes.isEmpty()) return
        if (sendQueue.size > 256) sendQueue.clear()
        sendQueue.offer(bytes)
    }

    fun close() {
        running = false
        sendQueue.offer(ByteArray(0))
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
    }

    private fun runSession() {
        var reason = "соединение закрыто"
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket = s

            val input = s.getInputStream()
            val handshake = BufferedOutputStream(s.getOutputStream(), 1024)
            handshake.write("CONNECT $deviceId\n".toByteArray(Charsets.UTF_8))
            handshake.flush()

            val line = readLine(input, 256) ?: throw IOException("relay закрыл соединение")
            if (!line.startsWith("OK")) {
                reason = if (line.startsWith("ERR OFFLINE")) {
                    "устройство не в сети"
                } else {
                    "relay: $line"
                }
                throw IOException(reason)
            }

            events.onConnected()
            Thread({ runWriter(s) }, "rat-write").apply {
                isDaemon = true
                start()
            }

            val decoder = MuxDecoder()
            val buf = ByteArray(128 * 1024)
            var broken = false
            while (running && !broken) {
                val n = input.read(buf)
                if (n < 0) break
                events.onBytesReceived(n)
                decoder.feed(buf, 0, n)
                while (running) {
                    val frame = try {
                        decoder.poll()
                    } catch (e: Exception) {
                        reason = e.message ?: "mux: битый поток"
                        broken = true
                        null
                    } ?: break
                    events.onFrame(frame)
                }
            }
            if (!broken) reason = "сессия завершена"
        } catch (e: Exception) {
            if (running) reason = e.message ?: e.javaClass.simpleName
        } finally {
            val wasRunning = running
            running = false
            try {
                socket?.close()
            } catch (_: IOException) {
            }
            if (wasRunning) events.onClosed(reason)
        }
    }

    private fun runWriter(s: Socket) {
        try {
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            while (running) {
                val bytes = sendQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (bytes.isEmpty()) continue
                out.write(bytes)
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun readLine(input: InputStream, max: Int): String? {
        val out = ByteArrayOutputStream(32)
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            out.write(b)
            if (out.size() > max) throw IOException("relay: слишком длинная строка")
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 8000
    }
}
