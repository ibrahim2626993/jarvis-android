package com.jarvis.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

object JarvisLocalAI {
    private const val PREFS = "jarvis_local_ai"
    private const val KEY_MEM = "qa_memory"
    private const val KEY_PERSONA = "persona_id"
    private val trLocale = Locale("tr", "TR")

    enum class Persona(val id: String, val label: String) {
        CLASSIC("classic", "Klasik Uşak"),
        BRIEF("brief", "Kısa Komuta"),
        STUDY("study", "Ders Modu"),
        WITTY("witty", "Esprili")
    }

    data class MemoryPair(val q: String, val a: String)

    private val knowledgeBase = listOf(
        MemoryPair("yapay zeka nedir ai", "Yapay zeka, bilgisayarların öğrenme, tahmin etme ve karar verme gibi insan benzeri görevleri gerçekleştirmesini sağlayan sistemlerdir."),
        MemoryPair("cpu islemci nedir", "İşlemci (CPU), cihazdaki tüm hesaplamaları ve komutları yürüten ana beyindir."),
        MemoryPair("ram bellek nedir", "RAM, çalışan uygulama ve verilerin geçici olarak hızlı erişim için tutulduğu çalışma belleğidir."),
        MemoryPair("gpu ekran karti nedir", "GPU, özellikle grafik çizimleri ve yapay zeka gibi paralel hesaplamaları hızlandıran işlemcidir."),
        MemoryPair("api nedir", "API, iki farklı yazılımın birbiriyle veri ve komut alışverişi yapmasını sağlayan arayüzdür."),
        MemoryPair("algoritma nedir", "Algoritma, bir problemi çözmek için izlenen adım adım ve kesin kurallar dizisidir."),
        MemoryPair("felsefe nedir", "Felsefe; varlık, bilgi, değer ve düşünme üzerine akıl yürüterek temel sorulara yanıt arayan disiplindir."),
        MemoryPair("newton hareket yasalari", "1: Eylemsizlik, 2: F = m * a (temel yasa), 3: Etki-tepki yasası."),
        MemoryPair("ohm yasasi direnc voltaj akim", "Ohm yasasına göre V = I * R formülüyle gerilim, akım ve direnç ilişkilidir."),
        MemoryPair("pil omru sarj ipucu", "Pil ömrünü uzatmak için ekran parlaklığını azaltın, gereksiz arka plan servislerini kapatın ve şarjı mümkünse yüzde 20-80 arasında tutun."),
        MemoryPair("ingilizce hello hi merhaba", "hello / hi = merhaba."),
        MemoryPair("ingilizce thanks thank you tesekkur", "thank you / thanks = teşekkür ederim."),
        MemoryPair("ingilizce water su", "water = su."),
        MemoryPair("ingilizce book kitap", "book = kitap."),
        MemoryPair("ingilizce time zaman saat", "time = zaman / saat."),
        MemoryPair("ingilizce friend arkadas", "friend = arkadaş.")
    )

    private val stopWords = setOf(
        "ve", "ile", "bir", "bu", "su", "o", "mi", "mu", "ne", "kim", "nasil",
        "nedir", "bana", "benim", "sen", "senin", "icin", "de", "da", "ise", "gibi", "daha", "cok"
    )

    private val jokes = listOf(
        "İki bit buluşmuş; biri diğerine 'Bugün biraz sıfır hissediyorum' demiş.",
        "Programcı bakkala gider: 'Bir ekmek al, yumurta varsa on tane al.' Eve on ekmekle döner.",
        "Wi-Fi sinyali zayıflayınca moralim de düşüyor, ikimiz de bağlantı arıyoruz."
    )

    private val quotes = listOf(
        "Küçük ama düzenli adımlar, büyük sıçramalardan daha uzağa taşır.",
        "Önce çalışan bir sürüm yap, sonra mükemmel hâle getir.",
        "Odaklandığın şey büyür; dikkatini en önemli işe ver."
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getPersona(ctx: Context): Persona {
        val id = prefs(ctx).getString(KEY_PERSONA, Persona.CLASSIC.id)
        return Persona.values().firstOrNull { it.id == id } ?: Persona.CLASSIC
    }

    fun setPersona(ctx: Context, persona: Persona) {
        prefs(ctx).edit().putString(KEY_PERSONA, persona.id).apply()
    }

    fun personaPrompt(ctx: Context): String = when (getPersona(ctx)) {
        Persona.CLASSIC -> "Kibar, sakin ve net bir J.A.R.V.I.S. asistanı gibi konuş."
        Persona.BRIEF -> "Çok kısa, tek cümlelik ve doğrudan komut tarzında cevap ver."
        Persona.STUDY -> "Öğretici, sade ve adım adım açıklayan bir çalışma koçu gibi konuş."
        Persona.WITTY -> "Zeki, hafif esprili ama yine de yardımcı ve net bir tonda konuş."
    }

    fun trNorm(s: String): String = s.lowercase(trLocale)
        .replace('ç', 'c').replace('ğ', 'g').replace('ı', 'i')
        .replace('ö', 'o').replace('ş', 's').replace('ü', 'u')
        .replace('â', 'a').replace('î', 'i').replace('û', 'u')
        .replace(Regex("[^a-z0-9\\s+\\-*/().,%^]"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private fun stem(w: String): String {
        val suffixes = listOf("misin", "musun", "lerden", "lardan", "lerin", "larin", "ler", "lar", "den", "dan", "nin", "nun", "dir", "tir")
        for (sf in suffixes) {
            if (w.length > sf.length + 2 && w.endsWith(sf)) return w.dropLast(sf.length)
        }
        return w
    }

    fun tokenize(s: String): List<String> = trNorm(s)
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 2 && it !in stopWords }
        .map { stem(it) }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val cur = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = min(min(dp[j] + 1, dp[j - 1] + 1), prev + cost)
                prev = cur
            }
        }
        return dp[b.length]
    }

    fun fuzzyHas(raw: String, vararg targets: String): Boolean {
        val tokens = trNorm(raw).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        val full = trNorm(raw)
        for (t in targets) {
            val tn = trNorm(t)
            if (full.contains(tn)) return true
            if (!tn.contains(' ') && tn.length >= 5) {
                val maxDist = if (tn.length >= 8) 2 else 1
                if (tokens.any { it.length >= 4 && levenshtein(it, tn) <= maxDist }) return true
            }
        }
        return false
    }

    fun getMemories(ctx: Context): MutableList<MemoryPair> {
        val raw = prefs(ctx).getString(KEY_MEM, "[]") ?: "[]"
        val out = mutableListOf<MemoryPair>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(MemoryPair(o.optString("q"), o.optString("a")))
            }
        } catch (_: Exception) { }
        return out
    }

    fun learn(ctx: Context, q: String, a: String) {
        val list = getMemories(ctx)
        val qn = trNorm(q)
        list.removeAll { trNorm(it.q) == qn }
        list.add(MemoryPair(q.trim(), a.trim()))
        val arr = JSONArray()
        list.takeLast(120).forEach { arr.put(JSONObject().put("q", it.q).put("a", it.a)) }
        prefs(ctx).edit().putString(KEY_MEM, arr.toString()).apply()
    }

    fun forget(ctx: Context, q: String): Boolean {
        val list = getMemories(ctx)
        val qn = trNorm(q)
        val before = list.size
        list.removeAll { trNorm(it.q).contains(qn) || qn.contains(trNorm(it.q)) }
        if (list.size == before) return false
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("q", it.q).put("a", it.a)) }
        prefs(ctx).edit().putString(KEY_MEM, arr.toString()).apply()
        return true
    }

    fun clearMemories(ctx: Context) {
        prefs(ctx).edit().remove(KEY_MEM).apply()
    }

    private fun retrieveBest(query: String, docs: List<MemoryPair>, threshold: Double): Pair<MemoryPair, Double>? {
        val qToks = tokenize(query)
        if (qToks.isEmpty() || docs.isEmpty()) return null
        val docToks = docs.map { tokenize(it.q + " " + it.a.take(60)) }
        val df = mutableMapOf<String, Int>()
        docToks.forEach { ts -> ts.toSet().forEach { df[it] = (df[it] ?: 0) + 1 } }
        val n = docs.size.toDouble()
        fun vec(ts: List<String>): Map<String, Double> {
            val tf = mutableMapOf<String, Int>()
            ts.forEach { tf[it] = (tf[it] ?: 0) + 1 }
            return tf.mapValues { (k, v) -> v * (ln((n + 1.0) / ((df[k] ?: 0) + 1.0)) + 1.0) }
        }
        val qv = vec(qToks)
        val qNorm = sqrt(qv.values.sumOf { it * it })
        if (qNorm == 0.0) return null
        var best: Pair<MemoryPair, Double>? = null
        docs.forEachIndexed { idx, doc ->
            val dv = vec(docToks[idx])
            val dNorm = sqrt(dv.values.sumOf { it * it })
            if (dNorm > 0.0) {
                val dot = qv.entries.sumOf { (k, v) -> v * (dv[k] ?: 0.0) }
                val sim = dot / (qNorm * dNorm)
                if (sim >= threshold && (best == null || sim > best!!.second)) best = doc to sim
            }
        }
        return best
    }

    fun trySolveMath(raw: String): String? {
        val n = trNorm(raw)
        Regex("(\\d+(?:[.,]\\d+)?)\\s*(?:nin|nan|nun|i)?\\s*yuzde\\s*(\\d+(?:[.,]\\d+)?)").find(n)?.let { m ->
            val base = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val pct = m.groupValues[2].replace(',', '.').toDoubleOrNull() ?: return null
            return "${fmtNum(base)} sayısının yüzde ${fmtNum(pct)} değeri: ${fmtNum(base * pct / 100.0)}"
        }
        val expr = n.replace("arti", "+").replace("eksi", "-")
            .replace("carpi", "*").replace("kere", "*")
            .replace("bolu", "/").replace("us", "^")
            .replace("x", "*").replace(',', '.')
            .replace(Regex("[^0-9.+\\-*/()^]"), "")
        if (expr.length < 3 || !expr.any { it.isDigit() } || !expr.any { it in "+-*/^" }) return null
        val res = ExprParser(expr).parse()
        return if (res.isNaN() || res.isInfinite()) null else "Sonuç: ${fmtNum(res)}"
    }

    fun tryConvertUnit(raw: String): String? {
        val n = trNorm(raw)
        val m = Regex("(\\d+(?:[.,]\\d+)?)\\s*(km|kilometre|m|metre|cm|kg|kilo|g|gram|c|derece|f|saat|dk|dakika|gb|mb)").find(n) ?: return null
        val v = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        return when (m.groupValues[2]) {
            "km", "kilometre" -> "${fmtNum(v)} km = ${fmtNum(v * 1000.0)} m (${fmtNum(v * 0.621371)} mil)"
            "m", "metre" -> "${fmtNum(v)} m = ${fmtNum(v * 100.0)} cm"
            "cm" -> "${fmtNum(v)} cm = ${fmtNum(v / 100.0)} m"
            "kg", "kilo" -> "${fmtNum(v)} kg = ${fmtNum(v * 1000.0)} g (${fmtNum(v * 2.20462)} lb)"
            "g", "gram" -> "${fmtNum(v)} g = ${fmtNum(v / 1000.0)} kg"
            "c", "derece" -> "${fmtNum(v)} °C = ${fmtNum(v * 9.0 / 5.0 + 32.0)} °F"
            "f" -> "${fmtNum(v)} °F = ${fmtNum((v - 32.0) * 5.0 / 9.0)} °C"
            "saat" -> "${fmtNum(v)} saat = ${fmtNum(v * 60.0)} dakika"
            "dk", "dakika" -> "${fmtNum(v)} dakika = ${fmtNum(v * 60.0)} saniye"
            "gb" -> "${fmtNum(v)} GB = ${fmtNum(v * 1024.0)} MB"
            "mb" -> "${fmtNum(v)} MB = ${fmtNum(v / 1024.0)} GB"
            else -> null
        }
    }

    private fun fmtNum(d: Double): String =
        if (abs(d - Math.rint(d)) < 1e-8) d.toLong().toString()
        else String.format(Locale.US, "%.4f", d).trimEnd('0').trimEnd('.')

    fun answerLocal(ctx: Context, raw: String): String? {
        val n = trNorm(raw)
        val p = getPersona(ctx)

        // Öğretme: "şunu öğren: soru = cevap" veya "öğren: wifi şifresi 1234"
        Regex("(?:sunu\\s+)?ogren[:\\s]+(.+)").find(n)?.let { m ->
            val body = raw.substring(raw.length - m.groupValues[1].length).trim()
            val parts = if (body.contains("=")) body.split("=", limit = 2)
                else if (body.contains(":")) body.split(":", limit = 2)
                else emptyList()
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                learn(ctx, parts[0], parts[1])
                return when (p) {
                    Persona.BRIEF -> "Öğrenildi."
                    Persona.WITTY -> "Beyin kıvrımlarına kazındı: ${parts[0].trim()}."
                    else -> "Yerel hafızama kaydettim: \"${parts[0].trim()}\" -> \"${parts[1].trim()}\"."
                }
            }
            return "Öğretmek için şöyle yazın: öğren: soru = cevap"
        }

        Regex("(?:bunu\\s+)?unut[:\\s]+(.+)").find(n)?.let { m ->
            return if (forget(ctx, m.groupValues[1])) "Yerel hafızadan sildim." else "Eşleşen kayıt bulamadım."
        }

        if (fuzzyHas(raw, "yazi tura", "para at")) {
            val side = if (Random.nextBoolean()) "Yazı" else "Tura"
            return if (p == Persona.BRIEF) side else "Havada döndü ve sonuç: $side!"
        }
        if (fuzzyHas(raw, "zar at")) {
            return "Zar sonucu: ${Random.nextInt(1, 7)}"
        }
        if (fuzzyHas(raw, "sifre uret", "parola olustur")) {
            val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%"
            val pass = (1..14).map { chars[Random.nextInt(chars.length)] }.joinToString("")
            return "Güçlü parola önerisi: $pass"
        }

        trySolveMath(raw)?.let { return it }
        tryConvertUnit(raw)?.let { return it }

        if (fuzzyHas(raw, "saka yap", "espri yap", "beni guldur")) {
            return jokes[Random.nextInt(jokes.size)]
        }
        if (fuzzyHas(raw, "motivasyon", "soz soyle", "tavsiye ver")) {
            return quotes[Random.nextInt(quotes.size)]
        }
        if (fuzzyHas(raw, "kimsin", "sen nesin", "adın ne", "adin ne")) {
            return "Ben J.A.R.V.I.S. V3. Yerel küçük yapay zeka motorumla Gemini bağlantısı olmadan da çalışabiliyorum. İsterseniz bana yeni bilgiler öğretebilirsiniz."
        }
        if (fuzzyHas(raw, "saat kac", "tarih ne", "bugun gunlerden")) {
            val now = Date()
            return "${SimpleDateFormat("d MMMM yyyy, EEEE", trLocale).format(now)} — saat ${SimpleDateFormat("HH:mm", trLocale).format(now)}."
        }
        if (fuzzyHas(raw, "merhaba", "selam", "gunaydin", "iyi aksamlar", "iyi geceler")) {
            return when (p) {
                Persona.BRIEF -> "Hazırım."
                Persona.STUDY -> "Selam, çalışma oturumuna hazır mıyız?"
                Persona.WITTY -> "Sistemler ayakta, kahvem sanal ama hızım gerçek. Buyurun?"
                else -> "Merhaba, yerel sistemler çevrimiçi. Size nasıl yardımcı olabilirim?"
            }
        }
        if (fuzzyHas(raw, "tesekkur", "sag ol", "eyvallah", "harikasin")) {
            return when (p) {
                Persona.BRIEF -> "Rica ederim."
                Persona.WITTY -> "Görevimiz. Bir sonraki meydan okuma nedir?"
                else -> "Rica ederim, her zaman hizmetinizdeyim."
            }
        }

        // Öğrenilmiş kişisel hafıza (yüksek öncelik)
        retrieveBest(raw, getMemories(ctx), 0.34)?.let { (mem, _) ->
            return mem.a
        }
        // Yerleşik bilgi bankası
        retrieveBest(raw, knowledgeBase, 0.38)?.let { (kb, _) ->
            return kb.a
        }
        return null
    }

    fun smartFallback(ctx: Context, raw: String): String {
        val p = getPersona(ctx)
        return when (p) {
            Persona.BRIEF -> "Yerel veride yok. 'öğren: soru = cevap' ile ekleyin."
            Persona.STUDY -> "Bu konu çevrimdışı belleğimde yok. Bana 'öğren: ${raw.take(24)} = ...' yazarak öğretebilir veya isteğe bağlı Ollama/Gemini bağlayabilirsiniz."
            else -> "Bu sorunun yanıtı henüz küçük yerel beynimde kayıtlı değil. İsterseniz 'öğren: soru = cevap' diyerek bana öğretebilir, ya da Pardus Ollama / Gemini bağlantısını açabilirsiniz."
        }
    }

    private class ExprParser(private val s: String) {
        private var pos = -1
        private var ch = 0
        private fun nextChar() { ch = if (++pos < s.length) s[pos].code else -1 }
        private fun eat(c: Int): Boolean { if (ch == c) { nextChar(); return true }; return false }
        fun parse(): Double {
            nextChar()
            val x = parseExpr()
            return if (pos < s.length) Double.NaN else x
        }
        private fun parseExpr(): Double {
            var x = parseTerm()
            while (true) {
                when {
                    eat('+'.code) -> x += parseTerm()
                    eat('-'.code) -> x -= parseTerm()
                    else -> return x
                }
            }
        }
        private fun parseTerm(): Double {
            var x = parseFactor()
            while (true) {
                when {
                    eat('*'.code) -> x *= parseFactor()
                    eat('/'.code) -> {
                        val d = parseFactor()
                        if (d == 0.0) return Double.NaN
                        x /= d
                    }
                    else -> return x
                }
            }
        }
        private fun parseFactor(): Double {
            if (eat('+'.code)) return parseFactor()
            if (eat('-'.code)) return -parseFactor()
            var x: Double
            val start = pos
            if (eat('('.code)) {
                x = parseExpr()
                if (!eat(')'.code)) return Double.NaN
            } else if (ch in '0'.code..'9'.code || ch == '.'.code) {
                while (ch in '0'.code..'9'.code || ch == '.'.code) nextChar()
                x = s.substring(start, pos).toDoubleOrNull() ?: return Double.NaN
            } else return Double.NaN
            if (eat('^'.code)) x = x.pow(parseFactor())
            return x
        }
    }
}
