package com.fujiang.answer.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.fujiang.answer.engine.Tapper
import com.fujiang.answer.util.LogX

/**
 * 无障碍服务：项目的「手」和「眼」。
 *
 * 两件事：
 *  1. 告诉主循环「现在前台是哪个 App」
 *  2. 下发点击手势
 *
 * 关于第 1 件事，踩过的坑：
 * vivo 有个 `com.vivo.upslide`（侧滑手势服务）会持续发无障碍事件，
 * 如果只听事件流，当前包名会被它反复覆盖，永远匹配不到模板。
 * 所以这里改成「以窗口信息为准」：从 getWindows() 里找 active 的
 * TYPE_APPLICATION 窗口，取它的包名。事件流只作兜底。
 */
class AccessService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: AccessService? = null

        /** 当前前台包名，拿不到时为空串 */
        val currentPackage: String
            get() = instance?.resolveForegroundPackage().orEmpty()

        /** 上次前台包名变化的时间（SystemClock.elapsedRealtime） */
        @Volatile
        var lastPackageChangeAt: Long = 0L
            private set

        val isConnected: Boolean get() = instance != null

        /** 这些包名不是「用户正在用的 App」，看到就忽略 */
        private val SYSTEM_PKGS = setOf(
            "com.android.systemui",
            "com.vivo.upslide",
            "com.bbk.launcher2",
            "com.vivo.launcher",
            "com.bbk.launcher",
            "android"
        )

        /** 供外部构造 Tapper；服务未连接时 sink 恒返回 false */
        fun tapper(): Tapper = Tapper { x, y, dur ->
            instance?.dispatchTap(x, y, dur) ?: false
        }

        /** 供外部下发滑动 */
        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long = 300): Boolean =
            instance?.dispatchSwipe(x1, y1, x2, y2, dur) ?: false

        /** 供外部给填空题填空 */
        fun fillText(answer: String, matchY: Float? = null): Boolean =
            instance?.doFillText(answer, matchY) ?: false
    }

    @Volatile
    private var lastEventPkg: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogX.i("无障碍服务已连接")
    }

    override fun onDestroy() {
        instance = null
        LogX.i("无障碍服务已断开")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg in SYSTEM_PKGS) return
        if (pkg != lastEventPkg) {
            lastEventPkg = pkg
            lastPackageChangeAt = android.os.SystemClock.elapsedRealtime()
            LogX.d("事件包名 -> $pkg")
        }
    }

    override fun onInterrupt() = Unit

    /**
     * 取当前前台 App 的包名。
     *
     * 以「active 的 TYPE_APPLICATION 窗口」为准；拿不到再退回事件流记录。
     */
    private fun resolveForegroundPackage(): String {
        val fromWindows = runCatching {
            windows?.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
            }?.root?.packageName?.toString()
        }.getOrNull()

        if (!fromWindows.isNullOrBlank() && fromWindows !in SYSTEM_PKGS) {
            if (fromWindows != lastEventPkg) {
                lastEventPkg = fromWindows
                lastPackageChangeAt = android.os.SystemClock.elapsedRealtime()
            }
            return fromWindows
        }
        return lastEventPkg
    }

    /**
     * 下发一次点击。
     * 注意：手势坐标是全屏绝对坐标，单位 px。
     */
    fun dispatchTap(x: Float, y: Float, durationMs: Long = 60): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(30))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return runCatching {
            dispatchGesture(gesture, null, null)
        }.onFailure { LogX.e("dispatchGesture 失败", it) }.getOrDefault(false)
    }

    /**
     * 给填空题填答案。
     *
     * 为什么用 ACTION_SET_TEXT 而不是模拟键盘：
     * adb/模拟按键打不出中文，而 ACTION_SET_TEXT 是直接往输入框节点写文本，
     * 完全绕过输入法，中文英文都行。
     *
     * 实测问卷星/学习通的 WebView 输入框在无障碍树里就是 android.widget.EditText，
     * 所以能拿到节点、能直接写。
     *
     * @param answer 要填入的答案
     * @param matchY 可选：只填「垂直位置最接近这个 y」的输入框（一页多空时用）
     */
    fun doFillText(answer: String, matchY: Float? = null): Boolean {
        val root = rootInActiveWindow ?: run {
            LogX.w("fillText: 无障碍根节点为空")
            return false
        }
        val edits = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        collectEditable(root, edits, 0)
        if (edits.isEmpty()) {
            LogX.w("fillText: 页面上找不到可编辑输入框")
            return false
        }

        val target = if (matchY != null) {
            edits.minByOrNull { node ->
                val b = android.graphics.Rect()
                node.getBoundsInScreen(b)
                kotlin.math.abs(b.centerY() - matchY)
            }
        } else {
            edits.firstOrNull { it.text.isNullOrBlank() } ?: edits.first()
        } ?: return false

        val rect = android.graphics.Rect()
        target.getBoundsInScreen(rect)
        val args = android.os.Bundle().apply {
            putCharSequence(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                answer
            )
        }
        val ok = target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        LogX.i("fillText('$answer') -> $ok @${rect.centerX()},${rect.centerY()}")
        return ok
    }

    private fun collectEditable(
        node: android.view.accessibility.AccessibilityNodeInfo?,
        out: MutableList<android.view.accessibility.AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (node == null || depth > 40) return
        if (node.isEditable && node.isVisibleToUser) out.add(node)
        for (i in 0 until node.childCount) {
            collectEditable(node.getChild(i), out, depth + 1)
        }
    }

    /**
     * 下发一次滑动。
     *
     * 方向约定（踩过一次坑，记清楚）：
     *   内容是往下滚（看后面的题） → 手指从屏幕下方划到屏幕上方
     *   内容是往上滚（回顶部）     → 手指从屏幕上方划到屏幕下方
     */
    fun dispatchSwipe(
        x1: Float, y1: Float, x2: Float, y2: Float,
        durationMs: Long = 300
    ): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return runCatching {
            dispatchGesture(gesture, null, null)
        }.onFailure { LogX.e("dispatchSwipe 失败", it) }.getOrDefault(false)
    }
}
