package com.fujiang.answer.engine

/**
 * 答案对齐：把题库返回的「文字答案」映射成「当前屏幕上的选项下标」。
 *
 * 为什么要这一步：同一道题，每个考生看到的选项顺序可能不同，
 * 题库给的往往是文字（"特殊侵权责任"），不能直接拿来当 index 用。
 */
object Matcher {

    /** 相似度阈值：低于此值宁可判红让用户确认，也不点错 */
    private const val THRESHOLD = 0.6

    /**
     * @param texts 题库答案文本
     * @param options 当前选项文本
     * @return 命中的选项下标，升序去重
     */
    fun align(texts: List<String>, options: List<String>): List<Int> {
        if (texts.isEmpty() || options.isEmpty()) return emptyList()
        val normalizedOptions = options.map { normalize(it) }
        val hits = mutableListOf<Int>()

        for (raw in texts) {
            val t = normalize(raw)
            if (t.isEmpty()) continue
            var bestIdx = -1
            var bestScore = 0.0
            normalizedOptions.forEachIndexed { idx, opt ->
                val s = similarity(t, opt)
                if (s > bestScore) {
                    bestScore = s
                    bestIdx = idx
                }
            }
            if (bestIdx >= 0 && bestScore >= THRESHOLD && bestIdx !in hits) {
                hits += bestIdx
            }
        }
        return hits.sorted()
    }

    fun toKeys(indices: List<Int>): List<String> =
        indices.mapNotNull { i -> ('A' + i).takeIf { i in 0..25 }?.toString() }

    fun keyText(indices: List<Int>): String = toKeys(indices).joinToString("")

    /** 归一化：去标点空白、转小写 */
    fun normalize(s: String): String =
        s.replace(Regex("[\\s\\p{Punct}，。、；：？！（）【】《》\"'·]"), "").lowercase()

    /**
     * 0..1 的相似度。
     *
     * 两个信号的较大者：
     *  - 编辑距离相似度（整体像不像）
     *  - 双向包含（短答案被长选项包住，比如「特殊侵权责任」被「过错推定责任」干扰时更稳）
     */
    fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val base = 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
        val contains = if (a.contains(b) || b.contains(a)) {
            minOf(a.length, b.length).toDouble() / maxOf(a.length, b.length) * 0.95
        } else 0.0
        return maxOf(base, contains)
    }

    fun levenshtein(a: String, b: String): Int {
        val n = a.length
        val m = b.length
        if (n == 0) return m
        if (m == 0) return n
        var prev = IntArray(m + 1) { it }
        var cur = IntArray(m + 1)
        for (i in 1..n) {
            cur[0] = i
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(
                    cur[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[m]
    }
}
