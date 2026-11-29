package com.fujiang.answer.model

import android.graphics.RectF

/** OCR 输出的一行文本 */
data class OcrLine(
    val text: String,
    val box: RectF,
    val score: Float = 1f
)

/** 切题结果 */
data class ParsedQuestion(
    val stem: String,
    val options: List<String>,
    val type: Int,                       // 0 单选 1 多选 2 填空 3 判断 4 简答
    val optionRects: List<RectF> = emptyList(),  // 相对全屏的像素坐标
    /** 题干最后一行的底部 y（像素）。填空题要靠它把答案填进「这一题」的输入框 */
    val stemBottom: Float = 0f,
    /**
     * 切分可能出了问题（选项数超过上限被截断）。
     * 出现这种情况说明下一题的内容混进了本题选项区，查库结果不可信，只记日志不阻断。
     */
    val suspectSplit: Boolean = false,
    /**
     * 题号（从题干开头的 "9.9、" / "*11.11、" 里提取）。
     *
     * **不能用 stem 里的题号**：切题时 stem 会被清掉题号（"9.9、腹膜后肿瘤…" → "腹膜后肿瘤…"），
     * 所以必须在切题的那一刻顺手提取并保存在这里。
     *
     * 这是「按顺序推进」的唯一依据——题号不会随 OCR 漂移，1 永远是 1。
     */
    val no: Int? = null
) {
    val isBlank: Boolean get() = stem.isBlank() || (options.isEmpty() && type != 2 && type != 4)
}

/** 查库结果 */
data class Answer(
    val texts: List<String>,   // 答案文本
    val keys: List<String>,    // 选项字母，如 ["B","C"]
    val source: String,
    val confidence: Float,
    val credits: Int = 0,
    val costMs: Long = 0
) {
    val keyText: String get() = keys.joinToString("")
}
