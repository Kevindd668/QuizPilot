package com.fujiang.answer.engine

import android.graphics.Path
import android.graphics.RectF
import com.fujiang.answer.util.LogX
import kotlinx.coroutines.delay

/**
 * 点击器。
 *
 * 第三档 App 拿不到稳定的可点击节点，所以一律用坐标点击。
 * 坐标来源是 OCR 的包围盒（已还原成全屏像素），中心点即点击点。
 *
 * **安全区**（这里有血泪）：
 * 实测点击落在屏幕边缘或顶部导航区时，会误触问卷星左上角的「×」，
 * 直接把整份问卷退出去——用户跑了五六次全退，就是这个原因。
 * 所以所有点击都要过一遍 [inSafeArea] 检查。
 *
 * @param sink 由无障碍服务提供：(x, y, durationMs) -> 是否成功下发手势
 */
class Tapper(private val sink: (Float, Float, Long) -> Boolean) {

    companion object {
        /** 顶部导航栏高度：状态栏 + 标题栏 + 进度条，这以下才是内容区 */
        private const val SAFE_TOP = 240f

        /** 底部安全边距：留出系统手势条 */
        private const val SAFE_BOTTOM_MARGIN = 120f

        /** 左右边缘：vivo 的侧滑返回手势区，必须避开 */
        private const val SAFE_LEFT = 90f
        private const val SAFE_RIGHT_MARGIN = 90f

        fun buildPath(x: Float, y: Float): Path = Path().apply { moveTo(x, y) }
    }

    /** 屏幕尺寸，由外部注入（用于算右边界） */
    var screenWidth: Int = 1080
    var screenHeight: Int = 2340

    /**
     * 判断点击位置是否安全。
     *
     * 不安全的情况：
     *  - 落在顶部导航区（问卷星的 × 和标题就在这）
     *  - 落在左右边缘（vivo 侧滑返回手势区，一点就返回）
     *  - 落在底部系统手势条区域
     */
    private fun inSafeArea(x: Float, y: Float): Boolean {
        if (y < SAFE_TOP) {
            LogX.w("点击被拦截：y=$y 落在顶部导航区（会误触 × 退出问卷）")
            return false
        }
        if (y > screenHeight - SAFE_BOTTOM_MARGIN) {
            LogX.w("点击被拦截：y=$y 落在底部手势区")
            return false
        }
        if (x < SAFE_LEFT) {
            LogX.w("点击被拦截：x=$x 落在左侧返回手势区")
            return false
        }
        if (x > screenWidth - SAFE_RIGHT_MARGIN) {
            LogX.w("点击被拦截：x=$x 落在右侧返回手势区")
            return false
        }
        return true
    }

    fun tap(x: Float, y: Float, durationMs: Long = 60): Boolean {
        if (!inSafeArea(x, y)) return false
        val ok = sink(x, y, durationMs)
        if (!ok) LogX.w("手势下发失败 ($x, $y)")
        return ok
    }

    fun tapCenter(rect: RectF, offsetY: Int = 0, durationMs: Long = 60): Boolean {
        val x = rect.centerX()
        val y = rect.centerY() + offsetY
        return tap(x, y, durationMs)
    }

    /**
     * 多选：逐个点。
     *
     * 间隔不能太短。实测 150ms 时，问卷星的多选框会在「点 A → 点 B」之间还没处理完，
     * 结果把刚点上的 A 又取消掉——多选题被点成反选。
     *
     * **不做补点校验**：加过「点完回读蓝色像素、没勾上就补点」，
     * 但 400ms 时 WebView 还没重绘，一直读到「没勾上」→ 补点反而取消。
     * 现场截图证明点击本身是生效的，错的是校验时机，所以只保证间隔。
     */
    suspend fun tapMany(
        rects: List<RectF>,
        offsetY: Int = 0,
        gapMs: Long = 400
    ): Int {
        var ok = 0
        rects.forEachIndexed { index, r ->
            if (tapCenter(r, offsetY)) ok++
            if (index != rects.lastIndex) delay(gapMs)
        }
        return ok
    }
}
