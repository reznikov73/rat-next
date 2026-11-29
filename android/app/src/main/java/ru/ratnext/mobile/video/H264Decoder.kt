package ru.ratnext.mobile.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Декодер H.264 в Surface через MediaCodec (аппаратный, если есть).
 *
 * Агент отдаёт Annex-B поток (см. `crates/session/frame.rs`): 16 байт мета
 * (frame_id, ts) уже срезаны вызывающим. SPS/PPS приходят в полосе перед
 * ключевыми кадрами — из них собираются `csd-0`/`csd-1`, а по SPS считается
 * реальный размер кадра (он может отличаться от размера монитора).
 */
class H264Decoder(
    private val surface: Surface,
    private val onSize: (Int, Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var hintWidth = 1920
    private var hintHeight = 1080
    private var framesWithoutCsd = 0

    var framesDecoded = 0L
        private set

    /** Сколько кадров реально дошло до экрана — это и есть fps оператора. */
    var framesRendered = 0L
        private set

    var framesDropped = 0L
        private set

    fun setSizeHint(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            hintWidth = width
            hintHeight = height
        }
    }

    /** Возвращает false, если кадр не удалось отдать декодеру (ссылки потеряны). */
    /** Возвращает код результата: [FEED_OK], [FEED_NEED_CSD] или [FEED_DROPPED]. */
    fun feed(data: ByteArray, offset: Int, length: Int, ptsUs: Long, keyframe: Boolean): Int {
        if (length <= 0) return FEED_OK
        if (keyframe || sps == null || pps == null) {
            updateParameterSets(data, offset, length)
        }
        val hasCsd = sps != null && pps != null
        if (!hasCsd && codec == null && ++framesWithoutCsd > WAIT_CSD_FRAMES) {
            Log.w(TAG, "SPS/PPS не пришли — пробуем декодировать без csd")
            configure(hintWidth, hintHeight)
        }
        if (!hasCsd && codec == null) {
            framesDropped++
            // Ждём параметры потока — это не потеря ссылок, замораживать картинку незачем.
            return FEED_NEED_CSD
        }
        if (codec == null && !configure(hintWidth, hintHeight)) return FEED_DROPPED
        val decoder = codec ?: return FEED_DROPPED

        var index = -1
        var attempt = 0
        while (attempt < 4) {
            index = decoder.dequeueInputBuffer(2000)
            if (index >= 0) break
            attempt++
        }
        if (index < 0) {
            framesDropped++
            return FEED_DROPPED
        }
        val buffer = decoder.getInputBuffer(index)
        if (buffer == null) {
            framesDropped++
            return FEED_DROPPED
        }
        buffer.clear()
        if (buffer.capacity() < length) {
            framesDropped++
            decoder.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return FEED_DROPPED
        }
        buffer.put(data, offset, length)
        decoder.queueInputBuffer(index, 0, length, ptsUs, 0)
        drain(decoder)
        framesDecoded++
        return FEED_OK
    }

    fun release() {
        releaseCodec()
        sps = null
        pps = null
    }

    /**
     * Сброс без потери параметров: после обрыва связи поток агента начинается
     * заново, ссылки декодера недействительны — кодек надо поднять заново,
     * а SPS/PPS можно сохранить (они же и придут с ближайшим IDR).
     */
    fun reset() {
        releaseCodec()
    }

    private fun updateParameterSets(data: ByteArray, offset: Int, length: Int) {
        val hadCsd = sps != null && pps != null
        val nals = splitNals(data, offset, offset + length)
        for (nal in nals) {
            when (nal.type) {
                7 -> {
                    val next = data.copyOfRange(nal.header, nal.end)
                    val known = sps
                    if (known != null && known.contentEquals(next)) continue
                    sps = next
                }
                8 -> {
                    val next = data.copyOfRange(nal.header, nal.end)
                    val known = pps
                    if (known != null && known.contentEquals(next)) continue
                    pps = next
                }
            }
        }
        val dimensions = sps?.let { parseSpsDimensions(it) }
        val width = dimensions?.first ?: hintWidth
        val height = dimensions?.second ?: hintHeight
        val hasCsd = sps != null && pps != null
        if (hasCsd) framesWithoutCsd = 0
        // Декодер, запущенный без csd, надо пересоздать, как только параметры появились.
        val needRecreate = codec != null &&
            ((!hadCsd && hasCsd) || width != configuredWidth || height != configuredHeight)
        if (needRecreate) releaseCodec()
    }

    private fun configure(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            // csd — с стартовым кодом: так его понимают все аппаратные декодеры.
            sps?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(it))) }
            pps?.let { format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(it))) }
            try {
                format.setInteger("low-latency", 1)
            } catch (_: Exception) {
            }
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
            configuredWidth = width
            configuredHeight = height
            Log.i(TAG, "декодер запущен ${width}x$height, csd: ${sps?.size ?: 0}/${pps?.size ?: 0} байт")
            true
        } catch (e: Exception) {
            Log.e(TAG, "декодер не запустился", e)
            onError("декодер: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(info, 0)
            } catch (e: Exception) {
                Log.e(TAG, "ошибка вывода декодера", e)
                onError("декодер: ${e.message ?: e.javaClass.simpleName}")
                releaseCodec()
                return
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                val w = format.getInteger("width")
                val h = format.getInteger("height")
                Log.i(TAG, "формат выхода ${w}x$h")
                if (w > 0 && h > 0) onSize(w, h)
                continue
            }
            if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
            if (index >= 0) {
                codec.releaseOutputBuffer(index, true)
                framesRendered++
            }
        }
    }

    private fun releaseCodec() {
        val current = codec ?: return
        codec = null
        try {
            current.stop()
        } catch (_: Exception) {
        }
        try {
            current.release()
        } catch (_: Exception) {
        }
        configuredWidth = 0
        configuredHeight = 0
    }

    private class Nal(val header: Int, val end: Int, val type: Int)

    /** Разбить Annex-B по стартовым кодам. Хвостовой нулевой байт безвреден. */
    private fun splitNals(data: ByteArray, from: Int, to: Int): List<Nal> {
        val marks = ArrayList<Int>(4)
        var i = from
        val zero = 0.toByte()
        val one = 1.toByte()
        while (i + 2 < to) {
            if (data[i] == zero && data[i + 1] == zero && data[i + 2] == one) {
                marks.add(i)
                i += 3
            } else {
                i++
            }
        }
        if (marks.isEmpty()) return emptyList()
        val out = ArrayList<Nal>(marks.size)
        for (k in marks.indices) {
            val header = marks[k] + 3
            if (header >= to) continue
            val end = if (k + 1 < marks.size) marks[k + 1] else to
            if (end <= header) continue
            out.add(Nal(header, end, data[header].toInt() and 0x1F))
        }
        return out
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0
        var exhausted = false
            private set

        fun u(count: Int): Int {
            var value = 0
            repeat(count) { value = (value shl 1) or bit() }
            return value
        }

        fun bit(): Int {
            val byteIndex = bitPos shr 3
            if (byteIndex >= data.size) {
                exhausted = true
                return 0
            }
            val bitIndex = 7 - (bitPos and 7)
            bitPos++
            return (data[byteIndex].toInt() ushr bitIndex) and 1
        }

        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                zeros++
                if (zeros > 31 || exhausted) return 0
            }
            if (zeros == 0) return 0
            return ((1 shl zeros) - 1) + u(zeros)
        }

        fun se(): Int {
            val k = ue()
            return if (k % 2 == 0) -(k / 2) else (k + 1) / 2
        }
    }

    /** Разбор SPS: нужен только размер кадра и единицы кропа. */
    private fun parseSpsDimensions(nal: ByteArray): Pair<Int, Int>? {
        if (nal.size < 4) return null
        val rbsp = removeEmulationPrevention(nal, 1, nal.size)
        val br = BitReader(rbsp)
        val profile = br.u(8)
        br.u(8)
        br.u(8)
        br.ue()
        var chromaFormat = 1
        if (profile in HIGH_PROFILES) {
            chromaFormat = br.ue()
            if (chromaFormat == 3) br.u(1)
            br.ue()
            br.ue()
            br.u(1)
            if (br.u(1) == 1) {
                val lists = if (chromaFormat != 3) 8 else 12
                for (n in 0 until lists) {
                    if (br.u(1) == 1) {
                        val size = if (n < 6) 16 else 64
                        var lastScale = 8
                        var nextScale = 8
                        repeat(size) {
                            if (nextScale != 0) nextScale = (lastScale + br.se() + 256) % 256
                            if (nextScale != 0) lastScale = nextScale
                        }
                    }
                }
            }
        }
        br.ue()
        val pocType = br.ue()
        if (pocType == 0) {
            br.ue()
        } else if (pocType == 1) {
            br.u(1)
            br.se()
            br.se()
            val cycle = br.ue()
            if (cycle > 256) return null
            repeat(cycle) { br.se() }
        }
        br.ue()
        br.u(1)
        val widthMbs = br.ue() + 1
        val heightMapUnits = br.ue() + 1
        val frameMbsOnly = br.u(1)
        if (frameMbsOnly == 0) br.u(1)
        br.u(1)
        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        if (br.u(1) == 1) {
            cropLeft = br.ue()
            cropRight = br.ue()
            cropTop = br.ue()
            cropBottom = br.ue()
        }
        if (br.exhausted) return null
        val chromaArrayType = if (chromaFormat == 3) 0 else chromaFormat
        val subWidth = if (chromaArrayType == 1 || chromaArrayType == 2) 2 else 1
        val subHeight = if (chromaArrayType == 1) 2 else 1
        val cropUnitX = subWidth
        val cropUnitY = subHeight * (2 - frameMbsOnly)
        val width = widthMbs * 16 - cropUnitX * (cropLeft + cropRight)
        val height = (2 - frameMbsOnly) * heightMapUnits * 16 - cropUnitY * (cropTop + cropBottom)
        if (width <= 0 || height <= 0) return null
        return width to height
    }

    private fun withStartCode(nal: ByteArray): ByteArray =
        byteArrayOf(0, 0, 0, 1) + nal

    private fun removeEmulationPrevention(nal: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(to - from)
        var size = 0
        var zeros = 0
        var i = from
        while (i < to) {
            val b = nal[i].toInt() and 0xFF
            if (zeros >= 2 && b == 0x03) {
                zeros = 0
                i++
                continue
            }
            out[size++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
            i++
        }
        return out.copyOf(size)
    }

    companion object {
        private const val TAG = "RatNext"
        private const val WAIT_CSD_FRAMES = 90
        val HIGH_PROFILES = intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

        const val FEED_OK = 0
        const val FEED_NEED_CSD = 1
        const val FEED_DROPPED = 2

        /**
         * Настоящий ли это IDR-кадр.
         *
         * Флаг KEYFRAME у агента ненадёжен: `frame::is_idr` ищет только
         * четырёхбайтовые старт-коды (`00 00 00 01`), а libx264 отдаёт
         * большинство NAL с трёхбайтовым (`00 00 01`) — флаг остаётся нулём.
         * Поэтому ищем NAL type 5 сами и понимаем оба вида старт-кодов.
         */
        fun containsIdr(data: ByteArray, offset: Int, length: Int): Boolean {
            val end = minOf(offset + length, data.size) - 4
            var i = offset
            while (i < end) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    if (data[i + 3].toInt() and 0x1F == 5) return true
                    i += 3
                } else {
                    i++
                }
            }
            return false
        }
    }
}
