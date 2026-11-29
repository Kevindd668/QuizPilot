package com.fujiang.answer.engine

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.fujiang.answer.util.LogX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 截屏器：MediaProjection + VirtualDisplay + ImageReader。
 *
 * 一个必须知道的坑：
 * VirtualDisplay 只在「屏幕内容发生变化」时产出新帧。
 * 如果按「请求-等待回调」的模式写，屏幕一静止就永远等不到帧，
 * 表现为 grab() 一直超时、日志刷「取帧失败」。
 *
 * 所以这里改成常驻消费：listener 持续收帧并保留最后一帧，
 * grab() 直接拿最后一帧的副本。屏幕静止时拿到的是「最后一次变化」的画面，
 * 对答题场景来说正好是页面加载完的那一帧。
 */
class Capturer(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int
) {

    private val thread = HandlerThread("capture").apply { start() }
    private val handler = Handler(thread.looper)

    private val reader: ImageReader = ImageReader.newInstance(
        width, height, PixelFormat.RGBA_8888, 3
    )

    private var display: VirtualDisplay? = null

    private val lock = Any()

    @Volatile
    private var latestFrame: Bitmap? = null

    @Volatile
    private var frameCount: Long = 0

    @Volatile
    private var lastFrameAt: Long = 0L

    init {
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val bmp = runCatching { imageToBitmap(image) }.getOrNull() ?: return@setOnImageAvailableListener
                synchronized(lock) {
                    latestFrame?.recycle()
                    latestFrame = bmp
                    frameCount++
                    lastFrameAt = SystemClock.elapsedRealtime()
                }
            } finally {
                image.close()
            }
        }, handler)

        display = projection.createVirtualDisplay(
            "answer-capture",
            width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
        LogX.i("Capturer 就绪 ${width}x$height @${densityDpi}dpi")
    }

    /**
     * 取当前帧的副本。调用方负责 recycle。
     *
     * 只接受「足够新鲜」的帧：超过 [maxAgeMs] 的旧帧宁可等新的也不用，
     * 否则会拿几分钟前的画面去识别（实测会一直识别到 App 自己的界面）。
     */
    suspend fun grab(timeoutMs: Long = 2500, maxAgeMs: Long = 1200): Bitmap? =
        withContext(Dispatchers.IO) {
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < timeoutMs) {
                synchronized(lock) {
                    val f = latestFrame
                    val age = SystemClock.elapsedRealtime() - lastFrameAt
                    if (f != null && !f.isRecycled && age <= maxAgeMs) {
                        return@withContext runCatching {
                            f.copy(Bitmap.Config.ARGB_8888, false)
                        }.getOrNull()
                    }
                }
                delay(30)
            }
            // 超时也没拿到新鲜帧：退而求其次，用最后一帧（总比没有强）
            synchronized(lock) {
                val f = latestFrame
                if (f != null && !f.isRecycled) {
                    LogX.w("grab 超时：使用 ${SystemClock.elapsedRealtime() - lastFrameAt}ms 前的旧帧")
                    return@withContext runCatching {
                        f.copy(Bitmap.Config.ARGB_8888, false)
                    }.getOrNull()
                }
            }
            LogX.w("grab 超时：${timeoutMs}ms 内未收到任何帧")
            null
        }

    fun stats(): String = "帧数=$frameCount 距上帧=${SystemClock.elapsedRealtime() - lastFrameAt}ms"

    /**
     * Image → Bitmap。
     *
     * 坑：ImageReader 给的 rowStride 往往大于 width * pixelStride，
     * 直接按 width 读会斜切，必须先按 stride 建大图再裁。
     */
    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width

        val raw = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888
        )
        raw.copyPixelsFromBuffer(buffer)

        return if (rowPadding == 0) raw
        else Bitmap.createBitmap(raw, 0, 0, image.width, image.height).also { raw.recycle() }
    }

    fun release() {
        runCatching { display?.release() }
        runCatching { reader.close() }
        runCatching { thread.quitSafely() }
        synchronized(lock) {
            latestFrame?.recycle()
            latestFrame = null
        }
        display = null
        LogX.i("Capturer 已释放")
    }
}
