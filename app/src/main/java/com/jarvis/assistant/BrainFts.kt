package com.jarvis.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

object BrainFts {
    data class Hit(val kind: String, val title: String, val snippet: String, val score: Int)

    private const val DB_NAME = "jarvis_fts_v42.db"
    private const val DB_VER = 1
    private val tr = Locale("tr", "TR")
    private val lock = Any()
    @Volatile private var dbHelper: Helper? = null
    @Volatile private var lastSyncMs = 0L

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, DB_NAME, null, DB_VER) {
        var mode: String = "plain"

        override fun onCreate(db: SQLiteDatabase) {
            ensureSchema(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {
            db.execSQL("DROP TABLE IF EXISTS mem_fts")
            db.execSQL("DROP TABLE IF EXISTS mem_plain")
            ensureSchema(db)
        }

        fun ensureSchema(db: SQLiteDatabase) {
            if (tableExists(db, "mem_fts")) {
                mode = if (testCol(db, "mem_fts")) "fts5" else "plain"
                if (mode != "plain") return
            }
            try {
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS mem_fts USING fts5(title, body, kind, ref_id UNINDEXED)")
                mode = "fts5"
                return
            } catch (_: Exception) {}
            try {
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS mem_fts USING fts4(title, body, kind, ref_id, notindexed=ref_id)")
                mode = "fts4"
                return
            } catch (_: Exception) {}
            db.execSQL("CREATE TABLE IF NOT EXISTS mem_plain (ref_id TEXT PRIMARY KEY, kind TEXT, title TEXT, body TEXT)")
            mode = "plain"
        }

        private fun tableExists(db: SQLiteDatabase, name: String): Boolean {
            db.rawQuery("SELECT 1 FROM sqlite_master WHERE name=? LIMIT 1", arrayOf(name)).use {
                return it.moveToFirst()
            }
        }

        private fun testCol(db: SQLiteDatabase, name: String): Boolean = try {
            db.rawQuery("SELECT title, body, kind, ref_id FROM $name LIMIT 0", null).use { true }
        } catch (_: Exception) { false }
    }

    private fun helper(ctx: Context): Helper {
        dbHelper?.let { return it }
        return synchronized(lock) {
            dbHelper ?: Helper(ctx.applicationContext).also {
                it.ensureSchema(it.writableDatabase)
                dbHelper = it
            }
        }
    }

    fun foldTr(input: String): String = input.lowercase(tr)
        .replace('ı', 'i').replace('İ', 'i').replace('ğ', 'g')
        .replace('ş', 's').replace('ç', 'c').replace('ö', 'o').replace('ü', 'u')
        .replace(Regex("""[^a-z0-9\s]"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    fun syncIfStale(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && lastSyncMs > 0L && now - lastSyncMs < 45_000L) return
        synchronized(lock) {
            val h = helper(ctx)
            val db = h.writableDatabase
            val docs = try { JarvisBrainDB.listDocs(ctx, 200) } catch (_: Exception) { emptyList() }
            val facts = try { JarvisBrainDB.listFacts(ctx, 400) } catch (_: Exception) { emptyList() }
            db.beginTransaction()
            try {
                if (h.mode == "plain") {
                    db.execSQL("DELETE FROM mem_plain")
                } else {
                    db.execSQL("DELETE FROM mem_fts")
                }
                for (f in facts) {
                    insertRow(db, h.mode, "f_${f.id}", "fact", f.q.take(80), f.a.take(260))
                }
                for (d in docs) {
                    val chunks = d.content.chunked(260).take(12)
                    chunks.forEachIndexed { idx, part ->
                        insertRow(db, h.mode, "d_${d.id}_$idx", "doc", d.title.take(80), part)
                    }
                }
                db.setTransactionSuccessful()
                lastSyncMs = now
            } catch (_: Exception) {
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun insertRow(db: SQLiteDatabase, mode: String, refId: String, kind: String, title: String, body: String) {
        val cv = ContentValues().apply {
            put("ref_id", refId)
            put("kind", kind)
            put("title", "${title.trim()} | ${foldTr(title)}")
            put("body", "${body.trim()} | ${foldTr(body)}")
        }
        if (mode == "plain") db.insertWithOnConflict("mem_plain", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        else db.insert("mem_fts", null, cv)
    }

    fun saveAutoFact(ctx: Context, key: String, value: String) {
        val k = key.trim().take(80)
        val v = value.trim().take(240)
        if (k.length < 2 || v.length < 2) return
        try { JarvisBrainDB.saveFact(ctx, k, v, "auto_v42") } catch (_: Exception) {}
        synchronized(lock) {
            val h = helper(ctx)
            val db = h.writableDatabase
            val id = "auto_${foldTr(k).take(40).replace(' ', '_')}"
            try {
                if (h.mode == "plain") db.delete("mem_plain", "ref_id=?", arrayOf(id))
                else db.delete("mem_fts", "ref_id=?", arrayOf(id))
                insertRow(db, h.mode, id, "fact", k, v)
            } catch (_: Exception) {}
        }
    }

    fun searchTopK(ctx: Context, query: String, k: Int = 3): List<Hit> {
        syncIfStale(ctx)
        val qTokens = foldTr(query).split(" ").filter { it.length >= 2 }.distinct().take(6)
        if (qTokens.isEmpty()) return emptyList()
        val rows = ArrayList<Hit>()
        synchronized(lock) {
            val h = helper(ctx)
            val db = h.readableDatabase
            val ftsMatch = qTokens.joinToString(" OR ") { "${it}*" }
            try {
                val cur = if (h.mode == "plain") {
                    db.rawQuery("SELECT kind, title, body FROM mem_plain LIMIT 120", null)
                } else {
                    db.rawQuery("SELECT kind, title, body FROM mem_fts WHERE mem_fts MATCH ? LIMIT 20", arrayOf(ftsMatch))
                }
                cur.use {
                    while (it.moveToNext()) {
                        val kind = it.getString(0).orEmpty()
                        val rawTitle = it.getString(1).orEmpty().substringBefore(" |").trim()
                        val rawBody = it.getString(2).orEmpty().substringBefore(" |").trim()
                        val hay = foldTr("$rawTitle $rawBody")
                        var sc = 0
                        for (t in qTokens) {
                            if (hay.contains(t)) sc += if (foldTr(rawTitle).contains(t)) 3 else 2
                        }
                        if (sc > 0) rows.add(Hit(kind, rawTitle, rawBody.take(180), sc))
                    }
                }
            } catch (_: Exception) {}
        }
        return rows.sortedByDescending { it.score }.take(k)
    }

    fun engineMode(ctx: Context): String = helper(ctx).mode
}
