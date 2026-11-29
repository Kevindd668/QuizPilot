package com.fujiang.answer.tiku

import com.fujiang.answer.model.ParsedQuestion
import com.fujiang.answer.util.LogX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 题库源统一接口 */
interface TikuSource {
    val id: String
    val costCredits: Boolean
    /** 返回答案文本列表；查不到返回空 */
    suspend fun query(q: ParsedQuestion): List<String>
}

private val client: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
}

private val JSON = "application/json; charset=utf-8".toMediaType()

// ---------------------------------------------------------------- icodef

/**
 * icodef 题库（免费）
 * POST https://cx.icodef.com/wyn-nb?v=4
 * Header: Authorization: <token>（可空）
 * Body : form question=...
 * 返回 : {"code":0,"data":"答案文本"}
 */
class IcodefSource(private val token: String = "") : TikuSource {

    override val id = "icodef"
    override val costCredits = false

    override suspend fun query(q: ParsedQuestion): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://cx.icodef.com/wyn-nb?v=4"
            val body = FormBody.Builder().add("question", q.stem).build()
            val req = Request.Builder()
                .url(url)
                .post(body)
                .apply { if (token.isNotBlank()) header("Authorization", token) }
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val text = resp.body?.string().orEmpty()
                val json = JSONObject(text)
                if (json.optInt("code", -1) != 0) return@use emptyList()
                val data = json.optString("data").trim()
                if (data.isEmpty()) emptyList() else splitAnswer(data)
            }
        }.onFailure { LogX.w("icodef 查询失败: ${it.message}") }.getOrDefault(emptyList())
    }

    private fun splitAnswer(s: String): List<String> =
        s.split('#', '|', '\n').map { it.trim() }.filter { it.isNotEmpty() }
}

// ---------------------------------------------------------------- wanneng

/**
 * 万能题库（付费，1 积分/题）
 * POST http://lyck6.cn/scriptService/api/autoAnswer/{10位Token}
 * Body : {"question": "...", "options": [...], "type": 0}
 * 返回 : result.answers 是选项下标数组
 *
 * Token 长度必须正好 10 位，否则服务端走免费端点（永远空答案）。
 */
class WannengSource(
    private val token: String,
    private val plat: Int = 0
) : TikuSource {

    override val id = "wanneng"
    override val costCredits = true

    override suspend fun query(q: ParsedQuestion): List<String> = withContext(Dispatchers.IO) {
        if (token.length != 10) {
            LogX.w("wanneng token 长度不是 10，跳过")
            return@withContext emptyList()
        }
        runCatching {
            val url = "http://lyck6.cn/scriptService/api/autoAnswer/$token"
            // 坑：直接 put("options", List) 在某些 ROM 上会被序列化成字符串
            // 而不是 JSON 数组（实测变成 "[\"A\",\"B\"]"），服务端返回 400 参数有误。
            // 必须显式构造 JSONArray。
            val optionsArray = JSONArray().apply {
                q.options.forEach { put(it) }
            }
            val payload = JSONObject().apply {
                put("question", q.stem)
                put("options", optionsArray)
                put("type", q.type)
                put("plat", plat)
            }
            val bodyText = payload.toString()
            LogX.d("wanneng 请求体: $bodyText")
            val req = Request.Builder()
                .url(url)
                .post(bodyText.toRequestBody(JSON))
                .header("plat", plat.toString())
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val text = resp.body?.string().orEmpty()
                val json = JSONObject(text)
                if (json.optInt("code", -1) != 0) {
                    LogX.w("wanneng 返回 code=${json.optInt("code")} msg=${json.optString("message")}")
                    return@use emptyList()
                }
                val result = json.optJSONObject("result") ?: return@use emptyList()
                if (!result.optBoolean("success", false)) return@use emptyList()

                val answers = result.optJSONArray("answers") ?: return@use emptyList()
                (0 until answers.length()).mapNotNull { i ->
                    val v = answers.opt(i)
                    when (v) {
                        is Number -> q.options.getOrNull(v.toInt())
                        is String -> v
                        else -> null
                    }
                }.filter { it.isNotBlank() }
            }
        }.onFailure { LogX.w("wanneng 查询失败: ${it.message}") }.getOrDefault(emptyList())
    }
}

// ---------------------------------------------------------------- 预留

/**
 * 不挂科（免费）暂未接入。
 *
 * 原因：它的返回体里的题目内容是加密的（bdjson + actk 需要自行解密），
 * 解密算法要单独移植，v0.1 不引入这个复杂度。等 icodef + wanneng 跑稳再补。
 */
class BuguakeSource : TikuSource {
    override val id = "buguake"
    override val costCredits = false
    override suspend fun query(q: ParsedQuestion): List<String> = emptyList()
}
