package ru.ratnext.mobile.session

import ru.ratnext.mobile.proto.FileStatus
import ru.ratnext.mobile.proto.FilesCodec
import ru.ratnext.mobile.proto.FilesKind
import ru.ratnext.mobile.proto.RemoteEntry
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Клиент канала «Файлы»: список каталогов, диски, mkdir/rename/delete,
 * скачивание и загрузка по окну кредитов (см. `crates/session/files.rs`).
 *
 * Кадры приходят с сетевого потока, дисковые операции идут в отдельном
 * потоке `rat-files` — чтение сессии не блокируется записью файла.
 */
class FilesClient(private val send: (ByteArray) -> Unit) {

    interface Listener {
        fun onProgress(name: String, done: Long, total: Long)
        fun onTransferred(name: String, ok: Boolean, message: String)
    }

    @Volatile
    var listener: Listener? = null

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rat-files").apply { isDaemon = true }
    }
    private val ids = AtomicInteger(1)
    private val tids = AtomicInteger(1)
    private val lock = Any()

    private val listWaiters = HashMap<Int, (Int, List<RemoteEntry>) -> Unit>()
    private val okWaiters = HashMap<Int, (Int, String) -> Unit>()
    private val drivesWaiters = HashMap<Int, (List<String>) -> Unit>()
    private val fsInfoWaiters = HashMap<Int, (Int, Long, Long) -> Unit>()
    private val downloads = HashMap<Int, Download>()
    private val uploads = HashMap<Int, Upload>()

    private class Download(val name: String, val file: File) {
        var total = 0L
        var raf: RandomAccessFile? = null
        var done = 0L
    }

    private class Upload(
        val name: String,
        val size: Long,
        val input: InputStream,
    ) {
        var sent = 0L
        var credits = 0
        var opened = false
        var closing = false
    }

    // ---------------------------------------------------------------- запросы

    fun list(path: String, callback: (Int, List<RemoteEntry>) -> Unit) {
        val id = ids.getAndIncrement()
        synchronized(lock) { listWaiters[id] = callback }
        send(FilesCodec.listReq(id, path))
    }

    fun mkdir(path: String, callback: (Int, String) -> Unit) {
        val id = ids.getAndIncrement()
        synchronized(lock) { okWaiters[id] = callback }
        send(FilesCodec.mkdirReq(id, path))
    }

    fun rename(oldPath: String, newPath: String, callback: (Int, String) -> Unit) {
        val id = ids.getAndIncrement()
        synchronized(lock) { okWaiters[id] = callback }
        send(FilesCodec.renameReq(id, oldPath, newPath))
    }

    fun delete(path: String, callback: (Int, String) -> Unit) {
        val id = ids.getAndIncrement()
        synchronized(lock) { okWaiters[id] = callback }
        send(FilesCodec.deleteReq(id, path))
    }

    fun drives(callback: (List<String>) -> Unit) {
        val id = ids.getAndIncrement()
        synchronized(lock) { drivesWaiters[id] = callback }
        send(FilesCodec.drivesReq(id))
    }

    fun fsInfo(path: String, callback: (Int, Long, Long) -> Unit) {
        val id = ids.getAndIncrement()
        synchronized(lock) { fsInfoWaiters[id] = callback }
        send(FilesCodec.fsInfoReq(id, path))
    }

    // ---------------------------------------------------------------- передача

    /** Скачать удалённый файл в локальный [target] (перезаписывается). */
    fun download(path: String, name: String, target: File) {
        val tid = tids.getAndIncrement()
        synchronized(lock) { downloads[tid] = Download(name, target) }
        send(FilesCodec.readOpen(tid, path))
    }

    /** Залить локальный поток в удалённый путь [remotePath]. */
    fun upload(name: String, size: Long, input: InputStream, remotePath: String) {
        val tid = tids.getAndIncrement()
        synchronized(lock) { uploads[tid] = Upload(name, size, input) }
        send(FilesCodec.writeOpen(tid, remotePath, size, true))
    }

    /** Сессия закончилась: всё незавершённое закрываем. */
    fun cancelAll() {
        val oldDownloads: List<Download>
        val oldUploads: List<Upload>
        synchronized(lock) {
            oldDownloads = downloads.values.toList()
            oldUploads = uploads.values.toList()
            downloads.clear()
            uploads.clear()
            listWaiters.clear()
            okWaiters.clear()
            drivesWaiters.clear()
            fsInfoWaiters.clear()
        }
        for (d in oldDownloads) runCatching { d.raf?.close() }
        for (u in oldUploads) runCatching { u.input.close() }
    }

    // ---------------------------------------------------------------- приём

    fun handleFrame(payload: ByteArray) {
        when (FilesCodec.kindOf(payload)) {
            FilesKind.LIST_RESP -> {
                val parsed = FilesCodec.parseList(payload) ?: return
                val waiter = synchronized(lock) { listWaiters.remove(parsed.first) } ?: return
                waiter(parsed.second, parsed.third)
            }

            FilesKind.OK_RESP -> {
                val parsed = FilesCodec.parseOk(payload) ?: return
                val waiter = synchronized(lock) { okWaiters.remove(parsed.first) } ?: return
                waiter(parsed.second, parsed.third)
            }

            FilesKind.DRIVES_RESP -> {
                val parsed = FilesCodec.parseDrives(payload) ?: return
                val waiter = synchronized(lock) { drivesWaiters.remove(parsed.first) } ?: return
                waiter(parsed.second)
            }

            FilesKind.FSINFO_RESP -> {
                val parsed = FilesCodec.parseFsInfo(payload) ?: return
                val waiter = synchronized(lock) { fsInfoWaiters.remove(parsed.first) } ?: return
                waiter(parsed.second, parsed.third.first, parsed.third.second)
            }

            FilesKind.READ_OPEN_RESP -> onReadOpen(payload)
            FilesKind.DATA -> onData(payload)
            FilesKind.CREDIT -> onCredit(payload)
            FilesKind.WRITE_OPEN_RESP -> onWriteOpen(payload)
            FilesKind.WRITE_CLOSE_RESP -> onWriteClose(payload)
            FilesKind.SERV_ERROR -> {
                val parsed = FilesCodec.parseServError(payload) ?: return
                failTransfer(parsed.first, parsed.second)
            }
        }
    }

    private fun onReadOpen(payload: ByteArray) {
        val parsed = FilesCodec.parseReadOpenResp(payload) ?: return
        val tid = parsed.first
        val status = parsed.second.first
        val size = parsed.second.second
        val download = synchronized(lock) { downloads[tid] } ?: return
        if (status != FileStatus.OK) {
            finishDownload(tid, false, "открытие: ${FileStatus.text(status)}")
            return
        }
        if (size == 0L) {
            runCatching { download.file.createNewFile() }
            finishDownload(tid, true, "")
            return
        }
        download.total = size
        io.execute {
            try {
                val raf = RandomAccessFile(download.file, "rw")
                raf.setLength(size)
                download.raf = raf
                listener?.onProgress(download.name, 0, size)
                send(FilesCodec.credit(tid, FilesCodec.WINDOW))
            } catch (e: Exception) {
                finishDownload(tid, false, e.message ?: "не открыть файл")
            }
        }
    }

    private fun onData(payload: ByteArray) {
        val parsed = FilesCodec.parseData(payload) ?: return
        val tid = parsed.first
        val offset = parsed.second
        val bytes = parsed.third
        io.execute {
            val download = synchronized(lock) { downloads[tid] } ?: return@execute
            try {
                val raf = download.raf ?: RandomAccessFile(download.file, "rw").also {
                    it.setLength(download.total)
                    download.raf = it
                }
                raf.seek(offset)
                raf.write(bytes)
                download.done = maxOf(download.done, offset + bytes.size)
                listener?.onProgress(download.name, download.done, download.total)
                if (download.done >= download.total) {
                    finishDownload(tid, true, "")
                } else {
                    // Окно держим полным: один кредит на принятый чанк.
                    send(FilesCodec.credit(tid, 1))
                }
            } catch (e: Exception) {
                finishDownload(tid, false, e.message ?: "запись файла")
            }
        }
    }

    private fun onCredit(payload: ByteArray) {
        val parsed = FilesCodec.parseCredit(payload) ?: return
        val tid = parsed.first
        synchronized(lock) {
            val upload = uploads[tid] ?: return
            upload.credits += parsed.second
        }
        io.execute { pumpUpload(tid) }
    }

    private fun onWriteOpen(payload: ByteArray) {
        val parsed = FilesCodec.parseWriteOpenResp(payload) ?: return
        val tid = parsed.first
        val status = parsed.second
        val upload = synchronized(lock) { uploads[tid] } ?: return
        if (status != FileStatus.OK) {
            finishUpload(tid, false, "открытие: ${FileStatus.text(status)}")
            return
        }
        synchronized(lock) { upload.opened = true }
        if (upload.size == 0L) {
            send(FilesCodec.writeClose(tid, nowSeconds()))
            return
        }
        io.execute { pumpUpload(tid) }
    }

    private fun onWriteClose(payload: ByteArray) {
        val parsed = FilesCodec.parseWriteCloseResp(payload) ?: return
        val status = parsed.second
        finishUpload(parsed.first, status == FileStatus.OK, FileStatus.text(status))
    }

    /** Качает данные в пределах выданных кредитов; порядок офсетов обязателен. */
    private fun pumpUpload(tid: Int) {
        var closeSent = false
        while (true) {
            val upload = synchronized(lock) { uploads[tid] } ?: return
            val credits: Int
            val opened: Boolean
            synchronized(lock) {
                credits = upload.credits
                opened = upload.opened
            }
            if (!opened) return
            if (upload.sent >= upload.size) {
                if (!closeSent) {
                    synchronized(lock) {
                        if (upload.closing) return
                        upload.closing = true
                    }
                    closeSent = true
                    send(FilesCodec.writeClose(tid, nowSeconds()))
                }
                return
            }
            if (credits <= 0) return
            val want = minOf(FilesCodec.CHUNK.toLong(), upload.size - upload.sent).toInt()
            val buffer = ByteArray(want)
            var read = 0
            try {
                while (read < want) {
                    val n = upload.input.read(buffer, read, want - read)
                    if (n < 0) break
                    read += n
                }
            } catch (e: Exception) {
                finishUpload(tid, false, e.message ?: "чтение файла")
                return
            }
            if (read <= 0) {
                finishUpload(tid, false, "файл короче заявленного размера")
                return
            }
            send(FilesCodec.data(tid, upload.sent, buffer, read))
            synchronized(lock) { upload.credits-- }
            upload.sent += read
            listener?.onProgress(upload.name, upload.sent, upload.size)
        }
    }

    private fun failTransfer(tid: Int, message: String) {
        val hasDownload = synchronized(lock) { downloads.containsKey(tid) }
        if (hasDownload) {
            finishDownload(tid, false, message)
            return
        }
        if (synchronized(lock) { uploads.containsKey(tid) }) {
            finishUpload(tid, false, message)
        }
    }

    private fun finishDownload(tid: Int, ok: Boolean, message: String) {
        val download = synchronized(lock) { downloads.remove(tid) } ?: return
        runCatching { download.raf?.close() }
        if (!ok) {
            send(FilesCodec.readCancel(tid))
            runCatching { download.file.delete() }
        }
        listener?.onTransferred(download.name, ok, message)
    }

    private fun finishUpload(tid: Int, ok: Boolean, message: String) {
        val upload = synchronized(lock) { uploads.remove(tid) } ?: return
        runCatching { upload.input.close() }
        if (!ok) send(FilesCodec.writeAbort(tid))
        listener?.onTransferred(upload.name, ok, message)
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000
}
