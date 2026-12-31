package com.jarvis.assistant

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

object CapabilityRegistry {
    data class JarvisTool(
        val id: String,
        val desc: String,
        val requiresApproval: Boolean = false,
        val isObservation: Boolean = false,
        val missingReason: String = "",
        val isAvailable: (Context) -> Boolean = { true }
    )

    @Volatile var shizukuCheck: (Context) -> Boolean = { false }
    @Volatile var remoteToolsProvider: (Context) -> List<JarvisTool> = { emptyList() }

    private fun hasPerm(ctx: Context, perm: String): Boolean =
        ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun canWriteSettings(ctx: Context): Boolean =
        try { Settings.System.canWrite(ctx) } catch (_: Exception) { false }

    private fun hasDnd(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted
    } catch (_: Exception) { false }

    private val localTools: List<JarvisTool> = listOf(
        JarvisTool("flashlight", "Telefon kamera flasi/isigi/feneri. action: on|off"),
        JarvisTool("volume", "Ses ayari. action: up|down|mute|unmute|0-100, value: media|ring|alarm"),
        JarvisTool(
            "brightness", "Ekran parlakligi. action: up|down|0-100",
            missingReason = "Sistem ayar yazma izni kapali",
            isAvailable = { canWriteSettings(it) }
        ),
        JarvisTool("media", "Muzik/medya kontrolu. action: play_pause|next|prev|stop"),
        JarvisTool("alarm", "Alarm kurar/gosterir. action: set|show, value: HH:MM|etiket"),
        JarvisTool("timer", "Geri sayim sayaci. action: set, value: saniye"),
        JarvisTool("open_app", "Uygulama acar. value: uygulama adi"),
        JarvisTool("youtube_search", "YouTube aramasi acar. value: arama"),
        JarvisTool("maps_nav", "Haritalar yol tarifi acar. value: yer"),
        JarvisTool("clipboard", "Pano okur/yazar. action: read|write, value: metin", isObservation = true),
        JarvisTool("battery_status", "Pil ve sarj durumu okur. action: get", isObservation = true),
        JarvisTool("device_status", "Pil, RAM, depolama, ag ozeti. action: get", isObservation = true),
        JarvisTool("call", "Arama ekrani acar. value: kisi veya numara", requiresApproval = true),
        JarvisTool("sms_draft", "SMS hazirlar. action: kisi/numara, value: mesaj", requiresApproval = true),
        JarvisTool("whatsapp_draft", "WhatsApp mesaji hazirlar. action: kisi/numara, value: mesaj", requiresApproval = true),
        JarvisTool(
            "read_notifications", "Son bildirimleri okur. action: get",
            isObservation = true,
            missingReason = "Bildirim erisim izni kapali",
            isAvailable = { JarvisEngine.isNotificationListenerEnabled(it) }
        ),
        JarvisTool(
            "dnd", "Rahatsiz Etme modu. action: on|off",
            missingReason = "Rahatsiz Etme izni kapali",
            isAvailable = { hasDnd(it) }
        ),
        JarvisTool(
            "screen", "Ekran kontrolu. action: read|lock|home|back|recents|screenshot|scroll_up|scroll_down|click, value: metin",
            isObservation = true,
            missingReason = "Erisilebilirlik izni kapali",
            isAvailable = { JarvisAccessibilityService.isConnected() }
        ),
        JarvisTool(
            "system_toggle", "Sistem anahtari (Shizuku). action: wifi|bluetooth|data|airplane|location, value: on|off",
            missingReason = "Shizuku aktif degil (bunun yerine open_settings kullan)",
            isAvailable = { shizukuCheck(it) }
        ),
        JarvisTool("open_settings", "Ayar ekrani acar. value: wifi|bluetooth|location|airplane|dnd|accessibility|notification_access|sound|display"),
        JarvisTool("memory", "Kisisel hafiza notu. action: save|search, value: metin (save: baslik|icerik)", isObservation = true),
        JarvisTool("ocr_camera", "Kamerayi acip yazi okuma moduna gecer. action: open", missingReason = "Kamera izni kapali", isAvailable = { hasPerm(it, Manifest.permission.CAMERA) }),
        JarvisTool("control_center", "Jarvis kontrol panelini veya cihaz baglama ekranini acar. action: open|pair")
    )

    fun allTools(ctx: Context): List<JarvisTool> = localTools + try { remoteToolsProvider(ctx) } catch (_: Exception) { emptyList() }

    fun activeTools(ctx: Context): List<JarvisTool> = allTools(ctx).filter {
        try { it.isAvailable(ctx) } catch (_: Exception) { false }
    }

    fun unavailableTools(ctx: Context): List<JarvisTool> = allTools(ctx).filter {
        try { !it.isAvailable(ctx) } catch (_: Exception) { true }
    }

    fun findTool(ctx: Context, id: String): JarvisTool? = allTools(ctx).firstOrNull { it.id == id }

    fun buildSystemPrompt(ctx: Context): String = buildString {
        append("Sen Vivo Y36 uzerinde %100 cevrimdisi calisan J.A.R.V.I.S. asistanisin. ")
        append("Turkce anla ve SADECE JSON dondur: {\"actions\":[{\"tool\":\"...\",\"action\":\"...\",\"value\":\"...\"}],\"reply\":\"...\"}. ")
        append("AKTIF ARACLAR listesindeki her seyi dogrudan yapma yetkin VAR; asla 'ben bir yapay zekayim, yapamam/acamam' deme. ")
        append("Normal sohbette actions=[] yap, reply alanina en fazla 1-2 kisa Turkce cumle yaz.\n\n")
        append("AKTIF ARACLAR:\n")
        activeTools(ctx).forEach { append("- ${it.id}: ${it.desc}\n") }
        val off = unavailableTools(ctx)
        if (off.isNotEmpty()) {
            append("\nIZIN EKSIK (bu araclar istenirse durustce hangi iznin kapali oldugunu soyle, yaptim deme):\n")
            off.forEach { append("- ${it.id}: ${it.missingReason}\n") }
        }
        append("\nSINIRLAR: Internet olmadigindan canli hava/haber/skor yok; sifre/banka asma, root ayari ve kapali cihazi uyandirma yok.\n")
        append("\nORNEKLER:\n")
        append("K: Onumu goremiyorum -> {\"actions\":[{\"tool\":\"flashlight\",\"action\":\"on\",\"value\":\"\"}],\"reply\":\"Feneri actim.\"}\n")
        append("K: Ekrani kapat -> {\"actions\":[{\"tool\":\"screen\",\"action\":\"lock\",\"value\":\"\"}],\"reply\":\"Ekrani kilitliyorum.\"}\n")
        append("K: Isigi kapat sesi 30 yap -> {\"actions\":[{\"tool\":\"flashlight\",\"action\":\"off\",\"value\":\"\"},{\"tool\":\"volume\",\"action\":\"30\",\"value\":\"media\"}],\"reply\":\"Feneri kapattim, sesi yuzde 30 yaptim.\"}\n")
        append("K: Selam -> {\"actions\":[],\"reply\":\"Selam, nasil yardimci olayim?\"}")
    }

    fun buildJsonSchema(ctx: Context): JSONObject {
        val toolEnum = JSONArray()
        val ids = activeTools(ctx).map { it.id }.distinct()
        if (ids.isEmpty()) toolEnum.put("none") else ids.forEach { toolEnum.put(it) }

        val actionProps = JSONObject()
            .put("tool", JSONObject().put("type", "string").put("enum", toolEnum))
            .put("action", JSONObject().put("type", "string"))
            .put("value", JSONObject().put("type", "string"))

        val actionObj = JSONObject()
            .put("type", "object")
            .put("properties", actionProps)
            .put("required", JSONArray().put("tool").put("action").put("value"))
            .put("additionalProperties", false)

        val rootProps = JSONObject()
            .put("actions", JSONObject().put("type", "array").put("items", actionObj))
            .put("reply", JSONObject().put("type", "string"))

        return JSONObject()
            .put("type", "object")
            .put("properties", rootProps)
            .put("required", JSONArray().put("actions").put("reply"))
            .put("additionalProperties", false)
    }
}
