package com.jarvis.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.ln
import kotlin.math.sqrt

object JarvisBrainDB {
    private const val DB_NAME = "jarvis_brain_v4.db"
    private const val DB_VER = 1
    private const val PACK_FORMAT = "jarvispack_v4"
    private const val MAX_IMPORT_BYTES = 512 * 1024
    private const val MAX_PACK_BYTES = 5 * 1024 * 1024

    data class BrainDoc(val id: Long, val title: String, val source: String, val content: String, val createdAt: Long)
    data class BrainFact(val id: Long, val q: String, val a: String, val tag: String)
    data class DocHit(val docTitle: String, val snippet: String, val score: Double)

    @Volatile
    private var dbHelper: DbHelper? = null

    private fun db(ctx: Context): SQLiteDatabase {
        val h = dbHelper ?: synchronized(this) {
            dbHelper ?: DbHelper(ctx.applicationContext).also { dbHelper = it }
        }
        return h.writableDatabase
    }

    private class DbHelper(ctx: Context) : SQLiteOpenHelper(ctx, DB_NAME, null, DB_VER) {
        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS docs (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "title TEXT NOT NULL," +
                    "source TEXT NOT NULL," +
                    "content TEXT NOT NULL," +
                    "created_at INTEGER NOT NULL)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS facts (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "q TEXT NOT NULL," +
                    "a TEXT NOT NULL," +
                    "tag TEXT NOT NULL DEFAULT ''," +
                    "updated_at INTEGER NOT NULL)"
            )
        }

        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(database)
        }
    }

    fun saveDoc(ctx: Context, title: String, content: String, source: String = "manual"): Long {
        val cleanTitle = title.trim().ifEmpty { "Not ${System.currentTimeMillis() % 10000}" }
        val cleanBody = content.trim()
        if (cleanBody.isEmpty()) return -1L
        val normTitle = JarvisLocalAI.trNorm(cleanTitle)
        val database = db(ctx)
        var existingId = -1L
        database.rawQuery("SELECT id, title FROM docs", null).use { c ->
            while (c.moveToNext()) {
                if (JarvisLocalAI.trNorm(c.getString(1)) == normTitle) {
                    existingId = c.getLong(0)
                    break
                }
            }
        }
        val cv = ContentValues().apply {
            put("title", cleanTitle)
            put("source", source)
            put("content", cleanBody)
            put("created_at", System.currentTimeMillis())
        }
        return if (existingId > 0) {
            database.update("docs", cv, "id = ?", arrayOf(existingId.toString()))
            existingId
        } else {
            database.insert("docs", null, cv)
        }
    }

    fun listDocs(ctx: Context, limit: Int = 100): List<BrainDoc> {
        val out = mutableListOf<BrainDoc>()
        db(ctx).rawQuery(
            "SELECT id, title, source, content, created_at FROM docs ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BrainDoc(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return out
    }

    fun deleteDoc(ctx: Context, id: Long): Boolean =
        db(ctx).delete("docs", "id = ?", arrayOf(id.toString())) > 0

    fun saveFact(ctx: Context, q: String, a: String, tag: String = "user"): Long {
        val cq = q.trim()
        val ca = a.trim()
        if (cq.isEmpty() || ca.isEmpty()) return -1L
        val normQ = JarvisLocalAI.trNorm(cq)
        val database = db(ctx)
        var existingId = -1L
        database.rawQuery("SELECT id, q FROM facts", null).use { c ->
            while (c.moveToNext()) {
                if (JarvisLocalAI.trNorm(c.getString(1)) == normQ) {
                    existingId = c.getLong(0)
                    break
                }
            }
        }
        val cv = ContentValues().apply {
            put("q", cq)
            put("a", ca)
            put("tag", tag)
            put("updated_at", System.currentTimeMillis())
        }
        return if (existingId > 0) {
            database.update("facts", cv, "id = ?", arrayOf(existingId.toString()))
            existingId
        } else {
            database.insert("facts", null, cv)
        }
    }

    fun listFacts(ctx: Context, limit: Int = 300): List<BrainFact> {
        val out = mutableListOf<BrainFact>()
        db(ctx).rawQuery(
            "SELECT id, q, a, tag FROM facts ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BrainFact(c.getLong(0), c.getString(1), c.getString(2), c.getString(3)))
            }
        }
        return out
    }

    fun forgetFact(ctx: Context, query: String): Boolean {
        val qn = JarvisLocalAI.trNorm(query)
        if (qn.isBlank()) return false
        val ids = listFacts(ctx, 500).filter {
            val fn = JarvisLocalAI.trNorm(it.q)
            fn.contains(qn) || qn.contains(fn)
        }.map { it.id }
        if (ids.isEmpty()) return false
        val database = db(ctx)
        ids.forEach { database.delete("facts", "id = ?", arrayOf(it.toString())) }
        return true
    }

    fun syncFromLocalAI(ctx: Context) {
        val existing = listFacts(ctx, 500).map { JarvisLocalAI.trNorm(it.q) }.toSet()
        for (mem in JarvisLocalAI.getMemories(ctx)) {
            if (JarvisLocalAI.trNorm(mem.q) !in existing) {
                saveFact(ctx, mem.q, mem.a, "v3_mem")
            }
        }
    }

    fun stats(ctx: Context): Pair<Int, Int> {
        val database = db(ctx)
        var dc = 0
        var fc = 0
        database.rawQuery("SELECT COUNT(*) FROM docs", null).use { if (it.moveToFirst()) dc = it.getInt(0) }
        database.rawQuery("SELECT COUNT(*) FROM facts", null).use { if (it.moveToFirst()) fc = it.getInt(0) }
        return dc to fc
    }

    private fun readBounded(ctx: Context, uri: Uri, maxBytes: Int): ByteArray? = try {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(4096)
            val out = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                val take = (maxBytes - total).coerceAtMost(n)
                if (take <= 0) break
                out.write(buf, 0, take)
                total += take
            }
            out.toByteArray()
        }
    } catch (_: Exception) { null }

    private fun resolveName(ctx: Context, uri: Uri, fallback: String): String {
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim().orEmpty().ifEmpty { fallback } else fallback
            } ?: fallback
        } catch (_: Exception) { fallback }
    }

    fun importTextUri(ctx: Context, uri: Uri, fallbackTitle: String = "Belge"): Pair<Boolean, String> {
        val bytes = readBounded(ctx, uri, MAX_IMPORT_BYTES)
            ?: return false to "Dosya okunamadı."
        val text = bytes.toString(Charsets.UTF_8).trim()
        if (text.isEmpty()) return false to "Dosya boş görünüyor."
        val name = resolveName(ctx, uri, fallbackTitle)
        val id = saveDoc(ctx, name, text, "file")
        return if (id > 0) true to "\"$name\" (${text.length} karakter) kişisel beyne kaydedildi."
        else false to "Belge kaydedilemedi."
    }

    private fun chunkText(text: String, maxLen: Int = 420): List<String> {
        val paras = text.split(Regex("\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()
        val cur = StringBuilder()
        for (p in paras) {
            if (p.length > maxLen) {
                if (cur.isNotEmpty()) { chunks.add(cur.toString()); cur.clear() }
                var start = 0
                while (start < p.length) {
                    val end = (start + maxLen).coerceAtMost(p.length)
                    chunks.add(p.substring(start, end))
                    if (end == p.length) break
                    start += (maxLen - 60).coerceAtLeast(100)
                }
            } else if (cur.length + p.length + 1 <= maxLen) {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(p)
            } else {
                chunks.add(cur.toString())
                cur.clear()
                cur.append(p)
            }
        }
        if (cur.isNotEmpty()) chunks.add(cur.toString())
        return chunks
    }

    private fun tfidfRank(query: String, items: List<String>, threshold: Double, topK: Int): List<Pair<Int, Double>> {
        val qToks = JarvisLocalAI.tokenize(query)
        if (qToks.isEmpty() || items.isEmpty()) return emptyList()
        val dToks = items.map { JarvisLocalAI.tokenize(it) }
        val df = mutableMapOf<String, Int>()
        dToks.forEach { ts -> ts.toSet().forEach { df[it] = (df[it] ?: 0) + 1 } }
        val n = items.size.toDouble()
        fun vec(ts: List<String>): Map<String, Double> {
            val tf = mutableMapOf<String, Int>()
            ts.forEach { tf[it] = (tf[it] ?: 0) + 1 }
            return tf.mapValues { (k, v) -> v * (ln((n + 1.0) / ((df[k] ?: 0) + 1.0)) + 1.0) }
        }
        val qv = vec(qToks)
        val qNorm = sqrt(qv.values.sumOf { it * it })
        if (qNorm == 0.0) return emptyList()
        val scored = mutableListOf<Pair<Int, Double>>()
        dToks.forEachIndexed { idx, ts ->
            val dv = vec(ts)
            val dNorm = sqrt(dv.values.sumOf { it * it })
            if (dNorm > 0.0) {
                val dot = qv.entries.sumOf { (k, v) -> v * (dv[k] ?: 0.0) }
                val sim = dot / (qNorm * dNorm)
                if (sim >= threshold) scored.add(idx to sim)
            }
        }
        return scored.sortedByDescending { it.second }.take(topK)
    }

    fun searchDocs(ctx: Context, query: String, topK: Int = 3): List<DocHit> {
        val docs = listDocs(ctx, 150)
        val pairs = mutableListOf<Pair<String, String>>()
        for (doc in docs) {
            for (ch in chunkText(doc.content)) pairs.add(doc.title to ch)
        }
        val ranked = tfidfRank(query, pairs.map { "${it.first} ${it.second}" }, 0.14, topK)
        return ranked.map { (i, sc) -> DocHit(pairs[i].first, pairs[i].second, sc) }
    }

    fun answerFromBrain(ctx: Context, query: String): String? {
        val facts = listFacts(ctx, 300)
        val fBest = tfidfRank(query, facts.map { "${it.q} ${it.a.take(60)}" }, 0.30, 1).firstOrNull()
        if (fBest != null) return facts[fBest.first].a

        val docHits = searchDocs(ctx, query, 2)
        if (docHits.isNotEmpty() && docHits[0].score >= 0.18) {
            val top = docHits[0]
            return "Kişisel beynindeki \"${top.docTitle}\" notunda şunu buldum: ${top.snippet}"
        }
        return null
    }

    fun makeStudyQuestions(ctx: Context, topic: String, count: Int = 5): String {
        val cleanTopic = topic.trim()
        val corpus = if (cleanTopic.isNotEmpty()) {
            val hits = searchDocs(ctx, cleanTopic, 5)
            if (hits.isNotEmpty()) hits.joinToString(" ") { it.snippet }
            else listDocs(ctx, 3).joinToString(" ") { it.content }
        } else {
            listDocs(ctx, 3).joinToString(" ") { it.content }
        }
        if (corpus.isBlank()) return "Kişisel beyinde henüz kayıtlı not veya belge yok. Önce .txt/.md belge ekleyin."
        val sents = corpus.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.length in 25..220 }
        val qs = mutableListOf<Pair<String, String>>()
        for (s in sents) {
            if (qs.size >= count.coerceIn(1, 10)) break
            val words = s.split(Regex("[\\s,.;:()\"']+")).filter { it.length >= 6 && it.any { ch -> ch.isLetter() } }
            val pick = words.maxByOrNull { it.length } ?: continue
            val idx = s.indexOf(pick, ignoreCase = true)
            if (idx >= 0) {
                val blank = s.replaceRange(idx, idx + pick.length, "________")
                qs.add(blank to pick)
            }
        }
        if (qs.isEmpty()) return "Bu metinden soru üretmek için yeterli cümle bulunamadı."
        return buildString {
            append("Notlarından ${qs.size} çalışma sorusu:\n")
            qs.forEachIndexed { i, (q, _) -> append("${i + 1}) $q\n") }
            append("\nCevaplar: ")
            append(qs.mapIndexed { i, (_, a) -> "${i + 1}-$a" }.joinToString(", "))
        }
    }

    fun exportPackJson(ctx: Context, masterId: String = "", extras: JSONObject? = null): String {
        syncFromLocalAI(ctx)
        val fArr = JSONArray()
        listFacts(ctx, 500).forEach {
            fArr.put(JSONObject().put("q", it.q).put("a", it.a).put("tag", it.tag))
        }
        val dArr = JSONArray()
        listDocs(ctx, 200).forEach {
            dArr.put(JSONObject().put("title", it.title).put("source", it.source).put("content", it.content))
        }
        return JSONObject()
            .put("format", PACK_FORMAT)
            .put("createdAt", System.currentTimeMillis())
            .put("masterId", masterId)
            .put("facts", fArr)
            .put("docs", dArr)
            .apply { if (extras != null) put("extras", extras) }
            .toString()
    }

    fun importPackJson(ctx: Context, raw: String): Pair<Boolean, String> {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_PACK_BYTES) return false to "Paket boyutu sınırı aşıldı."
        return try {
            val root = JSONObject(raw)
            if (root.optString("format") != PACK_FORMAT) return false to "Geçersiz .jarvispack formatı."
            var fc = 0
            var dc = 0
            root.optJSONArray("facts")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val q = o.optString("q").trim()
                    val a = o.optString("a").trim()
                    if (q.isNotEmpty() && a.isNotEmpty()) {
                        saveFact(ctx, q, a, o.optString("tag", "pack"))
                        JarvisLocalAI.learn(ctx, q, a)
                        fc++
                    }
                }
            }
            root.optJSONArray("docs")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = saveDoc(ctx, o.optString("title"), o.optString("content"), o.optString("source", "pack"))
                    if (id > 0) dc++
                }
            }
            true to "Paket aktarıldı: $fc bilgi, $dc belge eklendi."
        } catch (_: Exception) {
            false to ".jarvispack okunamadı (JSON hatası)."
        }
    }

    fun exportPackToUri(ctx: Context, uri: Uri, masterId: String = "", extras: JSONObject? = null): Pair<Boolean, String> {
        return try {
            val data = exportPackJson(ctx, masterId, extras).toByteArray(Charsets.UTF_8)
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(data) } ?: return false to "Hedef açılamadı."
            true to ".jarvispack dışa aktarıldı (${data.size / 1024} KB)."
        } catch (_: Exception) {
            false to "Dışa aktarma başarısız."
        }
    }

    fun importPackFromUri(ctx: Context, uri: Uri): Pair<Boolean, String> {
        val bytes = readBounded(ctx, uri, MAX_PACK_BYTES) ?: return false to "Paket dosyası okunamadı."
        return importPackJson(ctx, bytes.toString(Charsets.UTF_8))
    }
}
