package com.jarvis.assistant

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.util.Locale
import kotlin.math.sqrt

// ---------- HATIRLATICI PLANLAYICI & ALICILAR ----------

object ReminderScheduler {
    const val CHANNEL_REMINDERS = "jarvis_reminders"

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_REMINDERS, "J.A.R.V.I.S. Hatırlatıcılar", NotificationManager.IMPORTANCE_HIGH)
        ch.enableVibration(true)
        nm.createNotificationChannel(ch)
    }

    fun schedule(ctx: Context, item: ReminderItem) {
        ensureChannel(ctx)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, ReminderReceiver::class.java).apply {
            putExtra("rem_id", item.id)
            putExtra("rem_text", item.text)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, item.id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAtMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAtMs, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAtMs, pi)
        }
    }

    fun rescheduleAll(ctx: Context) {
        val now = System.currentTimeMillis()
        JarvisStore.getReminders(ctx).forEach {
            if (it.triggerAtMs > now) schedule(ctx, it)
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra("rem_id", 1001)
        val text = intent.getStringExtra("rem_text") ?: "Hatırlatma"
        JarvisStore.removeReminder(context, id)
        ReminderScheduler.ensureChannel(context)
        val openPi = PendingIntent.getActivity(
            context, id, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(context, ReminderScheduler.CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_jarvis)
            .setContentTitle("J.A.R.V.I.S. Hatırlatıcısı")
            .setContentText(text)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(id, notif)
        JarvisVibrate.pulse(context, 300)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ReminderScheduler.rescheduleAll(context)
        }
    }
}

object JarvisVibrate {
    fun pulse(ctx: Context, ms: Long) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) { }
    }
}

// ---------- BİLDİRİM OKUYUCU ----------

class JarvisNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        JarvisReplyStore.capture(sbn, packageName)
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return
        if (sbn.isOngoing) return
        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val appLabel = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { pkg }
        JarvisStore.addNotification(appLabel, title, text)
    }
}

// ---------- HIZLI AYARLAR KUTUCUĞU ----------

class JarvisTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = "J.A.R.V.I.S."
            state = Tile.STATE_ACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(this, 77, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }
}

// ---------- YÜZEN MİNİ ARC REACTOR BALONCUĞU ----------

class JarvisOverlayService : Service() {
    companion object {
        @Volatile var isRunning = false
    }

    private var wm: WindowManager? = null
    private var bubbleView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf(); return
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val sizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 54f, resources.displayMetrics).toInt()
        val params = WindowManager.LayoutParams(
            sizePx, sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 320
        }

        val view = object : View(this) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: Canvas) {
                val r = width / 2f
                p.style = Paint.Style.FILL
                p.color = Color.parseColor("#CC031326")
                c.drawCircle(r, r, r - 2f, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 5f
                p.color = Color.parseColor("#00E5FF")
                c.drawCircle(r, r, r - 5f, p)
                p.strokeWidth = 3f
                p.color = Color.parseColor("#80D8FF")
                c.drawCircle(r, r, r * 0.56f, p)
                p.style = Paint.Style.FILL
                p.color = Color.parseColor("#E1F5FE")
                c.drawCircle(r, r, r * 0.25f, p)
            }
        }

        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var downTime = 0L

        view.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = ev.rawX; touchY = ev.rawY
                    downTime = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (ev.rawX - touchX).toInt()
                    params.y = startY + (ev.rawY - touchY).toInt()
                    try { wm?.updateViewLayout(view, params) } catch (_: Exception) { }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dt = System.currentTimeMillis() - downTime
                    val dist = sqrt((ev.rawX - touchX) * (ev.rawX - touchX) + (ev.rawY - touchY) * (ev.rawY - touchY))
                    if (dist < 16f) {
                        if (dt > 650) {
                            stopSelf()
                        } else {
                            JarvisVibrate.pulse(this, 45)
                            startActivity(Intent(this, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
                            })
                        }
                    }
                    true
                }
                else -> false
            }
        }
        bubbleView = view
        wm?.addView(view, params)
        isRunning = true
    }

    override fun onDestroy() {
        isRunning = false
        bubbleView?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        super.onDestroy()
    }
}

// ---------- NÖBET MODU: ÇOKLU UYANDIRMA + SALLAMA + YAKINLIK ----------

class JarvisService : Service(), TextToSpeech.OnInitListener, SensorEventListener {
    companion object {
        const val ACTION_START = "com.jarvis.assistant.SENTINEL_START"
        const val ACTION_TOGGLE_PAUSE = "com.jarvis.assistant.SENTINEL_PAUSE"
        const val ACTION_STOP = "com.jarvis.assistant.SENTINEL_STOP"
        const val CHANNEL_SENTINEL = "jarvis_sentinel"
        const val NOTIF_ID = 42
        @Volatile var isRunning = false
        @Volatile var isPaused = false
        @Volatile var appInForeground = false
        @Volatile var currentInstance: JarvisService? = null
        fun setAppForeground(fg: Boolean) {
            appInForeground = fg
            currentInstance?.onAppForegroundChanged(fg)
        }
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var toneGen: ToneGenerator? = null
    private var sensorManager: SensorManager? = null
    private var isListening = false
    @Volatile private var isBusy = false
    private var awaitingWakeTts = false
    private var awaitingCommandUntilMs = 0L
    private var screenInteractive = true
    private var mutedBeepNow = false
    private var offlineMode = true
    private var offlinePackMissing = false
    private var consecutiveErrors = 0
    private var lastPartialText = ""
    private var pendingPartialWake: WakeMatch? = null
    private var lastShakeTime = 0L; private var shakeCount = 0
    private var lastProxNear = false; private var lastProxTime = 0L; private var proxWaveCount = 0

    private val ttsTimeoutRunnable = Runnable {
        if (isBusy) {
            isBusy = false
            if (awaitingWakeTts) {
                awaitingWakeTts = false
                awaitingCommandUntilMs = System.currentTimeMillis() + 12_000L
            }
            scheduleListen(250)
        }
    }
    private val listenRunnable = Runnable { startListenNow() }
    private val unmuteRunnable = Runnable { temporarilyMuteBeep(false) }
    private val listenWatchdog = Runnable {
        if (isListening && !isBusy) {
            destroyRecognizer()
            isListening = false
            scheduleListen(350)
        }
    }
    private val partialWakeRunnable = Runnable {
        val m = pendingPartialWake ?: return@Runnable
        pendingPartialWake = null
        if (!isListening || isBusy || System.currentTimeMillis() < awaitingCommandUntilMs) return@Runnable
        triggerWake(m.commandAfter)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> { screenInteractive = true; scheduleListen(400) }
                Intent.ACTION_SCREEN_OFF -> { screenInteractive = false; if (!canListenNow()) stopListenNow() }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        currentInstance = this; isRunning = true; isPaused = false
        offlineMode = JarvisStore.getBool(this, "stt_prefer_offline", true)
        ensureChannel()
        screenInteractive = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        toneGen = try { ToneGenerator(AudioManager.STREAM_MUSIC, 45) } catch (_: Exception) { null }
        tts = TextToSpeech(this, this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        registerSensors()
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenReceiver, f)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused; updateNotification(); JarvisWidgetProvider.refreshAll(this)
                if (isPaused) stopListenNow() else scheduleListen(250)
                return START_STICKY
            }
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf(); return START_NOT_STICKY
        }
        try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(NOTIF_ID, n)
        } catch (_: SecurityException) { stopSelf(); return START_NOT_STICKY }
        JarvisStore.setBool(this, "sentinel_enabled", true)
        JarvisWidgetProvider.refreshAll(this)
        JarvisAuto.registerRuntime(this)
        if (JarvisMesh.isLockedAgent(this)) JarvisAgentServer.start(this)
        scheduleListen(500)
        return START_STICKY
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SENTINEL, "J.A.R.V.I.S. Nöbet Modu", NotificationManager.IMPORTANCE_LOW).apply { setSound(null, null) })
    }

    private fun buildNotification(): Notification {
        val words = JarvisStore.getWakeWords(this).take(3).joinToString(", ")
        val txt = if (isPaused) "Duraklatıldı (Devam için dokunun)" else "Dinleniyor: $words"
        val openPi = PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pausePi = PendingIntent.getService(this, 11, Intent(this, JarvisService::class.java).setAction(ACTION_TOGGLE_PAUSE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopPi = PendingIntent.getService(this, 12, Intent(this, JarvisService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pIcon = Icon.createWithResource(this, if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
        val sIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        return Notification.Builder(this, CHANNEL_SENTINEL)
            .setSmallIcon(R.drawable.ic_jarvis).setContentTitle("J.A.R.V.I.S. Nöbet Modu")
            .setContentText(txt).setOngoing(true).setContentIntent(openPi)
            .addAction(Notification.Action.Builder(pIcon, if (isPaused) "Devam" else "Duraklat", pausePi).build())
            .addAction(Notification.Action.Builder(sIcon, "Kapat", stopPi).build()).build()
    }

    private fun updateNotification() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts?.language = Locale("tr", "TR")
        tts?.setSpeechRate(JarvisStore.getFloat(this, "tts_rate", 1.03f))
        tts?.setPitch(JarvisStore.getFloat(this, "tts_pitch", 0.95f))
        val saved = JarvisStore.getString(this, "tts_voice")
        if (saved.isNotBlank()) tts?.voices?.firstOrNull { it.name == saved }?.let { tts?.voice = it }
        ttsReady = true
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { uiHandler.post { finishTts(180L) } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { uiHandler.post { finishTts(350L) } }
        })
    }

    private fun finishTts(delayMs: Long) {
        uiHandler.removeCallbacks(ttsTimeoutRunnable)
        isBusy = false
        if (awaitingWakeTts) {
            awaitingWakeTts = false
            awaitingCommandUntilMs = System.currentTimeMillis() + 12_000L
        }
        scheduleListen(delayMs)
    }

    fun onAppForegroundChanged(fg: Boolean) {
        uiHandler.post {
            if (fg) { stopListenNow(); awaitingCommandUntilMs = 0L; awaitingWakeTts = false }
            else scheduleListen(450)
        }
    }

    private fun canListenNow(): Boolean {
        if (!isRunning || isPaused || appInForeground || isBusy) return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        if (JarvisStore.getBool(this, "sentinel_screen_only", false)) {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            if (!screenInteractive && !bm.isCharging) return false
        }
        return true
    }

    private fun resetWatchdog(ms: Long = 18_000L) {
        uiHandler.removeCallbacks(listenWatchdog)
        uiHandler.postDelayed(listenWatchdog, ms)
    }

    private fun scheduleListen(delayMs: Long) {
        uiHandler.removeCallbacks(listenRunnable)
        if (!canListenNow()) return
        uiHandler.postDelayed(listenRunnable, delayMs)
    }

    private fun stopListenNow() {
        uiHandler.removeCallbacks(listenRunnable)
        uiHandler.removeCallbacks(listenWatchdog)
        uiHandler.removeCallbacks(partialWakeRunnable)
        uiHandler.removeCallbacks(unmuteRunnable)
        pendingPartialWake = null; lastPartialText = ""; isListening = false
        try { recognizer?.cancel() } catch (_: Exception) {}
        temporarilyMuteBeep(false)
    }

    private fun destroyRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private fun ensureRecognizer(): SpeechRecognizer {
        recognizer?.let { return it }
        return SpeechRecognizer.createSpeechRecognizer(this).also { sr ->
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true; consecutiveErrors = 0
                    resetWatchdog(18_000L)
                    if (mutedBeepNow) { uiHandler.removeCallbacks(unmuteRunnable); uiHandler.postDelayed(unmuteRunnable, 250L) }
                }
                override fun onBeginningOfSpeech() {
                    if (System.currentTimeMillis() < awaitingCommandUntilMs) awaitingCommandUntilMs = System.currentTimeMillis() + 10_000L
                    resetWatchdog(20_000L)
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { isListening = false; resetWatchdog(8_000L) }
                override fun onError(error: Int) {
                    isListening = false
                    uiHandler.removeCallbacks(listenWatchdog)
                    uiHandler.removeCallbacks(partialWakeRunnable)
                    pendingPartialWake = null; lastPartialText = ""
                    temporarilyMuteBeep(false)
                    if (!canListenNow()) return
                    val fatal = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_SERVER
                    if (fatal) destroyRecognizer()
                    val delay = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> { consecutiveErrors = 0; 220L }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { isPaused = true; updateNotification(); return }
                        12, 13 -> { offlinePackMissing = true; offlineMode = false; 500L }
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                            if (!offlinePackMissing && !offlineMode) { offlineMode = true; 800L } else 2500L
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1400L
                        else -> { consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(5); (550L * consecutiveErrors).coerceAtMost(3000L) }
                    }
                    scheduleListen(delay)
                }
                override fun onResults(results: Bundle?) {
                    isListening = false; consecutiveErrors = 0
                    uiHandler.removeCallbacks(listenWatchdog)
                    uiHandler.removeCallbacks(partialWakeRunnable)
                    pendingPartialWake = null; lastPartialText = ""
                    temporarilyMuteBeep(false)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val heard = matches.firstOrNull()?.trim().orEmpty()
                    if (heard.isNotEmpty()) handleHeardText(heard, matches)
                    else scheduleListen(220L)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val parts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val pText = parts.firstOrNull()?.trim().orEmpty()
                    if (pText.isEmpty()) return
                    val now = System.currentTimeMillis()
                    if (now < awaitingCommandUntilMs) { awaitingCommandUntilMs = now + 7_000L; resetWatchdog(14_000L); return }
                    if (pText == lastPartialText) return
                    lastPartialText = pText; resetWatchdog(14_000L)
                    for (cand in parts) {
                        val m = JarvisStore.matchWakeWord(this@JarvisService, cand)
                        if (m != null) {
                            pendingPartialWake = m
                            uiHandler.removeCallbacks(partialWakeRunnable)
                            uiHandler.postDelayed(partialWakeRunnable, if (m.commandAfter.isNotBlank()) 950L else 1300L)
                            return
                        }
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            recognizer = sr
        }
    }

    private fun startListenNow() {
        if (!canListenNow() || isListening) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        if (JarvisStore.getBool(this, "mute_beep_enabled", true)) temporarilyMuteBeep(true)
        try {
            val sr = ensureRecognizer()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 8)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offlineMode && !offlinePackMissing)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 350L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 950L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
            }
            sr.startListening(intent)
            resetWatchdog(16_000L)
        } catch (_: Exception) {
            isListening = false; destroyRecognizer(); temporarilyMuteBeep(false)
            scheduleListen(1200L)
        }
    }

    private fun temporarilyMuteBeep(mute: Boolean) {
        if (mute == mutedBeepNow) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val dir = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, dir, 0)
            am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, dir, 0)
            mutedBeepNow = mute
        } catch (_: Exception) {}
    }

    private fun handleHeardText(primary: String, allCandidates: List<String>) {
        if (System.currentTimeMillis() < awaitingCommandUntilMs) {
            awaitingCommandUntilMs = 0L
            executeInBackground(primary)
            return
        }
        for (cand in allCandidates) {
            val m = JarvisStore.matchWakeWord(this, cand)
            if (m != null) { triggerWake(m.commandAfter); return }
        }
        scheduleListen(240L)
    }

    private fun triggerWake(commandAfter: String) {
        stopListenNow()
        JarvisVibrate.pulse(this, 60)
        if (JarvisStore.getBool(this, "sfx_enabled", true)) JarvisHudAudio.play("listen", true)
        if (commandAfter.isNotBlank()) {
            executeInBackground(commandAfter)
        } else if (JarvisStore.getBool(this, "sentinel_open_app_on_wake", false)) {
            try {
                startActivity(Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
                })
            } catch (_: Exception) {}
        } else {
            awaitingWakeTts = true
            speakFromService("Efendim?")
        }
    }

    private fun executeInBackground(cmd: String) {
        isBusy = true; stopListenNow()
        JarvisStore.appendChat(this, "user", cmd)
        JarvisV4Router.handleCommand(this, cmd, object : EngineCallback {
            override fun onReply(reply: String, userText: String?, speak: Boolean) {
                uiHandler.post {
                    JarvisStore.appendChat(this@JarvisService, "jarvis", reply)
                    if (speak) speakFromService(reply) else { isBusy = false; scheduleListen(350L) }
                }
            }
            override fun onActionEvent(event: String) {
                uiHandler.post {
                    if (event == "STOP_SENTINEL") stopSelf()
                    else if (event == "OPEN_CAMERA") {
                        try { startActivity(Intent(this@JarvisService, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) } catch (_: Exception) {}
                    }
                }
            }
        })
    }

    private fun speakFromService(text: String) {
        isBusy = true
        uiHandler.post {
            stopListenNow()
            uiHandler.removeCallbacks(ttsTimeoutRunnable)
            if (JarvisStore.getBool(this, "tts_enabled", true) && ttsReady) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "svc_${System.currentTimeMillis()}")
                uiHandler.postDelayed(ttsTimeoutRunnable, (text.length * 80L + 4000L).coerceIn(5000L, 18000L))
            } else {
                finishTts(150L)
            }
        }
    }

    private fun registerSensors() {
        val sm = sensorManager ?: return
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onSensorChanged(ev: SensorEvent) {
        if (!isRunning || isPaused || appInForeground || isBusy) return
        val now = System.currentTimeMillis()
        when (ev.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                if (!JarvisStore.getBool(this, "shake_enabled", true)) return
                val x = ev.values[0] / SensorManager.GRAVITY_EARTH
                val y = ev.values[1] / SensorManager.GRAVITY_EARTH
                val z = ev.values[2] / SensorManager.GRAVITY_EARTH
                if (sqrt(x * x + y * y + z * z) > 2.6f) {
                    if (now - lastShakeTime > 900L) shakeCount = 0
                    if (now - lastShakeTime > 220L) {
                        shakeCount++; lastShakeTime = now
                        if (shakeCount >= 2) { shakeCount = 0; triggerWake("") }
                    }
                }
            }
            Sensor.TYPE_PROXIMITY -> {
                if (!JarvisStore.getBool(this, "proximity_enabled", false)) return
                val isNear = ev.values[0] < ev.sensor.maximumRange * 0.6f
                if (isNear && !lastProxNear) {
                    if (now - lastProxTime > 1200L) proxWaveCount = 0
                    proxWaveCount++; lastProxTime = now
                    if (proxWaveCount >= 2) { proxWaveCount = 0; triggerWake("") }
                }
                lastProxNear = isNear
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        isRunning = false; isPaused = false; awaitingWakeTts = false; currentInstance = null
        JarvisStore.setBool(this, "sentinel_enabled", false)
        uiHandler.removeCallbacks(ttsTimeoutRunnable)
        stopListenNow(); destroyRecognizer()
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        try { sensorManager?.unregisterListener(this) } catch (_: Exception) {}
        tts?.stop(); tts?.shutdown(); toneGen?.release()
        JarvisWidgetProvider.refreshAll(this)
        super.onDestroy()
    }
}
