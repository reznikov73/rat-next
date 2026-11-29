package ru.ratnext.mobile.proto

import java.io.ByteArrayOutputStream

/**
 * Проводной протокол Rat Next, повторяющий серверную реализацию:
 * `crates/mux` (кадрирование), `crates/proto` (protobuf), `crates/session/input.rs`
 * (пакеты ввода и meta-сообщения).
 *
 * Держим всё в одном файле: формат простой, а лишние зависимости (protobuf-плагин,
 * protoc) для Android-сборки не нужны.
 */

// ---------------------------------------------------------------- mux

object Mux {
    const val VERSION = 1

    /** `[ver u8][channel u8][flags u8][seq u32 BE][len u32 BE]`. */
    const val HEADER_LEN = 11
    const val MAX_PAYLOAD = 16 * 1024 * 1024
}

enum class Channel(val id: Int) {
    CONTROL(0),
    INPUT(1),
    CURSOR(2),
    VIDEO(3),
    FILES(4),
    TERMINAL(5),
    CLIPBOARD(6);

    companion object {
        fun of(id: Int): Channel? = entries.firstOrNull { it.id == id }
    }
}

object MuxFlags {
    const val KEYFRAME = 0x01
    const val DROPPABLE = 0x02
}

class MuxException(message: String) : Exception(message)

class MuxFrame(
    val channel: Channel,
    val flags: Int,
    val seq: Long,
    val payload: ByteArray,
) {
    val isKeyframe: Boolean get() = (flags and MuxFlags.KEYFRAME) != 0
}

class MuxEncoder {
    private val out = ByteArrayOutputStream(64 * 1024)
    private var seq = 0L

    fun push(
        channel: Channel,
        flags: Int,
        payload: ByteArray,
        offset: Int = 0,
        length: Int = payload.size - offset,
    ) {
        out.write(Mux.VERSION)
        out.write(channel.id)
        out.write(flags)
        writeU32(seq)
        writeU32(length.toLong())
        out.write(payload, offset, length)
        seq = (seq + 1) and 0xFFFF_FFFFL
    }

    val isEmpty: Boolean get() = out.size() == 0

    fun take(): ByteArray {
        val bytes = out.toByteArray()
        out.reset()
        return bytes
    }

    private fun writeU32(v: Long) {
        out.write(((v ushr 24) and 0xFF).toInt())
        out.write(((v ushr 16) and 0xFF).toInt())
        out.write(((v ushr 8) and 0xFF).toInt())
        out.write((v and 0xFF).toInt())
    }
}

/** Потоковый разбор кадров mux: принимает произвольно нарезанные байты TCP. */
class MuxDecoder {
    private var buf = ByteArray(128 * 1024)
    private var start = 0
    private var end = 0

    fun buffered(): Int = end - start

    fun reset() {
        start = 0
        end = 0
    }

    fun feed(data: ByteArray, offset: Int, length: Int) {
        if (start > 0 && (start == end || start > 128 * 1024)) {
            System.arraycopy(buf, start, buf, 0, end - start)
            end -= start
            start = 0
        }
        if (end + length > buf.size) {
            var size = buf.size
            while (size < end + length) size *= 2
            buf = buf.copyOf(size)
        }
        System.arraycopy(data, offset, buf, end, length)
        end += length
    }

    fun poll(): MuxFrame? {
        if (end - start < Mux.HEADER_LEN) return null
        val ver = buf[start].toInt() and 0xFF
        if (ver != Mux.VERSION) throw MuxException("mux: версия $ver, ожидалась ${Mux.VERSION}")
        val channel = Channel.of(buf[start + 1].toInt() and 0xFF)
            ?: throw MuxException("mux: неизвестный канал ${buf[start + 1].toInt() and 0xFF}")
        val flags = buf[start + 2].toInt() and 0xFF
        val seq = readU32(start + 3)
        val len = readU32(start + 7)
        if (len > Mux.MAX_PAYLOAD) throw MuxException("mux: payload $len больше предела")
        val total = Mux.HEADER_LEN + len.toInt()
        if (end - start < total) return null
        val payload = buf.copyOfRange(start + Mux.HEADER_LEN, start + total)
        start += total
        return MuxFrame(channel, flags, seq, payload)
    }

    private fun readU32(pos: Int): Long =
        ((buf[pos].toLong() and 0xFF) shl 24) or
            ((buf[pos + 1].toLong() and 0xFF) shl 16) or
            ((buf[pos + 2].toLong() and 0xFF) shl 8) or
            (buf[pos + 3].toLong() and 0xFF)
}

// ---------------------------------------------------------------- protobuf v0

/** Минимальный protobuf: только varint и length-delimited — этого хватает схеме v0. */
internal object Pb {
    fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val low = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(low)
                return
            }
            out.write(low or 0x80)
        }
    }

    fun readVarint(data: ByteArray, pos: Int, limit: Int): Pair<Long, Int>? {
        var shift = 0
        var result = 0L
        var i = pos
        while (i < limit && shift < 64) {
            val b = data[i].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            i++
            if (b and 0x80 == 0) return result to i
            shift += 7
        }
        return null
    }
}

class Envelope(
    val kind: Kind,
    val requestId: Long,
    val nonce: Long,
    val capabilities: List<String>,
) {
    enum class Kind { HELLO, PING, PONG, OTHER }
}

object EnvelopeCodec {
    private const val VER = 1L
    private const val FIELD_VER = 1
    private const val FIELD_REQUEST_ID = 2
    private const val FIELD_HELLO = 10
    private const val FIELD_PING = 11
    private const val FIELD_PONG = 12

    /**
     * Envelope { ver = 1, hello { agent_version, capabilities } } — стартовое
     * сообщение агента (`crates/session/control.rs`).
     */
    fun hello(agentVersion: String, capabilities: List<String>): ByteArray {
        val inner = ByteArrayOutputStream()
        writeString(inner, 1, agentVersion)
        for (cap in capabilities) writeString(inner, 2, cap)

        val out = ByteArrayOutputStream()
        out.write(0x08)
        Pb.writeVarint(out, VER)
        out.write((FIELD_HELLO shl 3) or 2)
        Pb.writeVarint(out, inner.size().toLong())
        out.write(inner.toByteArray())
        return out.toByteArray()
    }

    /** Ответ на Ping: тот же request_id и nonce (`crates/session/control.rs`). */
    fun pong(requestId: Long, nonce: Long): ByteArray {
        val inner = ByteArrayOutputStream()
        inner.write(0x08)
        Pb.writeVarint(inner, nonce)

        val out = ByteArrayOutputStream()
        out.write(0x08)
        Pb.writeVarint(out, VER)
        out.write(0x10)
        Pb.writeVarint(out, requestId)
        out.write((FIELD_PONG shl 3) or 2)
        Pb.writeVarint(out, inner.size().toLong())
        out.write(inner.toByteArray())
        return out.toByteArray()
    }

    private fun writeString(out: ByteArrayOutputStream, field: Int, value: String) {
        val raw = value.toByteArray(Charsets.UTF_8)
        out.write((field shl 3) or 2)
        Pb.writeVarint(out, raw.size.toLong())
        out.write(raw)
    }

    /** Envelope { ver = 1, request_id, ping { nonce = request_id } }. */
    fun ping(requestId: Long): ByteArray {
        val inner = ByteArrayOutputStream()
        inner.write(0x08)
        Pb.writeVarint(inner, requestId)

        val out = ByteArrayOutputStream()
        out.write(0x08)
        Pb.writeVarint(out, VER)
        out.write(0x10)
        Pb.writeVarint(out, requestId)
        out.write((FIELD_PING shl 3) or 2)
        Pb.writeVarint(out, inner.size().toLong())
        out.write(inner.toByteArray())
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Envelope? {
        var pos = 0
        var requestId = 0L
        var kind = Envelope.Kind.OTHER
        var nonce = 0L
        var caps: List<String> = emptyList()
        while (pos < data.size) {
            val tagRes = Pb.readVarint(data, pos, data.size) ?: return null
            val tag = tagRes.first
            pos = tagRes.second
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (wire) {
                0 -> {
                    val r = Pb.readVarint(data, pos, data.size) ?: return null
                    pos = r.second
                    if (field == FIELD_REQUEST_ID) requestId = r.first
                }
                2 -> {
                    val r = Pb.readVarint(data, pos, data.size) ?: return null
                    val len = r.first.toInt()
                    pos = r.second
                    if (len < 0 || pos + len > data.size) return null
                    val payload = data.copyOfRange(pos, pos + len)
                    pos += len
                    when (field) {
                        FIELD_HELLO -> {
                            kind = Envelope.Kind.HELLO
                            caps = parseHello(payload)
                        }
                        FIELD_PING -> {
                            kind = Envelope.Kind.PING
                            nonce = firstVarintField(payload, 1)
                        }
                        FIELD_PONG -> {
                            kind = Envelope.Kind.PONG
                            nonce = firstVarintField(payload, 1)
                        }
                    }
                }
                5 -> pos += 4
                1 -> pos += 8
                else -> return null
            }
            if (pos > data.size) return null
        }
        return Envelope(kind, requestId, nonce, caps)
    }

    private fun firstVarintField(payload: ByteArray, field: Int): Long {
        if (payload.isEmpty()) return 0
        val tag = Pb.readVarint(payload, 0, payload.size) ?: return 0
        if ((tag.first ushr 3).toInt() != field) return 0
        return Pb.readVarint(payload, tag.second, payload.size)?.first ?: 0
    }

    private fun parseHello(payload: ByteArray): List<String> {
        val caps = ArrayList<String>()
        var pos = 0
        while (pos < payload.size) {
            val tag = Pb.readVarint(payload, pos, payload.size) ?: break
            pos = tag.second
            val field = (tag.first ushr 3).toInt()
            val wire = (tag.first and 0x7L).toInt()
            if (wire == 0) {
                pos = Pb.readVarint(payload, pos, payload.size)?.second ?: break
            } else if (wire == 2) {
                val lenRes = Pb.readVarint(payload, pos, payload.size) ?: break
                pos = lenRes.second
                val n = lenRes.first.toInt()
                if (n < 0 || pos + n > payload.size) break
                if (field == 2) caps.add(String(payload, pos, n, Charsets.UTF_8))
                pos += n
            } else {
                break
            }
        }
        return caps
    }
}

// ---------------------------------------------------------------- meta

object Meta {
    const val MAGIC = 0xAA
    const val SESSION_INFO = 1
    const val SWITCH = 2
    const val MONITORS = 3
    const val CLIP = 4
    const val CURSOR_IMG = 5
    const val VIDEO_OFF = 6
}

data class SessionInfo(
    val outX: Int,
    val outY: Int,
    val outW: Int,
    val outH: Int,
    val virtX: Int,
    val virtY: Int,
    val virtW: Int,
    val virtH: Int,
    val active: Int,
)

data class Monitor(val index: Int, val width: Int, val height: Int)

data class CursorState(
    val x: Int,
    val y: Int,
    val visible: Boolean,
    val kind: Int,
)

class CursorImage(
    val w: Int,
    val h: Int,
    val hotX: Int,
    val hotY: Int,
    val kind: Int,
    val rgba: ByteArray,
)

object MetaCodec {
    fun isMeta(payload: ByteArray): Boolean =
        payload.isNotEmpty() && (payload[0].toInt() and 0xFF) == Meta.MAGIC

    fun parseSessionInfo(p: ByteArray): SessionInfo? {
        if (p.size != 18 && p.size != 20) return null
        if (!isMeta(p) || (p[1].toInt() and 0xFF) != Meta.SESSION_INFO) return null
        return SessionInfo(
            outX = i16(p, 2),
            outY = i16(p, 4),
            outW = u16(p, 6),
            outH = u16(p, 8),
            virtX = i16(p, 10),
            virtY = i16(p, 12),
            virtW = i16(p, 14),
            virtH = i16(p, 16),
            active = if (p.size == 20) u16(p, 18) else 0,
        )
    }

    fun parseMonitors(p: ByteArray): List<Monitor>? {
        if (p.size < 3) return null
        if (!isMeta(p) || (p[1].toInt() and 0xFF) != Meta.MONITORS) return null
        val count = p[2].toInt() and 0xFF
        if (p.size != 3 + count * 6) return null
        return (0 until count).map { i ->
            val o = 3 + i * 6
            Monitor(u16(p, o), u16(p, o + 2), u16(p, o + 4))
        }
    }

    fun parseClip(p: ByteArray): String? {
        if (p.size < 2) return null
        if (!isMeta(p) || (p[1].toInt() and 0xFF) != Meta.CLIP) return null
        if (p.size > 2 + 128 * 1024) return null
        return String(p, 2, p.size - 2, Charsets.UTF_8)
    }

    fun parseCursor(p: ByteArray): CursorState? {
        if (p.size < 5) return null
        return CursorState(
            x = u16(p, 0),
            y = u16(p, 2),
            visible = p[4].toInt() != 0,
            kind = if (p.size >= 6) p[5].toInt() and 0xFF else 0,
        )
    }

    fun parseCursorImage(p: ByteArray): CursorImage? {
        if (p.size < 11) return null
        if (!isMeta(p) || (p[1].toInt() and 0xFF) != Meta.CURSOR_IMG) return null
        val w = u16(p, 2)
        val h = u16(p, 4)
        if (w == 0 || h == 0 || w > 128 || h > 128) return null
        val need = w * h * 4
        if (p.size < 11 + need) return null
        return CursorImage(w, h, i16(p, 6), i16(p, 8), p[10].toInt() and 0xFF, p.copyOfRange(11, 11 + need))
    }

    /** `AA 01` + 20 байт: область захвата, виртуальный стол, активный монитор. */
    fun sessionInfoPayload(info: SessionInfo): ByteArray {
        val p = ByteArray(20)
        p[0] = Meta.MAGIC.toByte()
        p[1] = Meta.SESSION_INFO.toByte()
        putU16(p, 2, info.outX)
        putU16(p, 4, info.outY)
        putU16(p, 6, info.outW)
        putU16(p, 8, info.outH)
        putU16(p, 10, info.virtX)
        putU16(p, 12, info.virtY)
        putU16(p, 14, info.virtW)
        putU16(p, 16, info.virtH)
        putU16(p, 18, info.active)
        return p
    }

    /** `AA 03` + count + (idx, w, h) — список мониторов. */
    fun monitorsPayload(monitors: List<Monitor>): ByteArray {
        val p = ByteArray(3 + monitors.size * 6)
        p[0] = Meta.MAGIC.toByte()
        p[1] = Meta.MONITORS.toByte()
        p[2] = (monitors.size and 0xFF).toByte()
        for ((i, monitor) in monitors.withIndex()) {
            val o = 3 + i * 6
            putU16(p, o, monitor.index)
            putU16(p, o + 2, monitor.width)
            putU16(p, o + 4, monitor.height)
        }
        return p
    }

    fun switchPayload(index: Int): ByteArray = byteArrayOf(
        Meta.MAGIC.toByte(),
        Meta.SWITCH.toByte(),
        ((index ushr 8) and 0xFF).toByte(),
        (index and 0xFF).toByte(),
    )

    fun clipPayload(text: String): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        val out = ByteArray(2 + raw.size)
        out[0] = Meta.MAGIC.toByte()
        out[1] = Meta.CLIP.toByte()
        System.arraycopy(raw, 0, out, 2, raw.size)
        return out
    }

    private fun u16(p: ByteArray, i: Int): Int =
        ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)

    private fun i16(p: ByteArray, i: Int): Int = u16(p, i).toShort().toInt()

    private fun putU16(p: ByteArray, i: Int, value: Int) {
        p[i] = ((value ushr 8) and 0xFF).toByte()
        p[i + 1] = (value and 0xFF).toByte()
    }
}

// ---------------------------------------------------------------- ввод

sealed class InputEvent {
    data class Move(val x: Int, val y: Int) : InputEvent()

    data class Button(val btn: Int, val down: Boolean, val x: Int, val y: Int) : InputEvent()

    data class Wheel(val dx: Int, val dy: Int, val x: Int, val y: Int) : InputEvent()

    data class Key(val vk: Int, val down: Boolean) : InputEvent()
}

object InputCodec {
    /** `[count u16 BE][tag + поля]` — формат `crates/session/input.rs`. */
    fun pack(events: List<InputEvent>): ByteArray {
        val out = ByteArrayOutputStream(2 + events.size * 9)
        out.write((events.size ushr 8) and 0xFF)
        out.write(events.size and 0xFF)
        for (event in events) {
            when (event) {
                is InputEvent.Move -> {
                    out.write(1)
                    writeU16(out, event.x)
                    writeU16(out, event.y)
                }
                is InputEvent.Button -> {
                    out.write(2)
                    out.write(event.btn)
                    out.write(if (event.down) 1 else 0)
                    writeU16(out, event.x)
                    writeU16(out, event.y)
                }
                is InputEvent.Wheel -> {
                    out.write(3)
                    writeU16(out, event.dx and 0xFFFF)
                    writeU16(out, event.dy and 0xFFFF)
                    writeU16(out, event.x)
                    writeU16(out, event.y)
                }
                is InputEvent.Key -> {
                    out.write(4)
                    writeU16(out, event.vk)
                    out.write(if (event.down) 1 else 0)
                }
            }
        }
        return out.toByteArray()
    }

    /** Подряд идущие Move схлопываются в последний — как во вьюере на Rust. */
    fun coalesce(events: List<InputEvent>): List<InputEvent> {
        val out = ArrayList<InputEvent>(events.size)
        for (event in events) {
            val last = out.lastOrNull()
            if (event is InputEvent.Move && last is InputEvent.Move) {
                out[out.size - 1] = event
            } else {
                out.add(event)
            }
        }
        return out
    }

    /**
     * Разбор пачки от вьюера (агентская сторона). Строго по длинам тел,
     * как в `crates/session/input.rs`: нехватка байт или неизвестный тег —
     * вся пачка отбрасывается (возвращается null).
     */
    fun parse(payload: ByteArray): List<InputEvent>? {
        if (payload.size < 2) return null
        val count = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        var pos = 2
        val events = ArrayList<InputEvent>(count)
        repeat(count) {
            if (pos >= payload.size) return null
            val tag = payload[pos].toInt() and 0xFF
            pos++
            when (tag) {
                1 -> {
                    if (pos + 4 > payload.size) return null
                    events.add(InputEvent.Move(u16(payload, pos), u16(payload, pos + 2)))
                    pos += 4
                }
                2 -> {
                    if (pos + 6 > payload.size) return null
                    events.add(
                        InputEvent.Button(
                            btn = payload[pos].toInt() and 0xFF,
                            down = (payload[pos + 1].toInt() and 0xFF) != 0,
                            x = u16(payload, pos + 2),
                            y = u16(payload, pos + 4),
                        ),
                    )
                    pos += 6
                }
                3 -> {
                    if (pos + 8 > payload.size) return null
                    events.add(
                        InputEvent.Wheel(
                            dx = u16(payload, pos).toShort().toInt(),
                            dy = u16(payload, pos + 2).toShort().toInt(),
                            x = u16(payload, pos + 4),
                            y = u16(payload, pos + 6),
                        ),
                    )
                    pos += 8
                }
                4 -> {
                    if (pos + 3 > payload.size) return null
                    events.add(
                        InputEvent.Key(
                            vk = u16(payload, pos),
                            down = (payload[pos + 2].toInt() and 0xFF) != 0,
                        ),
                    )
                    pos += 3
                }
                else -> return null
            }
        }
        return events
    }

    private fun u16(p: ByteArray, i: Int): Int =
        ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}
