package com.fujiang.answer.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.Settings
import com.fujiang.answer.service.AccessService

/**
 * 三项权限的检测与引导：悬浮窗、无障碍、屏幕捕获。
 *
 * 前两项在系统设置里开，第三项必须由 Activity 弹窗授权（MediaProjection）。
 */
object PermissionGate {

    fun hasOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun hasAccessibility(context: Context): Boolean {
        val expected = ComponentName(context, AccessService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == expected
        }
    }

    fun openOverlaySettings(activity: Activity) {
        activity.startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${activity.packageName}")
            )
        )
    }

    fun openAccessibilitySettings(activity: Activity) {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /** 三步是否全部就绪 */
    fun allGranted(context: Context): Boolean =
        hasOverlay(context) && hasAccessibility(context)

    /** 请求录屏授权；结果由 Activity 的 launcher 接收 */
    fun requestProjection(activity: Activity, launcher: (Intent) -> Unit) {
        val mpm = activity.getSystemService(MediaProjectionManager::class.java)
        launcher(mpm.createScreenCaptureIntent())
    }
}
