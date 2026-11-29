package ru.ratnext.mobile.agent

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Захват экрана телефона → H.264.
 *
 * Путь повторяет серверный `crates/session/agent.rs`: VirtualDisplay с surface
 * энкодера (кадр из композитора идёт в кодек без копирования через CPU),
 * Annex-B в полосе, SPS/PPS перед каждым IDR.
 *
 * Всё, что трогает [MediaCodec] и [VirtualDisplay], выполняется на одном
 * потоке `rat-agent-cap` — recreate при повороте экрана иначе гоняется
 * с потоком вывода кодека.
 */
class AgentCapture(
    private val context: Context,
    private val projection: MediaProjection,
    private val listener: Listener,
) {
    interface Listener {
        /** Кадр в Annex-B; [keyframe] — в потоке есть NAL type 5. */
        fun onFrame(data: ByteArray, keyframe: Boolean, tsUs: Long)

        /** Размер кадра изменился (старт или поворот экрана). */
        fun onCaptureSize(width: Int, height: Int)

        fun onCaptureError(text: String)
    }

    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val controlThread = HandlerThread("rat-agent-cap").apply { start() }
    private val control = Handler(controlThread.looper)

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var display: VirtualDisplay? = null
    private var drainThread: Thread? = null

    @Volatile
    private var draining = false

    private var width = 0
    private var height = 0
    private var csd: ByteArray? = null
    private var basePtsUs = -1L
    private var withPrependKey = false
    private var lastRotation = -1

    /** Кадры нужны только при подключённом зрителе — иначе не отдаём их вовсе. */
    @Volatile
    var framesEnabled = true

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val rotation = currentDisplay()?.rotation ?: return
            if (rotation == lastRotation) return
            lastRotation = rotation
            control.post { reconfigure() }
        }
    }

    // ------------------------------------------------------------- жизненный цикл

    fun start(): Boolean = onControl {
        lastRotation = currentDisplay()?.rotation ?: Surface.ROTATION_0
        val size = targetSize()
        if (size == null) {
            listener.onCaptureError("не удалось определить размер экрана")
            return@onControl false
        }
        if (!startEncoder(size.first, size.second)) return@onControl false
        val created = try {
            projection.createVirtualDisplay(
                "rat-agent",
                size.first,
                size.second,
                densityDpi(),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null,
            )
        } catch (e: Exception) {
            Log.e(TAG, "VirtualDisplay не создан", e)
            listener.onCaptureError("захват экрана: ${e.message ?: e.javaClass.simpleName}")
            null
        }
        if (created == null) {
            stopEncoder()
            return@onControl false
        }
        display = created
        width = size.first
        height = size.second
        displayManager.registerDisplayListener(displayListener, control)
        listener.onCaptureSize(width, height)
        Log.i(TAG, "захват запущен ${width}x$height, prepend=$withPrependKey")
        true
    }

    fun stop() {
        try {
            displayManager.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        onControl {
            display?.setSurface(null)
            display?.release()
            display = null
            stopEncoder()
        }
        controlThread.quitSafely()
    }

    /** Просьба выдать IDR: после подключения зрителя и после смены размера. */
    fun requestKeyframe() {
        val params = Bundle()
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        val current = codec ?: return
        try {
            current.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "request-sync не принят: ${e.message}")
        }
    }

    // ------------------------------------------------------------- размер

    private fun currentDisplay(): Display? =
        try {
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (_: Exception) {
            null
        }

    /**
     * Размер кадра: физический экран в текущей ориентации, не длиннее
     * [MAX_LONG_SIDE], обе стороны кратны [ALIGN] — иначе аппаратный энкодер
     * даёт зелёную полосу по краю (scrcpy#55).
     */
    private fun targetSize(): Pair<Int, Int>? {
        val display = currentDisplay() ?: return null
        val mode = display.mode ?: return null
        val swap = display.rotation == Surface.ROTATION_90 || display.rotation == Surface.ROTATION_270
        var w = if (swap) mode.physicalHeight else mode.physicalWidth
        var h = if (swap) mode.physicalWidth else mode.physicalHeight
        if (w <= 0 || h <= 0) return null
        val longSide = max(w, h)
        if (longSide > MAX_LONG_SIDE) {
            val scale = MAX_LONG_SIDE.toFloat() / longSide
            w = (w * scale).toInt()
            h = (h * scale).toInt()
        }
        w = align(w)
        h = align(h)
        return if (w >= MIN_SIDE && h >= MIN_SIDE) w to h else null
    }

    private fun align(value: Int): Int {
        val aligned = value and (ALIGN - 1).inv()
        return if (aligned < MIN_SIDE) MIN_SIDE else aligned
    }

    private fun densityDpi(): Int =
        context.resources.displayMetrics.densityDpi.coerceAtLeast(120)

    /** Поворот экрана: тот же VirtualDisplay, новый энкодер и resize. */
    private fun reconfigure() {
        if (display == null) return
        val size = targetSize() ?: return
        if (size.first == width && size.second == height) return
        Log.i(TAG, "поворот: ${width}x$height → ${size.first}x${size.second}")
        val oldWidth = width
        val oldHeight = height
        try {
            display?.setSurface(null)
        } catch (_: Exception) {
        }
        stopEncoder()
        if (startEncoder(size.first, size.second)) {
            try {
                display?.resize(size.first, size.second, densityDpi())
                display?.setSurface(inputSurface)
                width = size.first
                height = size.second
                listener.onCaptureSize(width, height)
                requestKeyframe()
                return
            } catch (e: Exception) {
                Log.e(TAG, "resize не удался", e)
            }
            stopEncoder()
        }
        // Откат: лучше прежняя ориентация, чем чёрный экран.
        if (startEncoder(oldWidth, oldHeight)) {
            try {
                display?.resize(oldWidth, oldHeight, densityDpi())
                display?.setSurface(inputSurface)
                width = oldWidth
                height = oldHeight
                listener.onCaptureSize(width, height)
                requestKeyframe()
            } catch (e: Exception) {
                Log.e(TAG, "откат размера не удался", e)
                listener.onCaptureError("поворот: ${e.message ?: e.javaClass.simpleName}")
            }
        } else {
            listener.onCaptureError("поворот: энкодер не перезапустился")
        }
    }

    // ------------------------------------------------------------- энкодер

    private fun buildFormat(w: Int, h: Int, prepend: Boolean): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        // Страховочный GOP: запросить IDR в протоколе нельзя, поэтому поток
        // должен восстанавливаться сам (в серверном агенте gop = 60 = 2 с).
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
        try {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
            )
        } catch (_: Exception) {
        }
        try {
            // На статичном экране compositor новых кадров не даёт: без повтора
            // вьюер не получит ни первого IDR, ни ответа на request-sync.
            format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_US)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            } catch (_: Exception) {
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                format.setInteger(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS)
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            } catch (_: Exception) {
            }
        }
        if (prepend) {
            // Не поддержано — configure() бросит, повторим без ключа.
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
        return format
    }

    private fun startEncoder(w: Int, h: Int): Boolean {
        var prepend = true
        while (true) {
            var created: MediaCodec? = null
            try {
                created = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                created.configure(
                    buildFormat(w, h, prepend),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                val surface = created.createInputSurface()
                created.start()
                codec = created
                inputSurface = surface
                withPrependKey = prepend
                csd = null
                basePtsUs = -1
                startDrain(created)
                return true
            } catch (e: Exception) {
                try {
                    created?.release()
                } catch (_: Exception) {
                }
                if (prepend) {
                    Log.w(TAG, "prepend-sps-pps не поддержан: ${e.message}")
                    prepend = false
                    continue
                }
                Log.e(TAG, "энкодер не запустился ${w}x$h", e)
                listener.onCaptureError("энкодер: ${e.message ?: e.javaClass.simpleName}")
                return false
            }
        }
    }

    private fun stopEncoder() {
        draining = false
        val drain = drainThread
        drainThread = null
        if (drain != null) {
            try {
                drain.join(500)
            } catch (_: InterruptedException) {
            }
        }
        val current = codec
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
        if (current != null) {
            try {
                current.stop()
            } catch (_: Exception) {
            }
            try {
                current.release()
            } catch (_: Exception) {
            }
        }
        csd = null
    }

    private fun startDrain(encoder: MediaCodec) {
        draining = true
        drainThread = Thread({ drainLoop(encoder) }, "rat-agent-enc").apply {
            isDaemon = true
            start()
        }
    }

    private fun drainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var firstFrame = true
        while (draining) {
            val index = try {
                encoder.dequeueOutputBuffer(info, 10_000)
            } catch (e: Exception) {
                // Молча выйти здесь — значит получить чёрный экран без следов в логе.
                Log.w(TAG, "дренаж остановлен: ${e.message ?: e.javaClass.simpleName}")
                return
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readCsdFromFormat(encoder)
                continue
            }
            if (index < 0) continue
            val buffer = try {
                encoder.getOutputBuffer(index)
            } catch (_: Exception) {
                null
            }
            if (buffer == null) {
                try {
                    encoder.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
                continue
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                // У CSD-буфера нет осмысленного времени — в протокол как кадр не идёт.
                csd = copyRange(buffer, info)
                try {
                    encoder.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
                continue
            }
            if (info.size > 0 && framesEnabled) {
                val data = copyRange(buffer, info)
                val keyframe = hasNalType(data, NAL_IDR)
                if (firstFrame) {
                    firstFrame = false
                    Log.i(TAG, "первый кадр энкодера: ${data.size} байт, key=$keyframe")
                }
                val out = if (keyframe && !hasNalType(data, NAL_SPS)) {
                    val sets = csd
                    if (sets != null) concat(sets, data) else data
                } else {
                    data
                }
                val ts = if (basePtsUs < 0) {
                    basePtsUs = info.presentationTimeUs
                    0L
                } else {
                    (info.presentationTimeUs - basePtsUs).coerceAtLeast(0)
                }
                listener.onFrame(out, keyframe, ts)
            }
            try {
                encoder.releaseOutputBuffer(index, false)
            } catch (_: Exception) {
            }
        }
    }

    private fun readCsdFromFormat(encoder: MediaCodec) {
        try {
            val format = encoder.outputFormat
            val sps = format.getByteBuffer("csd-0")
            val pps = format.getByteBuffer("csd-1")
            if (sps != null && pps != null) {
                val first = ByteArray(sps.remaining())
                sps.get(first)
                val second = ByteArray(pps.remaining())
                pps.get(second)
                csd = concat(first, second)
                Log.i(TAG, "csd из формата: ${first.size}/${second.size} байт")
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------- утилиты

    private fun copyRange(buffer: ByteBuffer, info: MediaCodec.BufferInfo): ByteArray {
        val data = ByteArray(info.size)
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.get(data)
        return data
    }

    private fun concat(first: ByteArray, second: ByteArray): ByteArray {
        val out = ByteArray(first.size + second.size)
        System.arraycopy(first, 0, out, 0, first.size)
        System.arraycopy(second, 0, out, first.size, second.size)
        return out
    }

    /** В потоке есть NAL указанного типа (3- и 4-байтовые старт-коды). */
    private fun hasNalType(data: ByteArray, type: Int): Boolean {
        var i = 0
        val limit = data.size - 3
        while (i < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                if ((data[i + 3].toInt() and 0x1F) == type) return true
                i += 3
            } else {
                i++
            }
        }
        return false
    }

    private fun <T> onControl(block: () -> T): T {
        val latch = CountDownLatch(1)
        var result: T? = null
        var failure: Throwable? = null
        val posted = control.post {
            try {
                result = block()
            } catch (e: Throwable) {
                failure = e
            } finally {
                latch.countDown()
            }
        }
        if (!posted || !latch.await(CONTROL_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            throw IllegalStateException(failure?.message ?: "поток захвата не ответил")
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private companion object {
        const val TAG = "RatNext"
        const val MAX_LONG_SIDE = 1920
        const val ALIGN = 16
        const val MIN_SIDE = 16
        const val BITRATE = 8_000_000
        const val FPS = 30
        const val I_FRAME_INTERVAL_SEC = 2
        const val REPEAT_FRAME_US = 250_000L
        const val CONTROL_TIMEOUT_SEC = 15L
        const val NAL_SPS = 7
        const val NAL_IDR = 5
    }
}
