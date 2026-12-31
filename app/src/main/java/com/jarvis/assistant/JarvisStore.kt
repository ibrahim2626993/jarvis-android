package com.jarvis.assistant

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

data class ChatMsg(val role: String, val text: String, val time: Long)
data class NoteItem(val id: Long, val text: String, val time: Long)
data class ReminderItem(val id: Int, val text: String, val triggerAtMs: Long)
data class ProtocolItem(val name: String, val commands: List<String>)
data class NotifItem(val app: String, val title: String, val text: String, val time: Long)
data class WakeMatch(val matchedWord: String, val commandAfter: String)

object JarvisStore {
    private const val PREF_NAME = "jarvis_v2_prefs"
    val trLocale = Locale("tr", "TR")

    const val DEFAULT_WAKE_WORDS = "jarvis, hey jarvis, uyan jarvis, hey sistem, asistan, bilgisayar"

    private val jarvisPhoneticVariants = setOf(
        "jarvis", "jarvıs", "carvis", "carvıs", "yarvis", "yarvıs",
        "cervis", "cervıs", "jarviş", "çarvis", "çarvıs", "jarwis",
        "jarvez", "jarves", "darvis", "javis", "jervis", "harvis", "garvis", "tarvis",
        "sarvis", "şarvis", "canvis", "jarfiz", "jarviz", "carviz", "yarviz", "jerviz", "cerviz", "jarvi", "yarvi"
    )

    private val shortGreetingPrefixes = setOf("hey", "hi", "selam", "uyan", "alo", "eh", "ey", "merhaba")

    private val recentNotifications = mutableListOf<NotifItem>()

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getString(ctx: Context, key: String, def: String = ""): String =
        prefs(ctx).getString(key, def) ?: def

    fun setString(ctx: Context, key: String, value: String) {
        prefs(ctx).edit().putString(key, value).apply()
    }

    fun getBool(ctx: Context, key: String, def: Boolean): Boolean =
        prefs(ctx).getBoolean(key, def)

    fun setBool(ctx: Context, key: String, value: Boolean) {
        prefs(ctx).edit().putBoolean(key, value).apply()
    }

    fun getFloat(ctx: Context, key: String, def: Float): Float =
        prefs(ctx).getFloat(key, def)

    fun setFloat(ctx: Context, key: String, value: Float) {
        prefs(ctx).edit().putFloat(key, value).apply()
    }

    fun getInt(ctx: Context, key: String, def: Int): Int =
        prefs(ctx).getInt(key, def)

    fun setInt(ctx: Context, key: String, value: Int) {
        prefs(ctx).edit().putInt(key, value).apply()
    }

    // ---------- WAKE WORDS ----------

    fun getWakeWordsRaw(ctx: Context): String =
        getString(ctx, "wake_words", DEFAULT_WAKE_WORDS).ifBlank { DEFAULT_WAKE_WORDS }

    fun setWakeWordsRaw(ctx: Context, raw: String) {
        setString(ctx, "wake_words", raw.ifBlank { DEFAULT_WAKE_WORDS })
    }

    fun getWakeWords(ctx: Context): List<String> =
        getWakeWordsRaw(ctx)
            .split(",", ";", "\n")
            .map { normalizeText(it) }
            .filter { it.isNotBlank() }
            .distinct()

    fun normalizeText(input: String): String =
        input.lowercase(trLocale)
            .replace(Regex("""[.,!?;:()\[\]{}"'’“”]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    fun matchWakeWord(ctx: Context, transcript: String): WakeMatch? {
        val rawTrim = transcript.trim()
        val normFull = normalizeText(rawTrim)
        if (normFull.isEmpty()) return null

        val tokens = normFull.split(" ").filter { it.isNotBlank() }
        val wakeWords = getWakeWords(ctx)

        // Uzun ifadeleri önce dene ("hey jarvis" -> "jarvis")
        val sorted = wakeWords.sortedByDescending { it.length }

        for (wake in sorted) {
            val wTokens = wake.split(" ").filter { it.isNotBlank() }
            if (wTokens.isEmpty() || wTokens.size > tokens.size) continue

            // Cümlenin herhangi bir yerindeki 1..4 kelimelik pencereyi tara (ilk 5 token içinde)
            val maxStart = minOf(tokens.size - wTokens.size, 10)
            for (start in 0..maxStart) {
                val slice = tokens.subList(start, start + wTokens.size)
                if (phraseMatches(slice, wTokens)) {
                    val afterTokens = tokens.subList(start + wTokens.size, tokens.size)
                    val afterCmd = stripLeadingFillers(afterTokens.joinToString(" "))
                    return WakeMatch(wake, afterCmd)
                }
            }
        }

        // Eğer listede "jarvis" veya "hey jarvis" varsa, "hey servis" / "uyan servis" gibi varyantları da yakala
        if (wakeWords.any { it.contains("jarvis") }) {
            for (i in 0 until minOf(tokens.size, 10)) {
                val t = tokens[i]
                if (t in jarvisPhoneticVariants) {
                    val after = stripLeadingFillers(tokens.subList(i + 1, tokens.size).joinToString(" "))
                    return WakeMatch("jarvis", after)
                }
                if (i + 1 < tokens.size && t in shortGreetingPrefixes && tokens[i + 1] in setOf("servis", "servisi", "cavit", "cervis", "carvis", "yarvis", "çarvis", "sarvis", "dervis", "tervis", "jerviz")) {
                    val after = stripLeadingFillers(tokens.subList(i + 2, tokens.size).joinToString(" "))
                    return WakeMatch("hey jarvis", after)
                }
            }
        }
        return null
    }

    private fun phraseMatches(heard: List<String>, target: List<String>): Boolean {
        if (heard.size != target.size) return false
        for (i in heard.indices) {
            val h = heard[i]
            val t = target[i]
            if (h == t) continue
            if (t == "jarvis" && h in jarvisPhoneticVariants) continue
            if (t == "hey" && h in setOf("ey", "eh", "hi", "hay")) continue
            val maxDist = when {
                t.length >= 8 -> 2
                t.length >= 5 -> 1
                else -> 0
            }
            if (maxDist > 0 && editDistance(h, t) <= maxDist) continue
            return false
        }
        return true
    }

    private fun stripLeadingFillers(s: String): String {
        return s.replace(Regex("""^(efendim|lütfen|bana|sana|bir|şey|hey)\s+"""), "").trim()
    }

    private fun editDistance(a: String, b: String): Int {
        if (abs(a.length - b.length) > 2) return 99
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val cur = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = cur
            }
        }
        return dp[b.length]
    }

    // ---------- KİŞİSEL BİLGİ & HAFIZA ----------

    fun getUserName(ctx: Context): String = getString(ctx, "user_name", "")
    fun setUserName(ctx: Context, name: String) = setString(ctx, "user_name", name.trim())

    fun getMemories(ctx: Context): MutableList<String> {
        val list = mutableListOf<String>()
        val raw = getString(ctx, "memories_json", "[]")
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) list.add(arr.getString(i))
        } catch (_: Exception) { }
        return list
    }

    fun addMemory(ctx: Context, fact: String) {
        val clean = fact.trim()
        if (clean.isEmpty()) return
        val list = getMemories(ctx)
        if (list.none { it.equals(clean, ignoreCase = true) }) {
            list.add(clean)
            if (list.size > 30) list.removeAt(0)
            saveStringList(ctx, "memories_json", list)
        }
    }

    fun clearMemories(ctx: Context) {
        setString(ctx, "memories_json", "[]")
    }

    private fun saveStringList(ctx: Context, key: String, items: List<String>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        setString(ctx, key, arr.toString())
    }

    // ---------- NOTLAR ----------

    fun getNotes(ctx: Context): MutableList<NoteItem> {
        val list = mutableListOf<NoteItem>()
        try {
            val arr = JSONArray(getString(ctx, "notes_json", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(NoteItem(o.getLong("id"), o.getString("text"), o.getLong("time")))
            }
        } catch (_: Exception) { }
        return list
    }

    fun addNote(ctx: Context, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val list = getNotes(ctx)
        list.add(0, NoteItem(System.currentTimeMillis(), clean, System.currentTimeMillis()))
        if (list.size > 50) list.removeAt(list.lastIndex)
        saveNotes(ctx, list)
    }

    fun clearNotes(ctx: Context) = setString(ctx, "notes_json", "[]")

    private fun saveNotes(ctx: Context, list: List<NoteItem>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("text", it.text).put("time", it.time))
        }
        setString(ctx, "notes_json", arr.toString())
    }

    // ---------- HATIRLATICILAR ----------

    fun getReminders(ctx: Context): MutableList<ReminderItem> {
        val list = mutableListOf<ReminderItem>()
        try {
            val arr = JSONArray(getString(ctx, "reminders_json", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(ReminderItem(o.getInt("id"), o.getString("text"), o.getLong("triggerAtMs")))
            }
        } catch (_: Exception) { }
        return list.sortedBy { it.triggerAtMs }.toMutableList()
    }

    fun addReminder(ctx: Context, text: String, triggerAtMs: Long): ReminderItem {
        val nextId = getInt(ctx, "next_rem_id", 1000) + 1
        setInt(ctx, "next_rem_id", nextId)
        val item = ReminderItem(nextId, text.trim(), triggerAtMs)
        val list = getReminders(ctx)
        list.add(item)
        saveReminders(ctx, list)
        return item
    }

    fun removeReminder(ctx: Context, id: Int) {
        val list = getReminders(ctx).filter { it.id != id }
        saveReminders(ctx, list)
    }

    private fun saveReminders(ctx: Context, list: List<ReminderItem>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("text", it.text).put("triggerAtMs", it.triggerAtMs))
        }
        setString(ctx, "reminders_json", arr.toString())
    }

    // ---------- PROTOKOLLER ----------

    fun getProtocols(ctx: Context): MutableList<ProtocolItem> {
        val raw = getString(ctx, "protocols_json", "")
        if (raw.isBlank()) {
            val defaults = listOf(
                ProtocolItem("uyku protokolü", listOf("sesi 15 yap", "parlaklık 10 yap", "rahatsız etme aç", "feneri kapat")),
                ProtocolItem("odak protokolü", listOf("rahatsız etme aç", "parlaklık 50 yap", "25 dakika sayaç kur")),
                ProtocolItem("sabah brifingi", listOf("durum raporu", "notlarımı oku", "yeni mesajım var mı")),
                ProtocolItem("tasarruf protokolü", listOf("parlaklık 15 yap", "sesi 20 yap", "feneri kapat"))
            )
            saveProtocols(ctx, defaults)
            return defaults.toMutableList()
        }
        val list = mutableListOf<ProtocolItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val cmdsArr = o.getJSONArray("cmds")
                val cmds = mutableListOf<String>()
                for (j in 0 until cmdsArr.length()) cmds.add(cmdsArr.getString(j))
                list.add(ProtocolItem(o.getString("name"), cmds))
            }
        } catch (_: Exception) { }
        return list
    }

    fun addProtocol(ctx: Context, name: String, cmds: List<String>) {
        val cleanName = name.lowercase(trLocale).trim()
        val cleanCmds = cmds.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanName.isEmpty() || cleanCmds.isEmpty()) return
        val list = getProtocols(ctx).filterNot { it.name.equals(cleanName, ignoreCase = true) }.toMutableList()
        list.add(ProtocolItem(cleanName, cleanCmds))
        saveProtocols(ctx, list)
    }

    fun deleteProtocol(ctx: Context, name: String) {
        saveProtocols(ctx, getProtocols(ctx).filterNot { it.name.equals(name, ignoreCase = true) })
    }

    private fun saveProtocols(ctx: Context, list: List<ProtocolItem>) {
        val arr = JSONArray()
        list.forEach { p ->
            val ca = JSONArray()
            p.commands.forEach { ca.put(it) }
            arr.put(JSONObject().put("name", p.name).put("cmds", ca))
        }
        setString(ctx, "protocols_json", arr.toString())
    }

    // ---------- SOHBET GEÇMİŞİ ----------

    fun getChat(ctx: Context): MutableList<ChatMsg> {
        val list = mutableListOf<ChatMsg>()
        try {
            val arr = JSONArray(getString(ctx, "chat_json", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(ChatMsg(o.getString("role"), o.getString("text"), o.getLong("time")))
            }
        } catch (_: Exception) { }
        return list
    }

    fun appendChat(ctx: Context, role: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val list = getChat(ctx)
        list.add(ChatMsg(role, clean, System.currentTimeMillis()))
        while (list.size > 40) list.removeAt(0)
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("role", it.role).put("text", it.text).put("time", it.time))
        }
        setString(ctx, "chat_json", arr.toString())
    }

    fun clearChat(ctx: Context) = setString(ctx, "chat_json", "[]")

    // ---------- BİLDİRİM HAFIZASI ----------

    fun addNotification(app: String, title: String, text: String) {
        synchronized(recentNotifications) {
            if (recentNotifications.any { it.app == app && it.title == title && it.text == text }) return
            recentNotifications.add(0, NotifItem(app, title, text, System.currentTimeMillis()))
            while (recentNotifications.size > 15) recentNotifications.removeAt(recentNotifications.lastIndex)
        }
    }

    fun getNotifications(): List<NotifItem> =
        synchronized(recentNotifications) { recentNotifications.toList() }

    fun clearNotifications() =
        synchronized(recentNotifications) { recentNotifications.clear() }
}
