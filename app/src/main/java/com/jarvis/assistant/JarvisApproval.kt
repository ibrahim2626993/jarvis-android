package com.jarvis.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong

object JarvisApproval {
    private const val PREFS = "jarvis_v4_approval"
    private const val KEY_ENABLED = "lock_enabled"
    private const val TIMEOUT_MS = 45_000L

    enum class Risk { LOW, HIGH }

    data class Pending(
        val id: Long,
        val title: String,
        val detail: String,
        val expiresAt: Long,
        val onApprove: () -> Unit,
        val onCancel: (() -> Unit)?
    )

    interface UiBridge {
        fun onPendingChanged(pending: Pending?)
    }

    private val ui = Handler(Looper.getMainLooper())
    private val seq = AtomicLong(1L)
    private val lock = Any()

    @Volatile
    private var current: Pending? = null
    private var timeoutTask: Runnable? = null

    @Volatile
    var uiBridge: UiBridge? = null

    private val cancelRe = Regex(
        "\\b(iptal|vazgec|hayir|durdur|yapma|reddet|olmaz|onaylama|onaylamiyorum|istemiyorum)\\b"
    )
    private val approveRe = Regex(
        "\\b(onayliyorum|onayla|onay|evet|kabul|uygula|devam et|tamam|olur|gonder)\\b"
    )

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getPending(): Pending? = synchronized(lock) {
        val p = current
        if (p != null && System.currentTimeMillis() > p.expiresAt) {
            clearLocked()
            null
        } else {
            p
        }
    }

    fun hasPending(): Boolean = getPending() != null

    fun promptText(p: Pending): String = buildString {
        append("Güvenlik onayı gerekiyor: ${p.title}.")
        if (p.detail.isNotBlank()) append(" ${p.detail}.")
        append(" Dokunarak veya sesle 'onaylıyorum' ya da 'iptal' deyin.")
    }

    /**
     * true  -> Onay bekleniyor (UI ve sesli yanit acilmali).
     * false -> Risk LOW veya kilit kapali; islem aninda calistirildi.
     */
    fun request(
        ctx: Context,
        title: String,
        detail: String = "",
        risk: Risk = Risk.HIGH,
        forceConfirm: Boolean = false,
        onCancel: (() -> Unit)? = null,
        onApprove: () -> Unit
    ): Boolean {
        if (!forceConfirm && (risk == Risk.LOW || !isEnabled(ctx))) {
            onApprove()
            return false
        }

        val id = seq.getAndIncrement()
        val pending = Pending(
            id = id,
            title = title.trim().ifEmpty { "Kritik İşlem" },
            detail = detail.trim(),
            expiresAt = System.currentTimeMillis() + TIMEOUT_MS,
            onApprove = onApprove,
            onCancel = onCancel
        )
        val replaced: Pending?
        synchronized(lock) {
            replaced = current
            timeoutTask?.let { ui.removeCallbacks(it) }
            current = pending
            val task = Runnable { expire(id) }
            timeoutTask = task
            ui.postDelayed(task, TIMEOUT_MS)
        }
        replaced?.onCancel?.invoke()
        JarvisHudAudio.play("alert", JarvisStore.getBool(ctx, "sfx_enabled", true))
        notifyUi(pending)
        return true
    }

    fun approveCurrent(): String {
        val p = takeCurrent() ?: return "Bekleyen güvenlik onayı yok."
        notifyUi(null)
        return try {
            p.onApprove()
            "Onaylandı: ${p.title}."
        } catch (_: Exception) {
            "İşlem çalıştırılırken hata oluştu."
        }
    }

    fun cancelCurrent(): String {
        val p = takeCurrent() ?: return "İptal edilecek bekleyen işlem yok."
        notifyUi(null)
        p.onCancel?.invoke()
        return "İptal edildi: ${p.title}."
    }

    /**
     * Bekleyen onay varken gelen ses/metin yanitini yakalar.
     * Eslesme yoksa null doner ve normal komut isleme devam eder.
     */
    fun tryHandleVoice(raw: String): String? {
        if (!hasPending()) return null
        val n = JarvisLocalAI.trNorm(raw)
        if (n.isEmpty()) return null
        if (cancelRe.containsMatchIn(n)) return cancelCurrent()
        if (approveRe.containsMatchIn(n)) return approveCurrent()
        return null
    }

    private fun expire(id: Long) {
        val expired: Pending?
        synchronized(lock) {
            if (current?.id != id) return
            expired = current
            clearLocked()
        }
        notifyUi(null)
        expired?.onCancel?.invoke()
    }

    private fun takeCurrent(): Pending? = synchronized(lock) {
        val p = current ?: return null
        clearLocked()
        if (System.currentTimeMillis() > p.expiresAt) {
            p.onCancel?.invoke()
            return null
        }
        p
    }

    private fun clearLocked() {
        current = null
        timeoutTask?.let { ui.removeCallbacks(it) }
        timeoutTask = null
    }

    private fun notifyUi(pending: Pending?) {
        ui.post { uiBridge?.onPendingChanged(pending) }
    }
}
