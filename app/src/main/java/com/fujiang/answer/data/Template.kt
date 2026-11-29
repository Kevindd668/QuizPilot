package com.fujiang.answer.data

import android.graphics.RectF
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * 平台模板。一个平台一份 YAML，加平台不改代码。
 *
 * 设计取舍：坐标一律用归一化（0-1），不用像素——同一份模板能盖住所有分辨率。
 */
data class Template(
    val name: String,
    val version: Int,
    val packages: List<String>,
    val hintText: List<String>,
    val questionRect: RectF,
    val optionsRect: RectF,
    val optionPattern: Regex,
    val stripQuestionNo: Boolean,
    val clickMode: String,
    val offsetY: Int,
    val gap: Int,
    val autoNext: Boolean,
    val nextText: List<String>,
    val submitText: List<String>,
    val timeoutMs: Int,
    val jitterMin: Int,
    val jitterMax: Int,
    val sourceFile: String = ""
) {
    fun matchesPackage(pkg: String): Boolean =
        packages.any { it.equals(pkg, ignoreCase = true) }

    fun matchesHint(screenText: String): Boolean =
        hintText.any { screenText.contains(it) }

    companion object {

        @Suppress("UNCHECKED_CAST")
        fun parse(text: String, sourceFile: String = ""): Result<Template> = runCatching {
            val yaml = Yaml(SafeConstructor(LoaderOptions()))
            val root = yaml.load<Any>(text) as? Map<String, Any?>
                ?: error("根节点不是映射")

            val name = str(root, "name") ?: error("缺少 name")
            val version = num(root, "version") ?: 1

            val match = root["match"] as? Map<String, Any?> ?: error("缺少 match")
            val packages = strList(match["packages"]).ifEmpty { error("match.packages 为空") }
            val hintText = strList(match["hint_text"]).ifEmpty { error("match.hint_text 为空") }

            val regions = root["regions"] as? Map<String, Any?> ?: error("缺少 regions")
            val questionRect = rect(regions["question"], "regions.question")
            val optionsRect = rect(regions["options"], "regions.options")

            if (questionRect.bottom > optionsRect.top) {
                error("题干区（bottom=${questionRect.bottom}）与选项区（top=${optionsRect.top}）重叠")
            }
            if (questionRect.height() < 0.05f) error("regions.question 高度过小")
            if (optionsRect.height() < 0.05f) error("regions.options 高度过小")

            val extract = root["extract"] as? Map<String, Any?> ?: emptyMap()
            val patternText = str(extract, "option_pattern") ?: "^[A-D][.、．\\s]"
            val pattern = runCatching { Regex(patternText) }
                .getOrElse { error("option_pattern 非法正则: $patternText") }

            val click = root["click"] as? Map<String, Any?> ?: emptyMap()
            val flow = root["flow"] as? Map<String, Any?> ?: emptyMap()

            val jitter = (flow["jitter_ms"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }
            val jitterMin = jitter?.getOrNull(0) ?: 300
            val jitterMax = jitter?.getOrNull(1) ?: 800

            val timeout = num(flow, "timeout_ms") ?: 8000
            if (timeout !in 1000..30000) error("flow.timeout_ms 超出 1000-30000 范围")

            Template(
                name = name,
                version = version,
                packages = packages,
                hintText = hintText,
                questionRect = questionRect,
                optionsRect = optionsRect,
                optionPattern = pattern,
                stripQuestionNo = bool(extract, "strip_question_no", true),
                clickMode = str(click, "mode") ?: "coordinate",
                offsetY = num(click, "offset_y") ?: 0,
                gap = num(click, "gap") ?: 0,
                autoNext = bool(flow, "auto_next", true),
                nextText = strList(flow["next_text"]).ifEmpty { listOf("下一题", "下一页") },
                submitText = strList(flow["submit_text"]).ifEmpty { listOf("提交") },
                timeoutMs = timeout,
                jitterMin = jitterMin,
                jitterMax = jitterMax,
                sourceFile = sourceFile
            )
        }

        private fun str(m: Map<String, Any?>, k: String): String? = (m[k] as? String)?.trim()?.takeIf { it.isNotEmpty() }

        private fun num(m: Map<String, Any?>, k: String): Int? = (m[k] as? Number)?.toInt()

        private fun bool(m: Map<String, Any?>, k: String, def: Boolean): Boolean =
            (m[k] as? Boolean) ?: def

        private fun strList(v: Any?): List<String> =
            (v as? List<*>)?.mapNotNull { (it as? String)?.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

        private fun rect(v: Any?, label: String): RectF {
            val list = v as? List<*> ?: error("$label 缺失或不是数组")
            val nums = list.map { (it as? Number)?.toFloat() ?: error("$label 含非数字") }
            if (nums.size != 4) error("$label 必须 4 个数")
            nums.forEach { if (it < 0f || it > 1f) error("$label 取值须在 0-1 之间，实际 $it") }
            val r = RectF(nums[0], nums[1], nums[2], nums[3])
            if (r.left >= r.right) error("$label 的 left >= right")
            if (r.top >= r.bottom) error("$label 的 top >= bottom")
            return r
        }
    }
}
