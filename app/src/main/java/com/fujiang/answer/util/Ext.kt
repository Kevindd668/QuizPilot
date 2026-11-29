package com.fujiang.answer.util

import android.content.Context
import android.graphics.Point
import android.graphics.RectF
import android.view.WindowManager

/** dp 转像素 */
fun Context.dp(v: Int): Int =
    (v * resources.displayMetrics.density).toInt()

/** 屏幕真实尺寸（含状态栏、导航栏） */
fun Context.realScreenSize(): Point {
    val wm = getSystemService(WindowManager::class.java)
    return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        val b = wm.currentWindowMetrics.bounds
        Point(b.width(), b.height())
    } else {
        val p = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(p)
        p
    }
}

/**
 * 模板坐标（归一化 0-1）→ 全屏像素坐标。
 *
 * 模板里的 regions 是相对全屏的比例；点击时还要把「选项区内的相对位置」
 * 换算回全屏，所以这里统一走一遍。
 */
fun RectF.toScreen(size: Point, normalized: RectF): RectF = RectF(
    left + normalized.left * size.x,
    top + normalized.top * size.y,
    left + normalized.right * size.x,
    top + normalized.bottom * size.y
)

/** 归一化矩形按屏幕尺寸放大 */
fun RectF.scaleTo(size: Point): RectF = RectF(
    left * size.x,
    top * size.y,
    right * size.x,
    bottom * size.y
)

/** 取屏幕长边，用于把 1080p 基准的像素偏移换算到当前机型 */
fun Point.longSide(): Int = maxOf(x, y)

fun Point.pixelScale(base: Int = 2400): Float = longSide().toFloat() / base
