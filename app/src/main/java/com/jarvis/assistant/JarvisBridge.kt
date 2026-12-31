package com.jarvis.assistant

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

object JarvisBridge {
    private const val PREFS = "jarvis_v3_bridge"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getPcUrl(ctx: Context): String = sp(ctx).getString("pc_url", "")?.trim().orEmpty()
    fun setPcUrl(ctx: Context, v: String) = sp(ctx).edit().putString("pc_url", v.trim().trimEnd('/')).apply()
    fun getPcToken(ctx: Context): String = sp(ctx).getString("pc_token", "")?.trim().orEmpty()
    fun setPcToken(ctx: Context, v: String) = sp(ctx).edit().putString("pc_token", v.trim()).apply()

    fun getOllamaUrl(ctx: Context): String = sp(ctx).getString("ollama_url", "")?.trim().orEmpty()
    fun setOllamaUrl(ctx: Context, v: String) = sp(ctx).edit().putString("ollama_url", v.trim().trimEnd('/')).apply()
    fun getOllamaModel(ctx: Context): String = sp(ctx).getString("ollama_model", "qwen2.5:3b")?.trim().orEmpty()
    fun setOllamaModel(ctx: Context, v: String) = sp(ctx).edit().putString("ollama_model", v.trim()).apply()

    fun isOllamaConfigured(ctx: Context): Boolean =
        getOllamaUrl(ctx).isNotBlank() && getOllamaModel(ctx).isNotBlank()

    private fun postJson(urlStr: String, body: JSONObject, token: String, readMs: Int): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4000
            readTimeout = readMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            if (token.isNotBlank()) setRequestProperty("X-Jarvis-Token", token)
            doOutput = true
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
            code to text
        } finally {
            conn.disconnect()
        }
    }

    fun sendPcCommand(ctx: Context, action: String, text: String = ""): String {
        val base = getPcUrl(ctx)
        if (base.isBlank()) return "Pardus köprüsü ayarlı değil. Ayarlardan PC adresini (ör. http://192.168.1.50:8765) girin."
        return try {
            val body = JSONObject().put("action", action).put("text", text)
            val (code, raw) = postJson("$base/cmd", body, getPcToken(ctx), 6000)
            when {
                code in 200..299 -> try { JSONObject(raw).optString("reply", "Bilgisayar komutu çalıştırıldı.") } catch (_: Exception) { "Komut gönderildi." }
                code == 401 || code == 403 -> "Pardus köprü anahtarı (token) hatalı."
                else -> "Bilgisayar yanıtı: HTTP $code."
            }
        } catch (_: Exception) {
            "Pardus bilgisayara ulaşılamadı. Aynı Wi-Fi'da olduğunuzdan ve pardus_bridge.py çalıştığından emin olun."
        }
    }

    fun askOllama(ctx: Context, prompt: String, systemPrompt: String): String? {
        if (!isOllamaConfigured(ctx)) return null
        val base = getOllamaUrl(ctx)
        val model = getOllamaModel(ctx)
        return try {
            val body = JSONObject()
                .put("model", model)
                .put("system", systemPrompt)
                .put("prompt", prompt)
                .put("stream", false)
            val (code, raw) = postJson("$base/api/generate", body, "", 30000)
            if (code !in 200..299 || raw.isBlank()) null
            else JSONObject(raw).optString("response").trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }
}
