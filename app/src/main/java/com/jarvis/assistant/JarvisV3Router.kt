package com.jarvis.assistant

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

object JarvisReplyStore {
    data class Entry(
        val key: String,
        val pkg: String,
        val sender: String,
        val preview: String,
        val remoteInput: RemoteInput,
        val intent: PendingIntent
    )

    private val items = mutableListOf<Entry>()

    fun capture(sbn: StatusBarNotification, myPkg: String) {
        if (sbn.packageName == myPkg) return
        val n = sbn.notification ?: return
        val actions = n.actions ?: return
        val act = actions.firstOrNull { a ->
            a.actionIntent != null && a.remoteInputs?.any { it.allowFreeFormInput } == true
        } ?: return
        val ri = act.remoteInputs?.firstOrNull { it.allowFreeFormInput } ?: return
        val pi = act.actionIntent ?: return
        val ex = n.extras ?: Bundle()
        val sender = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)
            ?: sbn.packageName).toString().trim()
        val text = (ex.getCharSequence(Notification.EXTRA_TEXT) ?: "").toString().trim()
        if (sender.isBlank()) return
        synchronized(items) {
            items.removeAll { it.key == sbn.key || (it.pkg == sbn.packageName && it.sender.equals(sender, true)) }
            items.add(0, Entry(sbn.key, sbn.packageName, sender, text, ri, pi))
            while (items.size > 20) items.removeAt(items.lastIndex)
        }
    }

    fun hasSender(name: String): Boolean {
        val q = JarvisLocalAI.trNorm(name)
        if (q.length < 2) return false
        return synchronized(items) { items.any { JarvisLocalAI.trNorm(it.sender).contains(q) } }
    }

    fun listSummary(): String = synchronized(items) {
        if (items.isEmpty()) "Yanıtlanabilir aktif bildirim yok. Bildirim Okuyucu izninin açık olduğundan emin olun."
        else "Yanıtlanabilir son bildirimler: " + items.take(5).joinToString("; ") {
            if (it.preview.isNotBlank()) "${it.sender}: ${it.preview.take(40)}" else it.sender
        }
    }

    fun sendReply(ctx: Context, target: String, message: String): String {
        val entry = synchronized(items) {
            if (target.isBlank()) items.firstOrNull()
            else {
                val q = JarvisLocalAI.trNorm(target)
                items.firstOrNull { JarvisLocalAI.trNorm(it.sender).contains(q) }
            }
        } ?: return if (target.isBlank()) "Yanıtlanabilir yeni bir bildirim bulunamadı."
        else "\"$target\" adına yanıtlanabilir bildirim bulunamadı."

        return try {
            val fill = Intent()
            val b = Bundle().apply { putCharSequence(entry.remoteInput.resultKey, message) }
            RemoteInput.addResultsToIntent(arrayOf(entry.remoteInput), fill, b)
            entry.intent.send(ctx, 0, fill)
            "${entry.sender} kişisine yanıt gönderildi: \"$message\"."
        } catch (_: Exception) {
            "Yanıt gönderilemedi; bildirim artık aktif olmayabilir."
        }
    }
}

object JarvisV3Router {
    private val ui = Handler(Looper.getMainLooper())

    private fun postReply(cb: EngineCallback, text: String, speak: Boolean = true) {
        ui.post { cb.onReply(text, null, speak) }
    }

    private fun postEvent(cb: EngineCallback, ev: String) {
        ui.post { cb.onActionEvent(ev) }
    }

    fun buildBriefingV3(ctx: Context, done: (String) -> Unit) {
        val base = try { JarvisEngine.buildBriefing(ctx) } catch (_: Exception) { "Sistemler çevrimiçi." }
        Thread {
            val weather = JarvisWeather.fetchSummary(ctx, shortMode = true)
            val memCount = JarvisLocalAI.getMemories(ctx).size
            val extra = if (memCount > 0) " Yerel hafızamda $memCount özel bilgi kayıtlı." else ""
            ui.post { done("$base $weather$extra") }
        }.start()
    }

    fun handleCommand(ctx: Context, raw: String, cb: EngineCallback) {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return
        val n = JarvisLocalAI.trNorm(cleaned)

        // 1) Kişilik modu
        if (n.contains("klasik mod") || n.contains("usak mod")) {
            JarvisLocalAI.setPersona(ctx, JarvisLocalAI.Persona.CLASSIC)
            postReply(cb, "Klasik Uşak kişilik moduna geçildi."); return
        }
        if (n.contains("kisa komuta") || n.contains("kisa mod")) {
            JarvisLocalAI.setPersona(ctx, JarvisLocalAI.Persona.BRIEF)
            postReply(cb, "Kısa komuta modu aktif."); return
        }
        if (n.contains("ders modu") || n.contains("calisma modu")) {
            JarvisLocalAI.setPersona(ctx, JarvisLocalAI.Persona.STUDY)
            postReply(cb, "Ders modu açıldı. Adım adım yardımcı olacağım."); return
        }
        if (n.contains("esprili mod") || n.contains("eglenceli mod")) {
            JarvisLocalAI.setPersona(ctx, JarvisLocalAI.Persona.WITTY)
            postReply(cb, "Esprili mod devrede. Hazırım."); return
        }

        // 2) Canlı Pomodoro / odak sayacı
        if (n.contains("pomodoro") || n.contains("odak sayac") || n.contains("odaklan")) {
            if (n.contains("durdur") || n.contains("kapat") || n.contains("iptal")) {
                postEvent(cb, "POMODORO_STOP")
                postReply(cb, "Odak sayacı durduruldu."); return
            }
            val mins = (Regex("(\\d+)\\s*(?:dk|dakika)").find(n)?.groupValues?.get(1)?.toIntOrNull() ?: 25).coerceIn(1, 180)
            postEvent(cb, "POMODORO:$mins")
            postReply(cb, "$mins dakikalık canlı Pomodoro sayacı başlatıldı."); return
        }

        // 3) Hava durumu (Open-Meteo)
        Regex("hava\\s+(?:şehri|sehri)\\s+(.+)", RegexOption.IGNORE_CASE).find(cleaned)?.let { m ->
            val city = m.groupValues[1].trim()
            if (city.isNotEmpty()) {
                JarvisWeather.setCity(ctx, city)
                postReply(cb, "Varsayılan hava durumu şehri $city olarak kaydedildi."); return
            }
        }
        if (n.contains("hava durumu") || n.contains("hava nasil") || n.contains("semsiye") || n.contains("yagmur yagacak")) {
            val stop = setOf("bugun", "yarin", "su", "an", "suan", "acaba", "bana", "disarida", "disarda", "icin")
            val cityCandidate = Regex("^([a-z\\s]{2,24})\\s+(?:icin\\s+)?hava").find(n)?.groupValues?.get(1)
                ?.trim()?.split(" ")?.filter { it !in stop }?.joinToString(" ").orEmpty()
            Thread { postReply(cb, JarvisWeather.fetchSummary(ctx, cityCandidate.ifBlank { null })) }.start()
            return
        }

        // 4) Bildirimlere doğrudan yanıt
        if (n.contains("yanitlanabilir bildirim") || n.contains("kim yazdi")) {
            postReply(cb, JarvisReplyStore.listSummary()); return
        }
        Regex("son\\s+(?:bildirime|mesaja)\\s+(.+)", RegexOption.IGNORE_CASE).find(cleaned)?.let { m ->
            val msg = m.groupValues[1]
                .replace(Regex("\\s+(yaz|gönder|gonder|yanıtla|yanitla|cevapla)$", RegexOption.IGNORE_CASE), "").trim()
            postReply(cb, JarvisReplyStore.sendReply(ctx, "", msg)); return
        }
        Regex("^(.+?)(?:'?(?:y?[ea]))\\s+[\"“']?(.+?)[\"”']?\\s+(yanıtla|yanitla|cevapla|yaz|gönder|gonder)$", RegexOption.IGNORE_CASE)
            .find(cleaned)?.let { m ->
                val who = m.groupValues[1].trim()
                val body = m.groupValues[2].trim()
                val verb = JarvisLocalAI.trNorm(m.groupValues[3])
                if (verb == "yanitla" || verb == "cevapla" || JarvisReplyStore.hasSender(who)) {
                    postReply(cb, JarvisReplyStore.sendReply(ctx, who, body)); return
                }
            }

        // 5) Pardus / PC Wi-Fi köprüsü
        if (Regex("\\b(pc|bilgisayar|pardus)\\b").containsMatchIn(n)) {
            when {
                n.contains("pano") -> {
                    val clip = readClipboard(ctx)
                    if (clip.isBlank()) postReply(cb, "Telefon panosu boş.")
                    else Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "clipboard", clip)) }.start()
                }
                Regex("ses.*(ac|artir|yukselt)").containsMatchIn(n) -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "vol_up")) }.start()
                Regex("ses.*(kis|azalt|dusur)").containsMatchIn(n) -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "vol_down")) }.start()
                n.contains("sessiz") -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "mute")) }.start()
                n.contains("sonraki") || n.contains("sarki gec") -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "next")) }.start()
                n.contains("onceki") -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "prev")) }.start()
                n.contains("oynat") || n.contains("duraklat") || n.contains("durdur") -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "play_pause")) }.start()
                n.contains("kilit") -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "lock")) }.start()
                n.contains("durum") || n.contains("acik mi") || n.contains("bagli mi") -> Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "status")) }.start()
                else -> {
                    val payload = Regex("(?:gönder|gonder|yolla|aç|ac|bildir)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
                        .find(cleaned)?.groupValues?.get(1)?.trim()
                    if (!payload.isNullOrBlank()) {
                        val act = if (payload.startsWith("http://") || payload.startsWith("https://")) "open_url" else "notify"
                        Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, act, payload)) }.start()
                    } else {
                        Thread { postReply(cb, JarvisBridge.sendPcCommand(ctx, "status")) }.start()
                    }
                }
            }
            return
        }

        // 6) Pano (Clipboard)
        if (n.contains("panoyu oku") || n.contains("panoda ne var")) {
            val clip = readClipboard(ctx)
            postReply(cb, if (clip.isBlank()) "Pano şu an boş." else "Panodaki metin: ${clip.take(500)}")
            return
        }
        if (n.contains("panoyu ozetle") || n.contains("panoyu cevir")) {
            val clip = readClipboard(ctx)
            if (clip.isBlank()) { postReply(cb, "Pano boş, işlenecek metin yok."); return }
            val isSum = n.contains("ozetle")
            val prompt = if (isSum) "Şu metni Türkçe olarak kısa ve maddeli özetle:\n$clip"
            else "Şu metni Türkçe ise İngilizceye, başka dildeyse Türkçeye çevir:\n$clip"
            handleAiText(ctx, prompt, summarizeLocally(clip, isSum), cb)
            return
        }

        // 7) Android hızlı ayar panelleri
        if (n.contains("wifi panel") || n.contains("wifi ayar")) {
            openPanel(ctx, Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS)
            postReply(cb, "Wi-Fi paneli açılıyor."); return
        }
        if (n.contains("internet panel") || n.contains("mobil veri ayar")) {
            openPanel(ctx, Settings.Panel.ACTION_INTERNET_CONNECTIVITY, Settings.ACTION_WIRELESS_SETTINGS)
            postReply(cb, "İnternet paneli açılıyor."); return
        }
        if (n.contains("bluetooth panel") || n.contains("bluetooth ayar")) {
            openPanel(ctx, Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_SETTINGS)
            postReply(cb, "Bluetooth ayarları açılıyor."); return
        }
        if (n.contains("ses panel")) {
            openPanel(ctx, Settings.Panel.ACTION_VOLUME, Settings.ACTION_SOUND_SETTINGS)
            postReply(cb, "Ses paneli açılıyor."); return
        }

        // 8) Yerel mini araçlar ve öğretme
        if (n.startsWith("ogren") || n.startsWith("sunu ogren") || n.startsWith("unut") || n.startsWith("bunu unut") ||
            JarvisLocalAI.fuzzyHas(cleaned, "yazi tura", "para at", "zar at", "sifre uret", "parola olustur", "saka yap", "espri yap", "motivasyon")
        ) {
            postReply(cb, JarvisLocalAI.answerLocal(ctx, cleaned) ?: JarvisLocalAI.smartFallback(ctx, cleaned))
            return
        }
        JarvisLocalAI.trySolveMath(cleaned)?.let { postReply(cb, it); return }
        JarvisLocalAI.tryConvertUnit(cleaned)?.let { postReply(cb, it); return }

        // 9) Mevcut V2 cihaz komutları
        val wrapped = object : EngineCallback {
            override fun onReply(reply: String, userText: String?, speak: Boolean) {
                val rn = JarvisLocalAI.trNorm(reply)
                val isMissingKey = rn.contains("api anahtar") || rn.contains("ai studio") || (rn.contains("anahtar") && rn.contains("ayar"))
                if (isMissingKey) handleAiFallback(ctx, cleaned, "", cb)
                else cb.onReply(reply, userText, speak)
            }
            override fun onActionEvent(event: String) = cb.onActionEvent(event)
        }
        JarvisEngine.handleCommand(ctx, cleaned, wrapped)
    }

    fun handleAiText(ctx: Context, prompt: String, fallbackLocal: String, cb: EngineCallback) {
        val key = JarvisStore.getString(ctx, "gemini_key").trim()
        Thread {
            val sys = JarvisLocalAI.personaPrompt(ctx)
            JarvisBridge.askOllama(ctx, prompt, sys)?.let { postReply(cb, it); return@Thread }
            if (key.isNotBlank()) {
                askGeminiLong(ctx, prompt, key)?.let { postReply(cb, it); return@Thread }
            }
            postReply(cb, fallbackLocal)
        }.start()
    }

    fun handleAiFallback(ctx: Context, userQuery: String, apiKey: String, cb: EngineCallback) {
        val key = apiKey.trim().ifBlank { JarvisStore.getString(ctx, "gemini_key").trim() }
        val localDirect = JarvisLocalAI.answerLocal(ctx, userQuery)
        Thread {
            val sys = JarvisLocalAI.personaPrompt(ctx)
            if (JarvisBridge.isOllamaConfigured(ctx)) {
                JarvisBridge.askOllama(ctx, userQuery, sys)?.let { postReply(cb, it); return@Thread }
            }
            if (key.isNotBlank()) {
                askGeminiLong(ctx, userQuery, key)?.let { postReply(cb, it); return@Thread }
            }
            postReply(cb, localDirect ?: JarvisLocalAI.smartFallback(ctx, userQuery))
        }.start()
    }

    private fun askGeminiLong(ctx: Context, userQuery: String, apiKey: String): String? {
        val model = JarvisStore.getString(ctx, "gemini_model", "gemini-2.5-flash").ifBlank { "gemini-2.5-flash" }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val contents = JSONArray()
        var lastRole = ""
        for (msg in JarvisStore.getChat(ctx).takeLast(10)) {
            val role = if (msg.role == "user") "user" else "model"
            if (contents.length() == 0 && role != "user") continue
            if (role == lastRole) continue
            contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", msg.text))))
            lastRole = role
        }
        if (lastRole == "user" && contents.length() > 0) contents.remove(contents.length() - 1)
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userQuery))))

        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", JarvisLocalAI.personaPrompt(ctx)))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 2048).put("temperature", 0.7))

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 9000
            readTimeout = 25000
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            doOutput = true
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) null
            else {
                val raw = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val cands = JSONObject(raw).optJSONArray("candidates") ?: return null
                if (cands.length() == 0) return null
                val parts = cands.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return null
                buildString {
                    for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text"))
                }.trim().ifEmpty { null }
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun readClipboard(ctx: Context): String = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim().orEmpty()
    } catch (_: Exception) { "" }

    private fun summarizeLocally(text: String, isSummary: Boolean): String {
        if (!isSummary) return "Çevrimdışı modda çeviri için isteğe bağlı Ollama veya Gemini bağlantısı gerekiyor."
        val sents = text.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        return if (sents.size <= 2) "Kısa metin: ${text.take(300)}"
        else "Yerel özet (${text.split(Regex("\\s+")).size} kelime): ${sents.take(2).joinToString(" ")}"
    }

    private fun openPanel(ctx: Context, primaryAction: String, fallbackAction: String) {
        try {
            ctx.startActivity(Intent(primaryAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            try { ctx.startActivity(Intent(fallbackAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
        }
    }
}
