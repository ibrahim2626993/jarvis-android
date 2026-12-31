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
    private const val KEY_AUTO_WEB = "auto_web"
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

    fun isAutoWebEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_AUTO_WEB, true)
    fun setAutoWebEnabled(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean(KEY_AUTO_WEB, on).apply()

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
        return presets.lastOrNull { ram >= it.minRamGb } ?: presets.first()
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

    fun needsWebSearch(raw: String): Boolean {
        val n = JarvisLocalAI.trNorm(raw)
        val triggers = listOf(
            "internette ara", "webde ara", "web de ara", "google", "arastir", "ara ",
            "guncel", "son dakika", "bugun ne oldu", "haberler", "fiyati", "kac tl", "dolar kac",
            "euro kac", "altin kac", "mac sonucu", "puan durumu", "kimdir", "ne zaman cikti",
            "kac yasinda", "hangi yil", "en son", "2025", "2026"
        )
        return triggers.any { n.contains(it) }
    }

    private fun stripSearchPrefix(raw: String): String =
        raw.replace(Regex("^(?:lütfen\\s+)?(?:internette|web'de|webde|web\\s+de|google'da|googleda)\\s+(?:araştır|arastir|ara)[:\\s]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(?:araştır|arastir)[:\\s]+", RegexOption.IGNORE_CASE), "")
            .trim().ifEmpty { raw.trim() }

    fun answerSmart(ctx: Context, userQuery: String, forceWeb: Boolean = false, apiKeyOverride: String = ""): Reply {
        requestCancel.set(false)
        val cleaned = userQuery.trim()
        val searchQ = stripSearchPrefix(cleaned)

        val ragHits = try { JarvisBrainDB.searchDocs(ctx, cleaned, 2).filter { it.score >= 0.16 } } catch (_: Exception) { emptyList() }
        val webPack = if (forceWeb || (isAutoWebEnabled(ctx) && needsWebSearch(cleaned))) {
            if (requestCancel.get()) return Reply("İptal edildi.", "Barge-In", false, ragHits.isNotEmpty())
            try { JarvisWebSearch.researchBrief(ctx, searchQ) } catch (_: Exception) { null }
        } else null

        val sys = buildString {
            append(JarvisLocalAI.personaPrompt(ctx))
            append(" Kısa, doğal ve anlaşılır Türkçe yanıt ver.")
            if (ragHits.isNotEmpty()) {
                append("\n\nKullanıcının kişisel notları:\n")
                ragHits.forEach { append("- [${it.docTitle}] ${it.snippet}\n") }
            }
            if (webPack != null && webPack.contextText.isNotBlank()) {
                append("\n\nGüncel web arama sonuçları:\n")
                append(webPack.contextText.take(2200))
                append("\nYalnızca bu bilgilerle çelişmeden özetleyerek cevapla.")
            }
        }

        val usedWeb = webPack != null && webPack.results.isNotEmpty()
        val usedRag = ragHits.isNotEmpty()

        // 0) APK içi gömülü motor yükleniyorsa bekle
        if (!requestCancel.get() && (JarvisEmbeddedEngine.state == JarvisEmbeddedEngine.State.STARTING ||
                JarvisEmbeddedEngine.state == JarvisEmbeddedEngine.State.COPYING_MODEL)) {
            JarvisEmbeddedEngine.waitUntilReady(25_000L)
        }

        // 1) Telefon içi llama-server (OpenAI uyumlu)
        if (!requestCancel.get()) {
            askLocalOpenAI(ctx, cleaned, sys)?.let {
                setLast(ctx, "Telefon LLM (llama-server)")
                return Reply(it, "Telefon LLM (llama-server)", usedWeb, usedRag)
            }
        }
        // 2) Pardus Ollama / LAN LLM
        if (!requestCancel.get() && JarvisBridge.isOllamaConfigured(ctx)) {
            askOllamaChat(ctx, cleaned, sys)?.let {
                setLast(ctx, "Pardus Ollama")
                return Reply(it, "Pardus Ollama", usedWeb, usedRag)
            }
        }
        // 3) İsteğe bağlı yerleşik JNI (ileri NDK entegrasyonu)
        if (!requestCancel.get()) {
            askNativeIfAvailable(ctx, cleaned, sys)?.let {
                setLast(ctx, "Native GGUF")
                return Reply(it, "Native GGUF", usedWeb, usedRag)
            }
        }
        // 4) İsteğe bağlı Gemini (sadece API anahtarı varsa)
        val key = apiKeyOverride.trim().ifBlank { JarvisStore.getString(ctx, "gemini_key").trim() }
        if (!requestCancel.get() && key.isNotBlank()) {
            askGeminiOptional(ctx, cleaned, sys, key)?.let {
                setLast(ctx, "Gemini (Opsiyonel)")
                return Reply(it, "Gemini (Opsiyonel)", usedWeb, usedRag)
            }
        }
        // 5) %100 çevrimdışı / LLM'siz yedek
        if (usedWeb && webPack != null) {
            setLast(ctx, "Web Arama (LLM'siz)")
            return Reply(webPack.plainSummary, "Web Arama (LLM'siz)", true, usedRag)
        }
        JarvisBrainDB.answerFromBrain(ctx, cleaned)?.let {
            setLast(ctx, "Kişisel Beyin (SQLite)")
            return Reply(it, "Kişisel Beyin (SQLite)", false, true)
        }
        val local = JarvisLocalAI.answerLocal(ctx, cleaned)
        setLast(ctx, "JarvisLocalAI")
        return Reply(local ?: JarvisLocalAI.smartFallback(ctx, cleaned), "JarvisLocalAI", false, false)
    }

    private fun setLast(ctx: Context, label: String) = sp(ctx).edit().putString(KEY_LAST_BACKEND, label).apply()

    private fun postJson(urlStr: String, body: JSONObject, connectMs: Int, readMs: Int): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectMs
            readTimeout = readMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
        }
        activeConn = conn
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) null
            else BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            if (activeConn === conn) activeConn = null
            conn.disconnect()
        }
    }

    private fun buildMessages(ctx: Context, userQuery: String, systemPrompt: String): JSONArray {
        val arr = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        for (m in JarvisStore.getChat(ctx).takeLast(4)) {
            val role = if (m.role == "user") "user" else "assistant"
            arr.put(JSONObject().put("role", role).put("content", m.text.take(350)))
        }
        arr.put(JSONObject().put("role", "user").put("content", userQuery))
        return arr
    }

    private fun askLocalOpenAI(ctx: Context, userQuery: String, systemPrompt: String): String? {
        val base = getLocalServerUrl(ctx)
        if (base.isBlank()) return null
        val body = JSONObject()
            .put("model", getActiveModel(ctx).ifBlank { "local" })
            .put("messages", buildMessages(ctx, userQuery, systemPrompt))
            .put("temperature", 0.7)
            .put("max_tokens", 384)
            .put("stream", false)
        val raw = postJson("$base/v1/chat/completions", body, 3000, 180_000) ?: return null
        return try {
            JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content")?.trim()?.ifEmpty { null }
        } catch (_: Exception) { null }
    }

    private fun askOllamaChat(ctx: Context, userQuery: String, systemPrompt: String): String? {
        val base = JarvisBridge.getOllamaUrl(ctx)
        val model = JarvisBridge.getOllamaModel(ctx)
        if (base.isBlank() || model.isBlank()) return null
        val body = JSONObject()
            .put("model", model)
            .put("messages", buildMessages(ctx, userQuery, systemPrompt))
            .put("stream", false)
        val raw = postJson("$base/api/chat", body, 2500, 40_000)
        if (raw != null) {
            try {
                JSONObject(raw).optJSONObject("message")?.optString("content")?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { return it }
            } catch (_: Exception) { }
        }
        return JarvisBridge.askOllama(ctx, userQuery, systemPrompt)
    }

    private fun askNativeIfAvailable(ctx: Context, userQuery: String, systemPrompt: String): String? {
        val active = getActiveModel(ctx)
        if (active.isBlank()) return null
        val file = File(modelsDir(ctx), active)
        if (!file.isFile) return null
        return try {
            val cls = Class.forName("com.jarvis.assistant.JarvisLlamaNative")
            val m = cls.getMethod("generate", String::class.java, String::class.java, String::class.java)
            (m.invoke(null, file.absolutePath, systemPrompt, userQuery) as? String)?.trim()?.ifEmpty { null }
        } catch (_: Exception) { null }
    }

    private fun askGeminiOptional(ctx: Context, userQuery: String, systemPrompt: String, apiKey: String): String? {
        val model = JarvisStore.getString(ctx, "gemini_model", "gemini-2.5-flash").ifBlank { "gemini-2.5-flash" }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val contents = JSONArray()
        var lastRole = ""
        for (msg in JarvisStore.getChat(ctx).takeLast(8)) {
            val role = if (msg.role == "user") "user" else "model"
            if (contents.length() == 0 && role != "user") continue
            if (role == lastRole) continue
            contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", msg.text))))
            lastRole = role
        }
        if (lastRole == "user" && contents.length() > 0) contents.remove(contents.length() - 1)
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userQuery))))
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 2048).put("temperature", 0.7))
        val raw = postJson(url, body, 6000, 25_000) ?: return null
        return try {
            val parts = JSONObject(raw).optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: return null
            buildString { for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text")) }
                .trim().ifEmpty { null }
        } catch (_: Exception) { null }
    }

    fun statusSummary(ctx: Context): String {
        val models = listDownloaded(ctx)
        val rec = recommendedPreset(ctx)
        val active = getActiveModel(ctx).ifBlank { "Seçilmedi" }
        val ollama = if (JarvisBridge.isOllamaConfigured(ctx)) JarvisBridge.getOllamaUrl(ctx) else "Ayarlı değil"
        return "RAM: ~${getDeviceRamGb(ctx)} GB (Önerilen: ${rec.label})\n" +
            "İndirilen GGUF: ${models.size} | Aktif: $active\n" +
            "Telefon Sunucu: ${getLocalServerUrl(ctx)}\n" +
            "Pardus Ollama: $ollama\n" +
            "Son Beyin: ${getLastBackend(ctx)}\nGömülü Motor: ${JarvisEmbeddedEngine.shortStatus()}"
    }
}
