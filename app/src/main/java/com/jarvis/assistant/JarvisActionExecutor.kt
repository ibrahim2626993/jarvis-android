package com.jarvis.assistant

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import java.net.URLEncoder

object JarvisActionExecutor {
    data class ActionCall(val tool: String, val action: String, val value: String)
    data class ExecResult(val tool: String, val ok: Boolean, val output: String, val isObservation: Boolean = false)

    @Volatile var remoteToolExecutor: ((Context, ActionCall, (String) -> Unit) -> ExecResult?)? = null

    init {
        CapabilityRegistry.shizukuCheck = { JarvisShizuku.isReady(it) }
    }

    fun ensureWired() {
        CapabilityRegistry.shizukuCheck = { JarvisShizuku.isReady(it) }
    }

    fun execute(ctx: Context, call: ActionCall, onEvent: (String) -> Unit = {}): ExecResult {
        ensureWired()
        remoteToolExecutor?.invoke(ctx, call, onEvent)?.let { return it }
        val act = call.action.trim().lowercase()
        val valTxt = call.value.trim()
        return when (call.tool.trim()) {
            "flashlight" -> {
                val on = act !in setOf("off", "kapat", "0", "false")
                val ok = JarvisEngine.setFlashlight(ctx, on)
                ExecResult("flashlight", ok, if (ok) (if (on) "Fener acildi." else "Fener kapatildi.") else "Fener kontrol edilemedi.")
            }
            "volume" -> ExecResult("volume", true, doVolume(ctx, act, valTxt))
            "brightness" -> doBrightness(ctx, act)
            "media" -> ExecResult("media", true, doMedia(ctx, act))
            "alarm" -> doAlarm(ctx, act, valTxt)
            "timer" -> doTimer(ctx, valTxt)
            "open_app" -> doOpenApp(ctx, valTxt.ifBlank { act })
            "youtube_search" -> doYouTube(ctx, valTxt.ifBlank { act })
            "maps_nav" -> doMaps(ctx, valTxt.ifBlank { act })
            "clipboard" -> doClipboard(ctx, act, valTxt)
            "battery_status" -> ExecResult("battery_status", true, readBattery(ctx), isObservation = true)
            "device_status" -> ExecResult("device_status", true, readDeviceStatus(ctx), isObservation = true)
            "call" -> requestCall(ctx, valTxt.ifBlank { act }, onEvent)
            "sms_draft" -> requestSms(ctx, act, valTxt, onEvent)
            "whatsapp_draft" -> requestWhatsApp(ctx, act, valTxt, onEvent)
            "read_notifications" -> readNotifs(ctx)
            "dnd" -> doDnd(ctx, act != "off")
            "screen" -> doScreen(act, valTxt)
            "system_toggle" -> doSystemToggle(ctx, act, valTxt)
            "open_settings" -> doOpenSettings(ctx, valTxt.ifBlank { act })
            "memory" -> doMemory(ctx, act, valTxt)
            "ocr_camera" -> { onEvent("OPEN_CAMERA"); ExecResult("ocr_camera", true, "Kamera aciliyor.") }
            "control_center" -> {
                onEvent(if (act == "pair") "OPEN_PAIR_UI" else "OPEN_V4_PANEL")
                ExecResult("control_center", true, if (act == "pair") "Cihaz baglama ekrani aciliyor." else "Kontrol paneli aciliyor.")
            }
            else -> ExecResult(call.tool, false, "Bu arac su an tanimli degil: ${call.tool}")
        }
    }

    private fun startSafe(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) { false }

    private fun doVolume(ctx: Context, act: String, target: String): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = when (target.lowercase()) {
            "ring", "zil" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        when (act) {
            "up", "artir" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, 0)
            "down", "kis" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, 0)
            "mute", "sessiz" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
            "unmute", "ac" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            else -> {
                val pct = act.filter { it.isDigit() }.toIntOrNull()?.coerceIn(0, 100) ?: return "Gecersiz ses degeri."
                am.setStreamVolume(stream, (max * pct) / 100, 0)
            }
        }
        val nowPct = (am.getStreamVolume(stream) * 100) / max
        return "Ses yuzde $nowPct olarak ayarlandi."
    }

    private fun doBrightness(ctx: Context, act: String): ExecResult {
        if (!Settings.System.canWrite(ctx)) return ExecResult("brightness", false, "Sistem ayar yazma izni kapali.")
        return try {
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val cur = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val next = when (act) {
                "up" -> (cur + 51).coerceAtMost(255)
                "down" -> (cur - 51).coerceAtLeast(10)
                else -> ((act.filter { it.isDigit() }.toIntOrNull() ?: 50).coerceIn(5, 100) * 255) / 100
            }
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
            ExecResult("brightness", true, "Parlaklik yuzde ${(next * 100) / 255} oldu.")
        } catch (_: Exception) {
            ExecResult("brightness", false, "Parlaklik ayarlanamadi.")
        }
    }

    private fun doMedia(ctx: Context, act: String): String {
        val code = when (act) {
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t + 10, KeyEvent.ACTION_UP, code, 0))
        return "Medya komutu gonderildi."
    }

    private fun doAlarm(ctx: Context, act: String, value: String): ExecResult {
        if (act == "show") return ExecResult("alarm", JarvisEngine.openAlarmsList(ctx), "Alarmlar acildi.")
        val m = Regex("""(\d{1,2})[:.](\d{2})""").find(value) ?: return ExecResult("alarm", false, "Saat HH:MM biciminde olmali.")
        val h = m.groupValues[1].toIntOrNull()?.coerceIn(0, 23) ?: return ExecResult("alarm", false, "Gecersiz saat.")
        val min = m.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: return ExecResult("alarm", false, "Gecersiz dakika.")
        val label = value.substringAfter("|", "J.A.R.V.I.S.").ifBlank { "J.A.R.V.I.S." }
        val ok = JarvisEngine.setRealAlarm(ctx, h, min, label)
        return ExecResult("alarm", ok, if (ok) String.format("%02d:%02d icin alarm kuruldu.", h, min) else "Alarm kurulamadi.")
    }

    private fun doTimer(ctx: Context, value: String): ExecResult {
        val rawNum = value.filter { it.isDigit() }.toIntOrNull() ?: return ExecResult("timer", false, "Sure belirtilmedi.")
        val secs = when {
            value.contains("saat", true) -> rawNum * 3600
            value.contains("dk", true) || value.contains("dak", true) -> rawNum * 60
            else -> rawNum
        }.coerceIn(5, 86400)
        val ok = JarvisEngine.setRealTimer(ctx, secs, "J.A.R.V.I.S.")
        return ExecResult("timer", ok, if (ok) "$secs saniyelik sayac baslatildi." else "Sayac baslatilamadi.")
    }

    private fun doOpenApp(ctx: Context, target: String): ExecResult {
        val q = BrainFts.foldTr(target)
        if (q.isBlank()) return ExecResult("open_app", false, "Uygulama adi belirtilmedi.")
        val pm = ctx.packageManager
        val hit = pm.getInstalledApplications(0).firstOrNull { app ->
            pm.getLaunchIntentForPackage(app.packageName) != null &&
                BrainFts.foldTr(pm.getApplicationLabel(app).toString()).let { it == q || it.contains(q) }
        } ?: return ExecResult("open_app", false, "$target bulunamadi.")
        val launch = pm.getLaunchIntentForPackage(hit.packageName) ?: return ExecResult("open_app", false, "$target acilamadi.")
        return ExecResult("open_app", startSafe(ctx, launch), "${pm.getApplicationLabel(hit)} acildi.")
    }

    private fun doYouTube(ctx: Context, q: String): ExecResult {
        val enc = URLEncoder.encode(q, "UTF-8")
        val ok = startSafe(ctx, Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", q)) ||
            startSafe(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$enc")))
        return ExecResult("youtube_search", ok, if (ok) "YouTube aramasi acildi: $q" else "YouTube acilamadi.")
    }

    private fun doMaps(ctx: Context, dest: String): ExecResult {
        val enc = URLEncoder.encode(dest, "UTF-8")
        val ok = startSafe(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$enc")))
        return ExecResult("maps_nav", ok, if (ok) "Haritalar acildi: $dest" else "Haritalar acilamadi.")
    }

    private fun doClipboard(ctx: Context, act: String, value: String): ExecResult {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return if (act == "write" && value.isNotBlank()) {
            cm.setPrimaryClip(ClipData.newPlainText("jarvis", value))
            ExecResult("clipboard", true, "Panoya kopyalandi.")
        } else {
            val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty().take(300)
            ExecResult("clipboard", true, if (txt.isBlank()) "Pano bos." else "Pano: $txt", isObservation = true)
        }
    }

    private fun readBattery(ctx: Context): String {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val l = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val s = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val pct = if (l >= 0) (l * 100) / s else -1
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val tempC = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        return "Pil yuzde $pct, ${if (chg) "sarj oluyor" else "pilde"}, sicaklik ${tempC}C."
    }

    private fun readDeviceStatus(ctx: Context): String {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
        val freeRam = mi.availMem / (1024L * 1024L)
        val totRam = mi.totalMem / (1024L * 1024L)
        val sf = StatFs(ctx.filesDir.absolutePath)
        val freeGb = sf.availableBytes / (1024L * 1024L * 1024L)
        return "${readBattery(ctx)} Bos RAM: ${freeRam}/${totRam} MB. Bos depolama: ${freeGb} GB."
    }

    private fun lookupPhone(ctx: Context, query: String): String {
        if (query.count { it.isDigit() } >= 5) return query.filter { it.isDigit() || it == '+' }
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return ""
        val q = BrainFts.foldTr(query)
        return try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = BrainFts.foldTr(c.getString(0).orEmpty())
                    if (name == q || name.contains(q)) return@use c.getString(1).orEmpty()
                }
                ""
            }.orEmpty()
        } catch (_: Exception) { "" }
    }

    private fun requestCall(ctx: Context, target: String, onEvent: (String) -> Unit): ExecResult {
        val num = lookupPhone(ctx, target)
        if (num.isBlank()) return ExecResult("call", false, "Numara bulunamadi (rehber izni gerekebilir).")
        val waiting = JarvisApproval.request(ctx, "Arama Baslat", "$target ($num) aranacak.", JarvisApproval.Risk.HIGH) {
            val ok = startSafe(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))
            if (ok) "Arama ekrani acildi: $target" else "Arama baslatilamadi."
        }
        return if (waiting) {
            val msg = JarvisApproval.getPending()?.let { JarvisApproval.promptText(it) } ?: "Onay bekleniyor."
            ExecResult("call", true, msg, isObservation = false)
        } else ExecResult("call", true, "Arama acildi.")
    }

    private fun requestSms(ctx: Context, target: String, body: String, onEvent: (String) -> Unit): ExecResult {
        val num = lookupPhone(ctx, target)
        if (num.isBlank()) return ExecResult("sms_draft", false, "Kisi numarasi bulunamadi.")
        val waiting = JarvisApproval.request(ctx, "SMS Hazirla", "$target: $body", JarvisApproval.Risk.HIGH) {
            val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$num")).putExtra("sms_body", body)
            if (startSafe(ctx, i)) "SMS taslagi acildi." else "SMS uygulamasi acilamadi."
        }
        return ExecResult("sms_draft", true, if (waiting) (JarvisApproval.getPending()?.let { JarvisApproval.promptText(it) } ?: "Onay bekleniyor.") else "SMS acildi.")
    }

    private fun requestWhatsApp(ctx: Context, target: String, body: String, onEvent: (String) -> Unit): ExecResult {
        val num = lookupPhone(ctx, target).filter { it.isDigit() }
        val waiting = JarvisApproval.request(ctx, "WhatsApp Mesaji", "$target: $body", JarvisApproval.Risk.HIGH) {
            val i = if (num.length >= 10) {
                val intl = if (num.startsWith("0")) "90${num.drop(1)}" else if (num.startsWith("90")) num else "90$num"
                Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$intl&text=${URLEncoder.encode(body, "UTF-8")}"))
            } else {
                Intent(Intent.ACTION_SEND).setType("text/plain").setPackage("com.whatsapp").putExtra(Intent.EXTRA_TEXT, body)
            }
            if (startSafe(ctx, i)) "WhatsApp taslagi acildi." else "WhatsApp acilamadi."
        }
        return ExecResult("whatsapp_draft", true, if (waiting) (JarvisApproval.getPending()?.let { JarvisApproval.promptText(it) } ?: "Onay bekleniyor.") else "WhatsApp acildi.")
    }

    private fun readNotifs(ctx: Context): ExecResult {
        if (!JarvisEngine.isNotificationListenerEnabled(ctx)) return ExecResult("read_notifications", false, "Bildirim erisim izni kapali.")
        val list = JarvisStore.getNotifications().take(6)
        if (list.isEmpty()) return ExecResult("read_notifications", true, "Yeni bildirim yok.", isObservation = true)
        val txt = list.joinToString(" | ") { "${it.app}: ${it.title} - ${it.text.take(70)}" }
        return ExecResult("read_notifications", true, txt, isObservation = true)
    }

    private fun doDnd(ctx: Context, on: Boolean): ExecResult {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) return ExecResult("dnd", false, "Rahatsiz Etme izni kapali.")
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        return ExecResult("dnd", true, if (on) "Rahatsiz Etme acildi." else "Rahatsiz Etme kapatildi.")
    }

    private fun doScreen(act: String, value: String): ExecResult {
        val svc = JarvisAccessibilityService.instance ?: return ExecResult("screen", false, "Erisilebilirlik izni kapali.")
        val (obs, res) = when (act) {
            "read" -> true to svc.readScreenSummary(30)
            "lock" -> false to svc.lockScreen()
            "screenshot" -> false to svc.takeScreenshotGlobal()
            "home" -> false to (if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) "Ana ekrana donuldu." else "Basarisiz.")
            "back" -> false to (if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) "Geri donuldu." else "Basarisiz.")
            "recents" -> false to (if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)) "Son uygulamalar acildi." else "Basarisiz.")
            "scroll_up" -> false to svc.scrollScreen("up")
            "scroll_down" -> false to svc.scrollScreen("down")
            "click" -> false to svc.clickByText(value)
            else -> false to (svc.handleAgentAction(act, value) ?: "Bilinmeyen ekran komutu.")
        }
        return ExecResult("screen", true, res, isObservation = obs)
    }

    private fun doSystemToggle(ctx: Context, target: String, value: String): ExecResult {
        if (!JarvisShizuku.isReady(ctx)) return ExecResult("system_toggle", false, "Shizuku aktif degil.")
        val on = value.lowercase() !in setOf("off", "kapat", "0", "false")
        val cmd = when (target) {
            "wifi" -> "svc wifi ${if (on) "enable" else "disable"}"
            "bluetooth" -> "svc bluetooth ${if (on) "enable" else "disable"}"
            "data" -> "svc data ${if (on) "enable" else "disable"}"
            "location" -> "settings put secure location_mode ${if (on) "3" else "0"}"
            "airplane" -> "settings put global airplane_mode_on ${if (on) "1" else "0"}"
            else -> return ExecResult("system_toggle", false, "Desteklenmeyen anahtar: $target")
        }
        return ExecResult("system_toggle", true, JarvisShizuku.runShell(ctx, cmd).ifBlank { "$target ${if (on) "acildi" else "kapatildi"}." })
    }

    private fun doOpenSettings(ctx: Context, target: String): ExecResult {
        val action = when (target.lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "notification_access" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return ExecResult("open_settings", startSafe(ctx, Intent(action)), "Ayarlar acildi: $target")
    }

    private fun doMemory(ctx: Context, act: String, value: String): ExecResult {
        return if (act == "save") {
            val parts = value.split("|", limit = 2)
            val k = parts.getOrNull(0)?.trim().orEmpty().ifBlank { "Not" }
            val v = parts.getOrNull(1)?.trim().orEmpty().ifBlank { k }
            BrainFts.saveAutoFact(ctx, k, v)
            ExecResult("memory", true, "Hafizaya kaydedildi: $k")
        } else {
            val hits = BrainFts.searchTopK(ctx, value, 3)
            val txt = if (hits.isEmpty()) "Hafizada eslesen kayit yok."
            else hits.joinToString(" | ") { "[${it.title}] ${it.snippet}" }
            ExecResult("memory", true, txt, isObservation = true)
        }
    }
}
