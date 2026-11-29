package com.fujiang.answer.engine

import com.fujiang.answer.util.LogX
import android.graphics.RectF
import com.fujiang.answer.data.Template
import com.fujiang.answer.model.OcrLine
import com.fujiang.answer.model.ParsedQuestion

/**
 * 切题：把 OCR 出来的行，拼成题干与选项。
 *
 * 核心思路不是「整屏 OCR 再猜断句」，而是模板里就把题干区和选项区分开截。
 * 两个区域独立识别，天然不会串。剩下的只是把选项行按「是否以 A./B. 开头」
 * 聚合成一题。
 */
object Structurer {

    /** 一道题的选项数上限。正常问卷 4–5 个，超过 6 基本就是把下一题吃进来了 */
    private const val MAX_OPTIONS = 6

    private val NOISE = Regex("^\\s*[（(]\\s*(单选题?|多选题?|判断题?|填空题?|简答题?)\\s*[）)]")
    private val QUESTION_NO = Regex("^\\s*\\d+\\s*[.、．]\\s*")

    /**
     * 多选题线索。
     *
     * 除了标准字形，还要认 OCR 读歪的碎片：实测「包括」会被读成「内容包」「包活」，
     * 「多选题」会被读成「多答题」「多过答题」。这些字一丢，题型就退回单选，
     * 题库只返回一个答案，多选题就废了。
     */
    private val MULTI_HINT = Regex(
        "(多选|多答|多过|下列哪些|哪些|正确的是|正确的有|错误的是|包括|包含|包活|属于|要点|措施|至少.{0,4}项)"
    )

    /** 主观题线索：填空 / 简答 / 问答 / 名词解释 —— 这类全部交给 AI，题库不参与 */
    private val ESSAY_HINT = Regex("(简答|问答|简述|试述|论述|请说明|请写出|名词解释|解释题)")
    private val JUDGE_HINT = Regex("(判断题|是否正确|对还是错|√|×)")

    /** 题号：用于把题号从头切掉（和 QUESTION_LINE 同一套写法） */
    private val QUESTION_NO_ANY = Regex(
        "^\\d{1,4}\\s*[,，.、．。]\\s*(?:\\d{1,4}\\s*[,，.、．。]?)?\\s*"
    )

    /** 题型标记：【单选题】【里选题】〔单选题〕(单选) 等，OCR 会认错字，所以按「括号里带单选/多选等」兜底 */
    private val TYPE_TAG = Regex("[【\\[（(〔][^】\\]）)〕]{0,6}(单选|多选|判断|填空|简答|里选|电选|选题)[^】\\]）)〕]{0,6}[】\\]）)〕]")

    /** 结尾的孤立星号/标点 */
    private val TAIL_NOISE = Regex("[\\s*＊·。、]+$")

    /** 末尾未闭合的题型括号（OCR 常把「【单选题】」的右括号吞掉） */
    private val TRAILING_TAG = Regex("[【\\[（(〔][^】\\]）)〕]{0,10}$")

    /**
     * OCR 高频错字纠正。
     *
     * 实测这台机器 + PP-OCRv4 mobile 的固定错误：
     *   「满28周」→「两28周」，「单选题」→「里选题」/「电选题」
     * 这些字字形相近，模型换不掉，只能在切题后按规则纠回来。
     */
    private val OCR_FIX = listOf(
        // 「两」后面跟数字+周/月/年/天，几乎一定是「满」
        Regex("两(\\s*\\d+\\s*[周月年天])") to "满$1",
        // 题型错字
        Regex("里选[题择]") to "单选题",
        Regex("电选[题择]") to "单选题",
        Regex("单远题") to "单选题",
        Regex("多选[题择]") to "多选题",
        Regex("判断[题择]") to "判断题",
        // 「血」被读成「而」、「吸」被读成「平」——医学题里错一次题库就搜不到
        Regex("出而") to "出血",
        Regex("而量") to "血量",
        Regex("凝而") to "凝血",
        Regex("而管") to "血管",
        Regex("而常规") to "血常规",
        Regex("怡盘") to "胎盘",
        Regex("平吸") to "呼吸",
        Regex("高而压") to "高血压",
        Regex("而压") to "血压",
        Regex("而糖") to "血糖",
        Regex("贫而") to "贫血",
        Regex("奸娠") to "妊娠",
        Regex("漆健") to "膝腱",
        Regex("漆腱") to "膝腱",
        Regex("膝健") to "膝腱"
    )

    private fun fixOcr(s: String): String {
        var r = s
        OCR_FIX.forEach { (re, rep) -> r = r.replace(re, rep) }
        return r
    }

    fun build(
        stemLines: List<OcrLine>,
        optionLines: List<OcrLine>,
        template: Template
    ): ParsedQuestion {
        val stem = buildStem(stemLines, template.stripQuestionNo)
        val (options, rects) = buildOptions(optionLines, template.optionPattern)

        if (options.isEmpty()) {
            return ParsedQuestion(stem, emptyList(), inferType(stem, 0))
        }

        return ParsedQuestion(
            stem = stem,
            options = options,
            type = inferType(stem, options.size),
            optionRects = rects,
            stemBottom = stemLines.maxOf { it.box.bottom }
        )
    }

    /**
     * 题目行：以题号开头，且题号后面必须紧跟中文。
     *
     * OCR 对题号的识别很不稳定，实测见过：
     *   1.1、  1，1、  *2，2、  33、  44、（后两个少一个点）
     * 所以：第一段数字+分隔符必须有，第二段可选；后面要求是中文，
     * 避免把「300ml」「100~120次/分」这种当成题号行。
     */
    /** 裁掉行首的星号/冒号/空白（OCR 常在这些位置带出不可见字符） */
    private fun stripLead(text: String): String {
        val s = text.trim()
        var i = 0
        // 一直跳到第一个数字/字母/汉字：OCR 会在行首塞进各种看不见的符号
        while (i < s.length && !s[i].isDigit() && !s[i].isLetter()) i++
        return if (i > 0 && i < s.length) s.substring(i) else s
    }

    private val QUESTION_LINE = Regex(
        "^\\d{1,4}\\s*[,，.、．。]\\s*(?:\\d{1,4}\\s*[,，.、．。]?)?\\s*\\S"
    )

    /**
     * 修正「点被 OCR 吞掉」导致的题号翻倍。
     *
     * 问卷星的题号是双写格式：9.9、10.10、11.11。
     * OCR 有时把中间那个点认丢，结果变成：
     *   9.9   -> 99    （实测 no=99，跳题守卫以为在第 99 题，疯狂往回滚，卡死）
     *   10.10 -> 1010  （实测 no=101）
     *   11.11 -> 1111
     *
     * 判断顺序：
     *   4 位且前两位==后两位 -> 取前两位（1010->10、1111->11）
     *   3 位                 -> 取前两位（101->10）
     *   2 位且两位相同       -> 取一位  （99->9）
     *   其余                 -> 原样   （10->10）
     */
    /**
     * 剥掉选项文本自带的字母编号。
     *
     * OCR 有时会把页面上的编号一起认进来：
     *   "A清理呼吸道，保持气道通畅"  → "清理呼吸道，保持气道通畅"
     *   "B. 建立呼吸"                → "建立呼吸"
     *   "C、维持循环"                → "维持循环"
     *
     * 如果不剥掉，选项文本和选项字母会对应错位，出现「答案 BCDE 实际点 ABCD」这种鬼现象。
     */
    private fun stripOptionPrefix(s: String): String =
        s.replace(Regex("^[A-Ha-h][\\s.、．,，)）:：　]+"), "").trim()

    private fun fixDuplicatedNo(digits: String?): Int? {
        if (digits.isNullOrEmpty()) return null
        val n: Int? = when {
            digits.length == 4 && digits.substring(0, 2) == digits.substring(2) ->
                digits.substring(0, 2).toIntOrNull()
            digits.length == 3 -> digits.substring(0, 2).toIntOrNull()
            digits.length == 2 && digits[0] == digits[1] -> digits[0].digitToInt()
            digits.length <= 2 -> digits.toIntOrNull()
            else -> null
        }
        return if (n != null && n in 1..200) n else null
    }

    /**
     * 整屏切题：不依赖模板坐标，直接从全屏 OCR 结果里找出「最上面那道完整题目」。
     *
     * 为什么需要这个：一屏多题 + 滚动时，固定坐标只对第一题有效，
     * 滚过之后同一块区域框到的是别的题的中段，识别出来就是「平吸扩生」这种碎片。
     */
    fun buildFromFullScreen(lines: List<OcrLine>): ParsedQuestion? {
        if (lines.isEmpty()) return null
        val sorted = lines.sortedBy { it.box.top }

        val startIdx = sorted.indexOfFirst { QUESTION_LINE.containsMatchIn(stripLead(it.text)) }
        if (startIdx < 0) {
            sorted.take(3).forEach { line ->
                LogX.d("无题号行候选: 原文=[" + line.text.take(28) + "] 裁剪后=[" + stripLead(line.text).take(28) + "]")
            }
            return null
        }

        // 下一道题的起始位置就是这道题的边界
        val nextIdx = sorted.drop(startIdx + 1)
            .indexOfFirst { QUESTION_LINE.containsMatchIn(stripLead(it.text)) }
        val block = if (nextIdx < 0) sorted.drop(startIdx)
        else sorted.drop(startIdx).take(nextIdx + 1)

        // 注意：**不能**用「block 少于 2 行就丢弃」这条。
        // 填空题密集的页面，一道题可能只占一行（题干和【填空题】标记在同一行），
        // 用 2 行门槛会把它们全部判成"切题失败"，然后一直空转。
        if (block.isEmpty()) return null

        // 题干：从题号行开始，往上吃续行，直到「已经出现过收尾标点」为止（最多 4 行）。
        // 注意是「行内出现过」而不是「最后一个字是」：
        // 悬浮球的「答」经常粘在题干行尾（…【单选题】答），按最后一个字判断会误判成未结束，
        // 然后把四个选项全吃进题干。
        val stemLines = mutableListOf(block[0])
        val endChars = listOf('？', '?', '。', '】', '）', ')', '！')
        for (i in 1 until block.size) {
            // 先切掉题号再判断：题号里可能带「。」（如 `*13。13、`），不切会误判成题干已收尾
            val lastText = stripLead(stemLines.last().text).replace(QUESTION_NO_ANY, "")
            val curText = block[i].text.trim()
            // 「【多选题」被折成两行时，第二行只剩「题）」，这种要算回题干
            val looksLikeTagTail = lastText.contains("【") &&
                (curText.startsWith("题") || curText.startsWith("选")) && curText.length <= 4
            if (looksLikeTagTail) {
                stemLines.add(block[i])
                continue
            }
            if (lastText.any { it in endChars }) break
            stemLines.add(block[i])
            if (stemLines.size >= 4) break
        }

        val optStart = stemLines.size
        val optLines = block.drop(optStart)
        val stemRaw = stemLines.joinToString("") { it.text }

        // 题号必须在切题时提取并保存：下面几行会把 stem 里的题号清掉
        // （"9.9、腹膜后肿瘤…" → "腹膜后肿瘤…"），清掉之后再也找不回来。
        // 兼容格式："9.9、"、"*11.11、"、"T1、"、"13。13、"
        val extractedNo: Int? = run {
            val head = stemRaw.trim()

            // 第一优先：完整双写格式「N + 分隔符 + 同一个 N + 顿号」
            //   *11，11、  → 11   （这里绝不能走重复修正，否则 11 会被还原成 1）
            //   *9.9、     → 9
            //   11.11、    → 11
            // 注意要允许分隔符两侧有空格：OCR 经常把「11.11、」认成「11. 11、」，
            // 不带 \s* 的话双写匹配失败，11 会被重复修正成 1（实测就是这个）。
            val dup = Regex("^[^0-9]{0,3}([0-9]{1,2})\\s*[，.、．。]\\s*([0-9]{1,2})\\s*[、，.．。]").find(head)
            if (dup != null) {
                val a = dup.groupValues[1]
                val b = dup.groupValues[2]
                if (a == b) {
                    val n = a.toIntOrNull()?.takeIf { it in 1..200 }
                    com.fujiang.answer.util.LogX.d(
                        "题号提取(双写): head=[" + head.take(26) + "] -> no=" + n
                    )
                    return@run n
                }
            }

            // 第二优先：点被吞掉的情况，交给 fixDuplicatedNo 还原
            //   *99、    → 9
            //   *1010、  → 10
            val m = Regex("^[^0-9]{0,3}([0-9]{1,4})").find(head)
            val digits = m?.groupValues?.getOrNull(1)
            val n = fixDuplicatedNo(digits)
            com.fujiang.answer.util.LogX.d(
                "题号提取: head=[" + head.take(26) + "] 数字串=[" + (digits ?: "无") + "] -> no=" + n
            )
            n
        }
        // 填空题本来就没有选项行，不能因为 optLines 空就把整题丢掉
        // （这里是之前填空题整片「切题失败」的真正原因）
        // 题型标记明确时，选项为空也放行：
        //  - 【填空题】本来就没有选项
        //  - 【判断题】【单选题】【多选题】的选项可能滚到屏幕外，
        //    这时应该交给上层「选项不足 → 退 PP-OCRv5 重认」兜底，而不是判空丢弃。
        // 实测：题干折行成「…包括?【多选」+「题】」时，如果只认「填空」，
        // 这一整题会被判失败，程序在它上面空转 90 秒（卡在第 8 题就是这个）。
        if (optLines.isEmpty() &&
            !stemRaw.contains("填空") &&
            !stemRaw.contains("判断") &&
            !stemRaw.contains("单选") &&
            !stemRaw.contains("多选")
        ) return null

        var stem = stripLead(stemRaw).replace(NOISE, "").replace(TYPE_TAG, "").replace(TRAILING_TAG, "")
            .replace(QUESTION_NO_ANY, "").replace(TAIL_NOISE, "").trim()
        // 清掉悬浮球被 OCR 进来的「答」（常粘在题干或选项末尾）
        stem = stem.replace(Regex("[\\s]*答$"), "").trim()
        stem = fixOcr(stem)
        if (stem.isEmpty()) return null

        // 选项：一行一个（问卷星的选项都是独立行），保留原始包围盒用于点击
        // 过滤掉悬浮球被 OCR 读进来的噪声（「答」、单个括号等）
        val NOISE_TOKENS = setOf("答", "）", ")", "】", "]", "（", "(", "【", "[", "√", "×", "□", "○")

        // 硬边界兜底：下一题的首行偶尔因为 OCR 缺字没被 block 划分抓住，
        // 这时它会落进本题的选项里，把题干文本一起带进查询串 → 题库查不到 → 跳题。
        val rawOptLines = optLines.filterNot { isQuestionLine(it.text) }
        val trimmedOptLines = rawOptLines.take(MAX_OPTIONS)
        val suspectSplit = rawOptLines.size > MAX_OPTIONS

        // ============ 关键：options 和 rects 必须同步过滤 ============
        //
        // 踩过的坑（这是「答案和实际选中的不一致」的真正原因）：
        // 之前 options 做了 filter（滤掉「答」、单个括号这类噪声），
        // 但 rects 直接 map 全部行 —— 一旦有行被过滤掉，两个列表的索引就错位了。
        //
        // 现场例子：
        //   行 0 = "答"           ← 被 filter 掉
        //   行 1 = "A清理呼吸道"   ← 保留
        //   行 2 = "B建立呼吸"     ← 保留
        //   options = ["A清理呼吸道", "B建立呼吸"]
        //   rects   = [答的框, A的框, B的框]
        //   → options[0] 对应的是 rects[0] = 「答」的位置
        //   → 屏幕显示「选了 BCDE」，实际点中的是 A/B/C/D 四个位置
        //   这就是用户看到的「答案和实际选择不一致」。
        //
        // 修法：先做一次统一的合法性过滤，options 和 rects 都从同一份结果分支出来。
        val validOptLines = trimmedOptLines.filter {
            val txt = fixOcr(it.text.trim())
            txt.isNotEmpty() && txt !in NOISE_TOKENS && txt.length >= 2
        }
        val options = validOptLines.map { stripOptionPrefix(fixOcr(it.text.trim())) }
        val rects = validOptLines.map { RectF(it.box) }
        // 题型标记明确时，允许选项为空：
//  - 【填空题】本来就没有选项
//  - 【判断题】/【单选题】/【多选题】的选项可能滚到屏幕外，
//    这时应该交给上层「选项不足 → 退 PP-OCRv5 重认」兜底，而不是直接判空丢弃。
if (options.isEmpty() &&
    !stemRaw.contains("填空") &&
    !stemRaw.contains("判断") &&
    !stemRaw.contains("单选") &&
    !stemRaw.contains("多选")
) return null

        if (suspectSplit) {
            LogX.w("选项数异常：识别到 ${rawOptLines.size} 个（上限 $MAX_OPTIONS），疑似混入下一题，已截断")
        }

        // 题型用「清洗前的原始题干」判断：
        // 「【多选题】」这种标记会在清洗时被删掉，用清洗后的题干永远判不出多选，
        // 结果题库按单选返回一个答案，多选题只点一个选项。
        // 填空题：原始题干里带「填空」就直接标 2，不然后面会被当成选择题点
        val type = if (stemRaw.contains("填空")) 2 else inferType(stemRaw, options.size)

        return ParsedQuestion(
            stem = stem,
            options = options,
            type = type,
            optionRects = rects,
            stemBottom = stemLines.maxOf { it.box.bottom },
            suspectSplit = suspectSplit
        ,
            no = extractedNo
        )
    }

    /** 判断一行文字是不是「题目行」（题号开头 + 后面跟中文） */
    fun isQuestionLine(text: String): Boolean = QUESTION_LINE.containsMatchIn(stripLead(text))

    private fun buildStem(lines: List<OcrLine>, stripNo: Boolean): String {
        if (lines.isEmpty()) return ""
        val raw = lines.sortedBy { it.box.top }
            .joinToString("") { it.text }
        var s = raw.replace(NOISE, "").trim()
        // 去掉题型标记（【单选题】等，右括号常被 OCR 吞掉，这里连未闭合的尾巴一起清）
        s = s.replace(TYPE_TAG, "").trim()
        s = s.replace(TRAILING_TAG, "").trim()
        if (stripNo) {
            s = s.replace(QUESTION_NO_ANY, "").trim()
        }
        s = s.replace(TAIL_NOISE, "").trim()
        return fixOcr(s)
    }

    /**
     * 选项聚合规则：
     *  - 一行以「A./B./C./D.」开头 → 开一个新选项
     *  - 否则 → 并入上一个选项（处理选项文字换行）
     */
    private fun buildOptions(lines: List<OcrLine>, pattern: Regex): Pair<List<String>, List<RectF>> {
        if (lines.isEmpty()) return emptyList<String>() to emptyList()
        val buffers = mutableListOf<Pair<StringBuilder, RectF>>()
        // 以行高推断「跨行」：与上一行顶部距离超过 1.8 倍行高视为新块
        var lastTop = Float.NaN
        var lastHeight = 0f

        lines.sortedBy { it.box.top }.forEach { line ->
            val text = line.text.trim()
            if (text.isEmpty()) return@forEach

            val isNewByMarker = pattern.containsMatchIn(text)
            val isNewByGap = !lastTop.isNaN() && line.box.top - lastTop > lastHeight * 1.8f
            val startNew = isNewByMarker || (buffers.isNotEmpty() && isNewByGap)

            if (startNew || buffers.isEmpty()) {
                // 去掉选项号前缀，并纠正 OCR 错字（「两28周」→「满28周」）
                val cleaned = pattern.find(text)?.let {
                    text.substring(it.range.last + 1).trim()
                } ?: text
                buffers += StringBuilder(fixOcr(cleaned)) to RectF(line.box)
            } else {
                buffers.last().first.append(fixOcr(text))
                // 扩大包围盒，点击时取整个选项块的中心
                buffers.last().second.union(line.box)
            }
            lastTop = line.box.top
            lastHeight = line.box.height().coerceAtLeast(1f)
        }

        return buffers.map { it.first.toString().trim() } to buffers.map { it.second }
    }

    /**
     * 题型推断。
     *
     * 最后一条 `optionCount >= 5 → 多选` 是结构性判据，不依赖 OCR 是否读对关键词。
     * 依据（已确认的实际规律）：
     *   判断题 = 2 个选项（对 / 错）
     *   单选题 = 3–4 个选项
     *   多选题 = 5 个及以上
     * 所以关键词被读歪时（「包括」→「内容包」），靠选项数量就能把多选题捞回来。
     */
    private fun inferType(stem: String, optionCount: Int): Int = when {
        ESSAY_HINT.containsMatchIn(stem) -> 4
        JUDGE_HINT.containsMatchIn(stem) || optionCount == 2 -> 3
        MULTI_HINT.containsMatchIn(stem) -> 1
        optionCount >= 5 -> 1
        else -> 0
    }
}
