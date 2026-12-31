package com.jarvis.assistant

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

object PairingUi {
    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    private fun btn(a: Activity, label: String, onClick: () -> Unit) = Button(a).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun info(a: Activity, txt: String) = TextView(a).apply {
        text = txt
        textSize = 13f
        setPadding(0, dp(a, 6), 0, dp(a, 4))
    }

    private fun toast(a: Activity, msg: String) {
        a.runOnUiThread { if (!a.isFinishing) Toast.makeText(a, msg, Toast.LENGTH_LONG).show() }
    }

    fun show(act: Activity, onMessage: (String) -> Unit = {}) {
        RemoteToolBridge.wire()
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        val devs = PairedDeviceStore.list(act)
        val srvTxt = if (PairingServer.isRunning()) "Açık (http://${PairingServer.localIp()}:${PairingServer.PORT})" else "Kapalı"
        box.addView(info(act, "Kayıtlı cihaz: ${devs.size} | Link sunucusu: $srvTxt\nBluetooth HID: ${BtHidController.statusText}"))

        box.addView(btn(act, "Tek Link Oluştur (Pardus / Windows)") {
            val url = PairingServer.start(act) { offer ->
                if (!act.isFinishing) showOfferDialog(act, offer, onMessage)
            }
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("jarvis_pair_url", url))
            AlertDialog.Builder(act)
                .setTitle("Bağlantı Linki Hazır (5 dk)")
                .setMessage("Aynı Wi-Fi'daki bilgisayarda bu adresi açın (panoya kopyalandı):\n\n$url\n\nPardus: bash jarvis_kurulum.sh\nWindows: jarvis_kurulum.bat çift tık\n\nBetik çalışınca onay penceresi burada açılır.")
                .setPositiveButton("Tamam", null)
                .setNeutralButton("Sunucuyu Kapat") { _, _ -> PairingServer.stop(); toast(act, "Link sunucusu kapatıldı.") }
                .show()
        })

        box.addView(btn(act, "Eşleşme Kodunu Yapıştır (JSON)") { showPasteCodeDialog(act, onMessage) })
        box.addView(btn(act, "Ağı Tara (mDNS / SSH)") { showMdnsDialog(act, onMessage) })
        box.addView(btn(act, "Bluetooth Kumanda (HID)") { showBtHidDialog(act, onMessage) })

        if (devs.isNotEmpty()) {
            box.addView(info(act, "--- Kayıtlı Cihazlar ---"))
            for (d in devs) {
                box.addView(btn(act, "${d.name} (${d.os}) - ${d.address()}") { showDeviceActions(act, d, onMessage) })
            }
        }

        AlertDialog.Builder(act)
            .setTitle("Cihaz Bağla & BT Kumanda")
            .setView(ScrollView(act).apply { addView(box) })
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showOfferDialog(act: Activity, offer: JSONObject, onMessage: (String) -> Unit) {
        val name = offer.optString("name", "Cihaz")
        val os = offer.optString("os", "linux")
        val ip = offer.optString("ip", "?")
        val user = offer.optString("user", "")
        AlertDialog.Builder(act)
            .setTitle("Yeni Cihaz Bağlansın mı?")
            .setMessage("Ad: $name\nSistem: $os\nIP: $ip\nKullanıcı: $user")
            .setPositiveButton("Bağla") { _, _ ->
                toast(act, "Anahtar gönderiliyor...")
                RemoteToolBridge.completePair(act, offer) { ok, msg ->
                    toast(act, msg)
                    act.runOnUiThread { onMessage(msg) }
                }
            }
            .setNegativeButton("Reddet", null)
            .show()
    }

    private fun showPasteCodeDialog(act: Activity, onMessage: (String) -> Unit) {
        val et = EditText(act).apply { hint = "{\"v\":1,\"type\":\"jarvis_pair\",...}" }
        AlertDialog.Builder(act)
            .setTitle("Eşleşme Kodu")
            .setView(et)
            .setPositiveButton("Eşleştir") { _, _ ->
                val raw = et.text.toString().trim()
                val obj = try { JSONObject(raw) } catch (_: Exception) { null }
                if (obj == null) { toast(act, "Geçersiz JSON kodu."); return@setPositiveButton }
                RemoteToolBridge.completePair(act, obj) { _, msg ->
                    toast(act, msg)
                    act.runOnUiThread { onMessage(msg) }
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showMdnsDialog(act: Activity, onMessage: (String) -> Unit) {
        val tv = info(act, "Wi-Fi taranıyor (8 sn)...")
        val dlg = AlertDialog.Builder(act)
            .setTitle("Ağdaki Cihazlar (mDNS)")
            .setView(tv)
            .setNegativeButton("Kapat") { _, _ -> MdnsDiscovery.stop() }
            .show()
        MdnsDiscovery.scan(act, 8000L) { list ->
            if (!dlg.isShowing) return@scan
            tv.text = if (list.isEmpty()) "Cihaz bulunamadı."
            else list.joinToString("\n") { "• ${it.name} — ${it.ip}:${it.port} (${it.host})" }
        }
    }

    private fun showDeviceActions(act: Activity, dev: PairedDeviceStore.Device, onMessage: (String) -> Unit) {
        val items = arrayOf("Kilitle", "Durum Oku", "Ekran Görüntüsü (Pardus)", "Cihazı Sil")
        AlertDialog.Builder(act)
            .setTitle("${dev.name} (${dev.os})")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> Thread {
                        val r = JarvisActionExecutor.execute(act, JarvisActionExecutor.ActionCall("remote_lock", "lock", dev.name))
                        toast(act, r.output); act.runOnUiThread { onMessage(r.output) }
                    }.start()
                    1 -> Thread {
                        val r = JarvisActionExecutor.execute(act, JarvisActionExecutor.ActionCall("remote_status", "get", dev.name))
                        toast(act, r.output); act.runOnUiThread { onMessage(r.output) }
                    }.start()
                    2 -> Thread {
                        val r = JarvisActionExecutor.execute(act, JarvisActionExecutor.ActionCall("remote_screenshot", "take", dev.name))
                        toast(act, r.output); act.runOnUiThread { onMessage(r.output) }
                    }.start()
                    3 -> { PairedDeviceStore.remove(act, dev.id); toast(act, "${dev.name} silindi.") }
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun safeBtName(d: BluetoothDevice): String = try { d.name ?: d.address } catch (_: SecurityException) { d.address }

    private fun showBtHidDialog(act: Activity, onMessage: (String) -> Unit) {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        val st = info(act, "Durum: ${BtHidController.statusText}")
        box.addView(st)
        box.addView(btn(act, "HID Başlat / Cihaz Seç") {
            BtHidController.start(act) { ok, msg ->
                act.runOnUiThread {
                    st.text = "Durum: $msg"
                    if (!ok) { toast(act, msg); return@runOnUiThread }
                    val devs = BtHidController.pairedDevices(act)
                    if (devs.isEmpty()) { toast(act, "Önce telefon BT ayarından PC'yi eşleyin."); return@runOnUiThread }
                    val names = devs.map { safeBtName(it) }.toTypedArray()
                    AlertDialog.Builder(act)
                        .setTitle("Bağlanılacak Bilgisayar")
                        .setItems(names) { _, i ->
                            val sent = BtHidController.connect(act, devs[i])
                            toast(act, if (sent) "Bağlantı istendi: ${names[i]}" else "Bağlanamadı.")
                        }
                        .show()
                }
            }
        })
        val macros = listOf(
            "◀ Önceki Slayt" to "prev_slide",
            "Sonraki Slayt ▶" to "next_slide",
            "⏯ Oynat / Duraklat" to "play_pause",
            "🔊 Ses + / -" to "vol_up",
            "Alt+Tab" to "alt_tab",
            "Terminal (Ctrl+Alt+T)" to "terminal",
            "🔒 Kilitle" to "lock"
        )
        for ((lbl, code) in macros) {
            box.addView(btn(act, lbl) {
                Thread {
                    val (_, msg) = BtHidController.runMacro(code)
                    toast(act, msg)
                }.start()
            })
        }
        val typeEt = EditText(act).apply { hint = "Bilgisayara yazılacak metin" }
        box.addView(typeEt)
        box.addView(btn(act, "Metni Yazdır") {
            val t = typeEt.text.toString()
            if (t.isNotBlank()) Thread {
                val (_, msg) = BtHidController.runMacro("type", t)
                toast(act, msg)
            }.start()
        })
        box.addView(btn(act, "HID Kapat") { BtHidController.stop(act); st.text = "Durum: Kapalı" })

        AlertDialog.Builder(act)
            .setTitle("Bluetooth HID Kumanda")
            .setView(ScrollView(act).apply { addView(box) })
            .setNegativeButton("Kapat", null)
            .show()
    }
}
