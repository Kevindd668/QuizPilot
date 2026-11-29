package com.fujiang.answer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.RectF
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.fujiang.answer.R
import com.fujiang.answer.data.Db
import com.fujiang.answer.data.Template
import com.fujiang.answer.data.TemplateRepo
import com.fujiang.answer.engine.Capturer
import com.fujiang.answer.engine.Matcher
import com.fujiang.answer.engine.OcrEngine
import com.fujiang.answer.engine.Structurer
import com.fujiang.answer.engine.Tapper
import com.fujiang.answer.model.OcrLine
import com.fujiang.answer.tiku.CreditBudget
import com.fujiang.answer.tiku.Router
import com.fujiang.answer.util.Hash
import com.fujiang.answer.util.LogX
import com.fujiang.answer.util.Settings
import com.fujiang.answer.util.realScreenSize
import com.fujiang.answer.util.scaleTo
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * 主服务：前台通知 + 状态机循环。
 *
 * 状态流转：
 *   IDLE → SCAN → RECOGNIZE → QUERY → ALIGN → TAP → NEXT → (loop)
 *
 * 每一步都有超时与降级；连续 3 次识别结果一致判定页面卡死，停下来提示。
 */
class AnswerService : Service() {

    companion object {
        const val ACTION_START = "com.fujiang.answer.START"
        const val ACTION_STOP = "com.fujiang.answer.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        // 悬浮球状态
        const val STATE_IDLE = 0
        const val STATE_SCANNING = 1
        const val STATE_ANSWERED = 2
        const val STATE_ALERT = 3

        private const val CHANNEL_ID = "answer_service"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 状态回调，供悬浮球订阅 */
        @Volatile
        var stateListener: ((Int) -> Unit)? = null

        /** 提示消息回调 */
        @Volatile
        var messageListener: ((String) -> Unit)? = null

        /** 自家界面的词：撞上就说明帧是旧画面，别拿去查库 */
        private val UI_NOISE = listOf(
            "答题小助手", "自动答题", "已完成", "平台模板", "本地缓存",
            "自动化等级", "导出日志", "重新加载", "屏幕捕获", "悬浮窗"
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null

    private lateinit var settings: Settings
    private lateinit var repo: TemplateRepo
    private lateinit var db: Db
    private lateinit var ocr: OcrEngine
    private lateinit var router: Router
    private lateinit var tapper: Tapper

    /** 屏幕尺寸缓存，给 Tapper 做安全区判断用 */
    private var screenW = 1080
    private var screenH = 2340
    private var budget: CreditBudget? = null

    private var projection: MediaProjection? = null
    private var capturer: Capturer? = null

    @Volatile
    private var abortRequested = false

    private var lastHash: String = ""
    private var lastAnswerAt: Long = 0L
    private var sameStemCount = 0
    private var lastStem: String = ""
    private var lastDiagAt: Long = 0L
    private var debugDumpCount = 0

    /** 已经判定「跳过」的题（查不到 / 填空题 / 无法对齐），不再重复处理 */
    /**
     * 已跳过的题：hash -> 登记时间。
     *
     * 为什么带时间戳：原来是纯 Set，服务不重启就永远记着。
     * 实测开了第二份问卷、题目和上一份重合时，程序一看「这题跳过过」就直接翻页，
     * 15 道题能跳掉 6 道。现在 5 分钟后自动失效。
     */
    private val skippedHashes = mutableMapOf<String, Long>()
    private val SKIP_TTL_MS = 5 * 60 * 1000L

    /**
     * 已经点过的题：hash -> 首次点的时间。
     *
     * 指纹修好之后，理论上同一题只会算出一个 hash。
     * 但 OCR 仍可能给出差异较大的题干（比如少认了开头的字），
     * 所以再加一道 60 秒的冷却：同一道题点过一次，一分钟内绝不再点。
     * 这是「反选」的最后一道保险。
     */
    private val answeredHashes = mutableMapOf<String, Long>()
    private val ANSWER_TTL_MS = 60 * 1000L

    /**
     * 已完成的题号。
     *
     * 这是「按顺序推进」的唯一依据。题号是页面上唯一不会随 OCR 漂移的身份标识：
     * 题干可能被认成「腹腹后」或「腹膜后」，但「9.9、」永远是 9。
     *
     * 和 skippedHashes 的区别：
     *   doneNos    = 已经答完的题，看到就滚过去
     *   skippedHashes = 查不到答案而放弃的题，同样滚过去
     */
    private val doneNos = mutableSetOf<Int>()

    /**
     * 跳题守卫连续回滚次数。
     *
     * 踩过的坑：进度表被清空后 next 永远是 1，而屏幕停在第 12 题，
     * 守卫就一直「应该做第 1 题，看到第 12 题 → 往回滚」，滚到底也看不到第 1 题，
     * 结果无限回滚、一题不答。
     * 所以连滚 3 次还到不了位，就承认现实：从当前位置开始，前面的一律标记为已跳过。
     */
    private var jumpGuardRetries = 0

    /**
     * 连续认出「状态栏垃圾题干」的次数。
     *
     * 实测坑：卡在页面某个位置时，每轮 tick 都会认出一堆「囚如中8念40%」的垃圾，
     * 然后回滚 500px，下一轮又是同样的垃圾——每次间隔 3 秒，硬卡 211 秒。
     * 这里累计次数，到阈值就改成大幅回滚，最后干脆通知用户。
     */
    private var garbageRetries = 0
    private var consecutiveSkips = 0
    private var lastSkipHash = ""
    private var sameSkipCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        repo = TemplateRepo(this)
        db = Db.get(this)
        ocr = OcrEngine(this)
        budget = CreditBudget(settings)
        router = Router(db, settings, budget!!)
        tapper = AccessService.tapper()
        repo.loadAll()
        LogX.init(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundCompat("准备中…")
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (code == 0 || data == null) {
                    notifyMessage("缺少屏幕捕获授权")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startCapture(code, data)
                startLoop()
            }
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------- 捕获

    private fun startCapture(resultCode: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = runCatching { mpm.getMediaProjection(resultCode, data) }.getOrNull()
        if (projection == null) {
            notifyMessage("屏幕捕获初始化失败")
            stopSelf()
            return
        }
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                LogX.w("MediaProjection 被系统停止")
                stopSelf()
            }
        }, null)

        val size = realScreenSize()
        val density = resources.displayMetrics.densityDpi
        capturer = Capturer(projection!!, size.x, size.y, density)
    }

    // ---------------------------------------------------------------- 主循环

    private fun startLoop() {
        if (loopJob?.isActive == true) return
        isRunning = true
        abortRequested = false
        loopJob = scope.launch {
            if (!ocr.init()) {
                notifyMessage("OCR 模型未就绪，请在 assets/ocr 放入模型")
                setState(STATE_ALERT)
            }
            loop()
        }
    }

    private suspend fun loop() {
        while (scope.isActive && isRunning && !abortRequested) {
            runCatching { tick() }
                .onFailure { LogX.e("循环异常", it) }
            delay(400)
        }
        LogX.i("主循环结束")
        setState(STATE_IDLE)
    }

    private suspend fun tick() {
        val cap = capturer ?: return
        val pkg = AccessService.currentPackage

        // 诊断：每 3 秒记一次当前包名与模板匹配结果（真机上 logcat 被国产 ROM 屏蔽，只能靠文件日志）
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastDiagAt > 3000) {
            lastDiagAt = nowMs
            val hit = repo.resolveByPackage(pkg)
            LogX.d("tick 诊断: pkg='$pkg' 模板='${hit?.name ?: "未匹配"}'")
        }

        if (pkg.isBlank() || pkg == packageName) return

        // 刚切换 App 的头 1.5 秒不干活：
        // VirtualDisplay 还在吐上一屏的旧帧，这时候识别出来的是「上一个界面」，
        // 实测会把自家设置页当成题目去查库并误点击。
        val sinceSwitch = android.os.SystemClock.elapsedRealtime() - AccessService.lastPackageChangeAt
        if (sinceSwitch < 1500) {
            LogX.d("包名刚切换 ${sinceSwitch}ms，等画面刷新")
            return
        }

        val template = repo.resolveByPackage(pkg) ?: run {
            setState(STATE_IDLE)
            return
        }

        setState(STATE_SCANNING)
        val size = realScreenSize()
        val frame = cap.grab() ?: run {
            LogX.w("取帧失败")
            return
        }

        try {
            // 认题：先只认上半屏（约 5 秒，比整屏快一半）。
            // 理由：程序每轮只处理「最上面那道题」，题号必然在上半屏，
            // 下半屏的字对这次决策毫无贡献。
            // 上半屏没有题号 → 说明题被滚到下方了（少见）→ 退整屏保底。
            val halfH = (frame.height * 0.5f).toInt().coerceAtLeast(1)
            val half = Bitmap.createBitmap(frame, 0, 0, frame.width, halfH)
            val halfLines = ocr.recognize(half)
            half.recycle()

            val lines = if (halfLines.any { Structurer.isQuestionLine(it.text) }) {
                halfLines
            } else {
                LogX.d("上半屏无题号，退整屏认题")
                ocr.recognize(frame)
            }

            if (lines.isEmpty()) {
                LogX.d("OCR 空：没读到文字")
                setState(STATE_IDLE)
                return
            }

            LogX.d(
                "OCR 结果：${lines.size} 行\n  " +
                    lines.take(12).joinToString(" | ") { it.text }.take(160)
            )

            var question: com.fujiang.answer.model.ParsedQuestion =
                Structurer.buildFromFullScreen(lines) ?: run {
                    LogX.d("整屏切题失败：屏幕里没有识别到题号行（可能在提交页或停在半截）")
                    setState(STATE_IDLE)
                    return
                }

            // ML Kit 会漏掉页面下方的选项（实测多选题 6 个只认出 2 个），
            // 选项一少，答案索引就错位，多选还可能只点到 1 个。
            // 这里做一次兜底：客观题选项少于 3 个时，退 PP-OCRv5 重认这一屏。
            val needRetry = (question.type == 0 || question.type == 1 || question.type == 3) &&
                question.options.size < 3
            if (needRetry) {
                LogX.w("选项只有 ${question.options.size} 个，退 PP-OCRv5 重认")
                ocr.useMlKit = false
                val retryLines = runCatching { ocr.recognize(frame) }.getOrDefault(emptyList())
                ocr.useMlKit = true
                val retryQ = Structurer.buildFromFullScreen(retryLines)
                if (retryQ != null && retryQ.options.size > question.options.size) {
                    LogX.i("重认后选项 ${question.options.size} -> ${retryQ.options.size} 个，采用新结果")
                    question = retryQ
                }
            }

            // ---- 第三层防护：题干质量兜底 ----
            // 题号滚出屏幕时，切题会用顶部的「12:49 / 84% / KB/s」当题干，
            // 选项坐标全错、点击全失败。识别到这种垃圾就向上回滚重认。
            if (looksLikeGarbage(question.stem)) {
                garbageRetries++
                // 回滚距离递增：500 → 900 → 1400。
                // 固定 500px 在「题号滚出屏幕很远」时根本够不回来，
                // 每轮都回滚 500、下轮又是垃圾，硬卡 200 多秒。
                val back = when {
                    garbageRetries <= 2 -> 500f
                    garbageRetries <= 4 -> 900f
                    else -> 1400f
                }
                LogX.w("题干疑似状态栏垃圾（" + question.stem.take(20) + "），第 ${garbageRetries} 次，回滚 ${back.toInt()}px")

                // 连续 8 次都认不到正常题目 → 判定这个位置彻底卡死，通知用户别等了
                if (garbageRetries >= 8) {
                    garbageRetries = 0
                    LogX.w("连续 8 次回滚仍认不到正常题目，暂停服务")
                    notifyMessage("卡住了：连续多次认不到题目，请手动滚动一下再启动")
                    setState(STATE_ALERT)
                    isRunning = false
                    return
                }

                var fixed: com.fujiang.answer.model.ParsedQuestion? = null
                for (attempt in 1..2) {
                    if (fixed != null) break
                    scrollUp(size, back)
                    delay(450)
                    val f2 = cap.grab() ?: continue
                    val l2 = runCatching { ocr.recognize(f2) }.getOrDefault(emptyList())
                    f2.recycle()
                    val q2 = Structurer.buildFromFullScreen(l2)
                    if (q2 != null && !looksLikeGarbage(q2.stem)) {
                        LogX.i("回滚第 $attempt 次认到正常题目：" + q2.stem.take(24))
                        fixed = q2
                    }
                }
                if (fixed != null) {
                    question = fixed
                } else {
                    LogX.w("回滚两次仍未认到正常题目，本题跳过")
                    setState(STATE_IDLE)
                    return
                }
            }

            LogX.d("切题结果: stem='${question.stem}' type=${question.type} options=${question.options.size} ${
                question.options.joinToString(" / ")
            }")
            if (question.suspectSplit) {
                LogX.w("注意：本题选项数异常，疑似混入下一题内容，查库结果可能不准")
            }

            // 自家界面的关键词：万一帧又滞后，至少别把自己的设置页当题答
            if (UI_NOISE.any { question.stem.contains(it) }) {
                LogX.d("识别到自家界面，跳过：${question.stem.take(30)}")
                setState(STATE_IDLE)
                return
            }

            // 同一道题还在屏幕上：
            //  - 刚答过（3 秒内）→ 什么都不做，等页面自己变
            //  - 已经答过但画面没动（>4 秒）→ 说明上次滚动没生效，再滚一次，别重复点击
            // 题目指纹：统一用「题干前 15 字 + 选项个数」。
            //
            // 为什么不用完整题干 + 完整选项：
            // OCR 每轮都有细微差异（「呼吸」↔「评吸」、「床旁」↔「末旁」），
            // 完整内容做 hash 会让同一道题被反复当成新题：
            //   00:24:44  使用硫酸镁观察要点 → ABCE
            //   00:25:22  同一道题 → ABCDE     ← 多选重复点击 = 反选
            //   00:26:01  又一遍 → BCDF
            // 多选题被点三次，最终勾成什么样完全不可控。
            // 指纹只用题干前 20 字，**绝对不能带选项个数**。
            //
            // 踩过的坑：之前是 stem.take(15) + "|" + options.size。
            // OCR 每轮认出的选项数会波动（同一道题 4→3→5），
            // 结果同一题算出三个不同指纹，被当成三道新题各点一次：
            //   15:18:09  临床特点 4opt → 点 ABCD
            //   15:18:20  临床特点 3opt → 又点 ABC（把 A/B/C 全取消）
            // 现场统计：21 次点击其实只有 12 道题，9 次是重复点击造成的反选。
            val hash = Hash.of(question.stem.take(20), emptyList())
            val now = System.currentTimeMillis()
            // 当前题最后一个选项的底部：滚动距离按它算，避免跳过下一题
            val lastOptBottom = question.optionRects.lastOrNull()?.bottom

            // 之前判定跳过的题（查不到/填空/无法对齐）：直接翻页，别重复浪费积分
            val nowTs = System.currentTimeMillis()
            skippedHashes.entries.removeAll { nowTs - it.value > SKIP_TTL_MS }

            // 识别到第 1 题 → 说明是新问卷或者页面刚刷新过，跳过表整个清空。
            // 否则上一份问卷跳过过的题，在这一份里会被直接跳过（实测 15 题跳 6 题）。
            if (isFirstQuestion(question.stem) && skippedHashes.isNotEmpty()) {
                LogX.i("检测到第 1 题，清空跳过表（原 ${skippedHashes.size} 条）")
                skippedHashes.clear()
            }
            // ========== 题号驱动的顺序控制 ==========
            // 注意：必须用 question.no，**不能**用 extractNo(question.stem)。
            // 切题时 stem 已经被清掉了题号（"9.9、腹膜后肿瘤…" → "腹膜后肿瘤…"），
            // 所以 extractNo(stem) 永远返回 null，顺序控制会完全失效。
            // 只用 question.no，**不加 extractNo(stem) 兜底**。
            // stem 在切题时已经被清掉题号，对它做正则只会产生误判——
            // 实测 stem 里混进 "24小时" 之类的数字时，会把题号算成 24、77 这种鬼值，
            // 然后「跳题守卫」以为自己在第 77 题，疯狂往回滚，彻底卡死。
            val qNo = question.no

            // 新问卷检测：看到第 1 题且已完成过 3 题以上 → 清空进度重新开始
            if (qNo == 1 && doneNos.size >= 3) {
                LogX.i("看到第 1 题（已完成 ${doneNos.size} 题），判定为新问卷，清空进度")
                doneNos.clear()
            }

            // 已答过的题号：只滚动，绝不重复点击
            if (qNo != null && qNo in doneNos) {
                LogX.d("第 $qNo 题已答过（累计 ${doneNos.size} 题），滚到下一题")
                scrollDown(size, lastOptBottom)
                return
            }

            // 顺序守卫：跳题就回滚。
            // 允许跳 1 题（题号可能被 OCR 读错一位），跳 2 题以上才判定为滚过头。
            if (qNo != null) {
                val next = (doneNos.maxOrNull() ?: 0) + 1
                if (qNo > next + 1) {
                    if (jumpGuardRetries >= 3) {
                        // 连滚 3 次还够不到目标题 → 说明前面的题根本不在可滚动范围内。
                        // 这时强行往回滚只会死循环，不如就从当前题开始，
                        // 把前面缺的题号标记成"已跳过"，保证程序能继续往下走。
                        LogX.w("回滚 3 次仍到不了第 $next 题，改为从第 $qNo 题开始（1..${qNo - 1} 标记为跳过）")
                        for (i in 1 until qNo) doneNos.add(i)
                        jumpGuardRetries = 0
                        // 不 return，继续处理当前这道题
                    } else {
                        jumpGuardRetries++
                        LogX.w("跳题：应该做第 $next 题，实际看到第 $qNo 题 → 往回滚（第 $jumpGuardRetries 次）")
                        scrollUp(size, 520f)
                        return
                    }
                } else {
                    jumpGuardRetries = 0
                }
            }

            // 已经点过的题：60 秒内不再点第二次（题号提取失败时的兜底）
            answeredHashes.entries.removeAll { nowTs - it.value > ANSWER_TTL_MS }
            if (qNo == null && answeredHashes.containsKey(hash)) {
                LogX.d("这题 60 秒内点过，跳过重复点击")
                scrollDown(size, lastOptBottom)
                return
            }

            if (skippedHashes.containsKey(hash)) {
                val moved = scrollDown(size, lastOptBottom)
                // 熔断条件：只有「滚动彻底失败」（下一题没被带进视野）才累加。
                // 之前只看 hash 相同就累加，填空题填入后题干前 15 字不变，
                // 会被误判成「卡住」直接停机。
                if (!moved) {
                    if (hash == lastSkipHash) {
                        sameSkipCount++
                        if (sameSkipCount >= 3) {
                            LogX.i("连续 3 次滚动失败且停在同一题，判定已到页面底部")
                            notifyMessage("已到页面底部，已自动停止。往下翻后重新启动即可")
                            setState(STATE_ALERT)
                            sameSkipCount = 0
                            isRunning = false
                            return
                        }
                    } else {
                        lastSkipHash = hash
                        sameSkipCount = 1
                    }
                } else {
                    sameSkipCount = 0
                }
                LogX.d("这题之前跳过了，已翻页")
                return
            }

            // 填空题：没有选项可点，但输入框能拿到节点，所以走「查库 → 直接写进输入框」
            val isFillBlank = question.type == 2 || question.type == 4 ||
                question.stem.contains("填空") || question.stem.contains("空题") ||
                question.stem.contains("简答") || question.stem.contains("问答") ||
                question.stem.contains("___") || question.stem.contains("＿＿") ||
                question.options.any { it.contains("空题") || it.contains("填空") }
            if (isFillBlank) {
                val t0 = System.currentTimeMillis()
                val blankResult = router.ask(question)
                if (blankResult == null || blankResult.texts.isEmpty()) {
                    LogX.i("填空题查不到答案，跳过：${question.stem.take(20)}")
                    skippedHashes[hash] = System.currentTimeMillis()
                    scrollDown(size, lastOptBottom)
                    lastHash = hash
                    lastAnswerAt = now
                    return
                }
                val ans = shortAnswer(blankResult.texts.first(), question.type)
                // 答案校验：题库对填空题常常返回一段解释，提炼后可能剩下「（空题）」这种垃圾。
                // 这种填进去只会污染页面（实测填过之后输入框里的字会被 OCR 当成题干），直接丢弃。
                val badAnswer = ans.isEmpty() ||
                    listOf(
                        "空题", "填空", "单题", "未知", "无法",
                        // 题库对填空题偶尔回「答案：正确」「答案：错误」这种，
                        // 填进数字空里就是纯污染，实测会把页面搞成「超过答案：ml」
                        "答案", "正确", "错误", "解析", "见图", "略"
                    ).any { ans.contains(it) } ||
                    ans.none { it.isDigit() || it.isLetter() } ||
                    // 答案是从题干里抠出来的（比如题干有「24小时内」，答案抓了「24小时」），
                    // 那不是答案，是题干本身的字，填进去只会污染
                    question.stem.contains(ans)
                if (badAnswer) {
                    LogX.i("填空题答案无效（$ans），跳过不填")
                    skippedHashes[Hash.of(question.stem.take(15), emptyList())] = System.currentTimeMillis()
                    lastHash = hash
                    lastAnswerAt = now
                    scrollDown(size, lastOptBottom)
                    return
                }
                // 一题多空：AI 常回「膈肌；骨盆上口」这种分号连写，
                // 直接整串塞进第一个框就全乱了。按分隔符拆开，逐个框填。
                val parts = ans.split("；", ";", "、", "/")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }

                val filled: Boolean = if (parts.size > 1) {
                    LogX.i("检测到 ${parts.size} 个空：${parts.joinToString(" | ")}")
                    var allOk = true
                    parts.forEachIndexed { i, part ->
                        // 每个空往下顺延 90px 找输入框（同一题的空通常纵向排列）
                        val ok = AccessService.fillText(part, question.stemBottom + 40f + i * 90f)
                        LogX.i("  第 ${i + 1} 空 '$part' -> $ok")
                        if (!ok) allOk = false
                        delay(250)
                    }
                    allOk
                } else {
                    AccessService.fillText(ans, question.stemBottom + 40f)
                }
                LogX.i("填空题填入 '$ans' -> $filled (${System.currentTimeMillis() - t0}ms)")
                db.logRun(
                    sessionId = settings.sessionId,
                    template = template.name,
                    question = question.stem,
                    answerKey = ans,
                    source = blankResult.source,
                    confidence = blankResult.confidence,
                    costMs = System.currentTimeMillis() - t0,
                    credits = blankResult.credits,
                    tapped = filled
                )
                lastHash = hash
                lastAnswerAt = now
                if (!filled) {
                    skippedHashes[hash] = System.currentTimeMillis()
                    // 再按「题干前15字」登记一次：万一下一轮题型被填进去的答案带偏（判成单选/判断），
                    // hash 会跟着变，靠前缀这条兜住，保证不重复填
                    skippedHashes[Hash.of(question.stem.take(15), emptyList())] = System.currentTimeMillis()
                    scrollDown(size, lastOptBottom)
                    return
                }
                // 填入成功也要登记跳过：填进去的文字会让下一轮题干变化，光靠 lastHash 挡不住
                skippedHashes[hash] = System.currentTimeMillis()
                skippedHashes[Hash.of(question.stem.take(15), emptyList())] = System.currentTimeMillis()
                setState(STATE_ANSWERED)
                delay(200)
                scrollDown(size, lastOptBottom)
                // 填空题处理完必须 return：否则会继续走下面选择题的查库+对齐逻辑，
                // 白花一次题库查询（实测每次多扣 1 积分），还会因为没选项走进 ALERT。
                return
            }

            // 同一道题还在屏幕上：
            //  - 刚答过（3 秒内）→ 什么都不做，等页面自己变
            //  - 已经答过但画面没动（>4 秒）→ 说明上次滚动没生效，再滚一次，别重复点击
            if (hash == lastHash) {
                if (now - lastAnswerAt > 4000) {
                    LogX.d("同一题仍在屏幕上，补一次滚动")
                    scrollDown(size, lastOptBottom)
                    lastAnswerAt = now
                }
                return
            }

            // 卡死检测：连续 3 次识别到同一道题却没翻页
            if (question.stem == lastStem) {
                sameStemCount++
                if (sameStemCount >= 3) {
                    notifyMessage("疑似卡住：同一题已识别 3 次")
                    setState(STATE_ALERT)
                    sameStemCount = 0
                    return
                }
            } else {
                sameStemCount = 0
                lastStem = question.stem
            }

            val result = router.ask(question)
            if (result == null) {
                // 查不到就跳过：记进跳过集合，滚动到下一题，不再等用户。
                // 否则每一轮都会重新识别同一题、重新查、重新卡住，整份问卷就停在这了。
                skippedHashes[hash] = System.currentTimeMillis()
                LogX.i("查不到答案，跳过并翻页（跳过表 ${skippedHashes.size} 条）")
                setState(STATE_ALERT)
                consecutiveSkips++
                if (consecutiveSkips >= 8) {
                    notifyMessage("连续 8 题都查不到，先停下来看看是不是题库或网络有问题")
                    consecutiveSkips = 0
                    return
                }
                scrollDown(size, lastOptBottom)
                lastHash = hash
                lastAnswerAt = System.currentTimeMillis()
                return
            }
            consecutiveSkips = 0

            val indices = Matcher.align(result.texts, question.options)
            if (indices.isEmpty()) {
                setState(STATE_ALERT)
                notifyMessage("答案无法对齐选项")
                return
            }

            lastHash = hash
            lastAnswerAt = now

            if (settings.autoLevel == Settings.LEVEL_L1) {
                skippedHashes[hash] = System.currentTimeMillis()
                skippedHashes[Hash.of(question.stem.take(15), emptyList())] = System.currentTimeMillis()
                setState(STATE_ANSWERED)
                notifyMessage("答案：${Matcher.keyText(indices)}（${result.source}）")
                delay(1500)
                return
            }

            if (abortRequested) return

            val rects = indices.mapNotNull { question.optionRects.getOrNull(it) }
            if (rects.isEmpty()) {
                setState(STATE_ALERT)
                return
            }
            // 多选题：只用「400ms 间隔」逐个点，**不做补点校验**。
            //
            // 踩过的坑：加了蓝色像素校验后，400ms 时截图 WebView 还没重绘完，
            // 一直读到「没勾上」→ 补点一次 → 反而把刚勾上的取消掉。
            // 现场截图证明点击本身是生效的（题 10 有两个蓝勾），错的是校验时机。
            // 所以干脆只保证间隔够，不补点。
            val tapped = tapper.tapMany(rects, template.offsetY, gapMs = 400)
            LogX.i("已点击 ${tapped}/${rects.size} 项：${Matcher.keyText(indices)}（${result.source}）")
            // 登记完成：优先记题号（顺序推进的依据），题号识别不出来才退回指纹
            garbageRetries = 0      // 答上了说明位置正常，计数器归零
            if (qNo != null) {
                doneNos.add(qNo)
                LogX.i("第 $qNo 题完成，累计 ${doneNos.size} 题")
                notifyMessage("已完成 ${doneNos.size} 题（第 $qNo 题）")
            }
            answeredHashes[hash] = System.currentTimeMillis()

            db.logRun(
                sessionId = settings.sessionId,
                template = template.name,
                question = question.stem,
                answerKey = Matcher.keyText(indices),
                source = result.source,
                confidence = result.confidence,
                costMs = result.costMs,
                credits = result.credits,
                tapped = tapped > 0
            )

            // 答完后按「题干前15字」登记：选项/填空题填入的内容会让下一轮题干走样，
            // 只靠 lastHash 挡不住，登记前缀 hash 才能避免同一题被反复处理。
            skippedHashes[hash] = System.currentTimeMillis()
            skippedHashes[Hash.of(question.stem.take(15), emptyList())] = System.currentTimeMillis()
            setState(STATE_ANSWERED)
            delay(400)

            if (template.autoNext && settings.autoLevel >= Settings.LEVEL_L2) {
                goNext(template, size, lastOptBottom)
            }
            delay(randomJitter(template))
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    /**
     * 翻页。
     *
     * 性能版：先直接滚，不预先扫屏。
     * 原来一进来就整屏 OCR 找「下一题」按钮，花 3.7 秒，
     * 而问卷星网页版根本没有这个按钮——今天 99 次滚动，命中 0 次。
     *
     * 改成：先滚；滚不动了（可能真的到提交页），才回头扫一次按钮。
     */
    private suspend fun goNext(template: Template, size: android.graphics.Point, lastOptBottom: Float? = null) {
        val moved = scrollDown(size, lastOptBottom)
        if (moved) return

        // 滚不动了才值得花一次 OCR 看看有没有「下一题 / 提交」按钮
        val cap = capturer ?: return
        val frame = cap.grab() ?: return
        try {
            val lines = ocr.recognize(frame)
            val nextHit = findText(lines, template.nextText)
            val submitHit = findText(lines, template.submitText)

            when {
                nextHit != null -> {
                    LogX.i("滚动失败但发现翻页按钮：${nextHit.text}")
                    tapper.tapCenter(nextHit.box)
                    delay(randomJitter(template))
                }
                submitHit != null -> {
                    LogX.i("检测到提交按钮：${submitHit.text}")
                    notifyMessage("已到提交页，请确认后手动提交")
                    setState(STATE_ALERT)
                }
                else -> LogX.d("滚动失败且没有按钮，确实到底了")
            }
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    /**
     * 翻到下一题。
     *
     * 性能版本（目标单题 ≤ 9 秒）：
     *   - 滚 2 步（约 888px，覆盖绝大多数题目高度）→ 验证 1 次
     *   - 没到位 → 补滚 3 步（约 1332px）→ 再验证 1 次
     *   - 还没到位 → 判定到底，不再硬试
     *
     * 为什么是 2+3 而不是 1+2+3：
     * 原来按 1→2→3 递增连发，每轮都验证一次，一题最多 OCR 3 次（11 秒）。
     * 实测 90% 的题滚 2 步就够，把这个场景做快，异常情况才付第二次验证的钱。
     *
     * 保留了「第一次失败后再补滚再验证」——这是用户明确要求的兜底，
     * 宁可多花 1.8 秒，也不能因为一次没滚准就把题丢了。
     */
    /**
     * 滚动到下一题。
     *
     * 性能核心：用「画面指纹」代替「OCR 认题号」来判断滚动有没有生效。
     *
     * 为什么能这么判：滚 3 步 = 1332px，这个距离足够把当前题推出屏幕。
     *   - 页面真滚了 → 顶部条带的像素一定变化 → 指纹不同
     *   - 页面到底了 → 手势无效，画面一动不动 → 指纹完全相同
     *
     * 一次 OCR 要 5 秒，一次指纹只要 10 毫秒。一题省 10 秒。
     *
     * 风险与兜底：指纹变化只证明「页面动了」，不证明「一定翻页了」。
     * 但即使滚过头或者没滚够，下一轮 tick 会重新认题，
     * 配合 skippedHashes 不会重复作答——比误判成「到底」然后停机安全得多。
     */
    private suspend fun scrollToNext(size: android.graphics.Point, lastOptBottom: Float? = null): Boolean {
        val x = size.x / 2f
        val fromY = size.y * 0.80f

        // ---- 第一层防护：按当前题的实际高度算滚动距离 ----
        // 固定 888px 在题目矮的时候会滚过头，题号被推出屏幕，
        // 后面就会拿状态栏文字当题干，选项坐标全错（实测 30% 点击失败）。
        val dist = if (lastOptBottom != null && lastOptBottom > size.y * 0.25f) {
            (lastOptBottom - size.y * 0.11f).coerceIn(size.y * 0.18f, size.y * 0.60f)
        } else {
            size.y * 0.38f   // 拿不到题高时的兜底（约 888px）
        }

        val before = stripSignature()
        AccessService.swipe(x, fromY, x, (fromY - dist).coerceAtLeast(size.y * 0.10f), 180)
        delay(450)

        val after = stripSignature()
        if (before != null && after != null && before != after) {
            // ---- 第二层防护：确认题号还在屏幕上 ----
            // 画面动了不代表「题号还在视野里」，滚过头时顶部条带全是空白。
            if (lastQuestionText() == null) {
                LogX.w("滚动 ${dist.toInt()}px 后顶部没有题号，疑似滚过头，回滚 420px")
                scrollUp(size, 420f)
                delay(400)
            }
            LogX.i("滚动 ${dist.toInt()}px -> 画面已变化")
            return true
        }

        // 画面没动：再补滚一次
        AccessService.swipe(x, fromY, x, (fromY - dist).coerceAtLeast(size.y * 0.10f), 180)
        delay(450)
        val after2 = stripSignature()
        if (after != null && after2 != null && after2 != after) {
            LogX.i("补滚 ${dist.toInt()}px -> 画面已变化")
            return true
        }
        LogX.w("滚动无效（画面两次都没变化），判定已到页面底部")
        return false
    }

    /** 向上滚动指定距离（回滚用） */
    private suspend fun scrollUp(size: android.graphics.Point, dist: Float) {
        val x = size.x / 2f
        val fromY = size.y * 0.30f
        val toY = (fromY + dist).coerceAtMost(size.y * 0.90f)
        AccessService.swipe(x, fromY, x, toY, 180)
    }

    /**
     * 判断题干是不是「状态栏垃圾」。
     *
     * 题号滚出屏幕时，buildFromFullScreen 会把顶部的「12:49 / 84% / KB/s」当成题目，
     * 于是选项坐标全错、点击全失败。这里用几条很保守的规则识别它。
     */
    private fun looksLikeGarbage(stem: String): Boolean {
        if (stem.length < 5) return true

        val chinese = stem.count { it in 0x4e00.toChar()..0x9fa5.toChar() }
        if (chinese < 3) return true

        // 状态栏特征：网速、时间
        if (stem.contains("KB/s") || stem.contains("KB/S") || stem.contains("kb/s")) return true
        if (Regex("\\d{1,2}:\\d{2}").containsMatchIn(stem)) return true
        if (Regex("^(念|会|公|评|台|%)").containsMatchIn(stem)) return true

        // 数字/符号占比过高：正常中文题干数字占比通常小于 15%，
        // 混进状态栏（14:54 73% 0.10 KB/S）时会飙到 30% 以上。
        val noisy = stem.count {
            it.isDigit() || it == '%' || it == ':' || it == '/' || it == '|'
        }
        if (noisy.toFloat() / stem.length > 0.30f) return true

        // 页面标题词混进题干：题号行被切歪时，标题会占据题干位置
        if (stem.contains("面试考试") || stem.contains("答题卡") || stem.contains("问卷星")) return true

        return false
    }

    /**
     * 顶部条带的画面指纹。
     *
     * 稀疏采样：每 12 行、每 36 列取一个像素，约 1400 个点，耗时 10 毫秒级。
     * 只取条带不取整屏，是为了避免下半屏的滚动动画干扰判断。
     */
    private suspend fun stripSignature(): Long? {
        val cap = capturer ?: return null
        val frame = cap.grab() ?: return null
        return try {
            val h = 600.coerceAtMost(frame.height)
            var hash = 1469598103L
            var y = 0
            while (y < h) {
                var px = 0
                while (px < frame.width) {
                    hash = hash * 31 + frame.getPixel(px, y)
                    px += 36
                }
                y += 12
            }
            hash
        } catch (e: Throwable) {
            LogX.e("画面指纹失败", e)
            null
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    /**
     * 从题干开头提取题号。
     *
     * 问卷星的题号有三种写法：
     *   "9.9、腹膜后肿瘤…"      → 9
     *   "*11.11、腹膜后肿瘤…"   → 11
     *   "T1、復膜后胛通早期…"   → 1（OCR 把 * 认成了 T）
     *
     * 允许开头有 0-3 个非数字字符（*、T、＊、空格），然后取第一串 1-3 位数字。
     * 超出 1..200 一律视为识别错误返回 null，交给指纹兜底。
     */
    private fun extractNo(stem: String): Int? {
        val m = Regex("^[^0-9]{0,3}([0-9]{1,3})").find(stem.trim()) ?: return null
        val n = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
        return if (n in 1..200) n else null
    }

    /** 判断当前是不是「第 1 题」（题干以 1 开头，或者刚落回页面顶部） */
    private fun isFirstQuestion(stem: String): Boolean {
        val t = stem.trim()
        return t.startsWith("1.") || t.startsWith("1、") || t.startsWith("1．") ||
            t.startsWith("（1）") || t.startsWith("(1)")
    }

    /** 滚完比对题号是否变化（变化 = 真的翻页了） */
    private suspend fun movedFrom(before: String?): Boolean {
        val cur = lastQuestionText()
        return cur != null && cur != before
    }

    /** 兼容旧调用：保留原签名，内部转调小步版本 */
    private suspend fun scrollDown(
        size: android.graphics.Point,
        lastOptionBottom: Float? = null
    ): Boolean = scrollToNext(size, lastOptionBottom)

    /**
     * 取当前屏幕上「最后一道题号行」的文本（滚动前后比对用）。
     *
     * 性能关键：先只识别上半屏（耗时约 1.8 秒，是整屏的一半）。
     * 上半屏找不到题号，说明题已经滚到下半部分，这时才退整屏（3.7 秒）。
     *
     * 为什么取「最后一道」而不是第一道：
     * 填空题一道题占的高度很大（题干两行 + 输入框），滚 2 步后上一题仍在屏上，
     * 比较「第一道题号」会一直判「没动」；比较最后一道才能反映真实位移。
     */
    private suspend fun lastQuestionText(): String? {
        val cap = capturer ?: return null
        val frame = cap.grab() ?: return null
        return try {
            // 快路 1：只看顶部 320px 条带。
            // 我们只关心「题号变没变」，不需要认全整行字，认得出题号前缀就够。
            // 面积只有整屏的 1/7，是这三个路径里最快的。
            val stripH = 600.coerceAtMost(frame.height)
            val strip = Bitmap.createBitmap(frame, 0, 0, frame.width, stripH)
            val stripLines = ocr.recognize(strip)
            strip.recycle()
            stripLines.lastOrNull { Structurer.isQuestionLine(it.text) }?.text?.trim()?.let { return it }

            // 快路 2：上半屏
            val halfH = (frame.height * 0.5f).toInt().coerceAtLeast(1)
            val half = Bitmap.createBitmap(frame, 0, 0, frame.width, halfH)
            val halfLines = ocr.recognize(half)
            half.recycle()
            halfLines.lastOrNull { Structurer.isQuestionLine(it.text) }?.text?.trim()?.let { return it }

            // 慢路：整屏
            LogX.d("顶部条带与上半屏都没有题号，退整屏")
            ocr.recognize(frame).lastOrNull { Structurer.isQuestionLine(it.text) }?.text?.trim()
        } catch (e: Throwable) {
            LogX.e("取题号行失败", e)
            null
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    /** 截一帧，只 OCR 上半屏，看有没有题号行 */
    /**
     * 从题库返回的文本里提炼「能填进输入框的短答案」。
     *
     * 实测万能题库对填空题会返回一大段解释，比如：
     *   「你当前的题干信息存在排版混乱，以下是各题的明确答案：1. …超过 500ml。…」
     * 整段塞进输入框就废了。这里按题型分开处理：
     *  - 填空题（type=2）：优先抓第一个「数字+单位」，抓不到就取第一行前 20 字
     *  - 简答题（type=4）：保留正文（本来就允许长文本），去掉 markdown 记号和前缀废话
     */
    private fun shortAnswer(raw: String, type: Int): String {
        var s = raw.replace("**", "").replace("*", "").trim()
        if (type == 2) {
            Regex("\\d+(?:\\.\\d+)?\\s*(?:ml|mL|g|mg|kg|cm|mm|次/分|次|周|天|小时|分钟|%|℃)?")
                .find(s)?.let { return it.value.trim() }
            return s.lineSequence().firstOrNull { it.isNotBlank() }?.take(20)?.trim().orEmpty()
        }
        s = s.lineSequence().map { it.trim() }
            .dropWhile { it.isEmpty() || it.endsWith("：") || it.endsWith(":") }
            .joinToString("\n").trim()
        return s.take(300)
    }

    /** 整屏 OCR 兜底：最后一题可能只显示在屏幕中下部 */
    private suspend fun fullScreenHasQuestion(): Boolean {
        val cap = capturer ?: return false
        val frame = cap.grab() ?: return false
        return try {
            val lines = ocr.recognize(frame)
            lines.any { Structurer.isQuestionLine(it.text) }
        } catch (e: Throwable) {
            LogX.e("整屏校验失败", e)
            false
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    private suspend fun halfScreenHasQuestion(): Boolean {
        val cap = capturer ?: return false
        val frame = cap.grab() ?: return false
        return try {
            val halfH = (frame.height * 0.5f).toInt().coerceAtLeast(1)
            val half = Bitmap.createBitmap(frame, 0, 0, frame.width, halfH)
            val lines = ocr.recognize(half)
            half.recycle()
            lines.any { Structurer.isQuestionLine(it.text) }
        } catch (e: Throwable) {
            LogX.e("滚动校验失败", e)
            false
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    /**
     * 判断某个坐标处的选项是否已被勾上。
     *
     * 做法：截当前屏幕，取该点周围 60×60 的一小块，统计「蓝色像素」比例。
     * 问卷星选中时圆圈会填充品牌蓝（约 #2F7BFF），没选中是白色空心圈。
     *
     * @return true=已勾选 / false=明显没勾 / null=判断不了（交给调用方决定）
     */
    private suspend fun checkOptionSelected(cx: Float, cy: Float): Boolean? {
        val cap = capturer ?: return null
        val frame = cap.grab() ?: return null
        return try {
            val r = 30
            val left = (cx - r).toInt().coerceAtLeast(0)
            val top = (cy - r).toInt().coerceAtLeast(0)
            val right = (cx + r).toInt().coerceAtMost(frame.width)
            val bottom = (cy + r).toInt().coerceAtMost(frame.height)
            if (right - left < 10 || bottom - top < 10) return null

            val w = right - left
            val h = bottom - top
            val pixels = IntArray(w * h)
            frame.getPixels(pixels, 0, w, left, top, w, h)

            var blue = 0
            for (p in pixels) {
                val rC = (p shr 16) and 0xFF
                val gC = (p shr 8) and 0xFF
                val bC = p and 0xFF
                // 品牌蓝：蓝通道高、红通道低
                if (bC > 150 && bC - rC > 60 && bC - gC > 40) blue++
            }
            val ratio = blue.toFloat() / pixels.size
            LogX.d("勾选校验 (${cx.toInt()},${cy.toInt()}) 蓝色占比=${"%.2f".format(ratio)}")
            when {
                ratio > 0.08f -> true    // 明显有蓝 = 勾上了
                ratio < 0.02f -> false   // 几乎没蓝 = 没勾上
                else -> null             // 灰区，不补点
            }
        } catch (e: Throwable) {
            LogX.e("勾选校验失败", e)
            null
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
    }

    private fun findText(lines: List<OcrLine>, targets: List<String>): OcrLine? =
        lines.firstOrNull { line ->
            targets.any { t -> line.text.replace(" ", "").contains(t) }
        }

    private fun crop(src: Bitmap, rect: RectF): Bitmap? = runCatching {
        val l = rect.left.toInt().coerceIn(0, src.width - 1)
        val t = rect.top.toInt().coerceIn(0, src.height - 1)
        val w = (rect.width().toInt()).coerceIn(1, src.width - l)
        val h = (rect.height().toInt()).coerceIn(1, src.height - t)
        Bitmap.createBitmap(src, l, t, w, h)
    }.getOrNull()

    private fun randomJitter(t: Template): Long {
        val min = t.jitterMin.coerceAtLeast(100)
        val max = t.jitterMax.coerceAtLeast(min)
        return Random.nextLong(min.toLong(), max.toLong() + 1)
    }

    // ---------------------------------------------------------------- 通知

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "答题助手", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "运行状态" }
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("答题小助手")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()

    private fun setState(state: Int) {
        stateListener?.invoke(state)
        val text = when (state) {
            STATE_SCANNING -> "识别中…"
            STATE_ANSWERED -> "已作答"
            STATE_ALERT -> "需要确认"
            else -> "待命"
        }
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun notifyMessage(msg: String) {
        LogX.i(msg)
        messageListener?.invoke(msg)
    }

    // ---------------------------------------------------------------- 生命周期

    fun requestAbort() {
        abortRequested = true
        isRunning = false
    }

    override fun onDestroy() {
        isRunning = false
        abortRequested = true
        loopJob?.cancel()
        scope.cancel()
        runCatching { capturer?.release() }
        runCatching { projection?.stop() }
        runCatching { ocr.release() }
        capturer = null
        projection = null
        LogX.i("AnswerService 销毁")
        super.onDestroy()
    }
}
