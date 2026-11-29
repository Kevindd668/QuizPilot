package com.fujiang.answer.tiku

import com.fujiang.answer.model.ParsedQuestion
import com.fujiang.answer.util.LogX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * DeepSeek 兜底通道。
 *
 * 只在题库查不到时才被调用（题库命中时一次都不调，省时省钱）。
 *
 * 两个能力：
 *  1. [fixOcrText]  —— 纠正 OCR 错字，让本来能查到的题重新查得到
 *  2. [answerDirectly] —— 题库彻底没有时，让 AI 自己判断
 *
 * 为什么纠错比直接答更值钱：
 *   纠错之后答案仍然来自题库（别人答过的，可信）；
 *   直接答是 AI 现场推理，专业题上它可能一本正经地错。
 *   所以默认只开纠错，直接答要手动开。
 */
class DeepSeekSource(
    private val apiKey: String,
    private val baseUrl: String = "https://api.deepseek.com",
    private val model: String = "deepseek-chat"
) {

    private val json = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    /**
     * 纠正 OCR 错字。
     *
     * 只输出纯文本，不加解释——所以 prompt 里死命令「不要解释、不要引号」。
     * 实测模型很听话，但为了防它偶尔多说一句，返回后还会再清洗一遍。
     *
     * @return 纠正后的文本；失败返回 null（调用方回退到原文本）
     */
    suspend fun fixOcrText(raw: String): String? = withContext(Dispatchers.IO) {
        if (raw.isBlank()) return@withContext null

        val prompt = """
            下面是从手机屏幕 OCR 出来的答题文本，可能有错别字、断行错误。
            已知的常见错法（括号里是正确写法）：
              内容包 / 包活（包括）
              多答题 / 多造答题 / 多过答题（多选题）
              出而（出血）  平吸（呼吸）  怡盘（胎盘）  凝而（凝血）
              直选（首选）  解疼（解痉）  好娠 / 奸娠（妊娠）
              高而压（高血压）

            只输出纠正后的文本，不要解释，不要加引号，不要换行。
            如果原文没有明显错误，就原样输出。

            原文：$raw
        """.trimIndent()

        val resp = chat(prompt, maxTokens = 120) ?: return@withContext null
        val cleaned = resp.trim()
            .removeSurrounding("\"")
            .removeSurrounding("「", "」")
            .replace("\n", "")
            .trim()

        if (cleaned.isBlank() || cleaned.length > raw.length * 3) {
            LogX.w("AI 纠错结果异常，丢弃：${cleaned.take(40)}")
            null
        } else {
            cleaned
        }
    }

    /**
     * 让 AI 直接答题。
     *
     * @return 选项字母列表（如 ["B","C","D","E"]）；填空题返回答案文本；失败返回 null
     */
    suspend fun answerDirectly(q: ParsedQuestion): List<String>? = withContext(Dispatchers.IO) {
        val noOptions = q.type == 2 || q.type == 4 || q.options.isEmpty()

        // 主观题里再分两类：
        //  - 纯填空（填一个词/数字）：要短
        //  - 简答 / 问答 / 名词解释：要长，而且必须成段
        val isEssay = q.type == 4 ||
            q.stem.contains("名词解释") || q.stem.contains("简答") ||
            q.stem.contains("问答") || q.stem.contains("简述") ||
            q.stem.contains("试述") || q.stem.contains("论述")

        val prompt: String
        val maxTok: Int

        if (noOptions) {
            if (isEssay) {
                // 名词解释/简答：原来只给 maxTokens=80，模型憋出几十个字就断了，
                // 所以每次回答都像没写完。这里给 600，并要求成段。
                maxTok = 600
                prompt = """
                    这是一道${if (q.stem.contains("名词解释")) "名词解释" else "简答/论述"}题。

                    要求：
                    1. 直接给出完整答案，不要复述题目，不要加"答："之类的前缀
                    2. 名词解释要包含「定义 + 关键特征/机制」，不少于 50 字
                    3. 简答/论述分条作答，每条独立成句
                    4. 只输出答案正文，不要任何解释说明

                    题目：${q.stem}
                """.trimIndent()
            } else {
                // 纯填空：答案通常是一个词、一个数字或一句话
                maxTok = 120
                prompt = """
                    填空题，请直接给出填入空格的答案。
                    只输出答案本身，不要解释，不要复述题目。
                    如果答案有多种写法，选最常见的一种。

                    题目：${q.stem}
                """.trimIndent()
            }
        } else {
            maxTok = 80
            val opts = q.options.mapIndexed { i, o ->
                "${('A' + i)}. $o"
            }.joinToString("\n")
            val typeDesc = when (q.type) {
                1 -> "多选题（**这道题有多个正确答案，必须全部选出**）"
                3 -> "判断题"
                else -> "单选题（只能选一个）"
            }
            // 多选题单独强调：之前模型只回一个字母，多选当单选答了。
            val extraRule = if (q.type == 1) {
                """
                    **这道题是多选题。多选题至少有 2 个正确答案，通常有 3-5 个。**
                    如果你只选出一个字母，说明你漏了——请逐个检查每个选项是否成立。
                    把所有成立的选项字母连写，例如：ABCDE
                    少选一个就算错，多选一个也算错。
                """.trimIndent()
            } else {
                "只回答正确选项的字母。"
            }
            prompt = """
                题目：${q.stem}

                选项：
                $opts

                题型：$typeDesc

                $extraRule
                不要解释，不要加标点，不要换行。
            """.trimIndent()
        }

        val resp = chat(prompt, maxTokens = maxTok) ?: return@withContext null

        if (noOptions) {
            val cleaned = resp.trim().removeSurrounding("\"").replace("\r", "")
            return@withContext if (cleaned.isBlank()) null else listOf(cleaned)
        }

        // 只留下 A-F，其它字符全丢掉（模型爱多写「答案是：B。」这类）
        val letters: List<Char> = resp.uppercase()
            .toList()
            .filter { it in 'A'..'F' }
            .distinct()
            .filter { (it - 'A') < q.options.size }

        if (letters.isEmpty()) {
            LogX.w("AI 答题返回无法解析：${resp.take(40)}")
            null
        } else {
            letters.map { it.toString() }
        }
    }

    /** 连通性测试：界面上的「测试连接」按钮用 */
    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        chat("只回复两个字：可用", maxTokens = 10) != null
    }

    /**
     * 发一次 chat 请求。
     *
     * 用的是官方 OpenAI 兼容格式；只支持官方域名，不做中转站。
     */
    private fun chat(prompt: String, maxTokens: Int): String? {
        if (apiKey.isBlank()) return null

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", maxTokens)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }

        val req = Request.Builder()
            .url("$baseUrl/chat/completions")
            .post(payload.toString().toRequestBody(json))
            .header("Authorization", "Bearer $apiKey")
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    LogX.w("DeepSeek HTTP ${resp.code}: ${body.take(120)}")
                    null
                } else {
                    val arr = JSONObject(body).optJSONArray("choices")
                    if (arr == null || arr.length() == 0) {
                        null
                    } else {
                        arr.getJSONObject(0)
                            .getJSONObject("message")
                            .optString("content")
                            .trim()
                    }
                }
            }
        }.onFailure { LogX.w("DeepSeek 调用失败: ${it.message}") }.getOrNull()
    }
}
