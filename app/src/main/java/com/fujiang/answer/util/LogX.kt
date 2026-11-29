package com.fujiang.answer.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 双写日志：logcat + 文件。
 *
 * 为什么要落文件：真机上跑的时候没人盯着 logcat，出问题只能事后查。
 * 日志按天切，保留 7 天，避免无限增长。
 */
object LogX {

    private const val TAG = "AutoAnswer"
    private const val KEEP_DAYS = 7

    private var dir: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.CHINA)
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.CHINA)

    fun init(context: Context) {
        val d = File(context.getExternalFilesDir(null), "logs")
        if (!d.exists()) d.mkdirs()
        dir = d
        prune()
    }

    fun d(msg: String) {
        Log.d(TAG, msg)
        write("D", msg)
    }

    fun i(msg: String) {
        Log.i(TAG, msg)
        write("I", msg)
    }

    fun w(msg: String) {
        Log.w(TAG, msg)
        write("W", msg)
    }

    fun e(msg: String, tr: Throwable? = null) {
        Log.e(TAG, msg, tr)
        write("E", msg + (tr?.let { "\n" + it.stackTraceToString() } ?: ""))
    }

    private fun write(level: String, msg: String) {
        val d = dir ?: return
        runCatching {
            val f = File(d, "run-${dayFmt.format(Date())}.log")
            f.appendText("${fmt.format(Date())} $level $msg\n")
        }
    }

    private fun prune() {
        val d = dir ?: return
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600_000L
        d.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }
}
