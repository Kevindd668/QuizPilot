package com.fujiang.answer.util

import java.security.MessageDigest

/**
 * 题目指纹。
 *
 * 归一化规则：去空白、去标点、转小写。这样「违反安全保障义务责任属于（）」
 * 和「违反安全保障义务责任属于()」会落到同一个 hash 上——缓存命中率主要靠这里。
 */
object Hash {

    // 全角/半角标点、空白、各类引号都要吃掉
    private val STRIP = Regex("[\\s\\p{Punct}\u3000-\u303F\uFF00-\uFFEF\u2018\u2019\u201C\u201D\u00B7]")

    fun of(stem: String, options: List<String>): String {
        val normalized = buildString {
            append(normalize(stem))
            append('|')
            options.forEach { append(normalize(it)); append('|') }
        }
        return md5(normalized)
    }

    fun normalize(s: String): String =
        s.replace(STRIP, "").lowercase().trim()

    private fun md5(s: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
