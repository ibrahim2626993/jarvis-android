package com.jarvis.assistant

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

object JarvisLocalLLM {
    private const val PREFS = "jarvis_v4_llm"
    private const val KEY_LOCAL_SERVER = "local_server_url"
    private const val KEY_ACTIVE_MODEL = "active_model"
    private const val KEY_LAST_BACKEND = "last_backend"
    private const val DEFAULT_LOCAL_SERVER = "http://127.0.0.1:8080"

    data class ModelPreset(val id: String, val label: String, val fileName: String, val sizeMb: Int, val minRamGb: Int, val url: String)
    data class Reply(val text: String, val backend: String, val usedWeb: Boolean, val usedRag: Boolean)

    val presets = listOf(
        ModelPreset("qwen05", "Qwen2.5 0.5B Instruct (Q4_K_M — Hafif)", "qwen2.5-0.5b-instruct-q4_k_m.gguf", 491, 3,
            "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"),
        ModelPreset("qwen15", "Qwen2.5 1.5B Instruct (Q4_K_M — Dengeli)", "qwen2.5-1.5b-instruct-q4_k_m.gguf", 1120, 4,
            "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf"),
        ModelPreset("qwen3", "Qwen2.5 3B Instruct (Q4_K_M — Güçlü)", "qwen2.5-3b-instruct-q4_k_m.gguf", 2100, 6,
            "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf")
    )

    private val downloadCancel = AtomicBoolean(false)
    private val requestCancel = AtomicBoolean(false)
    @Volatile private var activeConn: HttpURLConnection? = null

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getLocalServerUrl(ctx: Context): String =
        sp(ctx).getString(KEY_LOCAL_SERVER, DEFAULT_LOCAL_SERVER)?.trim().orEmpty().trimEnd('/')

    fun setLocalServerUrl(ctx: Context, url: String) =
        sp(ctx).edit().putString(KEY_LOCAL_SERVER, url.trim().trimEnd('/').ifEmpty { DEFAULT_LOCAL_SERVER }).apply()


    fun getActiveModel(ctx: Context): String = sp(ctx).getString(KEY_ACTIVE_MODEL, "").orEmpty()
    fun setActiveModel(ctx: Context, name: String) = sp(ctx).edit().putString(KEY_ACTIVE_MODEL, name.trim()).apply()

    fun getLastBackend(ctx: Context): String = sp(ctx).getString(KEY_LAST_BACKEND, "Henüz yok").orEmpty()

    fun modelsDir(ctx: Context): File {
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getDeviceRamGb(ctx: Context): Int {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            ((info.totalMem / (1024L * 1024L * 1024L)) + 1L).toInt().coerceAtLeast(2)
        } catch (_: Exception) { 4 }
    }

    fun recommendedPreset(ctx: Context): ModelPreset {
        val ram = getDeviceRamGb(ctx)
        val id = if (ram >= 3) "qwen15" else "qwen05"
        return presets.first { it.id == id }
    }

    fun listDownloaded(ctx: Context): List<File> =
        modelsDir(ctx).listFiles { f -> f.isFile && f.name.lowercase().endsWith(".gguf") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun deleteModel(ctx: Context, fileName: String): Boolean {
        val safe = sanitizeName(fileName)
        val ok = File(modelsDir(ctx), safe).delete()
        if (ok && getActiveModel(ctx) == safe) setActiveModel(ctx, "")
        return ok
    }

    private fun sanitizeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_").trim().trimStart('.')
        return when {
            base.isEmpty() -> "model.gguf"
            base.lowercase().endsWith(".gguf") -> base
            else -> "$base.gguf"
        }
    }

    fun cancelDownload() { downloadCancel.set(true) }

    fun cancelActiveRequest() {
        requestCancel.set(true)
        Thread { try { activeConn?.disconnect() } catch (_: Exception) { } }.start()
    }

    fun importModelUri(ctx: Context, uri: Uri): Pair<Boolean, String> {
        val name = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) { null } ?: "yerel_model.gguf"
        val safe = sanitizeName(name)
        val dir = modelsDir(ctx)
        val part = File(dir, "$safe.part")
        val target = File(dir, safe)
        return try {
            val ins = ctx.contentResolver.openInputStream(uri) ?: return false to "Dosya açılamadı."
            var total = 0L
            ins.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                }
            }
            if (total < 1024L * 1024L) { part.delete(); return false to "Dosya geçerli bir .gguf modeli gibi görünmüyor." }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) return false to "Model taşınamadı."
            setActiveModel(ctx, safe)
            true to "Model içe aktarıldı: $safe (${total / (1024L * 1024L)} MB)"
        } catch (_: Exception) {
            part.delete()
            false to "Model içe aktarma başarısız."
        }
    }

    fun downloadModel(ctx: Context, urlStr: String, fileName: String, onProgress: (Int, String) -> Unit): Pair<Boolean, String> {
        val cleanUrl = urlStr.trim()
        if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) {
            return false to "Geçersiz indirme adresi."
        }
        downloadCancel.set(false)
        val safe = sanitizeName(fileName)
        val dir = modelsDir(ctx)
        val part = File(dir, "$safe.part")
        val target = File(dir, safe)
        var conn: HttpURLConnection? = null
        return try {
            var cur = cleanUrl
            var hops = 0
            while (hops < 6) {
                conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "JarvisAndroid/4.0")
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    cur = URL(URL(cur), loc).toString()
                    hops++
                } else break
            }
            val c = conn ?: return false to "Bağlantı kurulamadı."
            if (c.responseCode !in 200..299) return false to "İndirme hatası: HTTP ${c.responseCode}"
            val totalLen = c.contentLengthLong
            val free = try { StatFs(dir.absolutePath).availableBytes } catch (_: Exception) { Long.MAX_VALUE }
            if (totalLen > 0 && free < totalLen + 150L * 1024L * 1024L) {
                return false to "Yetersiz depolama alanı (${totalLen / (1024L * 1024L)} MB gerekli)."
            }
            var done = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (downloadCancel.get()) { part.delete(); return false to "İndirme iptal edildi." }
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (totalLen > 0) {
                            val pct = ((done * 100L) / totalLen).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, "${done / (1024L * 1024L)} / ${totalLen / (1024L * 1024L)} MB")
                            }
                        } else if ((done % (5L * 1024L * 1024L)) < 65_536L) {
                            onProgress(-1, "${done / (1024L * 1024L)} MB indirildi")
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) return false to "Dosya kaydedilemedi."
            setActiveModel(ctx, safe)
            true to "İndirildi: $safe (${done / (1024L * 1024L)} MB)"
        } catch (_: Exception) {
            part.delete()
            false to "İndirme kesildi veya adres erişilemez. Özel .gguf URL girebilirsiniz."
        } finally {
            try { conn?.disconnect() } catch (_: Exception) { }
        }
    }

    private fun setLast(ctx: Context, name: String) {
        sp(ctx).edit().putString(KEY_LAST_BACKEND, name).apply()
    }

    private val histLock = Any()
    private val shortHistory = ArrayDeque<Pair<String, String>>()
    @Volatile private var warmedSysHash = 0
    @Volatile private var warming = false

    fun clearHistory() = synchronized(histLock) { shortHistory.clear() }

    private fun pushHistory(user: String, assistant: String) {
        synchronized(histLock) {
            shortHistory.addLast("user" to user.take(140))
            shortHistory.addLast("assistant" to assistant.take(140))
            while (shortHistory.size > 4) shortHistory.removeFirst()
        }
    }

    private fun recentHistory(): List<Pair<String, String>> =
        synchronized(histLock) { shortHistory.toList() }

    fun warmUpAsync(ctx: Context) {
        val app = ctx.applicationContext
        if (warming) return
        Thread {
            if (!JarvisEmbeddedEngine.isHealthy()) return@Thread
            val sys = CapabilityRegistry.buildSystemPrompt(app)
            val hash = sys.hashCode()
            if (warmedSysHash == hash) return@Thread
            warming = true
            try {
                val msgs = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", sys))
                    .put(JSONObject().put("role", "user").put("content", "."))
                val body = JSONObject()
                    .put("model", getActiveModel(app).ifBlank { "qwen2.5" })
                    .put("max_tokens", 1)
                    .put("temperature", 0.0)
                    .put("cache_prompt", true)
                    .put("stream", false)
                    .put("messages", msgs)
                val conn = (URL("${getLocalServerUrl(app)}/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 4000
                    readTimeout = 20000
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode in 200..299) {
                    try { conn.inputStream.use { it.readBytes() } } catch (_: Exception) {}
                    warmedSysHash = hash
                }
                conn.disconnect()
            } catch (_: Exception) {
            } finally { warming = false }
        }.start()
    }

    fun answerSmart(ctx: Context, userQuery: String, forceWeb: Boolean = false, apiKeyOverride: String = ""): Reply =
        answerTurn(ctx, userQuery, {}, null)

    fun answerTurn(
        ctx: Context,
        userQuery: String,
        onEvent: (String) -> Unit = {},
        onPartialSpeech: ((String) -> Unit)? = null
    ): Reply {
        requestCancel.set(false)
        JarvisActionExecutor.ensureWired()
        val cleaned = userQuery.trim()
        if (cleaned.isEmpty()) return Reply("", "Boş", false, false)

        if (!requestCancel.get() && (JarvisEmbeddedEngine.state == JarvisEmbeddedEngine.State.STARTING ||
                JarvisEmbeddedEngine.state == JarvisEmbeddedEngine.State.COPYING_MODEL)) {
            JarvisEmbeddedEngine.waitUntilReady(25_000L)
        }

        val ftsHits = try { BrainFts.searchTopK(ctx, cleaned, 3) } catch (_: Exception) { emptyList() }
        val usedRag = ftsHits.isNotEmpty()
        val sys = CapabilityRegistry.buildSystemPrompt(ctx)
        val snap = try { ContextSnapshot.build(ctx) } catch (_: Exception) { "" }

        val userBlock = buildString {
            if (snap.isNotBlank()) append(snap).append('\n')
            if (ftsHits.isNotEmpty()) {
                append("[Hafiza: ")
                append(ftsHits.joinToString(" | ") { "${it.title}: ${it.snippet.take(90)}" })
                append("]\n")
            }
            append(cleaned)
        }

        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
        recentHistory().forEach { (r, t) -> msgs.put(JSONObject().put("role", r).put("content", t)) }
        msgs.put(JSONObject().put("role", "user").put("content", userBlock))

        if (!requestCancel.get()) {
            val schema = CapabilityRegistry.buildJsonSchema(ctx)
            val obsResults = ArrayList<JarvisActionExecutor.ExecResult>()
            val earlyRan = AtomicBoolean(false)
            val earlyExecs = ArrayList<JarvisActionExecutor.ExecResult>()
            val streamRes = streamLlama(
                ctx = ctx,
                messages = msgs,
                schema = schema,
                maxTokens = 96,
                onActionsReady = { calls ->
                    if (calls.isNotEmpty() && calls.none { CapabilityRegistry.findTool(ctx, it.tool)?.isObservation == true }) {
                        if (earlyRan.compareAndSet(false, true)) {
                            calls.forEach { earlyExecs.add(JarvisActionExecutor.execute(ctx, it, onEvent)) }
                        }
                    }
                },
                onPartialReply = if (onPartialSpeech != null) { s -> onPartialSpeech(s) } else null
            )

            if (streamRes != null) {
                warmedSysHash = sys.hashCode()
                val obj = extractJsonObject(streamRes)
                val parsedCalls = parseActions(obj)
                val firstReply = obj?.optString("reply")?.trim().orEmpty()
                    .ifBlank { extractPartialJsonString(streamRes, "reply").first.trim() }

                val allExecs = if (earlyRan.get()) earlyExecs else parsedCalls.map {
                    val res = JarvisActionExecutor.execute(ctx, it, onEvent)
                    if (res.isObservation) obsResults.add(res)
                    res
                }

                val finalReply = if (obsResults.isNotEmpty() && !requestCancel.get()) {
                    val obsText = obsResults.joinToString("\n") { "${it.tool}: ${it.output}" }
                    val msgs2 = JSONArray(msgs.toString())
                        .put(JSONObject().put("role", "assistant").put("content", streamRes))
                        .put(JSONObject().put("role", "user").put("content", "ARAC SONUCLARI:\n$obsText\nTekrar arac cagirmadan SADECE reply alaninda 1-2 kisa dogal Turkce cumleyle cevapla."))
                    val replyOnly = JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject().put("reply", JSONObject().put("type", "string")))
                        .put("required", JSONArray().put("reply"))
                        .put("additionalProperties", false)
                    val r2 = streamLlama(ctx, msgs2, replyOnly, 96, null, onPartialSpeech)
                    val o2 = extractJsonObject(r2.orEmpty())
                    o2?.optString("reply")?.trim().orEmpty()
                        .ifBlank { obsResults.joinToString(" ") { it.output } }
                } else {
                    val failMsg = allExecs.firstOrNull { !it.ok }?.output
                    val apprMsg = allExecs.firstOrNull { it.output.contains("Onay") || it.output.contains("onay") }?.output
                    apprMsg ?: failMsg ?: firstReply.ifBlank { allExecs.joinToString(" ") { it.output } }
                        .ifBlank { streamRes.take(220) }
                }

                val out = finalReply.trim().ifBlank { "Tamam." }
                pushHistory(cleaned, out)
                setLast(ctx, "Telefon LLM (Qwen 1.5B)")
                return Reply(out, "Telefon LLM (Qwen 1.5B)", false, usedRag)
            }
        }

        if (requestCancel.get()) return Reply("Tamam, durdum.", "Barge-In", false, usedRag)
        try {
            JarvisBrainDB.answerFromBrain(ctx, cleaned)?.let {
                setLast(ctx, "Kişisel Beyin (SQLite)")
                return Reply(it, "Kişisel Beyin (SQLite)", false, true)
            }
        } catch (_: Exception) {}
        val local = JarvisLocalAI.answerLocal(ctx, cleaned)
        setLast(ctx, "JarvisLocalAI")
        return Reply(local ?: JarvisLocalAI.smartFallback(ctx, cleaned), "JarvisLocalAI", false, usedRag)
    }

    private fun streamLlama(
        ctx: Context,
        messages: JSONArray,
        schema: JSONObject?,
        maxTokens: Int,
        onActionsReady: ((List<JarvisActionExecutor.ActionCall>) -> Unit)?,
        onPartialReply: ((String) -> Unit)?,
        allowSchemaRetry: Boolean = true
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject()
                .put("model", getActiveModel(ctx).ifBlank { "qwen2.5" })
                .put("temperature", 0.15)
                .put("repeat_penalty", 1.1)
                .put("max_tokens", maxTokens)
                .put("cache_prompt", true)
                .put("stream", true)
                .put("messages", messages)
            if (schema != null) {
                body.put(
                    "response_format",
                    JSONObject().put("type", "json_schema").put(
                        "json_schema",
                        JSONObject().put("name", "jarvis_turn").put("schema", schema)
                    )
                )
            }
            conn = (URL("${getLocalServerUrl(ctx)}/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 45000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "text/event-stream")
            }
            activeConn = conn
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code == 400 && schema != null && allowSchemaRetry) {
                try { conn.errorStream?.close() } catch (_: Exception) {}
                conn.disconnect()
                return streamLlama(ctx, messages, null, maxTokens, onActionsReady, onPartialReply, false)
            }
            if (code !in 200..299) return null

            val sb = StringBuilder()
            var actionsFired = false
            var emittedLen = 0
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { br ->
                while (!requestCancel.get()) {
                    val line = br.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val chunk = try { JSONObject(data) } catch (_: Exception) { continue }
                    val ch0 = chunk.optJSONArray("choices")?.optJSONObject(0) ?: continue
                    val tok = ch0.optJSONObject("delta")?.optString("content").orEmpty()
                        .ifEmpty { ch0.optJSONObject("message")?.optString("content").orEmpty() }
                    if (tok.isEmpty()) continue
                    sb.append(tok)
                    val cur = sb.toString()
                    if (!actionsFired && onActionsReady != null) {
                        extractActionsArray(cur)?.let { arr ->
                            actionsFired = true
                            onActionsReady(parseActionArray(arr))
                        }
                    }
                    if (onPartialReply != null) {
                        val (rep, closed) = extractPartialJsonString(cur, "reply")
                        if (rep.length > emittedLen) {
                            val rem = rep.substring(emittedLen)
                            val cut = if (closed) rem.length else maxOf(rem.lastIndexOf('.'), rem.lastIndexOf('!'), rem.lastIndexOf('?')) + 1
                            if (cut > 0) {
                                val piece = rem.substring(0, cut).trim()
                                emittedLen += cut
                                if (piece.isNotEmpty()) onPartialReply(piece)
                            }
                        }
                    }
                }
            }
            sb.toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        } finally {
            if (activeConn === conn) activeConn = null
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        val s = raw.indexOf('{'); val e = raw.lastIndexOf('}')
        if (s < 0 || e <= s) return null
        return try { JSONObject(raw.substring(s, e + 1)) } catch (_: Exception) { null }
    }

    private fun parseActions(obj: JSONObject?): List<JarvisActionExecutor.ActionCall> =
        parseActionArray(obj?.optJSONArray("actions") ?: JSONArray())

    private fun parseActionArray(arr: JSONArray): List<JarvisActionExecutor.ActionCall> {
        val out = ArrayList<JarvisActionExecutor.ActionCall>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("tool").trim()
            if (t.isNotEmpty() && t != "none") {
                out.add(JarvisActionExecutor.ActionCall(t, o.optString("action").trim(), o.optString("value").trim()))
            }
        }
        return out
    }

    private fun extractActionsArray(json: String): JSONArray? {
        val key = json.indexOf("\"actions\"")
        if (key < 0) return null
        val start = json.indexOf('[', key + 9)
        if (start < 0) return null
        var depth = 0; var inStr = false; var esc = false
        for (i in start until json.length()) {
            val c = json[i]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return try { JSONArray(json.substring(start, i + 1)) } catch (_: Exception) { null }
                    }
                }
            }
        }
        return null
    }

    private fun extractPartialJsonString(json: String, field: String): Pair<String, Boolean> {
        val key = json.indexOf("\"$field\"")
        if (key < 0) return "" to false
        var i = json.indexOf(':', key + field.length + 2)
        if (i < 0) return "" to false
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return "" to false
        i++
        val out = StringBuilder(); var esc = false
        while (i < json.length) {
            val c = json[i]
            if (esc) {
                when (c) { 'n' -> out.append('\n'); 't' -> out.append('\t'); 'r' -> out.append(' '); else -> out.append(c) }
                esc = false
            } else if (c == '\\') esc = true
            else if (c == '"') return out.toString() to true
            else out.append(c)
            i++
        }
        return out.toString() to false
    }

    fun statusSummary(ctx: Context): String {
        val ram = getDeviceRamGb(ctx)
        val active = getActiveModel(ctx).ifBlank { "Seçilmedi" }
        val engine = JarvisEmbeddedEngine.shortStatus()
        val fts = try { BrainFts.engineMode(ctx) } catch (_: Exception) { "?" }
        val tools = try { CapabilityRegistry.activeTools(ctx).size } catch (_: Exception) { 0 }
        return "Mod: %100 Çevrimdışı | RAM: ${ram}GB | Model: $active | FTS: $fts | Aktif araç: $tools\nMotor: $engine\nSon yanıt: ${getLastBackend(ctx)}"
    }
}
