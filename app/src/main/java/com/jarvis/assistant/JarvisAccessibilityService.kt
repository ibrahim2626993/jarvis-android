package com.jarvis.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        private const val MAX_NODES = 250
        private const val MAX_DEPTH = 18

        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun openSettings(ctx: Context) {
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) { }
        }
    }

    private val hook: (String, String) -> String? = { action, text -> handleAgentAction(action, text) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        JarvisAgentServer.onActionHook = hook
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Pil tasarrufu için yalnızca komut geldiğinde aktif pencere okunur.
    }

    override fun onInterrupt() { }

    override fun onUnbind(intent: Intent?): Boolean {
        if (JarvisAgentServer.onActionHook === hook) JarvisAgentServer.onActionHook = null
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (JarvisAgentServer.onActionHook === hook) JarvisAgentServer.onActionHook = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun handleAgentAction(action: String, text: String): String? = when (action) {
        "lock" -> lockScreen()
        "home" -> doGlobal(GLOBAL_ACTION_HOME, "Ana ekrana dönüldü.")
        "back" -> doGlobal(GLOBAL_ACTION_BACK, "Geri gidildi.")
        "recents" -> doGlobal(GLOBAL_ACTION_RECENTS, "Son uygulamalar açıldı.")
        "notifications" -> doGlobal(GLOBAL_ACTION_NOTIFICATIONS, "Bildirim paneli açıldı.")
        "quick_settings" -> doGlobal(GLOBAL_ACTION_QUICK_SETTINGS, "Hızlı ayarlar açıldı.")
        "power_dialog" -> doGlobal(GLOBAL_ACTION_POWER_DIALOG, "Güç menüsü açıldı.")
        "screenshot" -> takeScreenshotGlobal()
        "read_screen" -> readScreenSummary()
        "click_text" -> clickByText(text)
        "scroll" -> scrollScreen(text)
        "type_text" -> typeIntoFocused(text)
        else -> null
    }

    fun doGlobal(code: Int, okMsg: String): String =
        if (performGlobalAction(code)) okMsg else "Sistem eylemi çalıştırılamadı."

    fun lockScreen(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            doGlobal(GLOBAL_ACTION_LOCK_SCREEN, "Ekran kilitlendi.")
        } else {
            "Ekran kilidi için Android 9 ve üzeri gerekiyor."
        }

    fun takeScreenshotGlobal(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            doGlobal(GLOBAL_ACTION_TAKE_SCREENSHOT, "Ekran görüntüsü alındı.")
        } else {
            "Ekran görüntüsü için Android 9 ve üzeri gerekiyor."
        }

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty() && out.size < MAX_NODES) {
            val (node, depth) = stack.removeFirst()
            out.add(node)
            if (depth >= MAX_DEPTH) continue
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                stack.addLast(child to (depth + 1))
            }
        }
        return out
    }

    fun readScreenSummary(maxItems: Int = 35): String {
        val root = rootInActiveWindow ?: return "Aktif ekran okunamadı."
        val pkg = root.packageName?.toString().orEmpty()
        val seen = LinkedHashSet<String>()
        val items = mutableListOf<String>()
        for (node in collectNodes(root)) {
            if (!node.isVisibleToUser) continue
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            val lbl = if (t.isNotEmpty()) t else d
            if (lbl.isEmpty() || lbl.length > 120) continue
            val norm = JarvisLocalAI.trNorm(lbl)
            if (norm.isEmpty() || !seen.add(norm)) continue
            items.add(if (node.isClickable) "[$lbl]" else lbl)
            if (items.size >= maxItems) break
        }
        if (items.isEmpty()) return "Ekranda okunabilir metin bulunamadı."
        val head = if (pkg.isNotEmpty()) "Ekran ($pkg): " else "Ekran: "
        return head + items.joinToString(" | ")
    }

    fun clickByText(target: String): String {
        val q = JarvisLocalAI.trNorm(target)
        if (q.isEmpty()) return "Tıklanacak öğe adı boş."
        val root = rootInActiveWindow ?: return "Aktif ekran okunamadı."
        val nodes = collectNodes(root).filter { it.isVisibleToUser }

        fun matches(node: AccessibilityNodeInfo, exact: Boolean): Boolean {
            val t = JarvisLocalAI.trNorm(node.text?.toString().orEmpty())
            val d = JarvisLocalAI.trNorm(node.contentDescription?.toString().orEmpty())
            return if (exact) (t == q || d == q) else (t.contains(q) || d.contains(q))
        }

        val hit = nodes.firstOrNull { matches(it, true) }
            ?: nodes.firstOrNull { matches(it, false) }
            ?: return "\"$target\" öğesi ekranda bulunamadı."

        var p: AccessibilityNodeInfo? = hit
        var steps = 0
        while (p != null && steps < 4) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return "\"$target\" tıklandı."
            }
            p = p.parent
            steps++
        }

        val rect = Rect()
        hit.getBoundsInScreen(rect)
        return if (!rect.isEmpty && tapAt(rect.exactCenterX(), rect.exactCenterY())) {
            "\"$target\" üzerine dokunuldu."
        } else {
            "\"$target\" tıklanamadı."
        }
    }

    fun typeIntoFocused(text: String): String {
        if (text.isEmpty()) return "Yazılacak metin boş."
        val root = rootInActiveWindow ?: return "Aktif ekran okunamadı."
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = when {
            focused != null && focused.isEditable -> focused
            else -> collectNodes(root).firstOrNull { it.isVisibleToUser && it.isEditable }
        } ?: return "Ekranda yazı yazılabilecek kutu bulunamadı."

        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            "Metin yazıldı."
        } else {
            "Metin kutusuna yazılamadı."
        }
    }

    fun scrollScreen(dirRaw: String): String {
        val dir = JarvisLocalAI.trNorm(dirRaw)
        val isUp = dir.contains("yukari") || dir.contains("up")
        val isLeft = dir.contains("sol") || dir.contains("left")
        val isRight = dir.contains("sag") || dir.contains("right")
        val root = rootInActiveWindow ?: return "Aktif ekran okunamadı."

        if (!isLeft && !isRight) {
            val action = if (isUp) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            val scrollable = collectNodes(root).firstOrNull { it.isVisibleToUser && it.isScrollable }
            if (scrollable != null && scrollable.performAction(action)) {
                return if (isUp) "Yukarı kaydırıldı." else "Aşağı kaydırıldı."
            }
        }

        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        if (w <= 0f || h <= 0f) return "Ekran boyutu okunamadı."
        val (x1, y1, x2, y2) = when {
            isUp -> listOf(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.75f)
            isLeft -> listOf(w * 0.2f, h * 0.5f, w * 0.8f, h * 0.5f)
            isRight -> listOf(w * 0.8f, h * 0.5f, w * 0.2f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f)
        }
        return if (swipe(x1, y1, x2, y2)) "Ekran kaydırıldı." else "Ekran kaydırılamadı."
    }

    private fun tapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}
