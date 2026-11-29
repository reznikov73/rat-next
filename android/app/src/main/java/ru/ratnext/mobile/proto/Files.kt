package ru.ratnext.mobile.proto

import java.io.ByteArrayOutputStream

/**
 * Канал «Файлы» — повторяет `crates/session/files.rs` (Rat Next).
 *
 * Все многобайтовые поля big-endian, строки — `u16` длина в байтах + UTF-8.
 * Формат кадра — обычный mux-кадр канала [Channel.FILES], поэтому запросы
 * и ответы кодируются здесь и уходят/приходят целиком.
 */

data class RemoteEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,
)

/** Виды сообщений канала Files (`files::kind`). */
object FilesKind {
    const val LIST_REQ = 1
    const val LIST_RESP = 2
    const val MKDIR_REQ = 3
    const val OK_RESP = 4
    const val RENAME_REQ = 5
    const val DELETE_REQ = 6
    const val DRIVES_REQ = 7
    const val DRIVES_RESP = 8
    const val READ_OPEN = 9
    const val READ_OPEN_RESP = 10
    const val CREDIT = 11
    const val DATA = 12
    const val READ_CANCEL = 14
    const val WRITE_OPEN = 15
    const val WRITE_OPEN_RESP = 16
    const val WRITE_CLOSE = 17
    const val WRITE_CLOSE_RESP = 18
    const val WRITE_ABORT = 19
    const val SERV_ERROR = 20
    const val FSINFO_REQ = 21
    const val FSINFO_RESP = 22
}

/** Коды статуса ответов (`files::st`). */
object FileStatus {
    const val OK = 0
    const val NOT_FOUND = 1
    const val DENIED = 2
    const val EXISTS = 3
    const val IO_ERR = 4
    const val BAD_REQ = 5

    fun text(code: Int): String = when (code) {
        OK -> "ок"
        NOT_FOUND -> "не найдено"
        DENIED -> "нет доступа"
        EXISTS -> "уже существует"
        IO_ERR -> "ошибка ввода-вывода"
        BAD_REQ -> "неверный запрос"
        else -> "код $code"
    }
}

object FilesCodec {
    /** Размер чанка передачи и начальное окно кредитов — как в files.rs. */
    const val CHUNK = 256 * 1024
    const val WINDOW = 16

    // ---------------------------------------------------------------- запросы

    fun listReq(id: Int, path: String): ByteArray = idPath(FilesKind.LIST_REQ, id, path)

    fun mkdirReq(id: Int, path: String): ByteArray = idPath(FilesKind.MKDIR_REQ, id, path)

    fun deleteReq(id: Int, path: String): ByteArray = idPath(FilesKind.DELETE_REQ, id, path)

    fun renameReq(id: Int, old: String, new: String): ByteArray {
        val out = ByteArrayOutputStream(16)
        out.u8(FilesKind.RENAME_REQ)
        out.u32(id)
        out.str(old)
        out.str(new)
        return out.toByteArray()
    }

    fun drivesReq(id: Int): ByteArray = tidOnly(FilesKind.DRIVES_REQ, id)

    fun fsInfoReq(id: Int, path: String): ByteArray = idPath(FilesKind.FSINFO_REQ, id, path)

    fun readOpen(tid: Int, path: String): ByteArray = idPath(FilesKind.READ_OPEN, tid, path)

    fun readCancel(tid: Int): ByteArray = tidOnly(FilesKind.READ_CANCEL, tid)

    fun credit(tid: Int, chunks: Int): ByteArray {
        val out = ByteArrayOutputStream(7)
        out.u8(FilesKind.CREDIT)
        out.u32(tid)
        out.u16(chunks)
        return out.toByteArray()
    }

    fun writeOpen(tid: Int, path: String, size: Long, overwrite: Boolean): ByteArray {
        val out = ByteArrayOutputStream(16 + path.length)
        out.u8(FilesKind.WRITE_OPEN)
        out.u32(tid)
        out.str(path)
        out.u64(size)
        out.u8(if (overwrite) 1 else 0)
        return out.toByteArray()
    }

    fun writeClose(tid: Int, mtime: Long): ByteArray {
        val out = ByteArrayOutputStream(13)
        out.u8(FilesKind.WRITE_CLOSE)
        out.u32(tid)
        out.u64(mtime)
        return out.toByteArray()
    }

    fun writeAbort(tid: Int): ByteArray = tidOnly(FilesKind.WRITE_ABORT, tid)

    fun data(tid: Int, offset: Long, bytes: ByteArray, length: Int): ByteArray {
        val out = ByteArrayOutputStream(17 + length)
        out.u8(FilesKind.DATA)
        out.u32(tid)
        out.u64(offset)
        out.u32(length)
        out.write(bytes, 0, length)
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- ответы

    fun kindOf(payload: ByteArray): Int = if (payload.isEmpty()) -1 else payload[0].toInt() and 0xFF

    fun parseList(payload: ByteArray): Triple<Int, Int, List<RemoteEntry>>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.LIST_RESP) return null
        val id = r.u32()
        val status = r.u8()
        val count = r.u32()
        if (count < 0 || count > 200_000) return null
        val entries = ArrayList<RemoteEntry>(count.coerceAtMost(4096))
        repeat(count) {
            val flags = r.u8()
            val size = r.u64()
            val mtime = r.u64()
            val name = r.str()
            entries.add(RemoteEntry(name, flags and 1 != 0, size, mtime))
        }
        Triple(id, status, entries)
    }.getOrNull()

    fun parseOk(payload: ByteArray): Triple<Int, Int, String>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.OK_RESP) return null
        Triple(r.u32(), r.u8(), r.str())
    }.getOrNull()

    fun parseDrives(payload: ByteArray): Pair<Int, List<String>>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.DRIVES_RESP) return null
        val id = r.u32()
        val count = r.u8()
        val list = ArrayList<String>(count)
        repeat(count) { list.add(r.str()) }
        id to list
    }.getOrNull()

    fun parseFsInfo(payload: ByteArray): Triple<Int, Int, Pair<Long, Long>>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.FSINFO_RESP) return null
        val id = r.u32()
        val status = r.u8()
        val free = r.u64()
        val total = r.u64()
        Triple(id, status, free to total)
    }.getOrNull()

    fun parseReadOpenResp(payload: ByteArray): Pair<Int, Pair<Int, Long>>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.READ_OPEN_RESP) return null
        val tid = r.u32()
        val status = r.u8()
        val size = r.u64()
        r.u64() // mtime — клиенту пока не нужен
        tid to (status to size)
    }.getOrNull()

    fun parseData(payload: ByteArray): Triple<Int, Long, ByteArray>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.DATA) return null
        val tid = r.u32()
        val offset = r.u64()
        val length = r.u32()
        if (length < 0 || length > r.left()) return null
        Triple(tid, offset, r.bytes(length))
    }.getOrNull()

    fun parseCredit(payload: ByteArray): Pair<Int, Int>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.CREDIT) return null
        r.u32() to r.u16()
    }.getOrNull()

    fun parseWriteOpenResp(payload: ByteArray): Pair<Int, Int>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.WRITE_OPEN_RESP) return null
        r.u32() to r.u8()
    }.getOrNull()

    fun parseWriteCloseResp(payload: ByteArray): Pair<Int, Int>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.WRITE_CLOSE_RESP) return null
        r.u32() to r.u8()
    }.getOrNull()

    fun parseServError(payload: ByteArray): Pair<Int, String>? = runCatching {
        val r = Rd(payload)
        if (r.u8() != FilesKind.SERV_ERROR) return null
        r.u32() to r.str()
    }.getOrNull()

    // ---------------------------------------------------------------- служебное

    private fun idPath(kind: Int, id: Int, path: String): ByteArray {
        val out = ByteArrayOutputStream(8 + path.length)
        out.u8(kind)
        out.u32(id)
        out.str(path)
        return out.toByteArray()
    }

    private fun tidOnly(kind: Int, tid: Int): ByteArray {
        val out = ByteArrayOutputStream(5)
        out.u8(kind)
        out.u32(tid)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.u8(value: Int) {
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.u16(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.u32(value: Int) {
        u16((value ushr 16) and 0xFFFF)
        u16(value and 0xFFFF)
    }

    private fun ByteArrayOutputStream.u64(value: Long) {
        u32((value ushr 32).toInt())
        u32(value.toInt())
    }

    private fun ByteArrayOutputStream.str(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        u16(bytes.size)
        write(bytes)
    }

    /** Читатель с проверкой границ: битый кадр не должен ронять сессию. */
    private class Rd(private val data: ByteArray) {
        private var pos = 0

        fun left(): Int = data.size - pos

        fun u8(): Int {
            require(left() >= 1)
            return data[pos++].toInt() and 0xFF
        }

        fun u16(): Int = (u8() shl 8) or u8()

        fun u32(): Int = (u16() shl 16) or u16()

        fun u64(): Long = (u32().toLong() shl 32) or (u32().toLong() and 0xFFFFFFFFL)

        fun bytes(count: Int): ByteArray {
            require(count >= 0 && left() >= count)
            val out = data.copyOfRange(pos, pos + count)
            pos += count
            return out
        }

        fun str(): String {
            val size = u16()
            require(left() >= size)
            val out = String(data, pos, size, Charsets.UTF_8)
            pos += size
            return out
        }
    }
}
