package com.jarvis.assistant

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.TimeUnit

object JarvisAuto {
    private const val PREFS = "jarvis_v4_auto"
    private const val KEY_RULES = "rules"
    private const val NOTIF_CH = "jarvis_auto_ch"
    const val ACTION_TIME_CHECK = "com.jarvis.assistant.AUTO_TIME_CHECK"
    private const val TIME_REQ_CODE = 4401

    enum class Trigger(val id: String, val label: String) {
        BATTERY_LOW("battery_low", "Pil Düşük"),
        CHARGING("charging", "Şarja Takıldı"),
        DISCHARGING("discharging", "Şarjdan Çıktı"),
        TIME("time", "Saat"),
        WIFI_ON("wifi_on", "Wi-Fi Bağlandı"),
        WIFI_OFF("wifi_off", "Wi-Fi Kesildi"),
        BT_ON("bt_on", "Bluetooth Bağlandı"),
        HEADSET_ON("headset_on", "Kulaklık Takıldı")
    }

    data class Rule(
        val id: Int,
        val trigger: Trigger,
        val param: String,
        val action: String,
        val actionArg: String,
        val enabled: Boolean = true,
        val lastFiredMs: Long = 0L
    )

    @Volatile private var runtimeRegistered = false
    @Volatile private var netCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var onSpeakHook: ((String) -> Unit)? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private val ui = Handler(Looper.getMainLooper())

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun listRules(ctx: Context): MutableList<Rule> {
        val raw = sp(ctx).getString(KEY_RULES, "[]") ?: "[]"
        val out = mutableListOf<Rule>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val tr = Trigger.values().firstOrNull { it.id == o.optString("trigger") } ?: continue
                out.add(
                    Rule(
                        id = o.optInt("id"),
                        trigger = tr,
                        param = o.optString("param"),
                        action = o.optString("action"),
                        actionArg = o.optString("actionArg"),
                        enabled = o.optBoolean("enabled", true),
                        lastFiredMs = o.optLong("lastFiredMs", 0L)
                    )
                )
            }
        } catch (_: Exception) { }
        return out
    }

    private fun saveRules(ctx: Context, list: List<Rule>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id).put("trigger", r.trigger.id).put("param", r.param)
                    .put("action", r.action).put("actionArg", r.actionArg)
                    .put("enabled", r.enabled).put("lastFiredMs", r.lastFiredMs)
            )
        }
        sp(ctx).edit().putString(KEY_RULES, arr.toString()).apply()
    }

    fun addRule(ctx: Context, trigger: Trigger, param: String, action: String, actionArg: String = ""): Rule {
        val list = listRules(ctx)
        val nextId = (list.maxOfOrNull { it.id } ?: 0) + 1
        val rule = Rule(nextId, trigger, param.trim(), action.trim(), actionArg.trim(), true, 0L)
        list.add(rule)
        saveRules(ctx, list)
        if (trigger == Trigger.TIME) scheduleNextTimeRule(ctx)
        return rule
    }

    fun removeRule(ctx: Context, id: Int): Boolean {
        val list = listRules(ctx)
        val changed = list.removeAll { it.id == id }
        if (changed) { saveRules(ctx, list); scheduleNextTimeRule(ctx) }
        return changed
    }

    fun setRuleEnabled(ctx: Context, id: Int, enabled: Boolean): Boolean {
        val list = listRules(ctx)
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        list[idx] = list[idx].copy(enabled = enabled)
        saveRules(ctx, list)
        scheduleNextTimeRule(ctx)
        return true
    }

    fun formatRules(ctx: Context): String {
        val list = listRules(ctx)
        if (list.isEmpty()) return "Kayıtlı otomasyon kuralı yok. Örnek: 'otomasyon ekle: pil %20 altına düşünce sessize al'"
        return list.joinToString("\n") { r ->
            val st = if (r.enabled) "AÇIK" else "KAPALI"
            val p = if (r.param.isNotBlank()) " (${r.param})" else ""
            val a = if (r.actionArg.isNotBlank()) "${r.action}: ${r.actionArg}" else r.action
            "#${r.id} [$st] ${r.trigger.label}$p -> $a"
        }
    }

    fun tryHandleCommand(ctx: Context, raw: String): String? {
        val n = JarvisLocalAI.trNorm(raw)
        if (!n.contains("otomasyon") && !n.contains("kural")) return null
        if (n.contains("listele") || n.contains("neler") || n.contains("goster")) return formatRules(ctx)
        Regex("(?:sil|kaldir)\\s*#?(\\d+)").find(n)?.let { m ->
            val id = m.groupValues[1].toIntOrNull() ?: return "Geçersiz kural numarası."
            return if (removeRule(ctx, id)) "Kural #$id silindi." else "Kural #$id bulunamadı."
        }
        Regex("(?:kapat|durdur)\\s*#?(\\d+)").find(n)?.let { m ->
            val id = m.groupValues[1].toIntOrNull() ?: return "Geçersiz kural numarası."
            return if (setRuleEnabled(ctx, id, false)) "Kural #$id kapatıldı." else "Kural #$id bulunamadı."
        }
        Regex("(?:ac|aktif)\\s*#?(\\d+)").find(n)?.let { m ->
            val id = m.groupValues[1].toIntOrNull() ?: return "Geçersiz kural numarası."
            return if (setRuleEnabled(ctx, id, true)) "Kural #$id açıldı." else "Kural #$id bulunamadı."
        }
        if (n.contains("ekle") || n.contains("olustur")) {
            val triggerPair: Pair<Trigger, String> = when {
                n.contains("pil") || n.contains("sarj %") || n.contains("yuzde") -> {
                    val pct = (Regex("(\\d{1,2})").find(n)?.groupValues?.get(1)?.toIntOrNull() ?: 20).coerceIn(5, 80)
                    Trigger.BATTERY_LOW to pct.toString()
                }
                n.contains("sarja tak") || n.contains("sarj basla") -> Trigger.CHARGING to ""
                n.contains("sarjdan cik") || n.contains("sarj kes") -> Trigger.DISCHARGING to ""
                n.contains("wifi baglan") -> Trigger.WIFI_ON to ""
                n.contains("wifi kes") || n.contains("wifi kop") -> Trigger.WIFI_OFF to ""
                n.contains("bluetooth") -> Trigger.BT_ON to ""
                n.contains("kulaklik") -> Trigger.HEADSET_ON to ""
                Regex("(\\d{1,2})[:.](\\d{2})").containsMatchIn(n) -> {
                    val tm = Regex("(\\d{1,2})[:.](\\d{2})").find(n)!!
                    val hh = tm.groupValues[1].toInt().coerceIn(0, 23)
                    val mm = tm.groupValues[2].toInt().coerceIn(0, 59)
                    val tag = when {
                        n.contains("hafta ici") -> "weekdays"
                        n.contains("hafta sonu") -> "weekend"
                        else -> "daily"
                    }
                    Trigger.TIME to String.format("%02d:%02d|%s", hh, mm, tag)
                }
                else -> return "Tetikleyici anlaşılamadı. Örnek: 'otomasyon ekle: pil %20 altına düşünce sessize al' veya 'kural ekle: saat 08:00 brifing'"
            }
            val (action, arg) = when {
                n.contains("sessiz") || n.contains("rahatsiz etme") || n.contains("dnd") -> "dnd_on" to ""
                n.contains("sesi ac") -> "dnd_off" to ""
                n.contains("brifing") -> "briefing" to ""
                n.contains("ders modu") -> "persona" to "study"
                n.contains("kisa mod") -> "persona" to "brief"
                n.contains("esprili mod") -> "persona" to "witty"
                n.contains("klasik mod") -> "persona" to "classic"
                n.contains("fener ac") -> "torch_on" to ""
                n.contains("fener kapat") -> "torch_off" to ""
                n.contains("kilitle") -> "lock_all" to ""
                n.contains("bildirim") -> {
                    val msg = Regex("bildirim\\s+(.+)$", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.trim().orEmpty()
                    "notify" to msg.ifBlank { "Otomasyon çalıştı." }
                }
                else -> "notify" to "${triggerPair.first.label} kuralı tetiklendi."
            }
            val r = addRule(ctx, triggerPair.first, triggerPair.second, action, arg)
            return "Kural #${r.id} eklendi: ${r.trigger.label}${if (r.param.isNotBlank()) " (${r.param})" else ""} -> ${r.action}"
        }
        return "Otomasyon komutları: 'otomasyon listele', 'otomasyon ekle: ...', 'kural sil 1'."
    }

    @Synchronized
    fun registerRuntime(ctx: Context) {
        if (runtimeRegistered) return
        val app = ctx.applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_HEADSET_PLUG)
        }
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val lvl = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                        if (!charging && lvl >= 0) {
                            val pct = (lvl * 100) / scale
                            onEvent(c, Trigger.BATTERY_LOW, pct)
                        }
                    }
                    Intent.ACTION_HEADSET_PLUG -> {
                        if (intent.getIntExtra("state", 0) == 1) onEvent(c, Trigger.HEADSET_ON)
                    }
                }
            }
        }
        try { app.registerReceiver(batteryReceiver, filter) } catch (_: Exception) { }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { onEvent(app, Trigger.WIFI_ON) }
                    override fun onLost(network: Network) { onEvent(app, Trigger.WIFI_OFF) }
                }
                netCallback = cb
                cm.registerNetworkCallback(req, cb)
            } catch (_: Exception) { }
        }
        scheduleNextTimeRule(app)
        runtimeRegistered = true
    }

    @Synchronized
    fun unregisterRuntime(ctx: Context) {
        if (!runtimeRegistered) return
        val app = ctx.applicationContext
        batteryReceiver?.let { try { app.unregisterReceiver(it) } catch (_: Exception) { } }
        batteryReceiver = null
        netCallback?.let { cb ->
            try {
                val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) { }
        }
        netCallback = null
        runtimeRegistered = false
    }

    fun onEvent(ctx: Context, trigger: Trigger, value: Int = -1) {
        val list = listRules(ctx)
        val now = System.currentTimeMillis()
        val cooldown = if (trigger == Trigger.TIME) 65_000L else 600_000L
        var dirty = false
        for (i in list.indices) {
            val r = list[i]
            if (!r.enabled || r.trigger != trigger) continue
            if (now - r.lastFiredMs < cooldown) continue
            val match = when (trigger) {
                Trigger.BATTERY_LOW -> {
                    val th = r.param.toIntOrNull() ?: 20
                    value in 0..th
                }
                Trigger.TIME -> isTimeRuleDueNow(r.param)
                else -> true
            }
            if (!match) continue
            list[i] = r.copy(lastFiredMs = now)
            dirty = true
            executeAction(ctx.applicationContext, r.action, r.actionArg)
        }
        if (dirty) saveRules(ctx, list)
    }

    private fun isTimeRuleDueNow(param: String): Boolean {
        val parts = param.split("|")
        val hm = parts[0].split(":")
        if (hm.size != 2) return false
        val hh = hm[0].toIntOrNull() ?: return false
        val mm = hm[1].toIntOrNull() ?: return false
        val cal = Calendar.getInstance()
        if (cal.get(Calendar.HOUR_OF_DAY) != hh || cal.get(Calendar.MINUTE) != mm) return false
        val day = cal.get(Calendar.DAY_OF_WEEK)
        return when (parts.getOrNull(1).orEmpty()) {
            "weekdays" -> day in Calendar.MONDAY..Calendar.FRIDAY
            "weekend" -> day == Calendar.SATURDAY || day == Calendar.SUNDAY
            else -> true
        }
    }

    fun scheduleNextTimeRule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, JarvisAutoReceiver::class.java).setAction(ACTION_TIME_CHECK)
        val pi = PendingIntent.getBroadcast(
            ctx, TIME_REQ_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val timeRules = listRules(ctx).filter { it.enabled && it.trigger == Trigger.TIME }
        if (timeRules.isEmpty()) { am.cancel(pi); return }
        val nextAt = timeRules.mapNotNull { nextTriggerMillis(it.param) }.minOrNull() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pi)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pi)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, nextAt, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pi)
        } catch (_: Exception) { }
    }

    private fun nextTriggerMillis(param: String): Long? {
        val parts = param.split("|")
        val hm = parts[0].split(":")
        if (hm.size != 2) return null
        val hh = hm[0].toIntOrNull() ?: return null
        val mm = hm[1].toIntOrNull() ?: return null
        val scope = parts.getOrNull(1).orEmpty()
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hh)
            set(Calendar.MINUTE, mm)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= now.timeInMillis + 1000L) cal.add(Calendar.DAY_OF_YEAR, 1)
        for (i in 0 until 8) {
            val d = cal.get(Calendar.DAY_OF_WEEK)
            val ok = when (scope) {
                "weekdays" -> d in Calendar.MONDAY..Calendar.FRIDAY
                "weekend" -> d == Calendar.SATURDAY || d == Calendar.SUNDAY
                else -> true
            }
            if (ok) return cal.timeInMillis
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return null
    }

    private fun executeAction(ctx: Context, action: String, arg: String) {
        when (action) {
            "notify" -> notifyUser(ctx, "J.A.R.V.I.S. Otomasyon", arg.ifBlank { "Kural tetiklendi." })
            "speak" -> {
                val msg = arg.ifBlank { "Otomasyon kuralı çalıştı." }
                ui.post { onSpeakHook?.invoke(msg) }
                notifyUser(ctx, "J.A.R.V.I.S.", msg)
            }
            "dnd_on" -> setDnd(ctx, true)
            "dnd_off" -> setDnd(ctx, false)
            "persona" -> JarvisLocalAI.Persona.values().firstOrNull { it.id == arg }?.let {
                JarvisLocalAI.setPersona(ctx, it)
                notifyUser(ctx, "J.A.R.V.I.S.", "Kişilik modu: ${it.label}")
            }
            "briefing" -> JarvisV3Router.buildBriefingV3(ctx) { brief ->
                ui.post { onSpeakHook?.invoke(brief) }
                notifyUser(ctx, "Sabah Brifingi", brief.take(200))
            }
            "lock_all" -> Thread { JarvisEmergency.lockAllDevices(ctx) }.start()
            "torch_on", "torch_off" -> JarvisAgentServer.onActionHook?.invoke(action, "")
            "shizuku" -> if (arg.isNotBlank()) Thread {
                notifyUser(ctx, "Shizuku Otomasyon", JarvisShizuku.runShell(ctx, arg).take(160))
            }.start()
        }
    }

    private fun setDnd(ctx: Context, on: Boolean) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
            nm.setInterruptionFilter(
                if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
        } else {
            notifyUser(ctx, "J.A.R.V.I.S.", "Sessiz/DND kuralı için Rahatsız Etme iznini açın.")
        }
    }

    fun notifyUser(ctx: Context, title: String, text: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(NOTIF_CH) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(NOTIF_CH, "J.A.R.V.I.S. Otomasyon", NotificationManager.IMPORTANCE_DEFAULT)
                    )
                }
                Notification.Builder(ctx, NOTIF_CH)
            } else {
                @Suppress("DEPRECATION") Notification.Builder(ctx)
            }
            nm.notify(
                (System.currentTimeMillis() and 0x7FFF).toInt() + 6000,
                b.setSmallIcon(R.drawable.ic_jarvis).setContentTitle(title).setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).build()
            )
        } catch (_: Exception) { }
    }
}

class JarvisAutoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> JarvisAuto.onEvent(context, JarvisAuto.Trigger.CHARGING)
            Intent.ACTION_POWER_DISCONNECTED -> JarvisAuto.onEvent(context, JarvisAuto.Trigger.DISCHARGING)
            Intent.ACTION_BATTERY_LOW -> JarvisAuto.onEvent(context, JarvisAuto.Trigger.BATTERY_LOW, 15)
            "android.bluetooth.device.action.ACL_CONNECTED" -> JarvisAuto.onEvent(context, JarvisAuto.Trigger.BT_ON)
            JarvisAuto.ACTION_TIME_CHECK -> {
                JarvisAuto.onEvent(context, JarvisAuto.Trigger.TIME)
                JarvisAuto.scheduleNextTimeRule(context)
            }
        }
    }
}

object JarvisEmergency {
    private val ui = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var siren: MediaPlayer? = null
    private var prevVol: Int? = null
    private var stopTask: Runnable? = null

    fun lockAllDevices(ctx: Context): String {
        val local = JarvisAccessibilityService.instance?.lockScreen()
            ?: "Bu cihazda ekran kilidi için Erişilebilirlik izni kapalı."
        val remote = JarvisMesh.broadcastAll(ctx, "lock")
        JarvisHudAudio.play("alert", JarvisStore.getBool(ctx, "sfx_enabled", true))
        return "Bu cihaz: $local\nDiğer cihazlar:\n$remote"
    }

    fun ringDevice(ctx: Context, targetQuery: String): String {
        val q = JarvisLocalAI.trNorm(targetQuery)
        if (q.isBlank() || q.contains("bu cihaz") || q.contains("telefonum")) {
            return startLocalSiren(ctx)
        }
        val dev = JarvisMesh.resolveTarget(ctx, targetQuery)
            ?: return "Eşleşmiş \"$targetQuery\" cihazı bulunamadı."
        val (_, msg) = JarvisMesh.sendCommand(ctx, dev, "ring")
        return "${dev.name}: $msg"
    }

    fun startLocalSiren(ctx: Context): String {
        stopLocalSiren(ctx)
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            synchronized(lock) { prevVol = cur }
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0) } catch (_: Exception) { }
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(ctx, uri)
                isLooping = true
                prepare()
                start()
            }
            synchronized(lock) {
                siren = mp
                val task = Runnable { stopLocalSiren(ctx) }
                stopTask = task
                ui.postDelayed(task, 45_000L)
            }
            JarvisAuto.notifyUser(ctx, "ACİL DURUM ALARMI", "Kayıp cihaz alarmı çalıyor (45 sn).")
            "Acil durum alarmı yüksek sesle çalıyor."
        } catch (_: Exception) {
            "Alarm başlatılamadı."
        }
    }

    fun stopLocalSiren(ctx: Context): String {
        JarvisAgentServer.stopAlarm()
        val mp: MediaPlayer?
        val pv: Int?
        synchronized(lock) {
            stopTask?.let { ui.removeCallbacks(it) }
            stopTask = null
            mp = siren
            siren = null
            pv = prevVol
            prevVol = null
        }
        try { mp?.stop() } catch (_: Exception) { }
        try { mp?.release() } catch (_: Exception) { }
        if (pv != null) {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_ALARM, pv, 0)
            } catch (_: Exception) { }
        }
        return "Alarm durduruldu."
    }
}

object JarvisShizuku {
    private const val PKG = "moe.shizuku.privileged.api"

    fun isAppInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) { false }

    private fun cls(): Class<*>? = try { Class.forName("rikka.shizuku.Shizuku") } catch (_: Exception) { null }

    fun isReady(ctx: Context): Boolean {
        val c = cls() ?: return false
        return try {
            val alive = c.getMethod("pingBinder").invoke(null) as? Boolean ?: false
            val perm = c.getMethod("checkSelfPermission").invoke(null) as? Int ?: -1
            alive && perm == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) { false }
    }

    fun status(ctx: Context): String {
        if (!isAppInstalled(ctx)) return "Shizuku uygulaması kurulu değil (isteğe bağlı)."
        val c = cls() ?: return "Bu APK sürümünde Shizuku API kitaplığı yüklü değil."
        return try {
            val alive = c.getMethod("pingBinder").invoke(null) as? Boolean ?: false
            if (!alive) "Shizuku servisi çalışmıyor. Kablosuz Hata Ayıklama ile başlatın."
            else if (isReady(ctx)) "Shizuku aktif ve yetkili."
            else "Shizuku çalışıyor ama J.A.R.V.I.S. izni verilmemiş."
        } catch (_: Exception) { "Shizuku durumu okunamadı." }
    }

    fun runShell(ctx: Context, command: String): String {
        val c = cls() ?: return "Shizuku API kitaplığı yüklü değil."
        if (!isReady(ctx)) return status(ctx)
        return try {
            val m = c.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = m.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
                ?: return "Shizuku işlem başlatamadı."
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) proc.waitFor(10, TimeUnit.SECONDS)
            else proc.waitFor()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val err = proc.errorStream.bufferedReader().readText().trim()
            (out + if (err.isNotEmpty()) "\n$err" else "").ifBlank { "Komut tamamlandı." }.take(600)
        } catch (_: Exception) {
            "Shizuku komutu çalıştırılamadı."
        }
    }
}
