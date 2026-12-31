package com.jarvis.assistant

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

object JarvisV4UI {
    const val REQ_SEND_FILE = 4411
    const val REQ_IMPORT_DOC = 4412
    const val REQ_EXPORT_PACK = 4413
    const val REQ_IMPORT_PACK = 4414
    const val REQ_IMPORT_GGUF = 4415

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var pendingSendTarget: String = ""

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun cardBg(ctx: Context, fill: String = "#10212B", stroke: String = "#22E5FF"): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            setStroke(dp(ctx, 1), Color.parseColor(stroke))
            cornerRadius = dp(ctx, 10).toFloat()
        }

    private fun makeBtn(ctx: Context, label: String, colorHex: String = "#103242", onClick: () -> Unit): Button =
        Button(ctx).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = cardBg(ctx, colorHex, "#22E5FF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 6) }
            setOnClickListener { onClick() }
        }

    private fun infoText(ctx: Context, text: String, hex: String = "#BFEFFF"): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(Color.parseColor(hex))
            textSize = 13f
            setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
        }

    private fun copyText(ctx: Context, label: String, value: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(ctx, "Panoya kopyalandı.", Toast.LENGTH_SHORT).show()
    }

    private fun safeNotify(onMessage: (String) -> Unit, msg: String) {
        ui.post { onMessage(msg) }
    }

    fun launchFileSend(act: Activity, targetHint: String) {
        pendingSendTarget = targetHint
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            act.startActivityForResult(i, REQ_SEND_FILE)
        } catch (_: Exception) {
            Toast.makeText(act, "Dosya seçici açılamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchOpenDoc(act: Activity, reqCode: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try { act.startActivityForResult(i, reqCode) }
        catch (_: Exception) { Toast.makeText(act, "Dosya seçici açılamadı.", Toast.LENGTH_SHORT).show() }
    }

    private fun launchCreatePack(act: Activity) {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "jarvis_brain.jarvispack")
        }
        try { act.startActivityForResult(i, REQ_EXPORT_PACK) }
        catch (_: Exception) { Toast.makeText(act, "Kaydetme ekranı açılamadı.", Toast.LENGTH_SHORT).show() }
    }

    fun handleActivityResult(act: Activity, reqCode: Int, resultCode: Int, data: Intent?, onMessage: (String) -> Unit): Boolean {
        if (reqCode !in listOf(REQ_SEND_FILE, REQ_IMPORT_DOC, REQ_EXPORT_PACK, REQ_IMPORT_PACK, REQ_IMPORT_GGUF)) return false
        if (resultCode != Activity.RESULT_OK) return true
        val uri = data?.data ?: return true
        when (reqCode) {
            REQ_SEND_FILE -> {
                val target = pendingSendTarget
                safeNotify(onMessage, "Dosya gönderiliyor...")
                Thread { safeNotify(onMessage, JarvisMesh.sendManualFileUri(act, target, uri)) }.start()
            }
            REQ_IMPORT_DOC -> Thread {
                safeNotify(onMessage, JarvisBrainDB.importTextUri(act, uri).second)
            }.start()
            REQ_EXPORT_PACK -> Thread {
                val res = JarvisBrainDB.exportPackToUri(act, uri, JarvisMesh.getDeviceId(act))
                safeNotify(onMessage, res.second)
            }.start()
            REQ_IMPORT_PACK -> Thread {
                safeNotify(onMessage, JarvisBrainDB.importPackFromUri(act, uri).second)
            }.start()
            REQ_IMPORT_GGUF -> {
                safeNotify(onMessage, "GGUF model kopyalanıyor...")
                Thread { val r = JarvisLocalLLM.importModelUri(act, uri); safeNotify(onMessage, r.second); if (r.first) JarvisEmbeddedEngine.startAsync(act, forceRestart = true) { m -> safeNotify(onMessage, m) } }.start()
            }
        }
        return true
    }

    fun showControlCenter(act: Activity, onMessage: (String) -> Unit) {
        val (dc, fc) = JarvisBrainDB.stats(act)
        val lockTxt = if (JarvisApproval.isEnabled(act)) "AÇIK" else "KAPALI"
        val a11yTxt = if (JarvisAccessibilityService.isConnected()) "AÇIK" else "KAPALI"
        val roleTxt = JarvisMesh.getRole(act).label
        val items = arrayOf(
            "Yerel AI / Web Arama / GGUF Model Yöneticisi",
            "Çoklu Cihaz (Master-Lock) [$roleTxt]",
            "Kişisel Beyin ($dc belge, $fc bilgi) / .jarvispack",
            "Otomasyon Kuralları (${JarvisAuto.listRules(act).size} kural)",
            "Güvenlik Kilidi & Erişim (Onay: $lockTxt | Ekran: $a11yTxt)",
            "Acil Durum: Tüm Cihazları Kilitle"
        )
        AlertDialog.Builder(act)
            .setTitle("J.A.R.V.I.S. V4 Kontrol Merkezi")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> showLlmDialog(act, onMessage)
                    1 -> showMeshDialog(act, onMessage)
                    2 -> showBrainDialog(act, onMessage)
                    3 -> showAutoDialog(act, onMessage)
                    4 -> showAccessDialog(act, onMessage)
                    5 -> JarvisApproval.request(
                        ctx = act,
                        title = "Tüm Cihazları Kilitle",
                        detail = "Bu telefon ve eşleşmiş tüm cihazlar kilitlenecek.",
                        forceConfirm = true,
                        onApprove = { Thread { safeNotify(onMessage, JarvisEmergency.lockAllDevices(act)) }.start() }
                    ).also { waiting ->
                        if (waiting) JarvisApproval.getPending()?.let { safeNotify(onMessage, JarvisApproval.promptText(it)) }
                    }
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    fun showLlmDialog(act: Activity, onMessage: (String) -> Unit) {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        box.addView(infoText(act, JarvisLocalLLM.statusSummary(act)))
        val autoWebCb = CheckBox(act).apply {
            text = "Sorularda otomatik ücretsiz web araması"
            isChecked = JarvisLocalLLM.isAutoWebEnabled(act)
        }
        val localUrl = EditText(act).apply {
            hint = "http://127.0.0.1:8080 (llama-server)"
            setText(JarvisLocalLLM.getLocalServerUrl(act))
        }
        val searxUrl = EditText(act).apply {
            hint = "İsteğe bağlı SearXNG adresi (örn. http://192.168.1.50:8081)"
            setText(JarvisWebSearch.getSearxUrl(act))
        }
        box.addView(autoWebCb)
        box.addView(infoText(act, "Telefon içi OpenAI uyumlu sunucu:"))
        box.addView(localUrl)
        box.addView(infoText(act, "SearXNG (boşsa DuckDuckGo + Wikipedia):"))
        box.addView(searxUrl)

        box.addView(makeBtn(act, "Önerilen / Hazır GGUF Model İndir") { showPresetDownload(act, onMessage) })
        box.addView(makeBtn(act, "Özel URL'den .gguf İndir") { showCustomUrlDownload(act, onMessage) })
        box.addView(makeBtn(act, "Telefondan .gguf Dosyası İçe Aktar") { launchOpenDoc(act, REQ_IMPORT_GGUF) })
        box.addView(makeBtn(act, "İndirilen Modelleri Yönet (${JarvisLocalLLM.listDownloaded(act).size})") { showDownloadedModels(act, onMessage) })

        AlertDialog.Builder(act)
            .setTitle("V4 AI & Model Yöneticisi")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("Kaydet") { _, _ ->
                JarvisLocalLLM.setAutoWebEnabled(act, autoWebCb.isChecked)
                JarvisLocalLLM.setLocalServerUrl(act, localUrl.text.toString())
                JarvisWebSearch.setSearxUrl(act, searxUrl.text.toString())
                Toast.makeText(act, "V4 AI ayarları kaydedildi.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showPresetDownload(act: Activity, onMessage: (String) -> Unit) {
        val list = JarvisLocalLLM.presets
        val recId = JarvisLocalLLM.recommendedPreset(act).id
        val labels = list.map { p -> (if (p.id == recId) "★ ÖNERİLEN: " else "") + "${p.label} (~${p.sizeMb} MB)" }.toTypedArray()
        AlertDialog.Builder(act)
            .setTitle("GGUF Model Seç")
            .setItems(labels) { _, w ->
                val p = list[w]
                startModelDownload(act, p.url, p.fileName, onMessage)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showCustomUrlDownload(act: Activity, onMessage: (String) -> Unit) {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        val uIn = EditText(act).apply { hint = "https://.../model.gguf" }
        val nIn = EditText(act).apply { hint = "Dosya adı (ör. qwen.gguf)" }
        box.addView(uIn)
        box.addView(nIn)
        AlertDialog.Builder(act)
            .setTitle("Özel GGUF İndir")
            .setView(box)
            .setPositiveButton("İndir") { _, _ ->
                val u = uIn.text.toString().trim()
                val f = nIn.text.toString().trim().ifEmpty { u.substringAfterLast('/').substringBefore('?').ifBlank { "custom.gguf" } }
                startModelDownload(act, u, f, onMessage)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun startModelDownload(act: Activity, url: String, fileName: String, onMessage: (String) -> Unit) {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 12), dp(act, 16), dp(act, 12))
        }
        val tv = infoText(act, "$fileName hazırlanıyor...")
        val pb = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        box.addView(tv)
        box.addView(pb)
        val dlg = AlertDialog.Builder(act)
            .setTitle("Model İndiriliyor")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("İptal") { _, _ -> JarvisLocalLLM.cancelDownload() }
            .show()
        dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread {
            val res = JarvisLocalLLM.downloadModel(act, url, fileName) { pct, txt ->
                ui.post {
                    if (!act.isFinishing && !act.isDestroyed) {
                        pb.isIndeterminate = pct < 0
                        if (pct >= 0) pb.progress = pct
                        tv.text = "$fileName — $txt"
                    }
                }
            }
            ui.post {
                try { if (dlg.isShowing) dlg.dismiss() } catch (_: Exception) { }
                onMessage(res.second); if (res.first) JarvisEmbeddedEngine.startAsync(act, forceRestart = true) { m -> safeNotify(onMessage, m) }
            }
        }.start()
    }

    private fun showDownloadedModels(act: Activity, onMessage: (String) -> Unit) {
        val files = JarvisLocalLLM.listDownloaded(act)
        if (files.isEmpty()) { Toast.makeText(act, "Henüz indirilmiş .gguf model yok.", Toast.LENGTH_SHORT).show(); return }
        val active = JarvisLocalLLM.getActiveModel(act)
        val labels = files.map { f ->
            (if (f.name == active) "✓ " else "") + "${f.name} (${f.length() / (1024L * 1024L)} MB)"
        }.toTypedArray()
        AlertDialog.Builder(act)
            .setTitle("İndirilen Modeller")
            .setItems(labels) { _, w ->
                val f = files[w]
                AlertDialog.Builder(act)
                    .setTitle(f.name)
                    .setItems(arrayOf("Aktif Model Yap", "Sil")) { _, c ->
                        if (c == 0) {
                            JarvisLocalLLM.setActiveModel(act, f.name)
                            safeNotify(onMessage, "Aktif model: ${f.name}"); JarvisEmbeddedEngine.startAsync(act, forceRestart = true) { m -> safeNotify(onMessage, m) }
                        } else {
                            JarvisLocalLLM.deleteModel(act, f.name)
                            safeNotify(onMessage, "Model silindi: ${f.name}")
                        }
                    }.show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    fun showMeshDialog(act: Activity, onMessage: (String) -> Unit) {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        box.addView(infoText(act, JarvisMesh.statusSummary(act) + "\nBu cihaz IP: ${JarvisMesh.getLocalIpAddress().ifBlank { "?" }}"))
        val nameIn = EditText(act).apply { hint = "Cihaz adı"; setText(JarvisMesh.getDeviceName(act)) }
        box.addView(infoText(act, "Bu cihazın adı:"))
        box.addView(nameIn)

        box.addView(makeBtn(act, "Master Daveti Üret (Pardus / Agent Eşleştir)") {
            val inv = JarvisMesh.createMasterInviteJson(act, 30)
            AlertDialog.Builder(act)
                .setTitle("30 Dakikalık Master Daveti")
                .setMessage(inv)
                .setPositiveButton("Kopyala") { _, _ -> copyText(act, "JARVIS_INVITE", inv) }
                .setNeutralButton("Paylaş") { _, _ ->
                    act.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, inv)
                    }, "Daveti Paylaş"))
                }
                .setNegativeButton("Kapat", null)
                .show()
        })
        box.addView(makeBtn(act, "Davet Kabul Et (Bu Cihazı Agent Yap)") {
            val inBox = EditText(act).apply { hint = "Ana cihazdan gelen JSON davetini yapıştırın" }
            AlertDialog.Builder(act)
                .setTitle("Master Daveti Kabul Et")
                .setView(inBox)
                .setPositiveButton("Kilitle ve Başlat") { _, _ ->
                    val (ok, msg) = JarvisMesh.acceptMasterInvite(act, inBox.text.toString())
                    if (ok) JarvisAgentServer.start(act)
                    safeNotify(onMessage, msg)
                }
                .setNegativeButton("İptal", null)
                .show()
        })
        box.addView(makeBtn(act, "Ağdaki Eşleşmiş Cihazları Tara (UDP)") {
            safeNotify(onMessage, "Eşleşmiş cihazlar taranıyor...")
            Thread {
                val found = JarvisMesh.discoverPaired(act)
                val msg = if (found.isEmpty()) "Yanıt veren eşleşmiş cihaz bulunamadı."
                else "Bulunan (${found.size}): " + found.joinToString(", ") { "${it.name} (${it.host})" }
                safeNotify(onMessage, msg)
            }.start()
        })
        box.addView(makeBtn(act, "Kayıtlı Cihazları Gör / Elle Dosya Gönder") {
            showPairedDevices(act, onMessage)
        })
        box.addView(makeBtn(act, "En Yakın Cihaza Elle Dosya Gönder") { launchFileSend(act, "en yakin") })
        if (JarvisMesh.isLockedAgent(act)) {
            box.addView(makeBtn(act, "Agent Kilidini Kaldır (Master Moduna Dön)", "#4A1818") {
                JarvisAgentServer.stop()
                JarvisMesh.clearMasterLock(act)
                safeNotify(onMessage, "Cihaz Master moduna döndürüldü.")
            })
        }

        AlertDialog.Builder(act)
            .setTitle("V4 Çoklu Cihaz (Master-Lock)")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("Adı Kaydet") { _, _ ->
                JarvisMesh.setDeviceName(act, nameIn.text.toString())
                Toast.makeText(act, "Cihaz adı kaydedildi.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showPairedDevices(act: Activity, onMessage: (String) -> Unit) {
        val devs = JarvisMesh.listDevices(act)
        if (devs.isEmpty()) {
            Toast.makeText(act, "Kayıtlı cihaz yok. Önce davet paylaşıp tarama yapın.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = devs.map { "${it.name} [${it.type}] — ${it.host}:${it.port}" }.toTypedArray()
        AlertDialog.Builder(act)
            .setTitle("Eşleşmiş Cihazlar")
            .setItems(labels) { _, w ->
                val d = devs[w]
                val acts = arrayOf("Durum Sor", "Yüksek Sesle Çaldır", "Panoyu Gönder (Elle)", "Dosya Gönder (Elle)", "Ekranı Kilitle", "Cihazı Sil")
                AlertDialog.Builder(act)
                    .setTitle(d.name)
                    .setItems(acts) { _, c ->
                        when (c) {
                            0 -> Thread { safeNotify(onMessage, "${d.name}: ${JarvisMesh.sendCommand(act, d, "status").second}") }.start()
                            1 -> Thread { safeNotify(onMessage, "${d.name}: ${JarvisMesh.sendCommand(act, d, "ring").second}") }.start()
                            2 -> {
                                val clip = JarvisV3Router.readClipboard(act)
                                if (clip.isBlank()) safeNotify(onMessage, "Telefon panosu boş.")
                                else Thread { safeNotify(onMessage, "${d.name}: ${JarvisMesh.sendCommand(act, d, "clipboard", clip).second}") }.start()
                            }
                            3 -> launchFileSend(act, d.name)
                            4 -> Thread { safeNotify(onMessage, "${d.name}: ${JarvisMesh.sendCommand(act, d, "lock").second}") }.start()
                            5 -> { JarvisMesh.removeDevice(act, d.id); safeNotify(onMessage, "${d.name} kaldırıldı.") }
                        }
                    }.show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    fun showBrainDialog(act: Activity, onMessage: (String) -> Unit) {
        val (dc, fc) = JarvisBrainDB.stats(act)
        val items = arrayOf(
            "Belge İçe Aktar (.txt / .md)",
            "Elle Not Ekle",
            "Notlardan 5 Çalışma Sorusu Çıkar",
            ".jarvispack Dışa Aktar (Cihaza Aktarma)",
            ".jarvispack İçe Aktar",
            "Kayıtlı Belgeleri Gör / Sil ($dc belge)"
        )
        AlertDialog.Builder(act)
            .setTitle("Kişisel Beyin ($dc belge, $fc bilgi)")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> launchOpenDoc(act, REQ_IMPORT_DOC)
                    1 -> {
                        val box = LinearLayout(act).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
                        }
                        val tIn = EditText(act).apply { hint = "Başlık (ör. Fizik Notları)" }
                        val bIn = EditText(act).apply { hint = "Metin"; minLines = 3 }
                        box.addView(tIn); box.addView(bIn)
                        AlertDialog.Builder(act)
                            .setTitle("Yeni Not")
                            .setView(box)
                            .setPositiveButton("Kaydet") { _, _ ->
                                val id = JarvisBrainDB.saveDoc(act, tIn.text.toString(), bIn.text.toString(), "manual")
                                safeNotify(onMessage, if (id > 0) "Not kişisel beyne kaydedildi." else "Metin boş.")
                            }.setNegativeButton("İptal", null).show()
                    }
                    2 -> safeNotify(onMessage, JarvisBrainDB.makeStudyQuestions(act, "", 5))
                    3 -> launchCreatePack(act)
                    4 -> launchOpenDoc(act, REQ_IMPORT_PACK)
                    5 -> {
                        val docs = JarvisBrainDB.listDocs(act, 50)
                        if (docs.isEmpty()) Toast.makeText(act, "Kayıtlı belge yok.", Toast.LENGTH_SHORT).show()
                        else AlertDialog.Builder(act)
                            .setTitle("Belgeler")
                            .setItems(docs.map { "${it.title} (${it.content.length} kar.)" }.toTypedArray()) { _, i ->
                                JarvisBrainDB.deleteDoc(act, docs[i].id)
                                safeNotify(onMessage, "Belge silindi: ${docs[i].title}")
                            }.setNegativeButton("Kapat", null).show()
                    }
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    fun showAutoDialog(act: Activity, onMessage: (String) -> Unit) {
        val rules = JarvisAuto.listRules(act)
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        box.addView(infoText(act, JarvisAuto.formatRules(act)))
        val cmdIn = EditText(act).apply { hint = "Ör. otomasyon ekle: pil %20 altına düşünce sessize al" }
        box.addView(cmdIn)
        box.addView(makeBtn(act, "Kural Ekle") {
            val res = JarvisAuto.tryHandleCommand(act, cmdIn.text.toString()) ?: "Ör. otomasyon ekle: saat 08:00 brifing"
            safeNotify(onMessage, res)
        })
        if (rules.isNotEmpty()) {
            box.addView(makeBtn(act, "Mevcut Kural Aç/Kapat veya Sil") {
                AlertDialog.Builder(act)
                    .setTitle("Kurallar")
                    .setItems(rules.map { "#${it.id} [${if (it.enabled) "AÇIK" else "KAPALI"}] ${it.trigger.label} -> ${it.action}" }.toTypedArray()) { _, idx ->
                        val r = rules[idx]
                        AlertDialog.Builder(act)
                            .setTitle("Kural #${r.id}")
                            .setItems(arrayOf(if (r.enabled) "Kapat" else "Aç", "Sil")) { _, c ->
                                if (c == 0) JarvisAuto.setRuleEnabled(act, r.id, !r.enabled)
                                else JarvisAuto.removeRule(act, r.id)
                                safeNotify(onMessage, "Kural #${r.id} güncellendi.")
                            }.show()
                    }.show()
            })
        }
        AlertDialog.Builder(act)
            .setTitle("Otomasyon Kuralları")
            .setView(ScrollView(act).apply { addView(box) })
            .setNegativeButton("Kapat", null)
            .show()
    }

    fun showAccessDialog(act: Activity, onMessage: (String) -> Unit) {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
        }
        val lockCb = CheckBox(act).apply {
            text = "Çift Kademeli Güvenlik Kilidi (Sesli + Dokunmalı Onay)"
            isChecked = JarvisApproval.isEnabled(act)
        }
        box.addView(lockCb)
        box.addView(infoText(act, "Ekran Ajanı (Accessibility): ${if (JarvisAccessibilityService.isConnected()) "AÇIK" else "KAPALI"}"))
        box.addView(makeBtn(act, "Erişilebilirlik Ayarlarını Aç") { JarvisAccessibilityService.openSettings(act) })
        box.addView(infoText(act, "Shizuku: ${JarvisShizuku.status(act)}"))
        box.addView(makeBtn(act, "Yerel Kayıp Cihaz Alarmını Çaldır") { safeNotify(onMessage, JarvisEmergency.startLocalSiren(act)) })
        box.addView(makeBtn(act, "Alarmı Durdur") { safeNotify(onMessage, JarvisEmergency.stopLocalSiren(act)) })
        AlertDialog.Builder(act)
            .setTitle("Güvenlik & Tam Erişim")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("Kaydet") { _, _ ->
                JarvisApproval.setEnabled(act, lockCb.isChecked)
                Toast.makeText(act, "Güvenlik ayarları kaydedildi.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    fun promptFirstLaunchModel(act: Activity, onMessage: (String) -> Unit) {
        if (act.isFinishing || act.isDestroyed) return
        if (!JarvisEmbeddedEngine.hasBinary(act)) return
        if (JarvisLocalLLM.listDownloaded(act).isNotEmpty()) return
        val prefs = act.getSharedPreferences("jarvis_v4_llm", Context.MODE_PRIVATE)
        if (prefs.getBoolean("skip_first_model_prompt", false)) return
        val p3 = JarvisLocalLLM.presets.firstOrNull { it.id == "qwen3" } ?: return
        val p15 = JarvisLocalLLM.presets.firstOrNull { it.id == "qwen15" } ?: return
        AlertDialog.Builder(act)
            .setTitle("Yerel AI Modelini İndir")
            .setMessage(
                "J.A.R.V.I.S. motoru (llama-server) APK içinde hazır.\n" +
                "Gemini ve internet olmadan doğal Türkçe sohbet için bir kez model indirin:\n\n" +
                "• Qwen2.5 3B (~2.1 GB): En güçlü Türkçe (8 GB RAM önerilir)\n" +
                "• Qwen2.5 1.5B (~1.1 GB): Yaklaşık 2x daha hızlı yanıt\n\n" +
                "Wi-Fi ve en az 3 GB boş alan önerilir."
            )
            .setCancelable(false)
            .setPositiveButton("3B İndir (~2.1 GB)") { _, _ ->
                startModelDownload(act, p3.url, p3.fileName, onMessage)
            }
            .setNeutralButton("1.5B İndir (~1.1 GB)") { _, _ ->
                startModelDownload(act, p15.url, p15.fileName, onMessage)
            }
            .setNegativeButton("Şimdi Değil") { _, _ ->
                prefs.edit().putBoolean("skip_first_model_prompt", true).apply()
            }
            .show()
    }
}
