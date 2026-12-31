package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.CountDownTimer
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_AUTO_LISTEN = "extra_auto_listen"
        const val APP_VERSION_NAME = "4.1"
        const val GITHUB_RELEASES_API = "https://api.github.com/repos/ibrahim2626993/jarvis-android/releases/latest"
        private const val REQ_PERMS = 101
        private const val REQ_CAMERA = 201
        private const val REQ_GALLERY = 202
    }

    data class JarvisTheme(val name: String, val accent: Int, val cardBg: Int, val stroke: Int, val bg: Int)

    private val themes = listOf(
        JarvisTheme("Mark VII", Color.parseColor("#00E5FF"), Color.parseColor("#081426"), Color.parseColor("#154360"), Color.parseColor("#030811")),
        JarvisTheme("Savaş Modu", Color.parseColor("#FF5252"), Color.parseColor("#240B0E"), Color.parseColor("#7A1F28"), Color.parseColor("#120406")),
        JarvisTheme("Gizlilik", Color.parseColor("#B388FF"), Color.parseColor("#170E28"), Color.parseColor("#4D2D82"), Color.parseColor("#0A0614")),
        JarvisTheme("Biyo-Tarama", Color.parseColor("#00E676"), Color.parseColor("#072116"), Color.parseColor("#145E3E"), Color.parseColor("#03100A"))
    )

    enum class JarvisState(val label: String) {
        IDLE("HAZIR"), LISTENING("DİNLİYOR"), THINKING("İŞLENİYOR"), SPEAKING("KONUŞUYOR")
    }

    private val trLocale = Locale("tr", "TR")
    private val uiHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var toneGen: ToneGenerator? = null
    private var currentState = JarvisState.IDLE
    private var activeThemeIdx = 0

    private lateinit var rootLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var reactorView: ArcReactorView
    private lateinit var statusText: TextView
    private lateinit var batteryText: TextView
    private lateinit var sentinelBtn: Button
    private lateinit var chatScroll: ScrollView
    private lateinit var chatContainer: LinearLayout
    private lateinit var inputText: EditText
    private lateinit var micBtn: Button
    private lateinit var sendBtn: Button
    private lateinit var camBtn: Button

    private var pendingAutoListen = false
    private var pendingSentinelStart = false
    private var userManuallyStoppedSpeech = false
    private var pomodoroTimer: CountDownTimer? = null
    private var pomodoroBanner: TextView? = null
    private var approvalBanner: LinearLayout? = null
    private var approvalText: TextView? = null
    private val approvalBridge = object : JarvisApproval.UiBridge {
        override fun onPendingChanged(pending: JarvisApproval.Pending?) {
            updateApprovalBanner(pending)
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            updateBatteryLabel()
            when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> addJarvisReply("Şarj bağlantısı algılandı. Güç hücreleri doluyor.", true)
                Intent.ACTION_BATTERY_LOW -> addJarvisReply("Uyarı: Pil seviyesi kritik düzeye yaklaştı.", true)
            }
        }
    }

    private val engineCallback = object : EngineCallback {
        override fun onReply(reply: String, userText: String?, speak: Boolean) {
            uiHandler.post { addJarvisReply(reply, speak) }
        }
        override fun onActionEvent(event: String) {
            uiHandler.post {
                when {
                    event.startsWith("THEME:") -> {
                        val idx = event.removePrefix("THEME:").toIntOrNull() ?: 0
                        applyTheme(idx)
                    }
                    event == "STOP_SENTINEL" -> {
                        stopService(Intent(this@MainActivity, JarvisService::class.java))
                        refreshSentinelButton()
                    }
                    event == "CLEAR_CHAT" -> {
                        JarvisStore.clearChat(this@MainActivity)
                        renderChatHistory()
                    }
                    event == "OPEN_CAMERA" -> openScanChooser()
            event == "OPEN_PAIR_UI" -> PairingUi.show(this) { msg -> android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show() }
                    event.startsWith("POMODORO:") -> startPomodoro(event.removePrefix("POMODORO:").toIntOrNull() ?: 25)
                    event == "POMODORO_STOP" -> stopPomodoro()
                    event == "BARGE_IN" -> {
                        userManuallyStoppedSpeech = true
                        try { tts?.stop() } catch (_: Exception) { }
                        JarvisLocalLLM.cancelActiveRequest()
                    }
                    event == "OPEN_V4_PANEL" -> JarvisV4UI.showControlCenter(this@MainActivity) { msg -> uiHandler.post { addJarvisReply(msg, true) } }
                    event.startsWith("OPEN_FILE_SEND:") -> JarvisV4UI.launchFileSend(this@MainActivity, event.removePrefix("OPEN_FILE_SEND:"))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemoteToolBridge.wire()
        JarvisActionExecutor.ensureWired()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        activeThemeIdx = JarvisStore.getInt(this, "theme_index", 0).coerceIn(0, themes.lastIndex)
        toneGen = try { ToneGenerator(AudioManager.STREAM_MUSIC, 45) } catch (_: Exception) { null }

        buildUI()
        applyTheme(activeThemeIdx)
        renderChatHistory()
        updateBatteryLabel()
        refreshSentinelButton()

        tts = TextToSpeech(this, this)
        initSpeechRecognizer()
        handleIncomingIntent(intent)
        requestBasicPermissions()
        JarvisHudAudio.play("startup", JarvisStore.getBool(this, "sfx_enabled", true))
        JarvisApproval.uiBridge = approvalBridge
        JarvisAuto.registerRuntime(this)
        JarvisAuto.onSpeakHook = { msg -> uiHandler.post { addJarvisReply(msg, true) } }
        JarvisAgentServer.onSpeakHook = { msg -> uiHandler.post { addJarvisReply(msg, true) } }
        if (JarvisMesh.isLockedAgent(this)) JarvisAgentServer.start(this)
        JarvisEmbeddedEngine.startAsync(this) { msg ->
            if (JarvisEmbeddedEngine.isHealthy()) JarvisLocalLLM.warmUpAsync(this)
            uiHandler.post { addJarvisReply(msg, false) }
        }
        uiHandler.postDelayed({
            JarvisV4UI.promptFirstLaunchModel(this@MainActivity) { msg ->
                uiHandler.post { addJarvisReply(msg, true) }
            }
        }, 900L)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { setIntent(it) }
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val act = intent.action
        if (act == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (shared.isNotEmpty()) uiHandler.postDelayed({ showSharedTextDialog(shared) }, 300L)
            return
        }
        if (intent.getBooleanExtra(JarvisWidgetProvider.EXTRA_OPEN_SCAN, false)) {
            uiHandler.postDelayed({ openScanChooser() }, 350L)
            return
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false) ||
            act == Intent.ACTION_ASSIST || act == Intent.ACTION_VOICE_COMMAND
        ) {
            pendingAutoListen = true
            uiHandler.postDelayed({
                if (pendingAutoListen) {
                    pendingAutoListen = false
                    toggleListening()
                }
            }, 350L)
        }
    }

    override fun onResume() {
        super.onResume()
        JarvisService.setAppForeground(true)
        JarvisWidgetProvider.refreshAll(this)
        updateApprovalBanner(JarvisApproval.getPending())
        refreshSentinelButton()
        updateBatteryLabel()
        renderChatHistory()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(powerReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        JarvisService.setAppForeground(false)
        JarvisWidgetProvider.refreshAll(this)
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) { }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeDp), stroke)
        }

    private fun buildUI() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleText = TextView(this).apply {
            text = "J.A.R.V.I.S. v4.1"
            textSize = 18f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.14f
        }
        statusText = TextView(this).apply {
            text = "● HAZIR"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
        }
        titleCol.addView(titleText)
        titleCol.addView(statusText)

        batteryText = TextView(this).apply {
            text = "--%"
            setTextColor(Color.parseColor("#B3E5FC"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        sentinelBtn = Button(this).apply {
            text = "NÖBET"
            textSize = 11f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                leftMargin = dp(6)
            }
            setOnClickListener { toggleSentinelMode() }
        }

        val settingsBtn = Button(this).apply {
            text = "⚙"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 17f
            background = roundedBg(Color.parseColor("#0B192C"), Color.parseColor("#1B4D70"), 18)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(6) }
            setOnClickListener { openSettingsDialog() }
        }

        topBar.addView(titleCol)
        topBar.addView(batteryText)
        topBar.addView(sentinelBtn)
        topBar.addView(settingsBtn)
        rootLayout.addView(topBar)
        pomodoroBanner = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#FFD740"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#241B05"), Color.parseColor("#FFD740"), 12)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            setOnClickListener { stopPomodoro(); Toast.makeText(this@MainActivity, "Odak sayacı durduruldu.", Toast.LENGTH_SHORT).show() }
        }
        rootLayout.addView(pomodoroBanner)
        approvalBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#2E1408"), Color.parseColor("#FF6E40"), 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            val tv = TextView(this@MainActivity).apply {
                setTextColor(Color.parseColor("#FFD180"))
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }
            approvalText = tv
            addView(tv)
            val btnRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            }
            val okBtn = Button(this@MainActivity).apply {
                text = "ONAYLA"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = roundedBg(Color.parseColor("#14532D"), Color.parseColor("#4ADE80"), 8)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) }
                setOnClickListener { addJarvisReply(JarvisApproval.approveCurrent(), true) }
            }
            val cancelBtn = Button(this@MainActivity).apply {
                text = "İPTAL"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = roundedBg(Color.parseColor("#5C1616"), Color.parseColor("#FF5252"), 8)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) }
                setOnClickListener { addJarvisReply(JarvisApproval.cancelCurrent(), true) }
            }
            btnRow.addView(okBtn)
            btnRow.addView(cancelBtn)
            addView(btnRow)
        }
        rootLayout.addView(approvalBanner)

        reactorView = ArcReactorView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.85f).apply {
                topMargin = dp(6); bottomMargin = dp(6)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                triggerRipple()
                if (currentState == JarvisState.SPEAKING) {
                    userManuallyStoppedSpeech = true
                    tts?.stop()
                    setState(JarvisState.IDLE)
                    uiHandler.postDelayed({ toggleListening() }, 150)
                } else {
                    toggleListening()
                }
            }
        }
        rootLayout.addView(reactorView)

        chatScroll = ScrollView(this).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f).apply {
                bottomMargin = dp(8)
            }
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        chatScroll.addView(chatContainer)
        rootLayout.addView(chatScroll)

        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = listOf(
            "V4 Panel", "İnternette ara", "Cihazları tara", "Dosya gönder", "Ekranı oku", "Otomasyon listele", "5 soru çıkar", "Hava durumu", "25 dk pomodoro", "Panoyu oku", "Kim yazdı", "Yazı tura", "Zar at", "Sabah brifingi", "Uyku protokolü", "Odak protokolü",
            "07:30 alarm kur", "5 dakika sayaç kur", "Feneri aç",
            "Yeni mesajım var mı", "Notlarım", "Durum raporu", "📷 Tara"
        )
        chips.forEach { cmd ->
            val chip = TextView(this).apply {
                text = cmd
                setTextColor(Color.parseColor("#80DEEA"))
                textSize = 11.5f
                background = roundedBg(Color.parseColor("#0B1F36"), Color.parseColor("#1A5276"), 16)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(6)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (cmd == "📷 Tara") openScanChooser() else submitCommand(cmd)
                }
            }
            chipRow.addView(chip)
        }
        chipScroll.addView(chipRow)
        rootLayout.addView(chipScroll)

        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        inputText = EditText(this).apply {
            hint = "Komut yazın veya \"Hey Jarvis\"..."
            setHintTextColor(Color.parseColor("#607D8B"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
            }
        }
        camBtn = Button(this).apply {
            text = "📷"
            textSize = 16f
            background = roundedBg(Color.parseColor("#0A192F"), Color.parseColor("#1B4D70"), 22)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(46)).apply { leftMargin = dp(6) }
            setOnClickListener { openScanChooser() }
        }
        sendBtn = Button(this).apply {
            text = "➤"
            setTextColor(Color.parseColor("#030811"))
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(46)).apply { leftMargin = dp(6) }
            setOnClickListener { sendTyped() }
        }
        micBtn = Button(this).apply {
            text = "🎤"
            textSize = 19f
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply { leftMargin = dp(6) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                toggleListening()
            }
        }
        dock.addView(inputText)
        dock.addView(camBtn)
        dock.addView(sendBtn)
        dock.addView(micBtn)
        rootLayout.addView(dock)

        setContentView(rootLayout)
    }

    private fun applyTheme(index: Int) {
        activeThemeIdx = index.coerceIn(0, themes.lastIndex)
        JarvisStore.setInt(this, "theme_index", activeThemeIdx)
        val t = themes[activeThemeIdx]
        rootLayout.setBackgroundColor(t.bg)
        window.statusBarColor = t.bg
        window.navigationBarColor = t.bg
        titleText.setTextColor(t.accent)
        batteryText.background = roundedBg(t.cardBg, t.stroke, 12)
        chatScroll.background = roundedBg(t.cardBg, t.stroke, 16)
        inputText.background = roundedBg(t.cardBg, t.stroke, 22)
        sendBtn.background = roundedBg(t.accent, t.accent, 22)
        reactorView.accentColor = t.accent
        setState(currentState)
    }

    private fun refreshSentinelButton() {
        val active = JarvisService.isRunning && !JarvisService.isPaused
        sentinelBtn.text = if (active) "● NÖBET" else "NÖBET"
        sentinelBtn.setTextColor(if (active) Color.parseColor("#03100A") else Color.parseColor("#80DEEA"))
        sentinelBtn.background = roundedBg(
            if (active) Color.parseColor("#00E676") else Color.parseColor("#0B192C"),
            if (active) Color.parseColor("#00E676") else Color.parseColor("#1B4D70"),
            14
        )
    }

    private fun toggleSentinelMode() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSentinelStart = true
            requestBasicPermissions()
            return
        }
        if (JarvisService.isRunning) {
            stopService(Intent(this, JarvisService::class.java))
            Toast.makeText(this, "Nöbet Modu kapatıldı.", Toast.LENGTH_SHORT).show()
        } else {
            val i = Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_START)
            startForegroundService(i)
            Toast.makeText(this, "Nöbet Modu aktif: \"Jarvis\" veya \"Hey Jarvis\" deyin.", Toast.LENGTH_LONG).show()
        }
        uiHandler.postDelayed({ refreshSentinelButton() }, 250)
    }

    private fun requestBasicPermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.RECORD_AUDIO)
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req == REQ_PERMS && pendingSentinelStart &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            pendingSentinelStart = false
            toggleSentinelMode()
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = trLocale
            applyTtsSettings()
            ttsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) { setState(JarvisState.SPEAKING) }
                override fun onDone(id: String?) {
                    setState(JarvisState.IDLE)
                    if (!userManuallyStoppedSpeech && JarvisStore.getBool(this@MainActivity, "hands_free", false)) {
                        uiHandler.postDelayed({ if (currentState == JarvisState.IDLE) toggleListening() }, 450)
                    }
                    userManuallyStoppedSpeech = false
                }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { setState(JarvisState.IDLE) }
            })
            uiHandler.post { maybeMorningBriefing() }
        }
    }

    private fun applyTtsSettings() {
        tts?.setSpeechRate(JarvisStore.getFloat(this, "tts_rate", 1.03f))
        tts?.setPitch(JarvisStore.getFloat(this, "tts_pitch", 0.95f))
        val vName = JarvisStore.getString(this, "tts_voice")
        if (vName.isNotBlank()) {
            tts?.voices?.firstOrNull { it.name == vName }?.let { tts?.voice = it }
        }
    }

    private fun maybeMorningBriefing() {
        val today = SimpleDateFormat("yyyy-MM-dd", trLocale).format(Date())
        if (JarvisStore.getString(this, "last_briefing_day") != today) {
            JarvisStore.setString(this, "last_briefing_day", today)
            JarvisV3Router.buildBriefingV3(this) { brief -> addJarvisReply(brief, true) }
        }
    }

    private fun initSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) {
                    setState(JarvisState.LISTENING)
                    if (JarvisStore.getBool(this@MainActivity, "sfx_enabled", true)) {
                        JarvisHudAudio.play("listen", JarvisStore.getBool(this@MainActivity, "sfx_enabled", true))
                    }
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rms: Float) { reactorView.audioLevel = ((rms + 2f) / 12f).coerceIn(0f, 1f) }
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() { reactorView.audioLevel = 0f; setState(JarvisState.THINKING) }
                override fun onError(err: Int) {
                    reactorView.audioLevel = 0f
                    setState(JarvisState.IDLE)
                }
                override fun onResults(results: Bundle?) {
                    reactorView.audioLevel = 0f
                    val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                    if (!heard.isNullOrEmpty()) submitCommand(heard) else setState(JarvisState.IDLE)
                }
                override fun onPartialResults(p: Bundle?) {}
                override fun onEvent(e: Int, b: Bundle?) {}
            })
        }
    }

    private fun toggleListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestBasicPermissions(); return
        }
        if (currentState == JarvisState.LISTENING) {
            speechRecognizer?.stopListening(); setState(JarvisState.IDLE); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Ses tanıma servisi bulunamadı.", Toast.LENGTH_LONG).show(); return
        }
        userManuallyStoppedSpeech = true
        tts?.stop()
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.startListening(i)
        } catch (_: Exception) {
            initSpeechRecognizer()
            speechRecognizer?.startListening(i)
        }
    }

    private fun setState(state: JarvisState) {
        currentState = state
        val t = themes[activeThemeIdx]
        val stateColor = when (state) {
            JarvisState.IDLE -> t.accent
            JarvisState.LISTENING -> Color.parseColor("#FF5252")
            JarvisState.THINKING -> Color.parseColor("#FFD740")
            JarvisState.SPEAKING -> Color.parseColor("#00E676")
        }
        uiHandler.post {
            reactorView.state = state
            reactorView.activeColor = stateColor
            statusText.text = "● ${state.label}"
            statusText.setTextColor(stateColor)
            val micFill = if (state == JarvisState.LISTENING) Color.parseColor("#B71C1C") else t.cardBg
            micBtn.background = roundedBg(micFill, stateColor, 26, 2)
        }
    }

    private fun sendTyped() {
        val txt = inputText.text.toString().trim()
        if (txt.isNotEmpty()) {
            inputText.setText("")
            submitCommand(txt)
        }
    }

    private fun submitCommand(raw: String) {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return
        val wake = JarvisStore.matchWakeWord(this, cleaned)
        val effective = if (wake != null && wake.commandAfter.isNotBlank()) wake.commandAfter else cleaned
        JarvisStore.appendChat(this, "user", cleaned)
        renderChatHistory()
        setState(JarvisState.THINKING)
        if (wake != null && wake.commandAfter.isBlank()) {
            addJarvisReply("Efendim, sizi dinliyorum.", true)
            return
        }
        JarvisLocalLLM.cancelActiveRequest()
        try { tts?.stop() } catch (_: Exception) { }
        JarvisV4Router.handleCommand(this, effective, engineCallback)
    }

    private fun addJarvisReply(reply: String, speak: Boolean) {
        updateBatteryLabel()
        JarvisStore.appendChat(this, "jarvis", reply)
        renderChatHistory()
        if (speak && JarvisStore.getBool(this, "tts_enabled", true) && ttsReady) {
            userManuallyStoppedSpeech = false
            setState(JarvisState.SPEAKING)
            tts?.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "ui_${System.currentTimeMillis()}")
        } else {
            setState(JarvisState.IDLE)
        }
    }

    private fun renderChatHistory() {
        chatContainer.removeAllViews()
        val msgs = JarvisStore.getChat(this)
        val t = themes[activeThemeIdx]
        if (msgs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Sistemler çevrimiçi.\n\"Hey Jarvis\" diyerek, reaktöre dokunarak veya alttan yazarak başlayabilirsiniz."
                setTextColor(Color.parseColor("#B0BEC5"))
                textSize = 13.5f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(24), dp(12), dp(12))
            }
            chatContainer.addView(empty)
            return
        }
        msgs.forEach { m ->
            val isUser = m.role == "user"
            val row = LinearLayout(this).apply {
                gravity = if (isUser) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            val bubble = TextView(this).apply {
                text = m.text
                textSize = 13.5f
                setTextColor(if (isUser) Color.WHITE else Color.parseColor("#E3F2FD"))
                background = roundedBg(
                    if (isUser) Color.parseColor("#16324F") else t.bg,
                    if (isUser) Color.parseColor("#29628A") else t.accent,
                    14
                )
                setPadding(dp(12), dp(8), dp(12), dp(8))
                maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Mesaj")
                        .setItems(arrayOf("Kopyala", "Notlara Kaydet", "Sesli Oku")) { _, w ->
                            when (w) {
                                0 -> {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("JARVIS", m.text))
                                    Toast.makeText(this@MainActivity, "Kopyalandı.", Toast.LENGTH_SHORT).show()
                                }
                                1 -> { JarvisStore.addNote(this@MainActivity, m.text); Toast.makeText(this@MainActivity, "Notlara kaydedildi.", Toast.LENGTH_SHORT).show() }
                                2 -> if (ttsReady) { setState(JarvisState.SPEAKING); tts?.speak(m.text, TextToSpeech.QUEUE_FLUSH, null, "rep_${System.currentTimeMillis()}") }
                            }
                        }.show()
                    true
                }
                if (!isUser) {
                    setOnClickListener {
                        if (ttsReady) {
                            setState(JarvisState.SPEAKING)
                            tts?.speak(m.text, TextToSpeech.QUEUE_FLUSH, null, "rep_${System.currentTimeMillis()}")
                        }
                    }
                }
            }
            row.addView(bubble)
            chatContainer.addView(row)
        }
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updateBatteryLabel() {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        batteryText.text = "${if (bm.isCharging) "⚡" else "🔋"} $pct%"
    }

    private fun openScanChooser() {
        AlertDialog.Builder(this)
            .setTitle("Tarama Modu")
            .setItems(arrayOf("Kameradan Hızlı Çekim", "Galeriden Görsel Seç (Yüksek Netlik)")) { _, which ->
                if (which == 0) {
                    try {
                        startActivityForResult(Intent(MediaStore.ACTION_IMAGE_CAPTURE), REQ_CAMERA)
                    } catch (_: Exception) {
                        Toast.makeText(this, "Kamera açılamadı.", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    try {
                        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                        startActivityForResult(Intent.createChooser(i, "Görsel Seç"), REQ_GALLERY)
                    } catch (_: Exception) {
                        Toast.makeText(this, "Galeri açılamadı.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (JarvisV4UI.handleActivityResult(this, requestCode, resultCode, data) { msg -> uiHandler.post { addJarvisReply(msg, true) } }) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val bmp: Bitmap? = when (requestCode) {
            REQ_CAMERA -> {
                @Suppress("DEPRECATION")
                data.extras?.get("data") as? Bitmap
            }
            REQ_GALLERY -> {
                val uri: Uri = data.data ?: return
                try {
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                } catch (_: Exception) { null }
            }
            else -> null
        }
        if (bmp != null) {
            JarvisStore.appendChat(this, "user", "📷 Görsel tarama gönderildi")
            renderChatHistory()
            setState(JarvisState.THINKING)
            JarvisEngine.askGeminiVision(
                this, bmp,
                "Bu görüntüde ne var? Kısa, net ve J.A.R.V.I.S. tarzında Türkçe açıkla. Metin veya soru varsa özetle ya da çöz.",
                engineCallback
            )
        }
    }
    private fun openSettingsDialog() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        scroll.addView(box)

        fun label(s: String) = TextView(this).apply {
            text = s
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(2))
        }

        val wakeInput = EditText(this).apply {
            setText(JarvisStore.getWakeWordsRaw(this@MainActivity))
        }
        val nameInput = EditText(this).apply {
            hint = "Adınız (ör. İbrahim)"
            setText(JarvisStore.getUserName(this@MainActivity))
        }
        val keyInput = EditText(this).apply {
            hint = "AIza..."
            setText(JarvisStore.getString(this@MainActivity, "gemini_key"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val modelInput = EditText(this).apply {
            setText(JarvisStore.getString(this@MainActivity, "gemini_model", "gemini-2.5-flash"))
        }

        val ttsCheck = CheckBox(this).apply {
            text = "Sesli yanıt (Türkçe TTS)"
            isChecked = JarvisStore.getBool(this@MainActivity, "tts_enabled", true)
        }
        val sfxCheck = CheckBox(this).apply {
            text = "Uyandırma bip sesi efekti"
            isChecked = JarvisStore.getBool(this@MainActivity, "sfx_enabled", true)
        }
        val handsFreeCheck = CheckBox(this).apply {
            text = "Eller serbest (cevap sonrası otomatik dinle)"
            isChecked = JarvisStore.getBool(this@MainActivity, "hands_free", false)
        }
        val screenOnlyCheck = CheckBox(this).apply {
            text = "Nöbet: sadece ekran açık/şarjdayken dinle"
            isChecked = JarvisStore.getBool(this@MainActivity, "sentinel_screen_only", true)
        }
        val shakeCheck = CheckBox(this).apply {
            text = "2x sallayarak uyandır"
            isChecked = JarvisStore.getBool(this@MainActivity, "shake_enabled", true)
        }
        val proxCheck = CheckBox(this).apply {
            text = "2x el sallayarak uyandır (yakınlık sensörü)"
            isChecked = JarvisStore.getBool(this@MainActivity, "proximity_enabled", false)
        }
        val muteBeepCheck = CheckBox(this).apply {
            text = "Nöbet: sessiz yeniden başlatma (deneysel)"
            isChecked = JarvisStore.getBool(this@MainActivity, "mute_beep_enabled", false)
        }

        val rateBar = SeekBar(this).apply {
            max = 100
            progress = ((JarvisStore.getFloat(this@MainActivity, "tts_rate", 1.03f) - 0.6f) * 100f)
                .toInt().coerceIn(0, 100)
        }

        val trVoices = try {
            tts?.voices?.filter { it.locale?.language == "tr" }?.sortedBy { it.name }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val voiceNames = listOf("Varsayılan") + trVoices.map { it.name }
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, voiceNames)
            val saved = JarvisStore.getString(this@MainActivity, "tts_voice")
            setSelection(voiceNames.indexOf(saved).coerceAtLeast(0))
        }

        val personas = JarvisLocalAI.Persona.values()
        val personaSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, personas.map { it.label })
            setSelection(personas.indexOf(JarvisLocalAI.getPersona(this@MainActivity)).coerceAtLeast(0))
        }
        val cityInput = EditText(this).apply { hint = "Ör. İstanbul"; setText(JarvisWeather.getCity(this@MainActivity)) }
        val pcUrlInput = EditText(this).apply { hint = "http://192.168.1.50:8765"; setText(JarvisBridge.getPcUrl(this@MainActivity)) }
        val pcTokInput = EditText(this).apply { hint = "jarvis123"; setText(JarvisBridge.getPcToken(this@MainActivity)) }
        val ollamaUrlInput = EditText(this).apply { hint = "http://192.168.1.50:11434 (İsteğe Bağlı)"; setText(JarvisBridge.getOllamaUrl(this@MainActivity)) }
        val ollamaModelInput = EditText(this).apply { hint = "qwen2.5:3b"; setText(JarvisBridge.getOllamaModel(this@MainActivity)) }

        val themeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, themes.map { it.name })
            setSelection(activeThemeIdx)
        }

        box.addView(label("Çoklu Uyandırma Kelimeleri (virgülle ayır):"))
        box.addView(wakeInput)
        box.addView(label("Size Nasıl Hitap Etsin?:"))
        box.addView(nameInput)
        box.addView(label("Gemini API Anahtarı (İsteğe Bağlı - Görsel/Bulut):"))
        box.addView(keyInput)
        box.addView(label("Gemini Model:"))
        box.addView(modelInput)
        box.addView(Button(this@MainActivity).apply {
            text = "V4 Kontrol Merkezi (LLM / Cihazlar / Beyin / Otomasyon)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#103242"), Color.parseColor("#22E5FF"), 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
            setOnClickListener {
                JarvisV4UI.showControlCenter(this@MainActivity) { msg ->
                    uiHandler.post { addJarvisReply(msg, true) }
                }
            }
        })
        box.addView(label("Kişilik Modu:"))
        box.addView(personaSpinner)
        box.addView(label("Hava Durumu Şehri (Ücretsiz Open-Meteo):"))
        box.addView(cityInput)
        box.addView(label("Pardus PC Köprü Adresi:"))
        box.addView(pcUrlInput)
        box.addView(label("Pardus PC Anahtarı (Token):"))
        box.addView(pcTokInput)
        box.addView(label("Yerel Ollama Adresi (İsteğe Bağlı):"))
        box.addView(ollamaUrlInput)
        box.addView(label("Ollama Modeli:"))
        box.addView(ollamaModelInput)
        box.addView(label("HUD Teması:"))
        box.addView(themeSpinner)
        box.addView(label("Türkçe TTS Sesi:"))
        box.addView(voiceSpinner)
        box.addView(label("Konuşma Hızı:"))
        box.addView(rateBar)
        box.addView(ttsCheck)
        box.addView(sfxCheck)
        box.addView(handsFreeCheck)
        box.addView(screenOnlyCheck)
        box.addView(shakeCheck)
        box.addView(proxCheck)
        box.addView(muteBeepCheck)

        fun actionBtn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        }

        box.addView(label("Kısayollar & Sistem İzinleri:"))
        box.addView(actionBtn("Yüzen Mini Baloncuk Aç / Kapat") {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else if (JarvisOverlayService.isRunning) {
                stopService(Intent(this, JarvisOverlayService::class.java))
                Toast.makeText(this, "Mini baloncuk kapatıldı.", Toast.LENGTH_SHORT).show()
            } else {
                startService(Intent(this, JarvisOverlayService::class.java))
                Toast.makeText(this, "Mini baloncuk açıldı (kapatmak için basılı tut).", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(actionBtn("Varsayılan Asistan Olarak Seç") {
            try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } catch (_: Exception) { }
        })
        box.addView(actionBtn("Bildirim Okuyucu İzni") {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Exception) { }
        })
        box.addView(actionBtn("Pil Optimizasyonunu Kapat (Nöbet için)") {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { }
        })
        box.addView(actionBtn("Protokolleri Yönet") { openProtocolsDialog() })
        box.addView(actionBtn("Sohbet & Hafızayı Temizle") {
            JarvisStore.clearChat(this)
            JarvisStore.clearMemories(this)
            renderChatHistory()
            Toast.makeText(this, "Temizlendi.", Toast.LENGTH_SHORT).show()
        })
        box.addView(actionBtn("Yerel AI Hafızasını Temizle (${JarvisLocalAI.getMemories(this).size} kayıt)") {
            JarvisLocalAI.clearMemories(this)
            Toast.makeText(this, "Yerel AI hafızası temizlendi.", Toast.LENGTH_SHORT).show()
        })
        box.addView(actionBtn("GitHub'dan Güncelleme Kontrol Et") { checkForUpdate() })

        AlertDialog.Builder(this)
            .setTitle("J.A.R.V.I.S. V4 Ayarları")
            .setView(scroll)
            .setPositiveButton("Kaydet") { _, _ ->
                JarvisStore.setWakeWordsRaw(this, wakeInput.text.toString())
                JarvisStore.setUserName(this, nameInput.text.toString())
                JarvisStore.setString(this, "gemini_key", keyInput.text.toString().trim())
                JarvisStore.setString(this, "gemini_model", modelInput.text.toString().trim().ifBlank { "gemini-2.5-flash" })
                JarvisLocalAI.setPersona(this, personas[personaSpinner.selectedItemPosition])
                JarvisWeather.setCity(this, cityInput.text.toString())
                JarvisBridge.setPcUrl(this, pcUrlInput.text.toString())
                JarvisBridge.setPcToken(this, pcTokInput.text.toString())
                JarvisBridge.setOllamaUrl(this, ollamaUrlInput.text.toString())
                JarvisBridge.setOllamaModel(this, ollamaModelInput.text.toString())
                JarvisStore.setBool(this, "tts_enabled", ttsCheck.isChecked)
                JarvisStore.setBool(this, "sfx_enabled", sfxCheck.isChecked)
                JarvisStore.setBool(this, "hands_free", handsFreeCheck.isChecked)
                JarvisStore.setBool(this, "sentinel_screen_only", screenOnlyCheck.isChecked)
                JarvisStore.setBool(this, "shake_enabled", shakeCheck.isChecked)
                JarvisStore.setBool(this, "proximity_enabled", proxCheck.isChecked)
                JarvisStore.setBool(this, "mute_beep_enabled", muteBeepCheck.isChecked)
                JarvisStore.setFloat(this, "tts_rate", 0.6f + rateBar.progress / 100f)
                val chosenVoice = if (voiceSpinner.selectedItemPosition == 0) "" else voiceSpinner.selectedItem.toString()
                JarvisStore.setString(this, "tts_voice", chosenVoice)
                applyTheme(themeSpinner.selectedItemPosition)
                applyTtsSettings()
                Toast.makeText(this, "Ayarlar kaydedildi.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun updateApprovalBanner(pending: JarvisApproval.Pending?) {
        if (pending == null) {
            approvalBanner?.visibility = View.GONE
            return
        }
        approvalText?.text = "ONAY BEKLENİYOR: ${pending.title}" +
            (if (pending.detail.isNotBlank()) "\n${pending.detail}" else "") +
            "\nDokunun veya sesle 'onaylıyorum' / 'iptal' deyin."
        approvalBanner?.visibility = View.VISIBLE
    }

    private fun openProtocolsDialog() {
        val list = JarvisStore.getProtocols(this)
        val names = list.map { "${it.name} (${it.commands.size} komut)" } + listOf("+ Yeni Protokol Ekle")
        AlertDialog.Builder(this)
            .setTitle("Protokoller")
            .setItems(names.toTypedArray()) { _, which ->
                if (which == list.size) {
                    val b = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(18), dp(12), dp(18), dp(4))
                    }
                    val nIn = EditText(this).apply { hint = "Protokol adı (ör. ders modu)" }
                    val cIn = EditText(this).apply { hint = "Komutlar (virgülle: sessize al, 40 dakika sayaç kur)" }
                    b.addView(nIn)
                    b.addView(cIn)
                    AlertDialog.Builder(this)
                        .setTitle("Yeni Protokol")
                        .setView(b)
                        .setPositiveButton("Ekle") { _, _ ->
                            JarvisStore.addProtocol(this, nIn.text.toString(), cIn.text.toString().split(","))
                            Toast.makeText(this, "Protokol kaydedildi.", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("İptal", null)
                        .show()
                } else {
                    val chosen = list[which]
                    AlertDialog.Builder(this)
                        .setTitle(chosen.name)
                        .setMessage(chosen.commands.joinToString("\n• ", prefix = "• "))
                        .setPositiveButton("Çalıştır") { _, _ -> JarvisEngine.executeProtocol(this, chosen, engineCallback) }
                        .setNeutralButton("Sil") { _, _ -> JarvisStore.deleteProtocol(this, chosen.name) }
                        .setNegativeButton("Geri", null)
                        .show()
                }
            }.show()
    }

    private fun checkForUpdate() {
        Toast.makeText(this, "Sürüm kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val conn = (URL(GITHUB_RELEASES_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    uiHandler.post { Toast.makeText(this, "Yayın bulunamadı (HTTP $code).", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                val raw = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val json = JSONObject(raw)
                val name = json.optString("name", json.optString("tag_name"))
                val body = json.optString("body", "")
                val assets = json.optJSONArray("assets")
                val apkUrl = if (assets != null && assets.length() > 0) {
                    assets.getJSONObject(0).optString("browser_download_url", "")
                } else {
                    json.optString("html_url", "")
                }
                uiHandler.post {
                    AlertDialog.Builder(this)
                        .setTitle("Son Yayın: $name")
                        .setMessage("Kurulu sürüm: v$APP_VERSION_NAME\n\n$body")
                        .setPositiveButton("APK İndir") { _, _ ->
                            if (apkUrl.isNotBlank()) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
                        }
                        .setNegativeButton("Kapat", null)
                        .show()
                }
            } catch (e: Exception) {
                uiHandler.post { Toast.makeText(this, "Kontrol başarısız: ${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        speechRecognizer?.destroy()
        pomodoroTimer?.cancel()
        if (JarvisApproval.uiBridge === approvalBridge) JarvisApproval.uiBridge = null
        if (isFinishing) JarvisEmbeddedEngine.stop()
        toneGen?.release()
        super.onDestroy()
    }

    private fun startPomodoro(mins: Int) {
        pomodoroTimer?.cancel()
        pomodoroBanner?.visibility = View.VISIBLE
        pomodoroTimer = object : CountDownTimer(mins * 60_000L, 1000L) {
            override fun onTick(left: Long) {
                val s = left / 1000L
                pomodoroBanner?.text = String.format(trLocale, "⏱ ODAK SAYACI: %02d:%02d  (Durdurmak için dokun)", s / 60L, s % 60L)
            }
            override fun onFinish() {
                pomodoroBanner?.visibility = View.GONE
                pomodoroTimer = null
                JarvisHudAudio.play("done", JarvisStore.getBool(this@MainActivity, "sfx_enabled", true))
                JarvisVibrate.pulse(this@MainActivity, 500)
                addJarvisReply("Odak süresi tamamlandı! Kısa bir mola verebilirsiniz.", true)
            }
        }.start()
    }

    private fun stopPomodoro() {
        pomodoroTimer?.cancel()
        pomodoroTimer = null
        pomodoroBanner?.visibility = View.GONE
    }

    private fun showSharedTextDialog(shared: String) {
        AlertDialog.Builder(this)
            .setTitle("Paylaşılan Metin")
            .setItems(arrayOf("Özetle", "Çevir", "Notlara Kaydet", "Komut Olarak Gönder")) { _, w ->
                when (w) {
                    0 -> {
                        JarvisStore.appendChat(this, "user", "Paylaşılan metni özetle")
                        renderChatHistory(); setState(JarvisState.THINKING)
                        val sents = shared.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
                        val localSum = if (sents.size <= 2) "Kısa metin: ${shared.take(300)}" else "Yerel özet: ${sents.take(2).joinToString(" ")}"
                        JarvisV3Router.handleAiText(this, "Şu metni Türkçe kısa ve maddeli özetle:\n$shared", localSum, engineCallback)
                    }
                    1 -> {
                        JarvisStore.appendChat(this, "user", "Paylaşılan metni çevir")
                        renderChatHistory(); setState(JarvisState.THINKING)
                        JarvisV3Router.handleAiText(this, "Şu metni Türkçe ise İngilizceye, başka dildeyse Türkçeye çevir:\n$shared",
                            "Çevrimdışı modda çeviri için isteğe bağlı Ollama veya Gemini bağlantısı gerekiyor.", engineCallback)
                    }
                    2 -> { JarvisStore.addNote(this, shared); addJarvisReply("Paylaşılan metin notlara kaydedildi.", true) }
                    3 -> submitCommand(shared)
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }
    class ArcReactorView(context: Context) : View(context) {
        var state: JarvisState = JarvisState.IDLE
        var accentColor: Int = Color.parseColor("#00E5FF")
        var activeColor: Int = Color.parseColor("#00E5FF")
        var audioLevel: Float = 0f

        private var angle = 0f
        private var rippleR = 0f
        private var rippleAlpha = 0
        private var cx = 0f
        private var cy = 0f
        private var baseR = 90f

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val rectOuter = RectF()
        private val rectMid = RectF()
        private val rectInner = RectF()

        fun triggerRipple() {
            rippleR = baseR * 0.28f
            rippleAlpha = 200
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            cx = w / 2f
            cy = h / 2f
            baseR = (minOf(w, h) * 0.43f).coerceAtLeast(50f)
            rectOuter.set(cx - baseR, cy - baseR, cx + baseR, cy + baseR)
            rectMid.set(cx - baseR * 0.77f, cy - baseR * 0.77f, cx + baseR * 0.77f, cy + baseR * 0.77f)
            rectInner.set(cx - baseR * 0.54f, cy - baseR * 0.54f, cx + baseR * 0.54f, cy + baseR * 0.54f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val color = activeColor
            val speed = when (state) {
                JarvisState.IDLE -> 0.85f
                JarvisState.LISTENING -> 2.5f
                JarvisState.THINKING -> 4.3f
                JarvisState.SPEAKING -> 1.9f
            }
            angle = (angle + speed) % 360f
            val pulse = 1f + sin(angle * PI / 30.0).toFloat() * 0.04f + audioLevel * 0.16f

            fillPaint.shader = RadialGradient(
                cx, cy, baseR * 1.15f * pulse,
                intArrayOf(color and 0x55FFFFFF, color and 0x18FFFFFF, Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, baseR * 1.15f * pulse, fillPaint)
            fillPaint.shader = null

            ringPaint.color = color
            ringPaint.alpha = 190
            ringPaint.strokeWidth = 6f
            canvas.drawArc(rectOuter, angle, 74f, false, ringPaint)
            canvas.drawArc(rectOuter, angle + 120f, 74f, false, ringPaint)
            canvas.drawArc(rectOuter, angle + 240f, 74f, false, ringPaint)

            tickPaint.color = color
            tickPaint.strokeWidth = 3f
            for (i in 0 until 36) {
                val aRad = ((i * 10f) - angle * 0.5f) * PI / 180.0
                val r1 = baseR * 0.86f
                val r2 = if (i % 3 == 0) baseR * 0.94f else baseR * 0.90f
                tickPaint.alpha = if (i % 3 == 0) 225 else 95
                canvas.drawLine(
                    cx + (cos(aRad) * r1).toFloat(), cy + (sin(aRad) * r1).toFloat(),
                    cx + (cos(aRad) * r2).toFloat(), cy + (sin(aRad) * r2).toFloat(), tickPaint
                )
            }

            ringPaint.alpha = 215
            ringPaint.strokeWidth = 8f
            for (i in 0 until 4) canvas.drawArc(rectMid, -angle * 1.45f + i * 90f, 50f, false, ringPaint)

            ringPaint.alpha = 145
            ringPaint.strokeWidth = 4f
            canvas.drawArc(rectInner, angle * 2.1f, 230f, false, ringPaint)

            val coreR = baseR * 0.28f * pulse
            fillPaint.color = color
            fillPaint.alpha = 95
            canvas.drawCircle(cx, cy, coreR * 1.28f, fillPaint)
            fillPaint.alpha = 230
            canvas.drawCircle(cx, cy, coreR * 0.82f, fillPaint)
            fillPaint.color = Color.WHITE
            fillPaint.alpha = 240
            canvas.drawCircle(cx, cy, coreR * 0.42f, fillPaint)

            if (rippleAlpha > 0) {
                ringPaint.color = color
                ringPaint.alpha = rippleAlpha
                ringPaint.strokeWidth = 4f
                canvas.drawCircle(cx, cy, rippleR, ringPaint)
                rippleR += baseR * 0.05f
                rippleAlpha = (rippleAlpha - 8).coerceAtLeast(0)
            }
            postInvalidateOnAnimation()
        }
    }
}
