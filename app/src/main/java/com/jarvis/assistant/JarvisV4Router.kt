package com.jarvis.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper

object JarvisV4Router {
    private val ui = Handler(Looper.getMainLooper())

    private fun postReply(cb: EngineCallback, text: String, speak: Boolean = true) {
        ui.post { cb.onReply(text, null, speak) }
    }

    private fun postEvent(cb: EngineCallback, event: String) {
        ui.post { cb.onActionEvent(event) }
    }

    private fun askApproval(
        ctx: Context,
        title: String,
        detail: String,
        cb: EngineCallback,
        onRun: () -> String
    ) {
        val waiting = JarvisApproval.request(
            ctx = ctx,
            title = title,
            detail = detail,
            risk = JarvisApproval.Risk.HIGH,
            onApprove = {
                Thread {
                    val out = try { onRun() } catch (_: Exception) { "İşlem sırasında hata oluştu." }
                    postReply(cb, out)
                }.start()
            }
        )
        if (waiting) {
            JarvisApproval.getPending()?.let { p -> postReply(cb, JarvisApproval.promptText(p)) }
        }
    }

    fun handleCommand(ctx: Context, raw: String, cb: EngineCallback) {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return
        val n = JarvisLocalAI.trNorm(cleaned)

        // 1) Bekleyen sesli onay (onayliyorum / iptal)
        JarvisApproval.tryHandleVoice(cleaned)?.let { res ->
            postReply(cb, res)
            return
        }

        // 2) Soz kesme (Barge-In)
        if (Regex("^(dur|sus|yeter|kisa kes|sessiz ol|konusmayi kes|sus jarvis|dur jarvis)$").matches(n)) {
            JarvisLocalLLM.cancelActiveRequest()
            postEvent(cb, "BARGE_IN")
            postReply(cb, "Tamam, durdum.", speak = false)
            return
        }

        // 3) Acil durum ve kayip cihaz
        if (n.contains("alarmi durdur") || n.contains("alarmi sustur") || n.contains("sireni kapat") || n.contains("calmayi durdur")) {
            postReply(cb, JarvisEmergency.stopLocalSiren(ctx))
            return
        }
        if (n.contains("acil durum") || n.contains("acil kilitle")) {
            Thread { postReply(cb, JarvisEmergency.lockAllDevices(ctx)) }.start()
            return
        }
        if (n.contains("caldir") || n.contains("kayip cihaz")) {
            val target = cleaned.replace(Regex("(kayıp|kayip|cihazı|cihazi|çaldır|caldir|bul)", RegexOption.IGNORE_CASE), "").trim()
            Thread { postReply(cb, JarvisEmergency.ringDevice(ctx, target)) }.start()
            return
        }
        if (n.contains("tum cihazlari kilitle") || n.contains("hepsini kilitle")) {
            askApproval(ctx, "Tüm Cihazları Kilitle", "Bu cihaz ve eşleşmiş tüm cihazlar kilitlenecek.", cb) {
                JarvisEmergency.lockAllDevices(ctx)
            }
            return
        }
        if (n.contains("tum cihazlari sessiz")) {
            Thread { postReply(cb, JarvisMesh.broadcastAll(ctx, "mute")) }.start()
            return
        }

        // 4) Coklu cihaz (Master-Lock Mesh) ve elle dosya/pano aktarimi
        if (n.contains("cihazlari tara") || n.contains("cihazlari bul") || n.contains("cihaz ara") || n.contains("ag tarama")) {
            Thread {
                val found = JarvisMesh.discoverPaired(ctx)
                val msg = if (found.isEmpty()) "Ağda yanıt veren eşleşmiş cihaz bulunamadı."
                else "Bulunan cihazlar (${found.size}): " + found.joinToString(", ") { "${it.name} (${it.host}, ${it.rttMs}ms)" }
                postReply(cb, msg)
            }.start()
            return
        }
        if (n.contains("en yakin cihaz")) {
            val near = JarvisMesh.getNearestDevice(ctx)
            postReply(cb, if (near != null) "En yakın kayıtlı cihaz: ${near.name} (${near.host})." else "Kayıtlı cihaz yok.")
            return
        }
        if (n.contains("mesh durum") || n.contains("cihaz durum") || n == "cihazlar" || n == "bagli cihazlar") {
            postReply(cb, JarvisMesh.statusSummary(ctx))
            return
        }
        if (n.contains("dosya gonder") || n.contains("dosya aktar") || n.contains("dosya yolla")) {
            val hint = when {
                n.contains("pc") || n.contains("pardus") || n.contains("bilgisayar") -> "pardus"
                n.contains("tablet") -> "tablet"
                n.contains("telefon") -> "telefon"
                else -> ""
            }
            postEvent(cb, "OPEN_FILE_SEND:$hint")
            postReply(cb, "Göndermek istediğiniz dosyayı seçin.")
            return
        }
        if ((n.contains("panoyu") || n.contains("bunu")) && (n.contains("gonder") || n.contains("yolla") || n.contains("aktar") || n.contains("kopyala"))) {
            val clip = JarvisV3Router.readClipboard(ctx)
            if (clip.isBlank()) { postReply(cb, "Telefon panosu boş."); return }
            val target = extractMeshTarget(n)
            if (target != null) {
                Thread { postReply(cb, JarvisMesh.sendManualText(ctx, target, clip, asClipboard = true)) }.start()
                return
            }
        }

        // V4 eslesmis Pardus / PC komutlari (yoksa V3 JarvisBridge'e duser)
        if (Regex("\\b(pc|pardus|bilgisayar)\\b").containsMatchIn(n)) {
            val pcDev = JarvisMesh.resolveTarget(ctx, "pardus")
            if (pcDev != null && pcDev.type == "pardus") {
                if (handlePardusV4(ctx, pcDev, cleaned, n, cb)) return
            }
        }

        // 5) Otomasyon kurallari
        JarvisAuto.tryHandleCommand(ctx, cleaned)?.let { res ->
            postReply(cb, res)
            return
        }

        // 6) Shizuku (istege bagli)
        if (n.contains("shizuku durum")) {
            postReply(cb, JarvisShizuku.status(ctx))
            return
        }
        Regex("^(?:shizuku|sistem\\s+komutu)[:\\s]+(.+)$", RegexOption.IGNORE_CASE).find(cleaned)?.let { m ->
            val shCmd = m.groupValues[1].trim()
            askApproval(ctx, "Shizuku Sistem Komutu", shCmd.take(100), cb) {
                JarvisShizuku.runShell(ctx, shCmd)
            }
            return
        }

        // 7) Ekran Ajani (AccessibilityService)
        if (handleScreenAgent(ctx, cleaned, n, cb)) return

        // 8) Web arastirmasi (Gemini'siz)
        if (n.startsWith("internette ara") || n.startsWith("webde ara") || n.startsWith("web de ara") ||
            n.startsWith("googleda ara") || n.startsWith("google da ara") || n.startsWith("arastir")
        ) {
            Thread {
                val rep = JarvisLocalLLM.answerSmart(ctx, cleaned, forceWeb = true)
                postReply(cb, "[${rep.backend}]\n${rep.text}")
            }.start()
            return
        }

        // 9) Kisisel Beyin (SQLite RAG + .jarvispack + soru uretici)
        if (n.contains("beyin durum") || n.contains("llm durum") || n.contains("model durum")) {
            val (dc, fc) = JarvisBrainDB.stats(ctx)
            postReply(cb, "Kişisel Beyin: $dc belge, $fc kayıtlı bilgi.\n${JarvisLocalLLM.statusSummary(ctx)}")
            return
        }
        Regex("^(?:not\\s+kaydet|belge\\s+ekle)[:\\s]+(.+)$", RegexOption.IGNORE_CASE).find(cleaned)?.let { m ->
            val body = m.groupValues[1].trim()
            val parts = if (body.contains("=")) body.split("=", limit = 2) else emptyList()
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                JarvisBrainDB.saveDoc(ctx, parts[0].trim(), parts[1].trim(), "voice")
                postReply(cb, "\"${parts[0].trim()}\" kişisel beyne kaydedildi.")
            } else {
                JarvisBrainDB.saveDoc(ctx, "Not ${System.currentTimeMillis() % 10000}", body, "voice")
                postReply(cb, "Not kişisel beyne kaydedildi.")
            }
            return
        }
        if (n.contains("notlarimda ara") || n.contains("beynimde ara")) {
            val q = cleaned.replace(Regex("(notlarımda|notlarimda|beynimde)\\s+(ara|bul)[:\\s]*", RegexOption.IGNORE_CASE), "").trim()
            val hits = JarvisBrainDB.searchDocs(ctx, q, 3)
            val msg = if (hits.isEmpty()) "Notlarında \"$q\" ile eşleşen bölüm bulunamadı."
            else hits.joinToString("\n\n") { "[${it.docTitle}] ${it.snippet}" }
            postReply(cb, msg)
            return
        }
        if (n.contains("soru cikar") || n.contains("sinav sorusu") || n.contains("calisma sorusu")) {
            val cnt = (Regex("(\\d+)\\s*soru").find(n)?.groupValues?.get(1)?.toIntOrNull() ?: 5).coerceIn(1, 10)
            val topic = cleaned
                .replace(Regex("\\d+\\s*(tane\\s*)?soru\\s*(çıkar|cikar|üret|uret|hazırla|hazirla)?", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(notlarımdan|notlarimdan|bana|sınav|sinav|çalışma|calisma|sorusu|soru)", RegexOption.IGNORE_CASE), "")
                .trim()
            postReply(cb, JarvisBrainDB.makeStudyQuestions(ctx, topic, cnt))
            return
        }
        if (n.startsWith("ogren") || n.startsWith("sunu ogren")) {
            val body = cleaned.replace(Regex("^(?:şunu\\s+|sunu\\s+)?(?:öğren|ogren)[:\\s]+", RegexOption.IGNORE_CASE), "").trim()
            val parts = when {
                body.contains("=") -> body.split("=", limit = 2)
                body.contains(":") -> body.split(":", limit = 2)
                else -> emptyList()
            }
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                JarvisBrainDB.saveFact(ctx, parts[0].trim(), parts[1].trim(), "user")
                JarvisLocalAI.learn(ctx, parts[0].trim(), parts[1].trim())
                postReply(cb, "Kişisel beyne kaydedildi: \"${parts[0].trim()}\" -> \"${parts[1].trim()}\".")
            } else {
                postReply(cb, "Öğretmek için: öğren: soru = cevap")
            }
            return
        }
        if (n.startsWith("unut") || n.startsWith("bunu unut")) {
            val target = cleaned.replace(Regex("^(?:bunu\\s+)?unut[:\\s]+", RegexOption.IGNORE_CASE), "").trim()
            val a = JarvisBrainDB.forgetFact(ctx, target)
            val b = JarvisLocalAI.forget(ctx, target)
            postReply(cb, if (a || b) "Kişisel beyinden silindi." else "Eşleşen kayıt bulunamadı.")
            return
        }

        // 10) V4 kontrol panelini sesle acma
        if (n.contains("v4 panel") || n.contains("gelismis panel") || n.contains("model yoneticisi") || n.contains("cihaz panel")) {
            postEvent(cb, "OPEN_V4_PANEL")
            postReply(cb, "V4 kontrol merkezi açılıyor.")
            return
        }

        // 11) V3 ve V2 komutlari (geri kalan her sey)
        JarvisV3Router.handleCommand(ctx, cleaned, cb)
    }

    private fun extractMeshTarget(n: String): String? = when {
        n.contains("en yakin") || n.contains("yakindaki") -> "en yakin"
        n.contains("pc") || n.contains("pardus") || n.contains("bilgisayar") -> "pardus"
        n.contains("tablet") -> "tablet"
        n.contains("telefon") -> "telefon"
        else -> null
    }

    private fun handlePardusV4(
        ctx: Context,
        dev: JarvisMesh.PairedDevice,
        cleaned: String,
        n: String,
        cb: EngineCallback
    ): Boolean {
        when {
            n.contains("kapat") -> askApproval(ctx, "Pardus Bilgisayarı Kapat", dev.name, cb) {
                JarvisMesh.sendCommand(ctx, dev, "poweroff").second
            }
            n.contains("yeniden baslat") || n.contains("restart") -> askApproval(ctx, "Pardus Yeniden Başlat", dev.name, cb) {
                JarvisMesh.sendCommand(ctx, dev, "reboot").second
            }
            n.contains("ekran goruntusu") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "screenshot").second) }.start()
            n.contains("sonraki slayt") || n.contains("slayt gec") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "slide_next").second) }.start()
            n.contains("onceki slayt") || n.contains("slayt geri") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "slide_prev").second) }.start()
            n.contains("kilit") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "lock").second) }.start()
            n.contains("durum") || n.contains("ram") || n.contains("cpu") || n.contains("disk") -> Thread {
                postReply(cb, JarvisMesh.sendCommand(ctx, dev, "status").second)
            }.start()
            n.contains("komut:") || n.contains("terminal:") -> {
                val cmd = Regex("(?:komut|terminal)[:\\s]+(.+)$", RegexOption.IGNORE_CASE).find(cleaned)?.groupValues?.get(1)?.trim().orEmpty()
                if (cmd.isBlank()) return false
                askApproval(ctx, "Pardus Terminal Komutu", "${dev.name}: ${cmd.take(100)}", cb) {
                    JarvisMesh.sendCommand(ctx, dev, "shell", cmd).second
                }
            }
            Regex("ses.*(ac|artir|yukselt)").containsMatchIn(n) -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "vol_up").second) }.start()
            Regex("ses.*(kis|azalt|dusur)").containsMatchIn(n) -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "vol_down").second) }.start()
            n.contains("sessiz") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "mute").second) }.start()
            n.contains("oynat") || n.contains("duraklat") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "play_pause").second) }.start()
            n.contains("sonraki") || n.contains("sarki gec") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "next").second) }.start()
            n.contains("onceki") -> Thread { postReply(cb, JarvisMesh.sendCommand(ctx, dev, "prev").second) }.start()
            else -> return false
        }
        return true
    }

    private fun handleScreenAgent(ctx: Context, cleaned: String, n: String, cb: EngineCallback): Boolean {
        val actionPair: Pair<String, String>? = when {
            n.contains("ekrani oku") || n.contains("ekranda ne var") -> "read_screen" to ""
            n.contains("ekrani kilitle") -> "lock" to ""
            n.contains("ekran goruntusu") -> "screenshot" to ""
            n == "ana ekran" || n == "ana ekrana don" -> "home" to ""
            n == "geri git" || n == "geri don" -> "back" to ""
            n.contains("son uygulamalar") -> "recents" to ""
            n.contains("guc menusu") -> "power_dialog" to ""
            n.contains("bildirim paneli") -> "notifications" to ""
            n.contains("asagi kaydir") -> "scroll" to "asagi"
            n.contains("yukari kaydir") -> "scroll" to "yukari"
            n.contains("sola kaydir") -> "scroll" to "sol"
            n.contains("saga kaydir") -> "scroll" to "sag"
            Regex("^ekrana\\s+yaz[:\\s]+(.+)$", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) -> {
                val txt = Regex("^ekrana\\s+yaz[:\\s]+(.+)$", RegexOption.IGNORE_CASE).find(cleaned)!!.groupValues[1].trim()
                "type_text" to txt
            }
            Regex("(?:ekranda\\s+)?[\"“']?(.+?)[\"”']?\\s+(?:butonuna\\s+|yazisina\\s+|yazısına\\s+)?(?:tıkla|tikla|bas)$", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) -> {
                val tgt = Regex("(?:ekranda\\s+)?[\"“']?(.+?)[\"”']?\\s+(?:butonuna\\s+|yazisina\\s+|yazısına\\s+)?(?:tıkla|tikla|bas)$", RegexOption.IGNORE_CASE)
                    .find(cleaned)!!.groupValues[1].trim()
                if (tgt.isNotBlank()) "click_text" to tgt else null
            }
            else -> null
        }
        val (act, arg) = actionPair ?: return false
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            postReply(cb, "Ekran ajanı kapalı. Ayarlardan J.A.R.V.I.S. Erişilebilirlik iznini açın.")
            JarvisAccessibilityService.openSettings(ctx)
            return true
        }
        postReply(cb, svc.handleAgentAction(act, arg) ?: "İşlem yapılamadı.")
        return true
    }
}
