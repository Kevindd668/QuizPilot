package com.fujiang.answer.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.fujiang.answer.model.OcrLine
import com.fujiang.answer.util.LogX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections

/**
 * 离线 OCR：DB 文本检测 + CRNN 识别，走 onnxruntime。
 *
 * 模型文件放在 assets/ocr/：
 *   det.onnx   文本检测（DBNet）
 *   rec.onnx   文本识别（PP-OCRv4 rec）
 *   keys.txt   字符字典，每行一个字符
 *
 * 模型缺失时 [isReady] 为 false，recognize 返回空列表——App 其余功能不受影响，
 * 界面上提示「请放入 OCR 模型」。
 */
class OcrEngine(private val context: Context) {

    companion object {
        private const val DET_SIDE = 736f       // 检测输入短边（rapidocr 官方 limit_side_len）
        private const val DET_MAX_SIDE = 960f   // 检测输入长边上限（手机整屏必须缩，不然 det 要跑 8-10 秒）
        private const val STATUS_BAR_H = 100f   // 状态栏高度，这以上的文字（时钟/电量）一律丢掉
        private const val DET_THRESHOLD = 0.3f
        private const val DET_BOX_THRESHOLD = 0.5f
        private const val MIN_BOX_SIDE = 6f
        private const val REC_HEIGHT = 48
        private const val BLANK_INDEX = 0
    }

    private var env: OrtEnvironment? = null
    /** ML Kit 中文识别（快路，主力） */
    private val mlKit = MlKitOcr()

    /** ML Kit 认出的行数少于这个值就退回 PP-OCRv5（防止它漏掉小块文字） */
    private val ML_KIT_MIN_LINES = 3

    /** 开关：默认走 ML Kit；需要纯 PP-OCRv5 调试时可以关掉 */
    /**
     * 是否走 ML Kit 快引擎。
     *
     * **默认关闭**：ML Kit 单次 0.4 秒，但实测漏选项（6 个多选题只认出 2 个）、
     * 错字多（生僻字全错），导致 AI 看不到完整选项只能答一个。
     * 自动答题的第一要求是**答对**，不是答快。
     * PP-OCRv5 单次 5 秒，但选项能认全、生僻字能认准，准确率 85–90%。
     */
    var useMlKit: Boolean = false

    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var keys: List<String> = emptyList()

    @Volatile
    var isReady: Boolean = false
        private set

    /** 加载模型；失败返回 false 并记录原因 */
    suspend fun init(): Boolean = withContext(Dispatchers.IO) {
        if (isReady) return@withContext true
        runCatching {
            val dir = File(context.filesDir, "ocr").apply { mkdirs() }
            val det = prepare(dir, "det.onnx")
            val rec = prepare(dir, "rec.onnx")
            val keyFile = prepare(dir, "keys.txt")

            if (det == null || rec == null || keyFile == null) {
                LogX.w("OCR 模型不完整，跳过初始化（det=${det != null}, rec=${rec != null}, keys=${keyFile != null}）")
                return@withContext false
            }

            keys = keyFile.readLines().filter { it.isNotEmpty() }

            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            detSession = e.createSession(det.absolutePath, opts)
            recSession = e.createSession(rec.absolutePath, opts)
            env = e
            isReady = true
            LogX.i("OCR 就绪：字典 ${keys.size} 字，det/rec 已加载")
            true
        }.onFailure { LogX.e("OCR 初始化失败", it) }.getOrDefault(false)
    }

    /**
     * 把 assets 里的模型拷到 filesDir 供 onnxruntime 读取。
     *
     * 关键：必须按「大小是否一致」判断要不要重拷。
     * 只判断"文件存在"的话，换了模型（比如从 PP-OCRv4 升到 v5）后
     * App 会一直用 filesDir 里的旧模型，而且字典和模型对不上，识别全乱。
     */
    private fun prepare(dir: File, name: String): File? {
        val target = File(dir, name)
        val assetSize = runCatching {
            context.assets.open("ocr/$name").use { it.available() }
        }.getOrDefault(-1)

        val upToDate = target.exists() &&
            target.length() > 1024 &&
            (assetSize <= 0 || target.length() == assetSize.toLong())

        if (upToDate) return target

        return runCatching {
            if (target.exists()) target.delete()
            context.assets.open("ocr/$name").use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
            LogX.i("OCR 模型已更新: $name ($assetSize B)")
            target
        }.getOrNull()
    }

    /**
     * 识别一张图。
     *
     * 双引擎策略（速度优先，精度兜底）：
     *   1. 先用 ML Kit 中文识别 —— 整屏 0.3–0.8 秒，PP-OCRv5 要 5 秒
     *   2. ML Kit 认出的行数太少（< 3 行）说明它可能漏了小块文字，
     *      这时退回 PP-OCRv5 重认一次，用它的高精度结果
     *
     * 这样 95% 的情况走快路，只有 ML Kit 明显吃亏时才付慢路的钱。
     *
     * @param offsetX / offsetY 该图在全屏坐标系里的左上角（区域裁剪时为区域偏移），
     *        返回的 box 会被还原为全屏坐标，供点击使用。
     */
    suspend fun recognize(bitmap: Bitmap, offsetX: Int = 0, offsetY: Int = 0): List<OcrLine> =
        withContext(Dispatchers.Default) {
            // ---- 快路：ML Kit ----
            if (useMlKit) {
                val t0 = System.currentTimeMillis()
                val mlLines = runCatching { mlKit.recognize(bitmap) }.getOrDefault(emptyList())
                val cost = System.currentTimeMillis() - t0

                // 丢掉状态栏残留（时钟 / 电量 / KB/s / 网络图标）
                val cleaned = mlLines.filter { it.box.top > STATUS_BAR_H }
                val hasQuestionLine = cleaned.any { Structurer.isQuestionLine(it.text) }

                // 判据不能只看行数：ML Kit 认 14 行但一个题号都没有的情况实测出现过，
                // 导致切题失败、程序空转。必须「有题号」才敢采信。
                if (cleaned.size >= ML_KIT_MIN_LINES && hasQuestionLine) {
                    LogX.d("ML Kit 识别 ${mlLines.size} 行，耗时 ${cost}ms")
                    return@withContext mlLines.map {
                        OcrLine(
                            text = it.text,
                            box = RectF(
                                it.box.left + offsetX,
                                it.box.top + offsetY,
                                it.box.right + offsetX,
                                it.box.bottom + offsetY
                            )
                        )
                    }
                }
                if (cleaned.isNotEmpty()) {
                    cleaned.take(4).forEachIndexed { i, l ->
                        LogX.d("MLKit[$i] top=${l.box.top.toInt()} [${l.text.take(30)}] -> 题号=${Structurer.isQuestionLine(l.text)}")
                    }
                }
                LogX.d("ML Kit 不合格（行数=${cleaned.size}, 有题号=$hasQuestionLine, ${cost}ms），退 PP-OCRv5")
            }

            // ---- 慢路：PP-OCRv5 ----
            if (!isReady) return@withContext emptyList()
            runCatching {
                val boxes = detect(bitmap)
                if (boxes.isEmpty()) return@withContext emptyList()

                boxes.mapNotNull { box ->
                    val crop = cropAndScale(bitmap, box) ?: return@mapNotNull null
                    val text = recognizeLine(crop)
                    crop.recycle()
                    if (text.isBlank()) null
                    else OcrLine(
                        text = text,
                        box = RectF(
                            box.left + offsetX,
                            box.top + offsetY,
                            box.right + offsetX,
                            box.bottom + offsetY
                        )
                    )
                }.sortedBy { it.box.top }
            }.onFailure { LogX.e("OCR 识别异常", it) }.getOrDefault(emptyList())
        }

    // ---------------------------------------------------------------- 检测

    private fun detect(src: Bitmap): List<RectF> {
        val session = detSession ?: return emptyList()
        val e = env ?: return emptyList()

        // 检测输入尺寸。
        //
        // rapidocr 官方是 limit_side_len=736、limit_type=min（短边缩放到 736）。
        // 但这是给「短边小于 736 的小图」用的——手机整屏 1080×2340 的短边本来就 1080，
        // 照搬官方逻辑等于「不缩放」，det 直接在 250 万像素上跑，实测一次要 8–10 秒。
        //
        // 这里补一条「长边上限」：超过 DET_MAX_SIDE 就等比缩小。
        // 关键：只缩检测输入，**识别用的 crop 仍然从原图取**，所以认字精度不受影响，
        // 只是检测框会略粗一点（一行字少几个像素的边）。
        val minSide = minOf(src.width, src.height).toFloat()
        val maxSide = maxOf(src.width, src.height).toFloat()
        val scale = when {
            minSide < DET_SIDE -> DET_SIDE / minSide              // 小图放大
            maxSide > DET_MAX_SIDE -> DET_MAX_SIDE / maxSide      // 大图缩小 ← 性能关键
            else -> 1f
        }
        var w = ((src.width * scale).toInt() / 32 * 32).coerceAtLeast(32)
        var h = ((src.height * scale).toInt() / 32 * 32).coerceAtLeast(32)
        if (w > 2000) { h = (h * 2000 / w); w = 2000 }
        if (h > 2000) { w = (w * 2000 / h); h = 2000 }
        w = w / 32 * 32; h = h / 32 * 32

        val resized = Bitmap.createScaledBitmap(src, w, h, true)
        val data = FloatArray(3 * h * w)
        val pixels = IntArray(h * w)
        resized.getPixels(pixels, 0, w, 0, 0, w, h)
        resized.recycle()

        // DBNet 的归一化是 (v/255 - 0.5) / 0.5，不是 ImageNet 均值方差。
        // 用错会让检测框整体偏移，后面裁出来的图就是错位的，识别自然全是乱码。
        // 另外 PaddleOCR 训练用的是 OpenCV 的 BGR 顺序，通道必须按 B/G/R 填，
        // 填成 RGB 会让颜色整个错位（实测识别率从 90%+ 掉到 20%）。
        for (i in pixels.indices) {
            val p = pixels[i]
            data[i] = ((p and 0xFF) / 255f - 0.5f) / 0.5f                    // B
            data[w * h + i] = (((p shr 8) and 0xFF) / 255f - 0.5f) / 0.5f     // G
            data[2 * w * h + i] = (((p shr 16) and 0xFF) / 255f - 0.5f) / 0.5f // R
        }

        val tensor = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(data), longArrayOf(1, 3, h.toLong(), w.toLong())
        )
        val inputName = session.inputNames.first()
        val out = session.run(Collections.singletonMap(inputName, tensor))
        tensor.close()

        val prob = out.use { result ->
            val t = result[0] as OnnxTensor
            val shape = t.info.shape       // [1,1,H,W]
            val ph = shape[2].toInt()
            val pw = shape[3].toInt()
            val buf = FloatArray(ph * pw)
            t.floatBuffer.get(buf)
            Triple(buf, pw, ph)
        }

        val (map, mw, mh) = prob
        return extractLineBoxes(map, mw, mh, src.width.toFloat() / mw, src.height.toFloat() / mh)
    }

    /**
     * 按「行投影」提取文本框。
     *
     * 这段是和电脑端 Python 复现对齐后重写的：
     *  1. 概率图二值化
     *  2. 逐行看有没有前景 → 连续有前景的 y 段就是一行
     *  3. 这一行里 x 的最小/最大值就是框的左右
     *  4. 映射回原图坐标，四周各留 4px
     *
     * 比之前的「连通域 + 按中心合并」稳得多：连通域会把一个字一个框，
     * 再合并时阈值稍偏就把上下两行粘一起，识别出来全是碎字。
     */
    private fun extractLineBoxes(
        prob: FloatArray, w: Int, h: Int,
        sx: Float, sy: Float
    ): List<RectF> {
        val mask = BooleanArray(w * h)
        for (i in mask.indices) mask[i] = prob[i] > DET_THRESHOLD

        val rows = mutableListOf<IntArray>()   // [y1, y2)
        var start = -1
        for (y in 0 until h) {
            var any = false
            val base = y * w
            for (x in 0 until w) if (mask[base + x]) { any = true; break }
            if (any && start < 0) start = y
            if (!any && start >= 0) {
                if (y - start > 5) rows.add(intArrayOf(start, y))
                start = -1
            }
        }
        if (start >= 0 && h - start > 5) rows.add(intArrayOf(start, h))

        val boxes = mutableListOf<RectF>()
        for (r in rows) {
            val y1 = r[0]; val y2 = r[1]
            var minX = w; var maxX = -1
            for (y in y1 until y2) {
                val base = y * w
                for (x in 0 until w) {
                    if (mask[base + x]) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                    }
                }
            }
            if (maxX < 0) continue
            val rect = RectF(
                minX * sx - 4f,
                y1 * sy - 4f,
                (maxX + 1) * sx + 4f,
                y2 * sy + 4f
            )
            if (rect.width() < MIN_BOX_SIDE || rect.height() < MIN_BOX_SIDE) continue
            boxes += rect
        }
        return boxes.sortedBy { it.top }
    }

    /** 二值化 + 连通域 + 外接矩形（DB 后处理的简化版） */
    private fun extractBoxes(
        prob: FloatArray, w: Int, h: Int,
        sx: Float, sy: Float
    ): List<RectF> {
        val visited = BooleanArray(w * h)
        val boxes = mutableListOf<RectF>()
        val queue = IntArray(w * h)
        val minPixels = 20

        for (start in 0 until w * h) {
            if (visited[start] || prob[start] < DET_THRESHOLD) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true

            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = 0
            var maxY = 0
            var sum = 0f
            var count = 0

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % w
                val y = idx / w
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
                sum += prob[idx]
                count++

                for (d in DIRS) {
                    val nx = x + d[0]
                    val ny = y + d[1]
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val ni = ny * w + nx
                    if (visited[ni] || prob[ni] < DET_THRESHOLD) continue
                    visited[ni] = true
                    queue[tail++] = ni
                }
            }

            if (count < minPixels) continue
            val score = sum / count
            if (score < DET_BOX_THRESHOLD) continue

            val rect = RectF(minX * sx, minY * sy, (maxX + 1) * sx, (maxY + 1) * sy)
            if (rect.width() < MIN_BOX_SIDE || rect.height() < MIN_BOX_SIDE) continue
            // 排除极端细长的误检
            if (rect.width() / rect.height() > 40f) continue
            boxes += rect
        }

        return boxes.sortedWith(compareBy({ it.top }, { it.left }))
    }

    private val DIRS = arrayOf(
        intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1),
        intArrayOf(-1, -1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(1, 1)
    )

    // ---------------------------------------------------------------- 识别

    private fun cropAndScale(src: Bitmap, box: RectF): Bitmap? {
        val l = box.left.toInt().coerceIn(0, src.width - 1)
        val t = box.top.toInt().coerceIn(0, src.height - 1)
        val r = box.right.toInt().coerceIn(l + 1, src.width)
        val b = box.bottom.toInt().coerceIn(t + 1, src.height)
        val w = r - l
        val h = b - t
        if (w <= 0 || h <= 0) return null

        val crop = Bitmap.createBitmap(src, l, t, w, h)
        val ratio = w.toFloat() / h
        val targetW = (REC_HEIGHT * ratio).toInt().coerceAtLeast(16).coerceAtMost(1280)
        val scaled = Bitmap.createScaledBitmap(crop, targetW, REC_HEIGHT, true)
        if (scaled !== crop) crop.recycle()
        return scaled
    }

    /**
     * 识别一整行文字。
     *
     * 这里踩过一个很贵的坑：我一开始按「rec 训练宽 320」把长行切成 320 宽的块分开识别，
     * 结果「满37周至不满42周」被识别成「两3/后吉全不（两422周」——切块切断了字形和上下文。
     *
     * 用同一张裁好的图在电脑端实测：整行一次性送进模型，识别完全正确。
     * 说明这个 rec 模型支持动态宽度，根本不用切。所以现在直接整行送。
     */
    private fun recognizeLine(bitmap: Bitmap): String = recognizeChunk(bitmap)

    private fun recognizeChunk(bitmap: Bitmap): String {
        val session = recSession ?: return ""
        val e = env ?: return ""

        val w = bitmap.width
        val h = bitmap.height
        val data = FloatArray(3 * h * w)
        val pixels = IntArray(h * w)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        // rec 网络最后的归一化是 (v/255 - 0.5) / 0.5，通道同样按 BGR 顺序
        for (i in pixels.indices) {
            val p = pixels[i]
            data[i] = ((p and 0xFF) / 255f - 0.5f) / 0.5f                    // B
            data[w * h + i] = (((p shr 8) and 0xFF) / 255f - 0.5f) / 0.5f     // G
            data[2 * w * h + i] = (((p shr 16) and 0xFF) / 255f - 0.5f) / 0.5f // R
        }

        val tensor = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(data), longArrayOf(1, 3, h.toLong(), w.toLong())
        )
        val inputName = session.inputNames.first()
        val out = session.run(Collections.singletonMap(inputName, tensor))
        tensor.close()

        return out.use { result ->
            val t = result[0] as OnnxTensor
            val shape = t.info.shape           // [1, T, C]
            val steps = shape[1].toInt()
            val classes = shape[2].toInt()
            val buf = FloatArray(steps * classes)
            t.floatBuffer.get(buf)
            ctcDecode(buf, steps, classes)
        }
    }

    /** CTC 贪心解码：argmax → 去连续重复 → 去 blank */
    private fun ctcDecode(probs: FloatArray, steps: Int, classes: Int): String {
        val sb = StringBuilder()
        var prev = -1
        for (t in 0 until steps) {
            var best = 0
            var bestScore = -Float.MAX_VALUE
            val base = t * classes
            for (c in 0 until classes) {
                val v = probs[base + c]
                if (v > bestScore) {
                    bestScore = v
                    best = c
                }
            }
            if (best != BLANK_INDEX && best != prev) {
                // index 0 是 blank，其余对应字典下标（-1）
                val idx = best - 1
                if (idx in keys.indices) sb.append(keys[idx])
            }
            prev = best
        }
        return sb.toString()
    }

    fun release() {
        runCatching { detSession?.close() }
        runCatching { recSession?.close() }
        detSession = null
        recSession = null
        isReady = false
    }
}
