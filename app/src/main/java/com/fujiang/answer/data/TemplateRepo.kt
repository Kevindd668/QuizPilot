package com.fujiang.answer.data

import android.content.Context
import com.fujiang.answer.util.LogX
import java.io.File

/**
 * 模板仓库：加载、校验、热加载。
 *
 * 目录优先级：
 *  1. filesDir/templates 下的 .yaml —— 用户可改，界面上能重新加载
 *  2. assets/templates 下的 .yaml   —— 首次启动时拷出作为默认
 *
 * 注意：Kotlin 的块注释可以嵌套，注释里千万不要出现斜杠加星号的组合，
 * 否则会开一个嵌套注释、一路吃到文件尾（踩过一次）。
 */
class TemplateRepo(private val context: Context) {

    /**
     * 模板目录优先放外部存储：
     *  - 用户能直接用文件管理器改
     *  - 调试时 adb push 就能生效，不用 run-as
     * 外部存储不可用时退回内部 filesDir。
     */
    private val dir: File = (
        context.getExternalFilesDir(null) ?: context.filesDir
    ).let { File(it, "templates") }.apply { mkdirs() }
    private val cache = mutableMapOf<String, Template>()

    data class LoadError(val file: String, val reason: String)

    var lastErrors: List<LoadError> = emptyList()
        private set

    fun ensureDefaults() {
        val assets = context.assets.list("templates").orEmpty()
        assets.filter { it.endsWith(".yaml") }.forEach { name ->
            val target = File(dir, name)
            if (!target.exists()) {
                runCatching {
                    context.assets.open("templates/$name").use { input ->
                        target.outputStream().use { input.copyTo(it) }
                    }
                }.onFailure { LogX.e("拷贝默认模板失败: $name", it) }
            }
        }
    }

    /** 全量重新加载；单个模板失败不影响其他模板。 */
    fun loadAll(): List<Template> {
        ensureDefaults()
        cache.clear()
        val errors = mutableListOf<LoadError>()

        dir.listFiles { f -> f.isFile && f.name.endsWith(".yaml") }?.forEach { file ->
            val text = runCatching { file.readText() }.getOrNull()
            if (text == null) {
                errors += LoadError(file.name, "读取失败")
                return@forEach
            }
            Template.parse(text, file.name)
                .onSuccess { cache[file.name] = it }
                .onFailure { errors += LoadError(file.name, it.message ?: "解析失败") }
        }

        lastErrors = errors
        errors.forEach { LogX.w("模板加载失败 ${it.file}: ${it.reason}") }
        LogX.i("模板加载完成：成功 ${cache.size}，失败 ${errors.size}")
        return templates()
    }

    fun templates(): List<Template> = cache.values.sortedBy { it.name }

    fun byName(fileName: String): Template? = cache[fileName]

    /** 按前台包名 + 页面文本挑选模板；匹配不到返回 null。 */
    fun resolve(packageName: String, screenText: String): Template? =
        cache.values.firstOrNull { it.matchesPackage(packageName) && it.matchesHint(screenText) }

    /** 兜底：只看包名 */
    fun resolveByPackage(packageName: String): Template? =
        cache.values.firstOrNull { it.matchesPackage(packageName) }

    fun dir(): File = dir
}
