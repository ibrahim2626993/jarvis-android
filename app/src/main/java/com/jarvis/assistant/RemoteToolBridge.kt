package com.jarvis.assistant

import android.content.Context
import org.json.JSONObject
import java.util.UUID

object RemoteToolBridge {
    @Volatile private var wired = false

    fun wire() {
        if (wired) return
        wired = true

        CapabilityRegistry.remoteToolsProvider = { ctx ->
            val tools = ArrayList<CapabilityRegistry.JarvisTool>()
            val devs = PairedDeviceStore.list(ctx)
            if (devs.isNotEmpty()) {
                val names = devs.joinToString("/") { it.name }
                tools.add(CapabilityRegistry.JarvisTool("remote_lock", "Eslesmis cihazi kilitler ($names). action: lock, value: cihaz"))
                tools.add(CapabilityRegistry.JarvisTool("remote_volume", "Eslesmis PC sesi ($names). action: up|down|mute|0-100, value: cihaz"))
                tools.add(CapabilityRegistry.JarvisTool("remote_status", "Eslesmis PC durumunu okur ($names). action: get, value: cihaz", isObservation = true))
                tools.add(CapabilityRegistry.JarvisTool("remote_screenshot", "Pardus PC ekran goruntusu alir ($names). action: take, value: cihaz"))
                tools.add(CapabilityRegistry.JarvisTool("remote_power", "Eslesmis PC kapat/yeniden baslat ($names). action: shutdown|reboot, value: cihaz", requiresApproval = true))
                tools.add(CapabilityRegistry.JarvisTool("remote_command", "Eslesmis PC komutu ($names). action: cihaz, value: komut", requiresApproval = true))
            }
            if (BtHidController.isConnected()) {
                tools.add(CapabilityRegistry.JarvisTool("hid_macro", "Bluetooth klavye/medya (${BtHidController.connectedName()}). action: next_slide|prev_slide|play_pause|vol_up|vol_down|mute|alt_tab|terminal|lock|copy|paste|enter|esc|type, value: metin"))
            }
            tools
        }

        ContextSnapshot.remoteSummaryProvider = { ctx ->
            val parts = ArrayList<String>()
            val p = PairedDeviceStore.summary(ctx)
            if (p.isNotBlank()) parts.add(p)
            if (BtHidController.isConnected()) parts.add("HID:${BtHidController.connectedName().take(12)}")
            parts.joinToString(";")
        }

        JarvisActionExecutor.remoteToolExecutor = { ctx, call, _ ->
            when (call.tool.trim()) {
                "remote_lock" -> runRemoteLock(ctx, call.value)
                "remote_volume" -> runRemoteVol(ctx, call.action, call.value)
                "remote_status" -> runRemoteStatus(ctx, call.value)
                "remote_screenshot" -> runRemoteScreenshot(ctx, call.value)
                "remote_power" -> runRemotePower(ctx, call.action, call.value)
                "remote_command" -> runRemoteCmd(ctx, call.action, call.value)
                "hid_macro" -> {
                    val (ok, msg) = BtHidController.runMacro(call.action, call.value)
                    JarvisActionExecutor.ExecResult("hid_macro", ok, msg)
                }
                else -> null
            }
        }
    }

    fun completePair(ctx: Context, offer: JSONObject, onDone: (Boolean, String) -> Unit) {
        val osType = offer.optString("os", "linux").lowercase()
        val ip = offer.optString("ip").trim()
        val host = offer.optString("host").trim()
        val name = offer.optString("name", host.ifBlank { ip }).trim()
        val port = offer.optInt("port", if (osType == "android") JarvisMesh.DEFAULT_PORT else 22)
        val pairPort = offer.optInt("pair_port", 8788)
        val user = offer.optString("user").trim()
        val token = offer.optString("token").trim()

        if (ip.isBlank() || token.isBlank()) {
            onDone(false, "Eşleşme verisi eksik."); return
        }
        Thread {
            if (osType == "android") {
                val dev = PairedDeviceStore.Device(
                    id = offer.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                    name = name, os = "android", host = host, ip = ip,
                    port = port, user = "", authType = "android_mesh", token = token,
                    lastSeenMs = System.currentTimeMillis()
                )
                PairedDeviceStore.upsert(ctx, dev)
                onDone(true, "$name (Android) kaydedildi.")
            } else {
                val (ok, msg) = RemoteSshAndKeys.sendPairRequest(ctx, ip, pairPort, token)
                if (ok) {
                    val dev = PairedDeviceStore.Device(
                        id = "${osType}-${host.ifBlank { ip }}",
                        name = name, os = osType, host = host, ip = ip,
                        port = port, user = user, authType = "ssh",
                        lastSeenMs = System.currentTimeMillis()
                    )
                    PairedDeviceStore.upsert(ctx, dev)
                    onDone(true, "$name ($osType) kalıcı olarak bağlandı!")
                } else {
                    onDone(false, msg)
                }
            }
        }.start()
    }

    private fun pickDev(ctx: Context, q: String): PairedDeviceStore.Device? = PairedDeviceStore.resolve(ctx, q)

    private fun runRemoteLock(ctx: Context, target: String): JarvisActionExecutor.ExecResult {
        val dev = pickDev(ctx, target) ?: return JarvisActionExecutor.ExecResult("remote_lock", false, "Eşleşmiş cihaz yok.")
        if (dev.os == "android") return JarvisActionExecutor.ExecResult("remote_lock", false, "Android hedef kilidi Mesh ekranından kullanılır.")
        val cmd = if (dev.os == "windows") "rundll32.exe user32.dll,LockWorkStation"
        else "loginctl lock-session || xdg-screensaver lock || DISPLAY=:0 gnome-screensaver-command -l"
        val (ok, out) = RemoteSshAndKeys.exec(ctx, dev, cmd)
        return JarvisActionExecutor.ExecResult("remote_lock", ok, if (ok) "${dev.name} kilitlendi." else out)
    }

    private fun runRemoteVol(ctx: Context, actRaw: String, target: String): JarvisActionExecutor.ExecResult {
        val dev = pickDev(ctx, target) ?: return JarvisActionExecutor.ExecResult("remote_volume", false, "Eşleşmiş cihaz yok.")
        val act = actRaw.trim().lowercase()
        val pct = act.filter { it.isDigit() }.toIntOrNull()?.coerceIn(0, 100)
        val cmd = if (dev.os == "windows") {
            val k = when (act) { "up" -> "[char]175"; "down" -> "[char]174"; else -> "[char]173" }
            "powershell -NoProfile -Command \"(New-Object -ComObject WScript.Shell).SendKeys($k)\""
        } else {
            when {
                act == "up" -> "pactl set-sink-volume @DEFAULT_SINK@ +10% || amixer -D pulse sset Master 10%+"
                act == "down" -> "pactl set-sink-volume @DEFAULT_SINK@ -10% || amixer -D pulse sset Master 10%-"
                act == "mute" -> "pactl set-sink-mute @DEFAULT_SINK@ toggle || amixer -D pulse sset Master toggle"
                pct != null -> "pactl set-sink-volume @DEFAULT_SINK@ ${pct}% || amixer -D pulse sset Master ${pct}%"
                else -> "pactl set-sink-mute @DEFAULT_SINK@ toggle"
            }
        }
        val (ok, out) = RemoteSshAndKeys.exec(ctx, dev, cmd)
        return JarvisActionExecutor.ExecResult("remote_volume", ok, if (ok) "${dev.name} ses ayarlandı." else out)
    }

    private fun runRemoteStatus(ctx: Context, target: String): JarvisActionExecutor.ExecResult {
        val dev = pickDev(ctx, target) ?: return JarvisActionExecutor.ExecResult("remote_status", false, "Eşleşmiş cihaz yok.", true)
        val cmd = if (dev.os == "windows") "hostname & whoami" else "hostname; uptime -p; free -m | head -n 2"
        val (ok, out) = RemoteSshAndKeys.exec(ctx, dev, cmd)
        return JarvisActionExecutor.ExecResult("remote_status", ok, "${dev.name}: $out", isObservation = true)
    }

    private fun runRemoteScreenshot(ctx: Context, target: String): JarvisActionExecutor.ExecResult {
        val dev = pickDev(ctx, target) ?: return JarvisActionExecutor.ExecResult("remote_screenshot", false, "Eşleşmiş cihaz yok.")
        if (dev.os != "linux") return JarvisActionExecutor.ExecResult("remote_screenshot", false, "Uzaktan ekran görüntüsü şu an Pardus/Linux için açık.")
        val (ok, out) = RemoteSshAndKeys.exec(ctx, dev, "DISPLAY=:0 scrot -o /tmp/jarvis_shot.png && ls -lh /tmp/jarvis_shot.png")
        return JarvisActionExecutor.ExecResult("remote_screenshot", ok, if (ok) "${dev.name} ekran görüntüsü kaydedildi (/tmp/jarvis_shot.png)." else out)
    }

    private fun runRemotePower(ctx: Context, actRaw: String, target: String): JarvisActionExecutor.ExecResult {
        val dev = pickDev(ctx, target) ?: return JarvisActionExecutor.ExecResult("remote_power", false, "Eşleşmiş cihaz yok.")
        val reboot = actRaw.lowercase().contains("reb") || actRaw.lowercase().contains("yeniden")
        val label = if (reboot) "Yeniden Başlat" else "Kapat"
        val cmd = if (dev.os == "windows") {
            if (reboot) "shutdown /r /t 10" else "shutdown /s /t 10"
        } else {
            if (reboot) "systemctl reboot" else "systemctl poweroff"
        }
        val waiting = JarvisApproval.request(ctx, "${dev.name}: $label", "Uzak cihaz $label komutu çalışacak.", JarvisApproval.Risk.HIGH) {
            val (ok, out) = RemoteSshAndKeys.exec(ctx, dev, cmd)
            if (ok) "${dev.name}: $label başlatıldı." else out
        }
        val msg = if (waiting) (JarvisApproval.getPending()?.let { JarvisApproval.promptText(it) } ?: "Onay bekleniyor.") else "İşlem tamam."
        return JarvisActionExecutor.ExecResult("remote_power", true, msg)
    }

    private fun runRemoteCmd(ctx: Context, target: String, rawCmd: String): JarvisActionExecutor.ExecResult {
        val dev = pickDev(ctx, target) ?: return JarvisActionExecutor.ExecResult("remote_command", false, "Eşleşmiş cihaz yok.")
        val cmd = rawCmd.trim()
        if (cmd.isBlank()) return JarvisActionExecutor.ExecResult("remote_command", false, "Komut boş.")
        val waiting = JarvisApproval.request(ctx, "${dev.name}: Komut", cmd.take(120), JarvisApproval.Risk.HIGH) {
            val (ok, out) = RemoteSshAndKeys.exec(ctx, dev, cmd, 15_000L)
            if (ok) out else "Hata: $out"
        }
        val msg = if (waiting) (JarvisApproval.getPending()?.let { JarvisApproval.promptText(it) } ?: "Onay bekleniyor.") else "Çalıştırıldı."
        return JarvisActionExecutor.ExecResult("remote_command", true, msg)
    }
}
