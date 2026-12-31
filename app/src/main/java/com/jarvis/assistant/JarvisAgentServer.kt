package com.jarvis.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

object JarvisAgentServer {
    private const val MAX_CMD_BYTES = 1024 * 1024
    private const val MAX_FILE_BYTES = 15 * 1024 * 1024
    private const val NOTIF_CH = "jarvis_agent_ch"

    private val ui = Handler(Looper.getMainLooper())
    private val alarmLock = Any()

    @Volatile private var running = false
    @Volatile private var httpSocket: ServerSocket? = null
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var pool: ExecutorService? = null
    @Volatile private var appCtx: Context? = null

    private var alarmPlayer: MediaPlayer? = null
    private var prevAlarmVol: Int? = null
    private var alarmStopTask: Runnable? = null

    /** Faz 3 (AccessibilityService / TTS) tarafindan baglanan kancalar. */
    @Volatile var onActionHook: ((action: String, text: String) -> String?)? = null
    @Volatile var onSpeakHook: ((text: String) -> Unit)? = null

    private data class HttpReq(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val errCode: Int
    )

    fun isRunning(): Boolean = running

    @Synchronized
    fun start(ctx: Context, port: Int = JarvisMesh.DEFAULT_PORT) {
        if (running) return
        val c = ctx.applicationContext
        appCtx = c
        running = true
        pool = Executors.newFixedThreadPool(4)
        Thread({ runHttpLoop(c, port) }, "jarvis-agent-http").apply { isDaemon = true; start() }
        Thread({ runUdpLoop(c, port) }, "jarvis-agent-udp").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        running = false
        try { httpSocket?.close() } catch (_: Exception) { }
        try { udpSocket?.close() } catch (_: Exception) { }
        httpSocket = null
        udpSocket = null
        try { pool?.shutdownNow() } catch (_: Exception) { }
        pool = null
        stopAlarm()
    }

    private fun runHttpLoop(ctx: Context, port: Int) {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            httpSocket = srv
            while (running) {
                val client = try { srv.accept() } catch (_: Exception) { break }
                val exec = pool
                if (exec == null || exec.isShutdown) {
                    try { client.close() } catch (_: Exception) { }
                    break
                }
                exec.execute { handleClient(ctx, client) }
            }
        } catch (_: Exception) {
        } finally {
            try { httpSocket?.close() } catch (_: Exception) { }
            httpSocket = null
        }
    }

    private fun runUdpLoop(ctx: Context, port: Int) {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 1000
                bind(InetSocketAddress(JarvisMesh.DISCOVERY_PORT))
            }
            udpSocket = sock
            val buf = ByteArray(2048)
            while (running) {
                val pkt = DatagramPacket(buf, buf.size)
                try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
                if (!JarvisMesh.isLockedAgent(ctx)) continue
                val o = try { JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8)) } catch (_: Exception) { continue }
                if (o.optString("op") != "probe") continue
                val lockedId = JarvisMesh.getLockedMasterId(ctx)
                val probeMaster = o.optString("masterId")
                if (!MessageDigest.isEqual(lockedId.toByteArray(Charsets.UTF_8), probeMaster.toByteArray(Charsets.UTF_8))) continue
                val ts = o.optLong("ts", 0L)
                val now = System.currentTimeMillis() / 1000L
                if (abs(now - ts) > 120L) continue
                val nonce = o.optString("nonce").trim()
                if (nonce.length < 4) continue
                val id = JarvisMesh.getDeviceId(ctx)
                val name = JarvisMesh.getDeviceName(ctx)
                val secret = JarvisMesh.getLockedMasterSecret(ctx)
                val sig = JarvisMesh.hmacSha256Hex(secret, "$id|android|$port|$now|$nonce")
                val reply = JSONObject()
                    .put("op", "here")
                    .put("id", id)
                    .put("name", name)
                    .put("type", "android")
                    .put("port", port)
                    .put("ts", now)
                    .put("nonce", nonce)
                    .put("sig", sig)
                    .toString().toByteArray(Charsets.UTF_8)
                try { sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port)) } catch (_: Exception) { }
            }
        } catch (_: Exception) {
        } finally {
            try { udpSocket?.close() } catch (_: Exception) { }
            udpSocket = null
        }
    }

    private fun readHttpRequest(ins: InputStream): HttpReq? {
        val hdrBuf = ByteArrayOutputStream()
        val end = byteArrayOf(13, 10, 13, 10)
        var matched = 0
        while (hdrBuf.size() < 16_384) {
            val b = ins.read()
            if (b == -1) return null
            hdrBuf.write(b)
            if (b.toByte() == end[matched]) {
                matched++
                if (matched == 4) break
            } else {
                matched = if (b.toByte() == end[0]) 1 else 0
            }
        }
        if (matched != 4) return null
        val lines = String(hdrBuf.toByteArray(), Charsets.ISO_8859_1).split("\r\n")
        if (lines.isEmpty()) return null
        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore("?")
        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val sep = lines[i].indexOf(':')
            if (sep > 0) headers[lines[i].substring(0, sep).trim().lowercase()] = lines[i].substring(sep + 1).trim()
        }
        if (headers["transfer-encoding"]?.contains("chunked", true) == true) {
            return HttpReq(method, path, headers, ByteArray(0), 400)
        }
        val maxBody = if (path == "/file") MAX_FILE_BYTES else MAX_CMD_BYTES
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 0 || len > maxBody) return HttpReq(method, path, headers, ByteArray(0), 413)
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = ins.read(body, off, len - off)
            if (n <= 0) return null
            off += n
        }
        return HttpReq(method, path, headers, body, 0)
    }

    private fun sendJson(sock: Socket, code: Int, reason: String, reply: String) {
        val raw = JSONObject().put("reply", reply).toString().toByteArray(Charsets.UTF_8)
        val head = ("HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${raw.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
        val out = sock.getOutputStream()
        out.write(head)
        out.write(raw)
        out.flush()
    }

    private fun handleClient(ctx: Context, client: Socket) {
        try {
            client.soTimeout = 15_000
            val req = readHttpRequest(client.getInputStream()) ?: return
            if (req.errCode == 400) { sendJson(client, 400, "Bad Request", "Desteklenmeyen istek."); return }
            if (req.errCode == 413) { sendJson(client, 413, "Payload Too Large", "Boyut sınırı aşıldı."); return }
            if (req.method != "POST" || (req.path != "/cmd" && req.path != "/file")) {
                sendJson(client, 404, "Not Found", "Bulunamadı."); return
            }
            if (!JarvisMesh.isLockedAgent(ctx)) {
                sendJson(client, 403, "Forbidden", "Cihaz Agent modunda veya Master kilidinde değil."); return
            }
            val (ok, why) = JarvisMesh.verifySignedRequest(
                ctx,
                req.headers["x-jarvis-master"].orEmpty(),
                req.headers["x-jarvis-ts"].orEmpty(),
                req.headers["x-jarvis-nonce"].orEmpty(),
                req.headers["x-jarvis-sig"].orEmpty(),
                req.body
            )
            if (!ok) { sendJson(client, 401, "Unauthorized", why); return }

            if (req.path == "/file") {
                val reply = saveReceivedFile(ctx, req.headers["x-jarvis-filename"].orEmpty(), req.body)
                sendJson(client, 200, "OK", reply)
                return
            }

            val obj = try { JSONObject(String(req.body, Charsets.UTF_8)) } catch (_: Exception) {
                sendJson(client, 400, "Bad Request", "JSON hatası."); return
            }
            val action = obj.optString("action").trim().lowercase()
            val text = obj.optString("text")
            val reply = executeAction(ctx, action, text)
            sendJson(client, 200, "OK", reply)
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) { }
        }
    }

    private fun executeAction(ctx: Context, action: String, text: String): String {
        onActionHook?.invoke(action, text)?.let { return it }
        return when (action) {
            "status" -> {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
                val chg = if (bm.isCharging) "şarjda" else "pilde"
                "${JarvisMesh.getDeviceName(ctx)} çevrimiçi — Pil %$pct ($chg), IP ${JarvisMesh.getLocalIpAddress().ifBlank { "?" }}"
            }
            "ring", "find" -> ringAlarm(ctx)
            "stop_ring" -> { stopAlarm(); "Alarm susturuldu." }
            "torch", "torch_on" -> setTorch(ctx, true)
            "torch_off" -> setTorch(ctx, false)
            "vol_up" -> adjustMediaVol(ctx, AudioManager.ADJUST_RAISE, "Ses artırıldı.")
            "vol_down" -> adjustMediaVol(ctx, AudioManager.ADJUST_LOWER, "Ses azaltıldı.")
            "mute" -> muteAll(ctx)
            "clipboard" -> {
                ui.post {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("JARVIS", text))
                }
                "Metin panoya kopyalandı."
            }
            "notify" -> {
                showNotification(ctx, "J.A.R.V.I.S. (Ana Cihaz)", text.ifBlank { "Bildirim" })
                "Bildirim gösterildi."
            }
            "speak" -> {
                val cb = onSpeakHook
                if (cb != null && text.isNotBlank()) { ui.post { cb(text) }; "Sesli anons iletildi." }
                else { showNotification(ctx, "J.A.R.V.I.S. Anons", text); "Bildirim olarak gösterildi." }
            }
            "open_url" -> {
                if (!text.startsWith("http://") && !text.startsWith("https://")) "Sadece http/https linki açılır."
                else try {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Link açıldı."
                } catch (_: Exception) { "Link açılamadı." }
            }
            "open_app" -> openAppByName(ctx, text)
            "brain_pack" -> JarvisBrainDB.importPackJson(ctx, text).second
            "lock" -> "Ekran kilidi için Erişilebilirlik izni (Faz 3) gerekiyor."
            else -> "Desteklenmeyen komut: $action"
        }
    }

    private fun ringAlarm(ctx: Context): String {
        stopAlarm()
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxV = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val curV = am.getStreamVolume(AudioManager.STREAM_ALARM)
            synchronized(alarmLock) { prevAlarmVol = curV }
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, maxV, 0) } catch (_: Exception) { }
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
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
            synchronized(alarmLock) {
                alarmPlayer = mp
                val task = Runnable { stopAlarm() }
                alarmStopTask = task
                ui.postDelayed(task, 45_000L)
            }
            showNotification(ctx, "ACİL ÇAĞRI", "Kayıp cihaz alarmı çalıyor.")
            "Cihaz yüksek sesle çalıyor (45 sn)."
        } catch (_: Exception) {
            "Alarm çalınamadı."
        }
    }

    fun stopAlarm() {
        val mp: MediaPlayer?
        val prevVol: Int?
        synchronized(alarmLock) {
            alarmStopTask?.let { ui.removeCallbacks(it) }
            alarmStopTask = null
            mp = alarmPlayer
            alarmPlayer = null
            prevVol = prevAlarmVol
            prevAlarmVol = null
        }
        try { mp?.stop() } catch (_: Exception) { }
        try { mp?.release() } catch (_: Exception) { }
        if (prevVol != null) {
            appCtx?.let { c ->
                try {
                    val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.setStreamVolume(AudioManager.STREAM_ALARM, prevVol, 0)
                } catch (_: Exception) { }
            }
        }
    }

    private fun setTorch(ctx: Context, on: Boolean): String {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull { cid ->
                val ch = cm.getCameraCharacteristics(cid)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { cid ->
                cm.getCameraCharacteristics(cid).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Flaş bulunamadı."
            cm.setTorchMode(id, on)
            if (on) "Fener açıldı." else "Fener kapatıldı."
        } catch (_: Exception) {
            "Fener değiştirilemedi."
        }
    }

    private fun adjustMediaVol(ctx: Context, dir: Int, okMsg: String): String = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        okMsg
    } catch (_: Exception) { "Ses değiştirilemedi." }

    private fun muteAll(ctx: Context): String = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        try { am.setStreamVolume(AudioManager.STREAM_RING, 0, 0) } catch (_: Exception) { }
        "Ses kapatıldı."
    } catch (_: Exception) { "Sessize alınamadı." }

    private fun openAppByName(ctx: Context, query: String): String {
        val q = JarvisLocalAI.trNorm(query)
        if (q.isBlank()) return "Uygulama adı boş."
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val hit = apps.firstOrNull {
            val lbl = JarvisLocalAI.trNorm(it.loadLabel(pm).toString())
            lbl == q || lbl.contains(q)
        } ?: return "\"$query\" uygulaması bulunamadı."
        return try {
            val li = pm.getLaunchIntentForPackage(hit.activityInfo.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return "Uygulama başlatılamadı."
            ctx.startActivity(li)
            "${hit.loadLabel(pm)} açıldı."
        } catch (_: Exception) { "Uygulama açılamadı." }
    }

    private fun saveReceivedFile(ctx: Context, rawName: String, bytes: ByteArray): String {
        val decoded = try { URLDecoder.decode(rawName, "UTF-8") } catch (_: Exception) { rawName }
        val clean = decoded.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._\\-ğüşöçıİĞÜŞÖÇ ]"), "_")
            .trim().trimStart('.').take(96).ifBlank { "jarvis_dosya.bin" }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, clean)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Jarvis")
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    showNotification(ctx, "Dosya Alındı", "$clean (${bytes.size / 1024} KB)")
                    return "Dosya kaydedildi: Downloads/Jarvis/$clean"
                }
            }
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir, "Jarvis")
            if (!dir.exists()) dir.mkdirs()
            val out = File(dir, clean)
            FileOutputStream(out).use { it.write(bytes) }
            showNotification(ctx, "Dosya Alındı", "$clean (${bytes.size / 1024} KB)")
            return "Dosya kaydedildi: ${out.name}"
        } catch (_: Exception) {
            return "Dosya kaydedilemedi."
        }
    }

    private fun showNotification(ctx: Context, title: String, text: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(NOTIF_CH) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(NOTIF_CH, "J.A.R.V.I.S. Bağlı Cihaz", NotificationManager.IMPORTANCE_HIGH)
                    )
                }
                Notification.Builder(ctx, NOTIF_CH)
            } else {
                @Suppress("DEPRECATION") Notification.Builder(ctx)
            }
            nm.notify(
                (System.currentTimeMillis() and 0x7FFF).toInt() + 4000,
                b.setSmallIcon(R.drawable.ic_jarvis).setContentTitle(title).setContentText(text).setAutoCancel(true).build()
            )
        } catch (_: Exception) { }
    }
}
