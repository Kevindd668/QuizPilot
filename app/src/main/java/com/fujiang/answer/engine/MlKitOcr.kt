package com.fujiang.answer.engine

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import com.fujiang.answer.model.OcrLine
import com.fujiang.answer.util.LogX
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * ML Kit 中文文字识别。
 *
 * 为什么换掉 PP-OCRv5：
 *   PP-OCRv5 是从服务器端移植过来的，det 这一步在手机整屏（1080×2340）上要跑 5 秒。
 *   ML Kit 的模型是专为端侧量化的 TFLite，同样一张图 0.3–0.8 秒，快 8–15 倍。
 *
 * 用的是 **bundled 版**（text-recognition-chinese 自带模型打进 APK），
 * 不依赖 Google Play 服务——vivo 这类国产 ROM 没有 GMS 也能跑。
 *
 * 精度上 ML Kit 对生僻字（膈、髂、糜、髌）不如 PaddleOCR，
 * 所以 [com.fujiang.answer.engine.OcrEngine] 会把它当主力，
 * 认出的行数太少时自动退回 PP-OCRv5 保底。
 */
class MlKitOcr {

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 识别一张图。
     *
     * ML Kit 的回调是异步的，这里用 suspendCancellableCoroutine 包成协程，
     * 让调用方可以像普通函数那样 `await` 结果。
     *
     * @return 按行切好的 OcrLine（带屏幕像素坐标）；失败返回空列表
     */
    suspend fun recognize(bmp: Bitmap): List<OcrLine> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bmp, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val lines = mutableListOf<OcrLine>()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val box: Rect? = line.boundingBox
                        val rectF = if (box != null) {
                            RectF(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat())
                        } else {
                            RectF(0f, 0f, 1f, 1f)
                        }
                        val txt = line.text.trim()
                        if (txt.isNotEmpty()) {
                            lines.add(OcrLine(text = txt, box = rectF, score = 1f))
                        }
                    }
                }
                // ML Kit 返回的顺序基本是阅读顺序，但为了保险按 top 再排一次
                cont.resume(lines.sortedBy { it.box.top })
            }
            .addOnFailureListener { e ->
                LogX.w("ML Kit 识别失败: ${e.message}")
                if (cont.isActive) cont.resume(emptyList())
            }
            .addOnCanceledListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    fun close() {
        runCatching { recognizer.close() }
    }
}
