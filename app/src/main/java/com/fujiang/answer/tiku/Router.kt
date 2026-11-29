package com.fujiang.answer.tiku

import com.fujiang.answer.data.Db
import com.fujiang.answer.model.ParsedQuestion
import com.fujiang.answer.util.LogX
import com.fujiang.answer.util.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 查库结果（未对齐到选项字母） */
data class QueryResult(
    val texts: List<String>,
    val source: String,
    val confidence: Float,
    val credits: Int,
    val costMs: Long
)

/**
 * 积分预算：按自然日累计，超过上限就拒绝付费查询。
 */
class CreditBudget(private val settings: Settings) {

    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.CHINA)
    private var day: String = dayFmt.format(Date())
    private var used: Int = 0

    private fun rollIfNeeded() {
        val today = dayFmt.format(Date())
        if (today != day) {
            day = today
            used = 0
        }
    }

    fun allow(): Boolean {
        rollIfNeeded()
        val limit = settings.dailyCreditLimit
        if (limit <= 0) return true
        return used < limit
    }

    fun consume(n: Int = 1) {
        rollIfNeeded()
        used += n
        LogX.i("积分消耗 $n，今日累计 $used / ${settings.dailyCreditLimit}")
    }

    fun usedToday(): Int {
        rollIfNeeded()
        return used
    }
}

/**
 * 题库路由 —— 省钱的那一刀在这里。
 *
 * 三段式：
 *   1. 本地缓存      2ms，零成本
 *   2. 免费源并发    1.5s 超时，命中即停
 *   3. 付费源        逐个试，命中即停
 *
 * 关键：付费源绝不与免费源并发。并发 = 每道题都扣积分，
 * 哪怕免费源已经命中，钱也照烧。
 */
class Router(
    private val db: Db,
    private val settings: Settings,
    private val budget: CreditBudget
) {

    /**
     * 主观题线索（和 Structurer 里同一套）：
     * 题干出现这些词，一律按主观题处理，直接交给 AI。
     */
    private val ESSAY_HINT_RUNTIME =
        Regex("(简答|问答|简述|试述|论述|请说明|请写出|名词解释|解释题|填空)")

    private fun freeSources(): List<TikuSource> = buildList {
        add(IcodefSource())
    }

    private fun paidSources(): List<TikuSource> = buildList {
        if (settings.usePaidSource) add(WannengSource(settings.wannengToken))
    }

    suspend fun ask(q: ParsedQuestion): QueryResult? {
        val ai = aiSource()

        // ========== 纯 AI 模式（对比测试用）==========
        // 跳过本地缓存、免费源、付费题库，所有题一律交给 DeepSeek。
        // 用来量化「纯 AI」和「题库 + AI」的差距：速度、准确率、成本。
        if (settings.forceAiOnly) {
            if (ai == null) {
                LogX.w("纯 AI 模式已开启但没有可用 Key")
                return null
            }
            val t0 = System.currentTimeMillis()
            val phrases = runCatching { ai.answerDirectly(q) }.getOrNull()
            if (phrases.isNullOrEmpty()) {
                LogX.w("纯 AI 模式：AI 未给出答案")
                return null
            }
            val texts = if (q.options.isEmpty()) {
                phrases
            } else {
                phrases.mapNotNull { letter -> q.options.getOrNull(letter[0] - 'A') }
            }
            if (texts.isEmpty()) return null
            val cost = System.currentTimeMillis() - t0
            LogX.i("纯 AI 作答：${phrases.joinToString("").take(30)} 耗时 ${cost}ms")
            return QueryResult(texts, "deepseek", 0.7f, 0, cost)
        }

        // ========== 主观题：填空 / 简答 / 问答 / 名词解释 ==========
        // 按定好的分工，这类题**全部由 DeepSeek 回答**，题库不参与。
        // 理由：填空题的答案只有一个词，题库常常给回一段解释；
        //      简答/问答/名词解释本来就没有标准答案可查，只能生成。
        if (isSubjective(q)) {
            if (ai != null) {
                val t0 = System.currentTimeMillis()
                ai.answerDirectly(q)?.let { phrases ->
                    val cost = System.currentTimeMillis() - t0
                    LogX.i("主观题交给 AI：${phrases.joinToString("").take(30)} 耗时 ${cost}ms")
                    return QueryResult(
                        texts = phrases,
                        source = "deepseek",
                        confidence = 0.75f,
                        credits = 0,
                        costMs = cost
                    )
                }
                LogX.w("AI 主观题作答失败，退回题库兜底")
            }
            // AI 不可用时退回题库，至少不空着
            return queryAll(q)
        }

        // ========== 客观题：单选 / 多选 / 判断 / 案例分析选择题 ==========
        // 题库优先（便宜、准），但题库慢（实测中位 2.4 秒）。
        // AI 只要 0.37 秒——所以让 AI 先跑 1 秒，它要是能出答案就直接用，
        // 出不来再把题库的结果拿过来。这样大多数题 1 秒内结束，慢的才等题库。
        queryAll(q)?.let { return it }

        val aiOk = ai != null && settings.useAiDirect
        val dbOk = settings.usePaidSource && budget.allow()

        if (aiOk && dbOk) {
            return coroutineScope {
                val aiJob = async(Dispatchers.IO) {
                    val t0 = System.currentTimeMillis()
                    val phrases = runCatching { ai!!.answerDirectly(q) }.getOrNull()
                        ?: return@async null
                    val texts = phrases.mapNotNull { letter -> q.options.getOrNull(letter[0] - 'A') }
                    if (texts.isEmpty()) null
                    else {
                        LogX.i("AI 先回：${phrases.joinToString("")} 耗时 ${System.currentTimeMillis() - t0}ms")
                        QueryResult(texts, "deepseek", 0.6f, 0, System.currentTimeMillis() - t0)
                    }
                }
                val dbJob = async(Dispatchers.IO) { queryPaidOnly(q) }

                // AI 给 1 秒机会；它慢就等题库
                val aiResult = withTimeoutOrNull(1000) { aiJob.await() }
                if (aiResult != null) {
                    dbJob.cancel()
                    return@coroutineScope aiResult
                }
                // AI 没赶上，拿题库的
                dbJob.await() ?: aiJob.await()
            }
        }

        if (dbOk) return queryPaidOnly(q)
        if (aiOk) {
            val t0 = System.currentTimeMillis()
            ai!!.answerDirectly(q)?.let { phrases ->
                val texts = phrases.mapNotNull { letter -> q.options.getOrNull(letter[0] - 'A') }
                if (texts.isNotEmpty()) {
                    return QueryResult(texts, "deepseek", 0.6f, 0, System.currentTimeMillis() - t0)
                }
            }
        }

        // 都失败了，最后试一次 AI 纠错后重查
        if (ai != null && settings.useAiFix) {
            val t0 = System.currentTimeMillis()
            val fixed = ai.fixOcrText(q.stem)
            if (fixed != null && fixed != q.stem) {
                LogX.i("AI 纠错：「${q.stem.take(24)}」→「${fixed.take(24)}」")
                queryAll(q.copy(stem = fixed), skipFree = true)?.let {
                    return it.copy(source = "${it.source}+AI修复", costMs = System.currentTimeMillis() - t0)
                }
            }
        }

        return null
    }

    /** 只跑付费题库（供并发路径使用） */
    private suspend fun queryPaidOnly(q: ParsedQuestion): QueryResult? {
        val t0 = System.currentTimeMillis()
        for (src in paidSources()) {
            val texts = runCatching { src.query(q) }.getOrNull() ?: continue
            if (texts.isEmpty()) continue
            budget.consume(1)
            val cost = System.currentTimeMillis() - t0
            persist(q, texts, src.id)
            LogX.i("付费源 ${src.id} 命中，耗时 ${cost}ms")
            return QueryResult(texts, src.id, 0.95f, 1, cost)
        }
        return null
    }

    /**
     * 是否主观题（全部交给 AI）。
     * 填空(2) / 简答(4) / 以及题干里带「简答/问答/名词解释」的。
     */
    private fun isSubjective(q: ParsedQuestion): Boolean {
        if (q.type == 2 || q.type == 4) return true
        return ESSAY_HINT_RUNTIME.containsMatchIn(q.stem)
    }

    /** 配了 Key 且开了至少一个开关才返回实例，否则省掉整个网络调用 */
    private fun aiSource(): DeepSeekSource? {
        if (!settings.aiEnabled()) return null
        return DeepSeekSource(
            apiKey = settings.deepseekKey,
            baseUrl = settings.deepseekBaseUrl,
            model = settings.deepseekModel
        )
    }

    /** 原来的三级题库查询（缓存 → 免费 → 付费），被 AI 兜底复用 */
    private suspend fun queryAll(q: ParsedQuestion, skipFree: Boolean = false): QueryResult? {
        val t0 = System.currentTimeMillis()

        // ---- 1. 本地缓存 ----
        db.findCached(q.stem, q.options)?.let { c ->
            LogX.d("本地命中: ${c.answerText}")
            return QueryResult(
                texts = c.answerText.split("#").filter { it.isNotBlank() },
                source = "local",
                confidence = 1f,
                credits = 0,
                costMs = System.currentTimeMillis() - t0
            )
        }

        // ---- 2. 免费源并发 ----
        if (settings.useFreeSources && !skipFree) {
            val free = withTimeoutOrNull(settings.freeSourceTimeoutMs) {
                coroutineScope {
                    freeSources().map { src ->
                        async {
                            runCatching { src.query(q) }.getOrDefault(emptyList())
                                .let { src.id to it }
                        }
                    }.awaitAll()
                }
            }
            free?.firstOrNull { it.second.isNotEmpty() }?.let { (id, texts) ->
                val cost = System.currentTimeMillis() - t0
                persist(q, texts, "free")
                LogX.i("免费源 $id 命中，耗时 ${cost}ms")
                return QueryResult(texts, id, 0.9f, 0, cost)
            }
            if (settings.useFreeSources && !skipFree) {
                LogX.d("免费源未命中，耗时 ${System.currentTimeMillis() - t0}ms")
            }
        }

        // ---- 3. 付费源 ----
        if (settings.usePaidSource && budget.allow()) {
            for (src in paidSources()) {
                val texts = runCatching { src.query(q) }.getOrNull() ?: continue
                if (texts.isEmpty()) continue
                budget.consume(1)
                val cost = System.currentTimeMillis() - t0
                persist(q, texts, src.id)
                LogX.i("付费源 ${src.id} 命中，耗时 ${cost}ms")
                return QueryResult(texts, src.id, 0.95f, 1, cost)
            }
            LogX.d("付费源未命中或积分不足")
        }

        return null
    }

    private fun persist(q: ParsedQuestion, texts: List<String>, source: String) {
        runCatching {
            db.saveCache(
                stem = q.stem,
                options = q.options,
                type = q.type,
                answerKey = "",
                answerText = texts.joinToString("#"),
                source = source
            )
        }.onFailure { LogX.e("缓存写入失败", it) }
    }
}
