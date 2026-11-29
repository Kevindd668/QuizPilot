package com.fujiang.answer.util

import android.content.Context
import android.content.SharedPreferences

/**
 * 应用配置。全部走 SharedPreferences，够用且无依赖。
 */
class Settings(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    companion object {
        const val LEVEL_L1 = 1   // 只显示
        const val LEVEL_L2 = 2   // 一键填
        const val LEVEL_L3 = 3   // 全自动

        /** 测试用官方 Key（本地测试，界面上可改） */
        // 仓库里不放真实 Key。填你自己的 DeepSeek 官方 Key（https://platform.deepseek.com）
    private const val DEFAULT_DEEPSEEK_KEY = ""
    }

    var wannengToken: String
        get() = sp.getString("wanneng_token", "") ?: ""
        set(v) = sp.edit().putString("wanneng_token", v.trim()).apply()

    var useFreeSources: Boolean
        get() = sp.getBoolean("use_free", true)
        set(v) = sp.edit().putBoolean("use_free", v).apply()

    var usePaidSource: Boolean
        get() = sp.getBoolean("use_paid", false)
        set(v) = sp.edit().putBoolean("use_paid", v).apply()

    /** 1 只显示 / 2 一键填 / 3 全自动 */
    var autoLevel: Int
        get() = sp.getInt("auto_level", LEVEL_L3)
        set(v) = sp.edit().putInt("auto_level", v).apply()

    /** 单日积分上限，0 表示不限制 */
    var dailyCreditLimit: Int
        get() = sp.getInt("credit_limit", 300)
        set(v) = sp.edit().putInt("credit_limit", v).apply()

    /** 免费源并发超时（毫秒） */
    var freeSourceTimeoutMs: Long
        get() = sp.getLong("free_timeout", 1500L)
        set(v) = sp.edit().putLong("free_timeout", v).apply()

    // ---------------- DeepSeek AI ----------------

    /**
     * DeepSeek API Key（官方，sk- + 32 位）。
     * 预置了测试 Key，首次安装即可用；界面上可以改。
     */
    var deepseekKey: String
        get() = sp.getString("deepseek_key", DEFAULT_DEEPSEEK_KEY) ?: DEFAULT_DEEPSEEK_KEY
        set(v) = sp.edit().putString("deepseek_key", v.trim()).apply()

    /** 只支持官方接口，不做中转站 */
    val deepseekBaseUrl: String get() = "https://api.deepseek.com"

    /** 模型名。实测这条 Key 会被路由到 deepseek-flash */
    var deepseekModel: String
        get() = sp.getString("deepseek_model", "deepseek-chat") ?: "deepseek-chat"
        set(v) = sp.edit().putString("deepseek_model", v.trim()).apply()

    /** AI 纠错：题库查不到时，让 AI 纠正 OCR 错字再查一遍（安全，默认开） */
    var useAiFix: Boolean
        get() = sp.getBoolean("ai_fix", true)
        set(v) = sp.edit().putBoolean("ai_fix", v).apply()

    /** AI 直接答题：题库完全没有时让 AI 自己判断（有风险，默认关） */
    var useAiDirect: Boolean
        get() = sp.getBoolean("ai_direct", true)
        set(v) = sp.edit().putBoolean("ai_direct", v).apply()

    /**
     * 纯 AI 模式：跳过本地缓存 / 免费源 / 付费题库，所有题一律交给 DeepSeek。
     * 用来做「纯 AI vs 题库+AI」的对比测试。
     */
    var forceAiOnly: Boolean
        get() = sp.getBoolean("ai_only", false)
        set(v) = sp.edit().putBoolean("ai_only", v).apply()

    /** AI 是否可用（有 Key 且至少开了一个开关） */
    fun aiEnabled(): Boolean = deepseekKey.isNotBlank() && (useAiFix || useAiDirect)

    var sessionId: String
        get() = sp.getString("session_id", null)
            ?: ("s" + System.currentTimeMillis()).also { sp.edit().putString("session_id", it).apply() }
        set(v) = sp.edit().putString("session_id", v).apply()

    fun snapshot(): Map<String, Any> = mapOf(
        "wannengToken" to (if (wannengToken.length == 10) "已配置" else "未配置"),
        "useFreeSources" to useFreeSources,
        "usePaidSource" to usePaidSource,
        "autoLevel" to autoLevel,
        "dailyCreditLimit" to dailyCreditLimit,
        "freeSourceTimeoutMs" to freeSourceTimeoutMs,
        "aiFix" to useAiFix,
        "aiDirect" to useAiDirect
    )
}
