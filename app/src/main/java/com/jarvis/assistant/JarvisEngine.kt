package com.jarvis.assistant

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Base64
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

interface EngineCallback {
    fun onReply(reply: String, userText: String?, speak: Boolean = true)
    fun onActionEvent(event: String) {}
}

object JarvisEngine {
    private val trLocale = Locale("tr", "TR")
    private val uiHandler = Handler(Looper.getMainLooper())
    var torchOn: Boolean = false

    private fun salutation(ctx: Context): String {
        val name = JarvisStore.getUserName(ctx)
        return if (name.isNotBlank()) name else "efendim"
    }

    fun buildBriefing(ctx: Context): String {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val greet = when (hour) {
            in 5..11 -> "Günaydın"
            in 12..17 -> "İyi günler"
            in 18..22 -> "İyi akşamlar"
            else -> "İyi geceler"
        }
        val now = SimpleDateFormat("HH:mm", trLocale).format(Date())
        val notes = JarvisStore.getNotes(ctx).size
        val rems = JarvisStore.getReminders(ctx).count { it.triggerAtMs > System.currentTimeMillis() }
        val notifs = JarvisStore.getNotifications().size
        return "$greet ${salutation(ctx)}. Saat $now, pil yüzde $pct${if (bm.isCharging) " (şarjda)" else ""}. " +
            "$notes kayıtlı not, $rems aktif hatırlatıcı ve $notifs okunmamış bildirim bulunuyor."
    }

    fun handleCommand(ctx: Context, raw: String, cb: EngineCallback, allowAi: Boolean = true) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val lower = text.lowercase(trLocale)

        // Protokol kontrolü
        val protocols = JarvisStore.getProtocols(ctx)
        val matchedProto = protocols.firstOrNull {
            lower == it.name || lower.contains(it.name) ||
                (it.name == "sabah brifingi" && (lower.contains("brifing") || lower == "günaydın jarvis"))
        }
        if (matchedProto != null) {
            executeProtocol(ctx, matchedProto, cb)
            return
        }

        // Çoklu / zincirleme komut ("feneri aç ve sesi 40 yap ve 5 dk sayaç kur")
        if (allowAi && !lower.contains("ara") && !lower.startsWith("not ") && !lower.contains("hatırlat") && !lower.contains("unutma")) {
            val parts = text.split(Regex("""\s+(?:ve|sonra)\s+|,\s*""", RegexOption.IGNORE_CASE))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (parts.size in 2..5 && parts.all { looksLikeLocalAction(it.lowercase(trLocale)) }) {
                val results = mutableListOf<String>()
                parts.forEach { p ->
                    val r = runSingleLocal(ctx, p, cb)
                    if (r != null) results.add(r)
                }
                if (results.isNotEmpty()) {
                    cb.onReply(results.joinToString(" "), text, true)
                    return
                }
            }
        }

        val localReply = runSingleLocal(ctx, text, cb)
        if (localReply != null) {
            cb.onReply(localReply, text, true)
            return
        }

        if (!allowAi) {
            cb.onReply("Bu komut yerel olarak yürütülemedi, ${salutation(ctx)}.", text, true)
            return
        }

        val apiKey = JarvisStore.getString(ctx, "gemini_key").trim()
        if (apiKey.isNotEmpty()) {
            askGemini(ctx, text, apiKey, cb)
        } else {
            cb.onReply(
                "Bu komutu çevrimdışı listede bulamadım, ${salutation(ctx)}. " +
                    "Örnekler: \"07:30 alarm kur\", \"feneri aç\", \"parlaklık 40\", \"annemi ara\", \"not al ...\", \"20 dk sonra hatırlat\", \"uyku protokolü\". " +
                    "Serbest sohbet için ⚙ Ayarlar'dan ücretsiz Gemini API anahtarı ekleyebilirsiniz.",
                text,
                true
            )
        }
    }

    fun executeProtocol(ctx: Context, protocol: ProtocolItem, cb: EngineCallback) {
        val parts = mutableListOf<String>()
        protocol.commands.forEach { cmd ->
            val r = runSingleLocal(ctx, cmd, cb)
            if (r != null) parts.add(r)
        }
        val msg = "${protocol.name.replaceFirstChar { it.titlecase(trLocale) }} devreye alındı. " +
            parts.joinToString(" ")
        cb.onReply(msg, protocol.name, true)
    }

    private fun looksLikeLocalAction(lower: String): Boolean {
        val keys = listOf(
            "alarm", "sayaç", "sayac", "zamanlayıcı", "timer", "fener", "flaş",
            "ses", "sessiz", "parlaklık", "parlaklik", "ekranı kıs", "rahatsız etme",
            "durdur", "oynat", "sonraki şarkı", "önceki şarkı", "aç", "ac", "kapat", "uyandır"
        )
        return keys.any { lower.contains(it) }
    }

    private fun runSingleLocal(ctx: Context, raw: String, cb: EngineCallback): String? {
        val text = raw.trim()
        val lower = text.lowercase(trLocale)
        val sir = salutation(ctx)

        // Tema & uygulama olayları
        if (lower.contains("savaş modu")) {
            cb.onActionEvent("THEME:1"); return "Savaş modu arayüzü aktif, $sir."
        }
        if (lower.contains("gizlilik modu")) {
            cb.onActionEvent("THEME:2"); return "Gizlilik modu devrede, $sir."
        }
        if (lower.contains("biyo mod") || lower.contains("biyo tarama")) {
            cb.onActionEvent("THEME:3"); return "Biyo-tarama arayüzüne geçildi, $sir."
        }
        if (lower.contains("mark 7") || lower.contains("normal tema") || lower.contains("mavi tema")) {
            cb.onActionEvent("THEME:0"); return "Mark VII arayüzü yüklendi, $sir."
        }
        if (lower.contains("nöbet modunu kapat") || lower.contains("nöbeti kapat") || lower.contains("dinlemeyi kapat")) {
            cb.onActionEvent("STOP_SENTINEL"); return "Arka plan nöbet modu kapatılıyor, $sir."
        }
        if (lower.contains("sohbeti temizle") || lower.contains("ekranı temizle")) {
            cb.onActionEvent("CLEAR_CHAT"); return "Sohbet geçmişi temizlendi, $sir."
        }
        if (lower.contains("tarama modu") || lower.contains("kamerayla tara") || lower.contains("buna bak") || lower.contains("fotoğrafı analiz")) {
            cb.onActionEvent("OPEN_CAMERA"); return "Tarama kamerası açılıyor, $sir."
        }

        // Kişisel isim & hafıza
        Regex("""(?:benim adım|bana)\s+([a-zçğıöşüA-ZÇĞİÖŞÜ\s]{2,20}?)(?:\s+de\b|\s+diye\s+hitap\s+et|\s+diyelim|$)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val name = m.groupValues[1].trim()
                if (name.length in 2..18) {
                    JarvisStore.setUserName(ctx, name)
                    return "Anlaşıldı, size bundan sonra $name diye hitap edeceğim."
                }
            }
        if (lower.startsWith("unutma ") || lower.startsWith("bunu hatırla ") || lower.startsWith("hafızaya kaydet ")) {
            val fact = text.replace(Regex("""^(?i)(unutma|bunu hatırla|hafızaya kaydet)\s+"""), "").trim()
            if (fact.isNotEmpty()) {
                JarvisStore.addMemory(ctx, fact)
                return "Hafızaya kaydedildi, $sir."
            }
        }
        if (lower.contains("hakkımda ne biliyorsun") || lower.contains("hafızam")) {
            val mems = JarvisStore.getMemories(ctx)
            val name = JarvisStore.getUserName(ctx)
            if (mems.isEmpty() && name.isBlank()) return "Henüz hakkınızda kayıtlı özel bir bilgi yok, $sir."
            val parts = mutableListOf<String>()
            if (name.isNotBlank()) parts.add("Adınız: $name.")
            if (mems.isNotEmpty()) parts.add("Kayıtlı bilgiler: ${mems.joinToString("; ")}.")
            return parts.joinToString(" ")
        }

        // Notlar
        if (lower.startsWith("not al ") || lower.startsWith("not ekle ") || lower.startsWith("bunu not et ") || lower.startsWith("not et ")) {
            val body = text.replace(Regex("""^(?i)(not al|not ekle|bunu not et|not et)\s+"""), "").trim()
            if (body.isNotEmpty()) {
                JarvisStore.addNote(ctx, body)
                return "Not kaydedildi: \"$body\"."
            }
        }
        if (lower.contains("notlarımı sil") || lower.contains("notları temizle")) {
            JarvisStore.clearNotes(ctx)
            return "Tüm notlar temizlendi, $sir."
        }
        if (lower.contains("notlarımı oku") || lower == "notlarım" || lower.contains("notları göster")) {
            val notes = JarvisStore.getNotes(ctx)
            if (notes.isEmpty()) return "Kayıtlı notunuz bulunmuyor, $sir."
            val summary = notes.take(5).mapIndexed { i, n -> "${i + 1}. ${n.text}" }.joinToString(" ")
            return "Toplam ${notes.size} notunuz var. $summary"
        }

        // Yerel Hatırlatıcılar
        if (lower.contains("hatırlatıcılar") || lower == "hatırlatıcılarım") {
            val upcoming = JarvisStore.getReminders(ctx).filter { it.triggerAtMs > System.currentTimeMillis() }
            if (upcoming.isEmpty()) return "Bekleyen hatırlatıcınız yok, $sir."
            val fmt = SimpleDateFormat("HH:mm", trLocale)
            val txt = upcoming.take(5).joinToString(" ") { "${fmt.format(Date(it.triggerAtMs))} - ${it.text}." }
            return "${upcoming.size} hatırlatıcınız var: $txt"
        }
        if (lower.contains("hatırlat") && !lower.contains("bunu hatırla")) {
            val trigger = parseFutureTimestamp(lower)
            if (trigger != null) {
                val desc = text
                    .replace(Regex("""(?i)\d+\s*(saat|dakika|dk|saniye|sn)\s*sonra"""), "")
                    .replace(Regex("""(?i)saat\s*\d{1,2}[:.]\d{2}['’]?(?:d[ae])?"""), "")
                    .replace(Regex("""(?i)\d{1,2}[:.]\d{2}['’]?(?:d[ae])?"""), "")
                    .replace(Regex("""(?i)(beni|bana|hatırlatır mısın|hatırlat)"""), "")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .ifEmpty { "Hatırlatma" }
                val item = JarvisStore.addReminder(ctx, desc, trigger)
                ReminderScheduler.schedule(ctx, item)
                val timeStr = SimpleDateFormat("HH:mm", trLocale).format(Date(trigger))
                return "$timeStr için \"$desc\" hatırlatıcısını ayarladım, $sir."
            }
        }

        // Bildirim okuyucu
        if (lower.contains("yeni mesaj") || lower.contains("bildirimleri oku") || lower.contains("bildirimlerim") || lower.contains("mesaj var mı")) {
            if (!isNotificationListenerEnabled(ctx)) {
                try {
                    ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) { }
                return "Bildirimleri okuyabilmem için açılan ekrandan J.A.R.V.I.S. Bildirim Okuyucu iznini açmanız gerekiyor, $sir."
            }
            val notifs = JarvisStore.getNotifications()
            if (notifs.isEmpty()) return "Şu an kayıtlı yeni bildirim bulunmuyor, $sir."
            val summary = notifs.take(4).joinToString(" ") { n ->
                val sender = if (n.title.isNotBlank()) "${n.title}: " else ""
                "${n.app}, $sender${n.text}."
            }
            return "${notifs.size} son bildirim bulundu. $summary"
        }

        // Alarmlar
        if (lower.contains("alarmları göster") || lower.contains("alarmlarımı göster") || lower == "saati aç") {
            return if (openAlarmsList(ctx)) "Alarmlarınızı açıyorum, $sir." else "Saat uygulaması bulunamadı."
        }
        if (lower.contains("alarm sil") || lower.contains("alarmı kapat") || lower.contains("alarm kapat")) {
            openAlarmsList(ctx)
            return "Android güvenlik kuralı gereği alarmları sizin kapatmanız gerekiyor; Saat ekranını açtım, $sir."
        }
        if (lower.contains("alarm") || lower.contains("uyandır")) {
            parseAlarmTime(lower)?.let { (h, m) ->
                val ok = setRealAlarm(ctx, h, m, "J.A.R.V.I.S.")
                val f = String.format(trLocale, "%02d:%02d", h, m)
                return if (ok) "$f için gerçek telefon alarmını kurdum, $sir." else "Saat uygulaması isteği karşılayamadı."
            }
        }

        // Sayaç / Timer
        if (lower.contains("sayaç") || lower.contains("sayac") || lower.contains("zamanlayıcı") || lower.contains("timer")) {
            val secs = parseDurationSeconds(lower)
            if (secs > 0) {
                val ok = setRealTimer(ctx, secs, "J.A.R.V.I.S.")
                return if (ok) "${formatDuration(secs)} sayaç başlatıldı, $sir." else "Saat uygulaması sayaç isteğini kabul etmedi."
            }
        }

        // El feneri
        if (lower.contains("fener") || lower.contains("flaş")) {
            val off = lower.contains("kapat") || lower.contains("söndür")
            return if (setFlashlight(ctx, !off)) {
                if (!off) "El feneri açıldı, $sir." else "El feneri kapatıldı, $sir."
            } else "Bu cihazda flaş kontrolü kullanılamıyor."
        }

        // Ekran parlaklığı
        if (lower.contains("parlaklık") || lower.contains("parlaklik") || lower.contains("ekranı kıs") || lower.contains("ekranı aç")) {
            return handleBrightness(ctx, lower, sir)
        }

        // Rahatsız etme / Sessiz mod
        if (lower.contains("rahatsız etme") || lower.contains("sessize al") || lower.contains("normal moda geç")) {
            val turnOn = lower.contains("aç") || lower.contains("sessize al")
            return handleDnd(ctx, turnOn && !lower.contains("kapat") && !lower.contains("normal"), sir)
        }

        // Ses seviyesi
        if (lower.contains("ses") && (lower.contains("artır") || lower.contains("yükselt") || lower.contains("kıs") || lower.contains("azalt") || lower.contains("kapat") || lower.contains("sessiz") || Regex("""\d+""").containsMatchIn(lower))) {
            return handleVolume(ctx, lower, sir)
        }

        // Medya kontrolü
        if (lower.contains("müziği durdur") || lower.contains("şarkıyı durdur") || lower.contains("müziği kapat") || lower == "durdur") {
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE); return "Medya duraklatıldı, $sir."
        }
        if (lower.contains("müziği başlat") || lower.contains("müziğe devam") || lower.contains("şarkıyı başlat") || lower == "devam et") {
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY); return "Medya devam ediyor, $sir."
        }
        if (lower.contains("sonraki şarkı") || lower.contains("şarkıyı geç") || lower.contains("sonraki parça")) {
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT); return "Sonraki parçaya geçildi, $sir."
        }
        if (lower.contains("önceki şarkı") || lower.contains("önceki parça")) {
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS); return "Önceki parçaya dönüldü, $sir."
        }

        // Pil, saat, tarih, durum raporu
        if (lower.contains("pil") || lower.contains("şarj")) {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val st = if (bm.isCharging) "şarj oluyor" else "pilde çalışıyor"
            return "Pil seviyeniz yüzde $pct ve cihaz $st, $sir."
        }
        if (lower.contains("saat kaç")) {
            return "Saat şu an ${SimpleDateFormat("HH:mm", trLocale).format(Date())}, $sir."
        }
        if (lower.contains("bugün günlerden") || lower.contains("tarih ne")) {
            return "Bugün ${SimpleDateFormat("d MMMM yyyy EEEE", trLocale).format(Date())}, $sir."
        }
        if (lower.contains("durum raporu")) {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val volPct = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) /
                am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val notes = JarvisStore.getNotes(ctx).size
            val rems = JarvisStore.getReminders(ctx).count { it.triggerAtMs > System.currentTimeMillis() }
            val notifs = JarvisStore.getNotifications().size
            val now = SimpleDateFormat("HH:mm", trLocale).format(Date())
            return "Saat $now. Pil yüzde $pct${if (bm.isCharging) " (şarjda)" else ""}. Medya sesi yüzde $volPct. Fener ${if (torchOn) "açık" else "kapalı"}. $notes not, $rems hatırlatıcı, $notifs bildirim mevcut."
        }

        // WhatsApp / SMS mesaj hazırlama
        Regex("""^(.+?)['’]?(?:y?[ae])\s+(?:whatsapp['’]?tan\s+yaz|whatsapp\s+yaz|whatsapp\s+mesaj)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val who = m.groupValues[1].trim()
                val msg = m.groupValues[2].trim()
                val phone = findContactPhone(ctx, who)
                return if (phone != null) {
                    openWhatsAppMessage(ctx, phone, msg)
                    "$who için WhatsApp mesajı hazırlandı, $sir."
                } else {
                    "Rehberde \"$who\" bulunamadı veya rehber izni kapalı, $sir."
                }
            }
        Regex("""^(.+?)['’]?(?:y?[ae])\s+(?:mesaj\s+at|mesaj\s+gönder|sms\s+at|sms\s+gönder)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val who = m.groupValues[1].trim()
                val msg = m.groupValues[2].trim()
                val phone = findContactPhone(ctx, who)
                return openSms(ctx, phone ?: "", msg).let {
                    if (phone != null) "$who için SMS ekranı açıldı, $sir." else "Rehberde numara bulunamadı; boş SMS ekranı hazırlandı, $sir."
                }
            }

        // YouTube / Google / Harita arama
        if (lower.contains("youtube'da") || lower.contains("youtubeda")) {
            val q = text.replace(Regex("(?i)(youtube'?da|ara|aç|çal)"), "").trim()
            openUrl(ctx, "https://www.youtube.com/results?search_query=${URLEncoder.encode(q, "UTF-8")}")
            return "YouTube'da \"$q\" aranıyor, $sir."
        }
        if (lower.contains("google'da") || lower.contains("googleda") || lower.contains("internette ara")) {
            val q = text.replace(Regex("(?i)(google'?da|internette|ara)"), "").trim()
            openUrl(ctx, "https://www.google.com/search?q=${URLEncoder.encode(q, "UTF-8")}")
            return "Google'da \"$q\" aranıyor, $sir."
        }
        if (lower.contains("haritada") || lower.contains("yol tarifi")) {
            val q = text.replace(Regex("(?i)(haritada|yol tarifi|göster|aç|ara)"), "").trim()
            openUrl(ctx, "geo:0,0?q=${URLEncoder.encode(q, "UTF-8")}")
            return "Haritalarda \"$q\" açılıyor, $sir."
        }

        // Arama (numara veya rehberden isim)
        Regex("""(\+?[\d\s\-]{10,15})""").find(text)?.let { pm ->
            if (lower.contains("ara")) {
                val num = pm.groupValues[1].replace(Regex("""[\s\-]"""), "")
                openDial(ctx, num)
                return "$num arama ekranında hazır, $sir."
            }
        }
        if (lower.endsWith(" ara")) {
            val whoRaw = text.replace(Regex("""\s+(?i)ara$"""), "").trim()
            val num = findContactPhone(ctx, whoRaw)
            if (num != null) {
                openDial(ctx, num)
                return "Rehberden $whoRaw arama ekranına getirildi, $sir."
            }
            if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return "İsimle arama için Ayarlar'dan Rehber iznini vermeniz gerekiyor, $sir."
            }
        }

        // Wi-Fi / Bluetooth / Uygulama açma
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            startSafe(ctx, Intent(Settings.ACTION_WIFI_SETTINGS))
            return "Wi-Fi ayarları açılıyor, $sir."
        }
        if (lower.contains("bluetooth")) {
            startSafe(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return "Bluetooth ayarları açılıyor, $sir."
        }
        if (lower.endsWith(" aç") || lower.endsWith(" ac") || lower.contains("uygulamasını aç") || lower.startsWith("aç ")) {
            val target = lower
                .replace("uygulamasını aç", "")
                .replace(Regex("""\s+(aç|ac)$"""), "")
                .replace(Regex("""^aç\s+"""), "")
                .trim()
            val opened = openAppByName(ctx, target)
            if (opened != null) return "$opened açılıyor, $sir."
        }

        return null
    }

    // ---------- DONANIM & SİSTEM İŞLEVLERİ ----------

    private fun startSafe(ctx: Context, intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setRealAlarm(ctx: Context, hour: Int, minute: Int, label: String): Boolean {
        return try {
            val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
            true
        } catch (_: SecurityException) {
            startSafe(ctx, Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            })
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    fun setRealTimer(ctx: Context, seconds: Int, label: String): Boolean =
        startSafe(ctx, Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        })

    fun openAlarmsList(ctx: Context): Boolean = startSafe(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS))

    fun setFlashlight(ctx: Context, enable: Boolean): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(id, enable)
            torchOn = enable
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun handleVolume(ctx: Context, lower: String, sir: String): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val num = Regex("""(\d{1,3})""").find(lower)
        if (num != null && !lower.contains("artır") && !lower.contains("kıs") && !lower.contains("azalt")) {
            val pct = num.groupValues[1].toInt().coerceIn(0, 100)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * pct) / 100, AudioManager.FLAG_SHOW_UI)
            return "Medya sesi yüzde $pct oldu, $sir."
        }
        return when {
            lower.contains("kapat") || lower.contains("sessiz") -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                "Medya sesi kapatıldı, $sir."
            }
            lower.contains("kıs") || lower.contains("azalt") -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Ses kısıldı, $sir."
            }
            else -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Ses artırıldı, $sir."
            }
        }
    }

    private fun handleBrightness(ctx: Context, lower: String, sir: String): String {
        if (!Settings.System.canWrite(ctx)) {
            startSafe(ctx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            return "Ekran parlaklığını değiştirebilmem için açılan sistem iznini onaylayın, $sir."
        }
        val cr = ctx.contentResolver
        val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
        val num = Regex("""(\d{1,3})""").find(lower)
        val targetPct = when {
            num != null -> num.groupValues[1].toInt().coerceIn(5, 100)
            lower.contains("kıs") || lower.contains("düşür") || lower.contains("azalt") -> ((cur * 100 / 255) - 25).coerceIn(5, 100)
            else -> ((cur * 100 / 255) + 25).coerceIn(5, 100)
        }
        val targetVal = (targetPct * 255) / 100
        return try {
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, targetVal)
            "Ekran parlaklığı yüzde $targetPct yapıldı, $sir."
        } catch (_: Exception) {
            "Parlaklık değiştirilemedi, $sir."
        }
    }

    private fun handleDnd(ctx: Context, enable: Boolean, sir: String): String {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            startSafe(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            return "Rahatsız Etme modunu kontrol etmem için açılan izni vermeniz gerekiyor, $sir."
        }
        return try {
            nm.setInterruptionFilter(
                if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            if (enable) "Rahatsız Etme modu açıldı, $sir." else "Normal bildirim moduna dönüldü, $sir."
        } catch (_: Exception) {
            "Rahatsız Etme modu değiştirilemedi."
        }
    }

    private fun sendMediaKey(ctx: Context, keyCode: Int) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun openUrl(ctx: Context, url: String) {
        startSafe(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun openDial(ctx: Context, number: String) {
        startSafe(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
    }

    private fun openSms(ctx: Context, number: String, body: String): Boolean {
        val uri = if (number.isNotBlank()) Uri.parse("smsto:$number") else Uri.parse("smsto:")
        return startSafe(ctx, Intent(Intent.ACTION_SENDTO, uri).putExtra("sms_body", body))
    }

    private fun openWhatsAppMessage(ctx: Context, rawPhone: String, msg: String) {
        var digits = rawPhone.replace(Regex("""\D"""), "")
        if (digits.startsWith("0") && digits.length == 11) digits = "90${digits.drop(1)}"
        else if (digits.length == 10 && digits.startsWith("5")) digits = "90$digits"
        val url = "https://wa.me/$digits?text=${URLEncoder.encode(msg, "UTF-8")}"
        openUrl(ctx, url)
    }

    private fun findContactPhone(ctx: Context, rawName: String): String? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val cleaned = rawName.lowercase(trLocale)
            .replace(Regex("""['’](i|ı|u|ü|yi|yı|yu|yü|e|a|ye|ya)$"""), "")
            .replace(Regex("""(mı|mi|mu|mü|im|ım|um|üm)$"""), "")
            .trim()
        val rawLower = rawName.lowercase(trLocale).trim()
        var bestPhone: String? = null
        var bestScore = 0
        try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = (c.getString(0) ?: "").lowercase(trLocale)
                    val num = c.getString(1) ?: continue
                    val score = when {
                        name == rawLower || name == cleaned -> 100
                        name.startsWith(cleaned) && cleaned.length >= 2 -> 80
                        name.contains(cleaned) && cleaned.length >= 3 -> 60
                        cleaned.contains(name) && name.length >= 3 -> 50
                        else -> 0
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestPhone = num
                    }
                }
            }
        } catch (_: Exception) { }
        return bestPhone
    }

    fun isNotificationListenerEnabled(ctx: Context): Boolean {
        val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        val cn = ComponentName(ctx, JarvisNotificationListener::class.java).flattenToString()
        return flat.contains(cn)
    }

    private fun openAppByName(ctx: Context, targetRaw: String): String? {
        val target = targetRaw.lowercase(trLocale).trim()
        if (target.isEmpty()) return null
        if (target.contains("ayarlar")) {
            startSafe(ctx, Intent(Settings.ACTION_SETTINGS)); return "Ayarlar"
        }
        if (target.contains("kamera")) {
            return if (startSafe(ctx, Intent("android.media.action.STILL_IMAGE_CAMERA"))) "Kamera" else null
        }
        if (target == "saat" || target == "alarm") {
            return if (openAlarmsList(ctx)) "Saat" else null
        }
        val aliases = mapOf(
            "harita" to "maps", "haritalar" to "maps",
            "hesap makinesi" to "calculator", "galeri" to "gallery",
            "fotoğraflar" to "photos", "mesajlar" to "messag"
        )
        val key = aliases.entries.firstOrNull { target.contains(it.key) }?.value ?: target
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val match = apps.firstOrNull {
            val l = it.loadLabel(pm).toString().lowercase(trLocale)
            l == target || l.contains(target) || l.contains(key)
        } ?: apps.firstOrNull { it.activityInfo.packageName.lowercase(Locale.US).contains(key) }
        if (match != null) {
            val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(launch)
                return match.loadLabel(pm).toString()
            }
        }
        return null
    }

    // ---------- TÜRKÇE ZAMAN ÇÖZÜMLEYİCİLER ----------

    private fun parseFutureTimestamp(lower: String): Long? {
        val rel = parseDurationSeconds(lower)
        if (rel > 0 && (lower.contains("sonra") || lower.contains("içinde") || !lower.contains(":"))) {
            return System.currentTimeMillis() + rel * 1000L
        }
        val pair = parseAlarmTime(lower) ?: return null
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, pair.first)
        cal.set(Calendar.MINUTE, pair.second)
        cal.set(Calendar.SECOND, 0)
        if (cal.timeInMillis <= System.currentTimeMillis() + 5000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    fun parseAlarmTime(lower: String): Pair<Int, Int>? {
        if (lower.contains("sonra") || lower.contains("dakikalık") || lower.contains("saatlik")) {
            val rel = parseDurationSeconds(lower)
            if (rel > 0) {
                val cal = Calendar.getInstance()
                cal.add(Calendar.SECOND, rel)
                return Pair(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
            }
        }
        Regex("""(\d{1,2})\s*buçuk""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair(h, 30)
        }
        Regex("""(\d{1,2})['’]?(?:y?[iuüı])?\s*çeyrek\s*geçe""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair(h, 15)
        }
        Regex("""(\d{1,2})['’]?(?:y?[ae])?\s*çeyrek\s*kala""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair((h + 23) % 24, 45)
        }
        Regex("""\b(\d{1,2})[:.\s](\d{2})\b""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            val m = it.groupValues[2].toInt()
            if (h in 0..23 && m in 0..59) return Pair(h, m)
        }
        Regex("""\b(\d{1,2})\b""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair(h, 0)
        }
        return null
    }

    private fun adjustPeriod(rawHour: Int, lower: String): Int {
        var h = rawHour
        if ((lower.contains("akşam") || lower.contains("öğleden sonra")) && h in 1..11) h += 12
        else if (lower.contains("gece") && h == 12) h = 0
        return h
    }

    fun parseDurationSeconds(lower: String): Int {
        var total = 0
        Regex("""(\d+)\s*(?:saatlik|saat)""").find(lower)?.let { total += it.groupValues[1].toInt() * 3600 }
        Regex("""(\d+)\s*(?:dakikalık|dakika|dk)""").find(lower)?.let { total += it.groupValues[1].toInt() * 60 }
        Regex("""(\d+)\s*(?:saniyelik|saniye|sn)""").find(lower)?.let { total += it.groupValues[1].toInt() }
        return total
    }

    private fun formatDuration(totalSeconds: Int): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return buildString {
            if (h > 0) append("$h saat ")
            if (m > 0) append("$m dakika ")
            if (s > 0 && h == 0) append("$s saniye")
        }.trim()
    }

    // ---------- ÇOK TURLU GEMINI AI + ZİNCİRLEME ETİKET + GÖRSEL TARAMA ----------

    private fun buildSystemPrompt(ctx: Context): String {
        val nowStr = SimpleDateFormat("HH:mm, d MMMM yyyy EEEE", trLocale).format(Date())
        val sir = salutation(ctx)
        val mems = JarvisStore.getMemories(ctx).joinToString("; ").ifBlank { "yok" }
        val notes = JarvisStore.getNotes(ctx).take(5).joinToString("; ") { it.text }.ifBlank { "yok" }
        val protos = JarvisStore.getProtocols(ctx).joinToString(", ") { it.name }
        return """
            Sen Tony Stark'ın asistanı J.A.R.V.I.S.'sin. Türkçe konuş, kullanıcıya "$sir" diye hitap et, kısa, zeki ve net ol.
            Şu an zaman: $nowStr
            Kişisel hafıza: $mems
            Son notlar: $notes
            Mevcut protokoller: $protos
            Bir veya birden fazla telefon eylemi gerekiyorsa yanıtının en sonuna şu etiketlerden istediğin kadarını ekleyebilirsin:
            [ALARM:HH:MM] [TIMER:saniye] [TORCH:ON] [TORCH:OFF] [VOLUME:0-100] [BRIGHTNESS:5-100]
            [DND:ON] [DND:OFF] [MEDIA:PLAY|PAUSE|NEXT|PREV] [OPEN:uygulama_adi]
            [CALL:isim_veya_numara] [SMS:isim|mesaj] [NOTE:metin] [REMIND:dakika_sonra|metin]
            [MEMORIZE:bilgi] [PROTOCOL:protokol_adi]
        """.trimIndent()
    }

    private fun askGemini(ctx: Context, userQuery: String, apiKey: String, cb: EngineCallback) {
        val model = JarvisStore.getString(ctx, "gemini_model", "gemini-2.5-flash").ifBlank { "gemini-2.5-flash" }
        val historyRaw = JarvisStore.getChat(ctx).takeLast(10)

        Thread {
            try {
                val contents = JSONArray()
                var lastRole = ""
                for (msg in historyRaw) {
                    val role = if (msg.role == "user") "user" else "model"
                    if (contents.length() == 0 && role != "user") continue
                    if (role == lastRole) continue
                    contents.put(
                        JSONObject().put("role", role)
                            .put("parts", JSONArray().put(JSONObject().put("text", msg.text)))
                    )
                    lastRole = role
                }
                if (lastRole == "user" && contents.length() > 0) {
                    contents.remove(contents.length() - 1)
                }
                contents.put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userQuery)))
                )

                val body = JSONObject().apply {
                    put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", buildSystemPrompt(ctx)))))
                    put("contents", contents)
                    put("generationConfig", JSONObject().put("temperature", 0.65).put("maxOutputTokens", 320))
                }

                val replyRaw = postGemini(model, apiKey, body)
                if (replyRaw == null) {
                    cb.onReply("Gemini API yanıt veremedi. Ayarlardan anahtarınızı veya model adını kontrol edin.", userQuery, true)
                    return@Thread
                }
                uiHandler.post {
                    executeAiTags(ctx, replyRaw, cb)
                    val clean = replyRaw.replace(Regex("""\[[A-Z]+:[^\]]+\]"""), "").trim()
                        .ifEmpty { "Emriniz yerine getirildi, ${salutation(ctx)}." }
                    cb.onReply(clean, userQuery, true)
                }
            } catch (e: Exception) {
                cb.onReply("Bağlantı hatası: ${e.message ?: "bilinmeyen hata"}", userQuery, true)
            }
        }.start()
    }

    fun askGeminiVision(ctx: Context, bitmap: Bitmap, prompt: String, cb: EngineCallback) {
        val apiKey = JarvisStore.getString(ctx, "gemini_key").trim()
        if (apiKey.isEmpty()) {
            cb.onReply("Kamera tarama analizi için ⚙ Ayarlar'dan ücretsiz Gemini API anahtarınızı ekleyin, ${salutation(ctx)}.", "📷 Tarama", true)
            return
        }
        val model = JarvisStore.getString(ctx, "gemini_model", "gemini-2.5-flash").ifBlank { "gemini-2.5-flash" }
        Thread {
            try {
                val maxSide = 1024f
                val scale = minOf(maxSide / bitmap.width, maxSide / bitmap.height, 1f)
                val scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else bitmap
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)

                val parts = JSONArray()
                    .put(JSONObject().put("text", prompt))
                    .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", b64)))

                val body = JSONObject().apply {
                    put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", buildSystemPrompt(ctx)))))
                    put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                    put("generationConfig", JSONObject().put("temperature", 0.5).put("maxOutputTokens", 380))
                }
                val reply = postGemini(model, apiKey, body)
                if (reply == null) {
                    cb.onReply("Görsel analiz tamamlanamadı. API anahtarını veya kotanızı kontrol edin.", "📷 Tarama", true)
                } else {
                    val clean = reply.replace(Regex("""\[[A-Z]+:[^\]]+\]"""), "").trim()
                    cb.onReply(clean, "📷 Tarama", true)
                }
            } catch (e: Exception) {
                cb.onReply("Tarama hatası: ${e.message ?: "bilinmeyen hata"}", "📷 Tarama", true)
            }
        }.start()
    }

    private fun postGemini(model: String, apiKey: String, body: JSONObject): String? {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 25000
            setRequestProperty("Content-Type", "application/json")
            doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
        if (code !in 200..299 || text.isBlank()) return null
        return JSONObject(text)
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
    }

    private fun executeAiTags(ctx: Context, raw: String, cb: EngineCallback) {
        val sir = salutation(ctx)
        Regex("""\[ALARM:(\d{1,2}):(\d{2})\]""").findAll(raw).forEach {
            val h = it.groupValues[1].toInt()
            val m = it.groupValues[2].toInt()
            if (h in 0..23 && m in 0..59) {
                setRealAlarm(ctx, h, m, "J.A.R.V.I.S.")
            }
        }
        Regex("""\[TIMER:(\d+)\]""").findAll(raw).forEach {
            val secs = it.groupValues[1].toInt()
            if (secs > 0) setRealTimer(ctx, secs, "J.A.R.V.I.S.")
        }
        if (raw.contains("[TORCH:ON]")) setFlashlight(ctx, true)
        if (raw.contains("[TORCH:OFF]")) setFlashlight(ctx, false)
        Regex("""\[VOLUME:(\d{1,3})\]""").findAll(raw).forEach {
            handleVolume(ctx, "ses ${it.groupValues[1]}", sir)
        }
        Regex("""\[BRIGHTNESS:(\d{1,3})\]""").findAll(raw).forEach {
            handleBrightness(ctx, "parlaklık ${it.groupValues[1]}", sir)
        }
        if (raw.contains("[DND:ON]")) handleDnd(ctx, true, sir)
        if (raw.contains("[DND:OFF]")) handleDnd(ctx, false, sir)
        Regex("""\[MEDIA:([A-Z_]+)\]""").findAll(raw).forEach {
            when (it.groupValues[1]) {
                "PLAY" -> sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY)
                "PAUSE" -> sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE)
                "NEXT" -> sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT)
                "PREV" -> sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
        }
        Regex("""\[OPEN:([^\]]+)\]""").findAll(raw).forEach {
            openAppByName(ctx, it.groupValues[1].trim())
        }
        Regex("""\[CALL:([^\]]+)\]""").findAll(raw).forEach {
            val v = it.groupValues[1].trim()
            val phone = if (v.any { ch -> ch.isDigit() } && v.length >= 7) v else findContactPhone(ctx, v)
            if (phone != null) openDial(ctx, phone)
        }
        Regex("""\[SMS:([^|\]]+)\|([^\]]+)\]""").findAll(raw).forEach {
            val phone = findContactPhone(ctx, it.groupValues[1].trim()) ?: ""
            openSms(ctx, phone, it.groupValues[2].trim())
        }
        Regex("""\[NOTE:([^\]]+)\]""").findAll(raw).forEach {
            JarvisStore.addNote(ctx, it.groupValues[1].trim())
        }
        Regex("""\[REMIND:(\d+)\|([^\]]+)\]""").findAll(raw).forEach {
            val mins = it.groupValues[1].toInt().coerceAtLeast(1)
            val item = JarvisStore.addReminder(ctx, it.groupValues[2].trim(), System.currentTimeMillis() + mins * 60_000L)
            ReminderScheduler.schedule(ctx, item)
        }
        Regex("""\[MEMORIZE:([^\]]+)\]""").findAll(raw).forEach {
            JarvisStore.addMemory(ctx, it.groupValues[1].trim())
        }
        Regex("""\[PROTOCOL:([^\]]+)\]""").findAll(raw).forEach { m ->
            val pName = m.groupValues[1].lowercase(trLocale).trim()
            JarvisStore.getProtocols(ctx).firstOrNull { it.name.contains(pName) }?.let {
                executeProtocol(ctx, it, cb)
            }
        }
    }
}
