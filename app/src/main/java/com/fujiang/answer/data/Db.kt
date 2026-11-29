package com.fujiang.answer.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.fujiang.answer.util.Hash
import com.fujiang.answer.util.LogX
import org.json.JSONArray
import java.io.File

/**
 * 本地数据库：题目缓存 + 作答记录。
 *
 * 为什么不用 Room：省一个注解处理器与一套插件版本兼容问题，
 * 这里只有两张表、五个查询，裸 SQLite 更利索。
 */
class Db private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, NAME, null, VERSION) {

    companion object {
        private const val NAME = "answer.db"
        private const val VERSION = 1

        @Volatile
        private var instance: Db? = null

        fun get(context: Context): Db =
            instance ?: synchronized(this) {
                instance ?: Db(context).also { instance = it }
            }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE question (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              hash TEXT NOT NULL UNIQUE,
              question TEXT NOT NULL,
              options TEXT NOT NULL,
              type INTEGER NOT NULL,
              answer_key TEXT NOT NULL,
              answer_text TEXT NOT NULL,
              source TEXT NOT NULL,
              created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE run_log (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              session_id TEXT NOT NULL,
              template TEXT NOT NULL,
              question TEXT NOT NULL,
              answer_key TEXT,
              source TEXT,
              confidence REAL,
              cost_ms INTEGER,
              credits INTEGER DEFAULT 0,
              tapped INTEGER DEFAULT 0,
              created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_run_session ON run_log(session_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 首版无升级路径
    }

    // ---------------- 题目缓存 ----------------

    data class Cached(
        val question: String,
        val options: List<String>,
        val type: Int,
        val answerKey: String,
        val answerText: String,
        val source: String
    )

    fun findCached(stem: String, options: List<String>): Cached? {
        val hash = Hash.of(stem, options)
        readableDatabase.query(
            "question", null, "hash = ?", arrayOf(hash), null, null, null
        ).use { c ->
            if (!c.moveToFirst()) return null
            return Cached(
                question = c.getString(c.getColumnIndexOrThrow("question")),
                options = parseJsonArray(c.getString(c.getColumnIndexOrThrow("options"))),
                type = c.getInt(c.getColumnIndexOrThrow("type")),
                answerKey = c.getString(c.getColumnIndexOrThrow("answer_key")),
                answerText = c.getString(c.getColumnIndexOrThrow("answer_text")),
                source = c.getString(c.getColumnIndexOrThrow("source"))
            )
        }
    }

    fun saveCache(
        stem: String,
        options: List<String>,
        type: Int,
        answerKey: String,
        answerText: String,
        source: String
    ) {
        val hash = Hash.of(stem, options)
        val values = ContentValues().apply {
            put("hash", hash)
            put("question", stem)
            put("options", JSONArray(options).toString())
            put("type", type)
            put("answer_key", answerKey)
            put("answer_text", answerText)
            put("source", source)
            put("created_at", System.currentTimeMillis())
        }
        runCatching {
            writableDatabase.insertWithOnConflict(
                "question", null, values, SQLiteDatabase.CONFLICT_REPLACE
            )
        }.onFailure { LogX.e("写入题目缓存失败", it) }
    }

    fun cacheCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM question", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    // ---------------- 作答记录 ----------------

    fun logRun(
        sessionId: String,
        template: String,
        question: String,
        answerKey: String?,
        source: String?,
        confidence: Float,
        costMs: Long,
        credits: Int,
        tapped: Boolean
    ) {
        val values = ContentValues().apply {
            put("session_id", sessionId)
            put("template", template)
            put("question", question)
            put("answer_key", answerKey)
            put("source", source)
            put("confidence", confidence)
            put("cost_ms", costMs)
            put("credits", credits)
            put("tapped", if (tapped) 1 else 0)
            put("created_at", System.currentTimeMillis())
        }
        runCatching { writableDatabase.insert("run_log", null, values) }
            .onFailure { LogX.e("写入作答记录失败", it) }
    }

    data class RunStats(val total: Int, val credits: Int, val avgCostMs: Long)

    fun todayStats(): RunStats {
        val startOfDay = System.currentTimeMillis() / 86_400_000L * 86_400_000L
        readableDatabase.rawQuery(
            "SELECT COUNT(*), IFNULL(SUM(credits),0), IFNULL(AVG(cost_ms),0) FROM run_log WHERE created_at >= ?",
            arrayOf(startOfDay.toString())
        ).use { c ->
            if (!c.moveToFirst()) return RunStats(0, 0, 0)
            return RunStats(c.getInt(0), c.getInt(1), c.getLong(2))
        }
    }

    fun exportCsv(target: File, sessionId: String? = null): Int {
        val where = if (sessionId != null) "WHERE session_id = ?" else ""
        val args = if (sessionId != null) arrayOf(sessionId) else null
        var rows = 0
        target.bufferedWriter().use { w ->
            w.appendLine("id,session_id,template,question,answer_key,source,confidence,cost_ms,credits,tapped,created_at")
            readableDatabase.query("run_log", null, where, args, null, null, "id ASC").use { c ->
                while (c.moveToNext()) {
                    val cols = listOf(
                        "id", "session_id", "template", "question", "answer_key",
                        "source", "confidence", "cost_ms", "credits", "tapped", "created_at"
                    )
                    w.appendLine(cols.joinToString(",") { key ->
                        val raw = c.getString(c.getColumnIndexOrThrow(key)) ?: ""
                        "\"" + raw.replace("\"", "\"\"") + "\""
                    })
                    rows++
                }
            }
        }
        return rows
    }

    private fun parseJsonArray(s: String): List<String> = runCatching {
        val arr = JSONArray(s)
        (0 until arr.length()).map { arr.getString(it) }
    }.getOrDefault(emptyList())
}
