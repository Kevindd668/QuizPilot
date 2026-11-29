package com.fujiang.answer.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.fujiang.answer.service.AnswerService
import com.fujiang.answer.util.LogX
import com.fujiang.answer.util.dp

/**
 * 悬浮球：常驻入口。
 *
 * 四色状态：
 *   灰 待命 / 蓝 识别中 / 绿 已作答 / 红 需确认
 *
 * 交互：拖动移动，松手吸附左右边缘；40dp 内位移视为点击；长按收起。
 */
class FloatingBall(private val context: Context) {

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var view: View? = null
    private var lp: WindowManager.LayoutParams? = null
    private var dot: GradientDrawable? = null
    private var label: TextView? = null

    var onClick: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    val isShowing: Boolean get() = view != null

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (view != null) return

        val size = context.dp(52)
        val container = FrameLayout(context)
        val circle = TextView(context).apply {
            text = "答"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            dot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(stateColor(AnswerService.STATE_IDLE))
                setStroke(context.dp(2), Color.parseColor("#40FFFFFF"))
            }
            background = dot
        }
        container.addView(
            circle,
            FrameLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER }
        )
        label = circle

        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 贴右边、靠上：问卷星的选项占满整行，球盖住哪一截都会被 OCR 读进来
            // （实测把「心跳骤停」读成「跳骤停答」）。露在屏幕边缘最安全。
            x = context.resources.displayMetrics.widthPixels - context.dp(26)
            y = context.dp(90)
        }

        container.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var dragging = false
            private val touchSlop = context.dp(8)

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        startX = params.x
                        startY = params.y
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!dragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            params.x = (startX + dx).toInt()
                            params.y = (startY + dy).toInt()
                            runCatching { wm.updateViewLayout(container, params) }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (dragging) {
                            snapToEdge(container, params)
                        } else {
                            onClick?.invoke()
                        }
                    }
                }
                return true
            }
        })

        container.setOnLongClickListener {
            onLongPress?.invoke()
            true
        }

        startPulse(container)

        runCatching {
            wm.addView(container, params)
            view = container
            lp = params
            LogX.i("悬浮球已显示")
        }.onFailure { LogX.e("悬浮球添加失败", it) }
    }

    /**
     * 悬浮球做极轻微的呼吸动画。
     *
     * 不是为了好看：Android 的 VirtualDisplay 只在画面变化时产出新帧，
     * 屏幕一静止，截图就会拿到几秒前的旧帧（实测会一直识别到 App 自己的界面）。
     * 让悬浮球持续做 1% 的透明度变化，就能一直有帧可抓。
     */
    private fun startPulse(v: View) {
        val anim = android.animation.ObjectAnimator.ofFloat(v, "alpha", 1f, 0.92f).apply {
            duration = 900
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
        }
        anim.start()
    }

    private fun snapToEdge(v: View, params: WindowManager.LayoutParams) {
        val screen = context.resources.displayMetrics.widthPixels
        val margin = context.dp(8)
        params.x = if (params.x + v.width / 2 < screen / 2) margin
        else screen - v.width - margin
        runCatching { wm.updateViewLayout(v, params) }
    }

    fun setState(state: Int) {
        main.post {
            dot?.setColor(stateColor(state))
        }
    }

    fun setText(text: String) {
        main.post { label?.text = text }
    }

    fun hide() {
        main.post {
            val v = view ?: return@post
            runCatching { wm.removeView(v) }
            view = null
            lp = null
            LogX.i("悬浮球已移除")
        }
    }

    private fun stateColor(state: Int): Int = when (state) {
        AnswerService.STATE_SCANNING -> Color.parseColor("#2F80ED")
        AnswerService.STATE_ANSWERED -> Color.parseColor("#27AE60")
        AnswerService.STATE_ALERT -> Color.parseColor("#EB5757")
        else -> Color.parseColor("#828282")
    }
}
