package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    enum class JarvisState(val label: String, val color: Int) {
        IDLE("HAZIR", Color.parseColor("#00E5FF")),
        LISTENING("DİNLİYOR", Color.parseColor("#FF5252")),
        THINKING("İŞLENİYOR", Color.parseColor("#FFD740")),
        SPEAKING("KONUŞUYOR", Color.parseColor("#00E676"))
    }

    private val trLocale = Locale("tr", "TR")
    private val uiHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE) }

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var toneGen: ToneGenerator? = null
    private var torchOn = false
    private var currentState = JarvisState.IDLE

    private lateinit var reactorView: ArcReactorView
    private lateinit var statusText: TextView
    private lateinit var batteryText: TextView
    private lateinit var responseText: TextView
    private lateinit var inputText: EditText
    private lateinit var micBtn: Button

    private val reqAudio = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#030811")
        window.navigationBarColor = Color.parseColor("#050D1A")

        toneGen = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 45)
        } catch (_: Exception) {
            null
        }

        buildUI()
        tts = TextToSpeech(this, this)
        initSpeechRecognizer()
        updateBatteryLabel()
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeDp), stroke)
        }
    }

    private fun buildUI() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#030811"))
            setPadding(dp(16), dp(14), dp(16), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Üst durum çubuğu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val title = TextView(this).apply {
            text = "J.A.R.V.I.S."
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 20f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.16f
        }

        statusText = TextView(this).apply {
            text = "● HAZIR"
            setTextColor(JarvisState.IDLE.color)
            textSize = 12f
            typeface = Typeface.MONOSPACE
        }

        titleCol.addView(title)
        titleCol.addView(statusText)

        batteryText = TextView(this).apply {
            text = "--%"
            setTextColor(Color.parseColor("#90CAF9"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg(Color.parseColor("#0B192C"), Color.parseColor("#1B4D70"), 14)
        }

        val settingsBtn = Button(this).apply {
            text = "⚙"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 18f
            background = roundedBg(Color.parseColor("#0B192C"), Color.parseColor("#1B4D70"), 18)
            val lp = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                leftMargin = dp(8)
            }
            layoutParams = lp
            setOnClickListener { openSettingsDialog() }
        }

        topBar.addView(titleCol)
        topBar.addView(batteryText)
        topBar.addView(settingsBtn)
        root.addView(topBar)

        // Arc Reactor
        reactorView = ArcReactorView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                toggleListening()
            }
        }
        root.addView(reactorView)

        // Yanıt kartı
        val cardScroll = ScrollView(this).apply {
            background = roundedBg(Color.parseColor("#081426"), Color.parseColor("#154360"), 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(138)
            ).apply {
                bottomMargin = dp(10)
            }
        }

        responseText = TextView(this).apply {
            text = "Sistemler çevrimiçi, efendim.\nReaktöre veya mikrofona dokunup doğrudan alarm, sayaç, fener, ses ya da uygulama komutu verebilirsiniz."
            setTextColor(Color.parseColor("#E3F2FD"))
            textSize = 14.5f
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        cardScroll.addView(responseText)
        root.addView(cardScroll)

        // Hızlı test çipleri
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val quickCommands = listOf(
            "07:30 alarm kur",
            "5 dakika sayaç kur",
            "Feneri aç",
            "Pil durumu",
            "Alarmları göster",
            "YouTube aç"
        )

        quickCommands.forEach { cmd ->
            val chip = TextView(this).apply {
                text = cmd
                setTextColor(Color.parseColor("#80DEEA"))
                textSize = 12f
                background = roundedBg(Color.parseColor("#0B1F36"), Color.parseColor("#1A5276"), 16)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    handleCommand(cmd)
                }
            }
            chipRow.addView(chip)
        }

        chipScroll.addView(chipRow)
        root.addView(chipScroll)

        // Alt giriş & mikrofon çubuğu
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        inputText = EditText(this).apply {
            hint = "Komut yazın (ör. 07:30 alarm kur)"
            setHintTextColor(Color.parseColor("#546E7A"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = roundedBg(Color.parseColor("#0A192F"), Color.parseColor("#1B4D70"), 22)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendTypedCommand()
                    true
                } else false
            }
        }

        val sendBtn = Button(this).apply {
            text = "➤"
            setTextColor(Color.parseColor("#030811"))
            textSize = 16f
            background = roundedBg(Color.parseColor("#00B8D4"), Color.parseColor("#00E5FF"), 24)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                leftMargin = dp(8)
            }
            setOnClickListener { sendTypedCommand() }
        }

        micBtn = Button(this).apply {
            text = "🎤"
            textSize = 20f
            background = roundedBg(Color.parseColor("#006064"), Color.parseColor("#00E5FF"), 28, 2)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply {
                leftMargin = dp(8)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                toggleListening()
            }
        }

        dock.addView(inputText)
        dock.addView(sendBtn)
        dock.addView(micBtn)
        root.addView(dock)

        setContentView(root)
    }

    private fun sendTypedCommand() {
        val text = inputText.text.toString().trim()
        if (text.isNotEmpty()) {
            inputText.setText("")
            handleCommand(text)
        }
    }

    private fun setState(state: JarvisState) {
        currentState = state
        uiHandler.post {
            reactorView.state = state
            statusText.text = "● ${state.label}"
            statusText.setTextColor(state.color)
            val micBg = if (state == JarvisState.LISTENING) Color.parseColor("#B71C1C") else Color.parseColor("#006064")
            micBtn.background = roundedBg(micBg, state.color, 28, 2)
        }
    }

    private fun playChime(type: Int) {
        try {
            toneGen?.startTone(type, 110)
        } catch (_: Exception) { }
    }

    private fun updateBatteryLabel() {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val icon = if (bm.isCharging) "⚡" else "🔋"
        batteryText.text = "$icon $pct%"
    }

    // ---------- SES TANIMA & KONUŞMA ----------

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = trLocale
            tts?.setSpeechRate(1.03f)
            tts?.setPitch(0.95f)
            ttsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    setState(JarvisState.SPEAKING)
                }

                override fun onDone(utteranceId: String?) {
                    setState(JarvisState.IDLE)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    setState(JarvisState.IDLE)
                }
            })
        }
    }

    private fun initSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    setState(JarvisState.LISTENING)
                    playChime(ToneGenerator.TONE_PROP_BEEP)
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    reactorView.audioLevel = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    reactorView.audioLevel = 0f
                    setState(JarvisState.THINKING)
                }

                override fun onError(error: Int) {
                    reactorView.audioLevel = 0f
                    setState(JarvisState.IDLE)
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        responseText.text = "Ses algılanmadı, efendim. Tekrar dokunup söyleyebilirsiniz."
                    } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        responseText.text = "Mikrofon izni verilmedi."
                    }
                }

                override fun onResults(results: Bundle?) {
                    reactorView.audioLevel = 0f
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val heard = matches?.firstOrNull()?.trim()
                    if (!heard.isNullOrEmpty()) {
                        handleCommand(heard)
                    } else {
                        setState(JarvisState.IDLE)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!partial.isNullOrEmpty()) {
                        responseText.text = "Siz: \"$partial\""
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun toggleListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), reqAudio)
            return
        }
        if (currentState == JarvisState.LISTENING) {
            speechRecognizer?.stopListening()
            setState(JarvisState.IDLE)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Cihazda ses tanıma servisi bulunamadı.", Toast.LENGTH_LONG).show()
            return
        }
        tts?.stop()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            initSpeechRecognizer()
            speechRecognizer?.startListening(intent)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqAudio && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            toggleListening()
        } else {
            respond("Mikrofon izni olmadan sesinizi duyamam, efendim.")
        }
    }

    private fun respond(reply: String, userSaid: String? = null) {
        uiHandler.post {
            updateBatteryLabel()
            val header = if (!userSaid.isNullOrEmpty()) "Siz: \"$userSaid\"\n\n" else ""
            responseText.text = "${header}J.A.R.V.I.S.: $reply"
            val ttsEnabled = prefs.getBoolean("tts_enabled", true)
            if (ttsEnabled && ttsReady) {
                setState(JarvisState.SPEAKING)
                tts?.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "jarvis_${System.currentTimeMillis()}")
            } else {
                setState(JarvisState.IDLE)
            }
        }
    }

    // ---------- KOMUT MOTORU (YEREL + GERÇEK ANDROID EYLEMLERİ) ----------

    private fun handleCommand(raw: String) {
        val text = raw.trim()
        val lower = text.lowercase(trLocale)
        setState(JarvisState.THINKING)

        // 1) Alarmları göster
        if (lower.contains("alarmları göster") || lower.contains("alarmlarımı göster") || lower == "saati aç") {
            val ok = openAlarmsList()
            respond(if (ok) "Alarmlarınızı açıyorum, efendim." else "Saat uygulaması bulunamadı.", text)
            return
        }

        // 2) Alarm kurma (gerçek telefon alarmı)
        if (lower.contains("alarm") || lower.contains("uyandır")) {
            val parsed = parseAlarmTime(lower)
            if (parsed != null) {
                val (hour, minute) = parsed
                val ok = setRealAlarm(hour, minute, "J.A.R.V.I.S.")
                val formatted = String.format(trLocale, "%02d:%02d", hour, minute)
                if (ok) {
                    playChime(ToneGenerator.TONE_PROP_ACK)
                    respond("$formatted için gerçek telefon alarmını kurdum, efendim.", text)
                } else {
                    respond("Alarm uygulaması isteği karşılayamadı, efendim.", text)
                }
                return
            }
        }

        // 3) Zamanlayıcı / sayaç kurma (gerçek telefon sayacı)
        if (lower.contains("sayaç") || lower.contains("sayac") || lower.contains("zamanlayıcı") || lower.contains("timer")) {
            val secs = parseDurationSeconds(lower)
            if (secs > 0) {
                val ok = setRealTimer(secs, "J.A.R.V.I.S.")
                if (ok) {
                    playChime(ToneGenerator.TONE_PROP_ACK)
                    respond("${formatDuration(secs)} uzunluğunda zamanlayıcı başlatıldı, efendim.", text)
                } else {
                    respond("Saat uygulaması zamanlayıcı isteğini kabul etmedi.", text)
                }
                return
            }
        }

        // 4) El feneri
        if (lower.contains("fener") || lower.contains("el feneri") || lower.contains("flaş")) {
            val turnOff = lower.contains("kapat") || lower.contains("söndür")
            val ok = setFlashlight(!turnOff)
            if (ok) {
                respond(if (!turnOff) "El feneri açıldı, efendim." else "El feneri kapatıldı, efendim.", text)
            } else {
                respond("Bu cihazda flaş kontrolü kullanılamıyor.", text)
            }
            return
        }

        // 5) Ses seviyesi
        if (lower.contains("ses") && (lower.contains("artır") || lower.contains("yükselt") || lower.contains("kıs") || lower.contains("azalt") || lower.contains("kapat") || lower.contains("sessiz") || lower.contains("aç") || Regex("""\d+""").containsMatchIn(lower))) {
            val reply = handleVolume(lower)
            respond(reply, text)
            return
        }

        // 6) Pil, saat, tarih, durum raporu
        if (lower.contains("pil") || lower.contains("şarj")) {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val chargeState = if (bm.isCharging) "şarj oluyor" else "pilde çalışıyor"
            respond("Pil seviyeniz yüzde $pct ve cihaz şu an $chargeState, efendim.", text)
            return
        }

        if (lower.contains("saat kaç")) {
            val now = SimpleDateFormat("HH:mm", trLocale).format(Date())
            respond("Saat şu an $now, efendim.", text)
            return
        }

        if (lower.contains("bugün günlerden") || lower.contains("tarih ne")) {
            val today = SimpleDateFormat("d MMMM yyyy EEEE", trLocale).format(Date())
            respond("Bugün $today, efendim.", text)
            return
        }

        if (lower.contains("durum raporu")) {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val volPct = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) /
                am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val now = SimpleDateFormat("HH:mm", trLocale).format(Date())
            respond("Saat $now. Pil yüzde $pct${if (bm.isCharging) " (şarjda)" else ""}. Medya sesi yüzde $volPct. El feneri ${if (torchOn) "açık" else "kapalı"}. Tüm sistemler aktif, efendim.", text)
            return
        }

        // 7) YouTube / Google / Harita arama
        if (lower.contains("youtube'da") || lower.contains("youtubeda")) {
            val q = text.replace(Regex("(?i)(youtube'?da|ara|aç|çal)"), "").trim()
            val url = "https://www.youtube.com/results?search_query=${URLEncoder.encode(q, "UTF-8")}"
            openUrl(url)
            respond("YouTube'da \"$q\" aranıyor, efendim.", text)
            return
        }

        if (lower.contains("google'da") || lower.contains("googleda") || lower.contains("internette ara")) {
            val q = text.replace(Regex("(?i)(google'?da|internette|ara)"), "").trim()
            val url = "https://www.google.com/search?q=${URLEncoder.encode(q, "UTF-8")}"
            openUrl(url)
            respond("Google'da \"$q\" aranıyor, efendim.", text)
            return
        }

        if (lower.contains("haritada") || lower.contains("yol tarifi")) {
            val q = text.replace(Regex("(?i)(haritada|yol tarifi|göster|aç|ara)"), "").trim()
            openUrl("geo:0,0?q=${URLEncoder.encode(q, "UTF-8")}")
            respond("Haritalarda \"$q\" açılıyor, efendim.", text)
            return
        }

        // 8) Numara çevirme
        val phoneMatch = Regex("""(\+?[\d\s\-]{10,15})""").find(text)
        if (phoneMatch != null && lower.contains("ara")) {
            val number = phoneMatch.groupValues[1].replace(Regex("""[\s\-]"""), "")
            try {
                startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
                respond("$number numarası arama ekranında hazır, efendim.", text)
            } catch (_: Exception) {
                respond("Arama ekranı açılamadı.", text)
            }
            return
        }

        // 9) Wi-Fi / Bluetooth / Uygulama açma
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            respond("Wi-Fi ayarlarını açıyorum, efendim.", text)
            return
        }

        if (lower.contains("bluetooth")) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            respond("Bluetooth ayarlarını açıyorum, efendim.", text)
            return
        }

        if (lower.endsWith(" aç") || lower.endsWith(" ac") || lower.contains("uygulamasını aç") || lower.startsWith("aç ")) {
            val target = lower
                .replace("uygulamasını aç", "")
                .replace(Regex("""\s+(aç|ac)$"""), "")
                .replace(Regex("""^aç\s+"""), "")
                .trim()
            val openedName = openAppByName(target)
            if (openedName != null) {
                respond("$openedName açılıyor, efendim.", text)
                return
            }
        }

        // 10) Ücretsiz Gemini API (kayıtlıysa)
        val apiKey = prefs.getString("gemini_key", "")?.trim().orEmpty()
        if (apiKey.isNotEmpty()) {
            askGemini(text, apiKey)
        } else {
            respond(
                "Bu komutu yerel sistemde bulamadım, efendim. Örnekler: \"07:30 alarm kur\", \"5 dakika sayaç kur\", \"feneri aç\", \"pil durumu\", \"YouTube aç\". Serbest sohbet için sağ üstteki ⚙ simgesinden ücretsiz Gemini API anahtarınızı ekleyebilirsiniz.",
                text
            )
        }
    }

    // ---------- GERÇEK ANDROID EYLEM FONKSİYONLARI ----------

    private fun setRealAlarm(hour: Int, minute: Int, label: String): Boolean {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            }
            startActivity(intent)
            true
        } catch (_: SecurityException) {
            try {
                val fallback = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                }
                startActivity(fallback)
                true
            } catch (_: Exception) {
                false
            }
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun setRealTimer(seconds: Int, label: String): Boolean {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun openAlarmsList(): Boolean {
        return try {
            startActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun setFlashlight(enable: Boolean): Boolean {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(camId, enable)
            torchOn = enable
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun handleVolume(lower: String): String {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val numMatch = Regex("""(\d{1,3})""").find(lower)
        if (numMatch != null && !lower.contains("artır") && !lower.contains("kıs") && !lower.contains("azalt")) {
            val pct = numMatch.groupValues[1].toInt().coerceIn(0, 100)
            val target = (maxVol * pct) / 100
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            return "Medya sesi yüzde $pct olarak ayarlandı, efendim."
        }
        return when {
            lower.contains("kapat") || lower.contains("sessiz") -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                "Medya sesi kapatıldı, efendim."
            }
            lower.contains("kıs") || lower.contains("azalt") -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Ses kısıldı, efendim."
            }
            else -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Ses artırıldı, efendim."
            }
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Bağlantı açılamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAppByName(targetRaw: String): String? {
        val target = targetRaw.lowercase(trLocale).trim()
        if (target.isEmpty()) return null

        if (target.contains("ayarlar")) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
            return "Ayarlar"
        }
        if (target.contains("kamera")) {
            return try {
                startActivity(Intent("android.media.action.STILL_IMAGE_CAMERA"))
                "Kamera"
            } catch (_: Exception) {
                null
            }
        }
        if (target == "saat" || target == "alarm") {
            return if (openAlarmsList()) "Saat" else null
        }

        val aliases = mapOf(
            "harita" to "maps",
            "haritalar" to "maps",
            "hesap makinesi" to "calculator",
            "galeri" to "gallery",
            "fotoğraflar" to "photos",
            "mesajlar" to "messag"
        )
        val searchKey = aliases.entries.firstOrNull { target.contains(it.key) }?.value ?: target

        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)

        val match = apps.firstOrNull { ri ->
            val label = ri.loadLabel(pm).toString().lowercase(trLocale)
            label == target || label.contains(target) || label.contains(searchKey)
        } ?: apps.firstOrNull { ri ->
            ri.activityInfo.packageName.lowercase(Locale.US).contains(searchKey)
        }

        if (match != null) {
            val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            if (launch != null) {
                startActivity(launch)
                return match.loadLabel(pm).toString()
            }
        }
        return null
    }

    // ---------- TÜRKÇE ZAMAN & SÜRE ÇÖZÜMLEYİCİ ----------

    private fun parseAlarmTime(lower: String): Pair<Int, Int>? {
        // 1) Göreli süre: "15 dakika sonra alarm", "1 saat 20 dk sonra alarm"
        if (lower.contains("sonra") || lower.contains("dakikalık") || lower.contains("saatlik")) {
            val relSecs = parseDurationSeconds(lower)
            if (relSecs > 0) {
                val cal = Calendar.getInstance()
                cal.add(Calendar.SECOND, relSecs)
                return Pair(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
            }
        }

        // 2) "7 buçuk"
        Regex("""(\d{1,2})\s*buçuk""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair(h, 30)
        }

        // 3) "7'yi çeyrek geçe" / "8'e çeyrek kala"
        Regex("""(\d{1,2})['’]?(?:y?[iuüı])?\s*çeyrek\s*geçe""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair(h, 15)
        }
        Regex("""(\d{1,2})['’]?(?:y?[ae])?\s*çeyrek\s*kala""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair((h + 23) % 24, 45)
        }

        // 4) "07:30", "7.30", "7 30"
        Regex("""\b(\d{1,2})[:.\s](\d{2})\b""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            val m = it.groupValues[2].toInt()
            if (h in 0..23 && m in 0..59) return Pair(h, m)
        }

        // 5) Tek sayı: "sabah 7'de alarm", "saat 9 alarm"
        Regex("""\b(\d{1,2})\b""").find(lower)?.let {
            val h = adjustPeriod(it.groupValues[1].toInt(), lower)
            if (h in 0..23) return Pair(h, 0)
        }
        return null
    }

    private fun adjustPeriod(rawHour: Int, lower: String): Int {
        var h = rawHour
        if ((lower.contains("akşam") || lower.contains("öğleden sonra")) && h in 1..11) {
            h += 12
        } else if (lower.contains("gece") && h == 12) {
            h = 0
        }
        return h
    }

    private fun parseDurationSeconds(lower: String): Int {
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

    // ---------- GEMINI API (DOĞAL DİLDEN GERÇEK TELEFON KONTROLÜ) ----------

    private fun askGemini(userQuery: String, apiKey: String) {
        val model = prefs.getString("gemini_model", "gemini-2.5-flash")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "gemini-2.5-flash"

        Thread {
            try {
                val nowStr = SimpleDateFormat("HH:mm, d MMMM yyyy", trLocale).format(Date())
                val sysPrompt = """
                    Sen Tony Stark'ın asistanı J.A.R.V.I.S.'sin. Türkçe konuş, kullanıcıya "efendim" de, kısa ve zeki yanıt ver. Şu an saat: $nowStr.
                    Kullanıcı dolaylı yoldan bir telefon işlemi isterse cevabının en sonuna şu etiketlerden uygun olanı ekle:
                    - Alarm: [ALARM:HH:MM]
                    - Sayaç (saniye): [TIMER:300]
                    - Fener aç: [TORCH:ON]
                    - Fener kapat: [TORCH:OFF]
                    - Uygulama aç: [OPEN:uygulama_adi]
                """.trimIndent()

                val body = JSONObject().apply {
                    put("system_instruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
                    })
                    put("contents", JSONArray().put(
                        JSONObject().put("role", "user").put(
                            "parts", JSONArray().put(JSONObject().put("text", userQuery))
                        )
                    ))
                    put("generationConfig", JSONObject().put("temperature", 0.6).put("maxOutputTokens", 240))
                }

                val endpoint = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 20000
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val rawResp = BufferedReader(InputStreamReader(stream)).use { it.readText() }

                if (code !in 200..299) {
                    respond("Gemini API hatası ($code). Ayarlardan anahtarınızı veya model adını kontrol edin.", userQuery)
                    return@Thread
                }

                val replyRaw = JSONObject(rawResp)
                    .getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text")

                uiHandler.post {
                    executeAiTags(replyRaw)
                    val clean = replyRaw.replace(Regex("""\[[A-Z]+:[^\]]+\]"""), "").trim()
                    respond(clean, userQuery)
                }
            } catch (e: Exception) {
                respond("Bağlantı kurulamadı: ${e.message ?: "bilinmeyen hata"}", userQuery)
            }
        }.start()
    }

    private fun executeAiTags(text: String) {
        Regex("""\[ALARM:(\d{1,2}):(\d{2})\]""").find(text)?.let {
            setRealAlarm(it.groupValues[1].toInt(), it.groupValues[2].toInt(), "J.A.R.V.I.S.")
        }
        Regex("""\[TIMER:(\d+)\]""").find(text)?.let {
            setRealTimer(it.groupValues[1].toInt(), "J.A.R.V.I.S.")
        }
        if (text.contains("[TORCH:ON]")) setFlashlight(true)
        if (text.contains("[TORCH:OFF]")) setFlashlight(false)
        Regex("""\[OPEN:([^\]]+)\]""").find(text)?.let {
            openAppByName(it.groupValues[1].trim())
        }
    }

    // ---------- AYARLAR PENCERESİ ----------

    private fun openSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }

        val keyInput = EditText(this).apply {
            hint = "Gemini API Anahtarı (AIza...)"
            setText(prefs.getString("gemini_key", ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val modelInput = EditText(this).apply {
            hint = "Model adı"
            setText(prefs.getString("gemini_model", "gemini-2.5-flash"))
        }

        val ttsCheck = CheckBox(this).apply {
            text = "Sesli yanıt (Türkçe TTS)"
            isChecked = prefs.getBoolean("tts_enabled", true)
        }

        box.addView(TextView(this).apply { text = "Google AI Studio Ücretsiz API Anahtarı:" })
        box.addView(keyInput)
        box.addView(TextView(this).apply { text = "Model:" })
        box.addView(modelInput)
        box.addView(ttsCheck)

        AlertDialog.Builder(this)
            .setTitle("J.A.R.V.I.S. Ayarları")
            .setView(box)
            .setPositiveButton("Kaydet") { _, _ ->
                prefs.edit()
                    .putString("gemini_key", keyInput.text.toString().trim())
                    .putString("gemini_model", modelInput.text.toString().trim())
                    .putBoolean("tts_enabled", ttsCheck.isChecked)
                    .apply()
                Toast.makeText(this, "Ayarlar kaydedildi.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        speechRecognizer?.destroy()
        toneGen?.release()
        super.onDestroy()
    }

    // ---------- 60 FPS ARC REACTOR CANVAS ----------

    class ArcReactorView(context: Context) : View(context) {
        var state: JarvisState = JarvisState.IDLE
        var audioLevel: Float = 0f

        private var angle = 0f
        private var cx = 0f
        private var cy = 0f
        private var baseR = 100f

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val rectOuter = RectF()
        private val rectMid = RectF()
        private val rectInner = RectF()

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            cx = w / 2f
            cy = h / 2f
            baseR = (minOf(w, h) * 0.42f).coerceAtLeast(60f)
            rectOuter.set(cx - baseR, cy - baseR, cx + baseR, cy + baseR)
            rectMid.set(cx - baseR * 0.78f, cy - baseR * 0.78f, cx + baseR * 0.78f, cy + baseR * 0.78f)
            rectInner.set(cx - baseR * 0.56f, cy - baseR * 0.56f, cx + baseR * 0.56f, cy + baseR * 0.56f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val color = state.color
            val speed = when (state) {
                JarvisState.IDLE -> 0.8f
                JarvisState.LISTENING -> 2.4f
                JarvisState.THINKING -> 4.0f
                JarvisState.SPEAKING -> 1.8f
            }
            angle = (angle + speed) % 360f
            val pulse = 1f + sin(angle * PI / 30.0).toFloat() * 0.04f + audioLevel * 0.14f

            // Arka glow
            fillPaint.shader = RadialGradient(
                cx, cy, baseR * 1.1f * pulse,
                intArrayOf(color and 0x55FFFFFF, color and 0x18FFFFFF, Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, baseR * 1.1f * pulse, fillPaint)
            fillPaint.shader = null

            // Dış segmente halkalar
            ringPaint.color = color
            ringPaint.alpha = 180
            ringPaint.strokeWidth = 6f
            canvas.drawArc(rectOuter, angle, 70f, false, ringPaint)
            canvas.drawArc(rectOuter, angle + 120f, 70f, false, ringPaint)
            canvas.drawArc(rectOuter, angle + 240f, 70f, false, ringPaint)

            // Çentik çemberi
            tickPaint.color = color
            tickPaint.strokeWidth = 3f
            val tickCount = 36
            for (i in 0 until tickCount) {
                val aRad = ((i * (360f / tickCount)) - angle * 0.5f) * PI / 180.0
                val r1 = baseR * 0.87f
                val r2 = if (i % 3 == 0) baseR * 0.94f else baseR * 0.90f
                tickPaint.alpha = if (i % 3 == 0) 220 else 95
                canvas.drawLine(
                    cx + (cos(aRad) * r1).toFloat(),
                    cy + (sin(aRad) * r1).toFloat(),
                    cx + (cos(aRad) * r2).toFloat(),
                    cy + (sin(aRad) * r2).toFloat(),
                    tickPaint
                )
            }

            // Ters yöne dönen orta halka
            ringPaint.alpha = 210
            ringPaint.strokeWidth = 8f
            for (i in 0 until 4) {
                canvas.drawArc(rectMid, -angle * 1.4f + i * 90f, 48f, false, ringPaint)
            }

            // İç dalga halkası
            ringPaint.alpha = 140
            ringPaint.strokeWidth = 4f
            canvas.drawArc(rectInner, angle * 2f, 220f, false, ringPaint)

            // Enerji çekirdeği
            val coreR = baseR * 0.28f * pulse
            fillPaint.color = color
            fillPaint.alpha = 90
            canvas.drawCircle(cx, cy, coreR * 1.25f, fillPaint)
            fillPaint.alpha = 230
            canvas.drawCircle(cx, cy, coreR * 0.82f, fillPaint)
            fillPaint.color = Color.WHITE
            fillPaint.alpha = 240
            canvas.drawCircle(cx, cy, coreR * 0.42f, fillPaint)

            postInvalidateOnAnimation()
        }
    }
}
