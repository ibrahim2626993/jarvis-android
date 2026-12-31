package com.jarvis.assistant

import android.content.Context
import android.os.Build
import android.text.Html
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

object JarvisWebSearch {
    private const val PREFS = "jarvis_v4_web"
    private const val KEY_SEARX = "searx_url"
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"

    data class Result(val title: String, val url: String, val snippet: String, val source: String)
    data class ResearchPack(val query: String, val results: List<Result>, val contextText: String, val plainSummary: String)

    fun getSearxUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SEARX, "")?.trim().orEmpty()

    fun setSearxUrl(ctx: Context, url: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SEARX, url.trim().trimEnd('/')).apply()

    private fun httpGetText(urlStr: String, timeoutMs: Int = 7000): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8")
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Exception) { null } finally { conn.disconnect() }
    }

    @Suppress("DEPRECATION")
    private fun cleanHtml(raw: String): String {
        val stripped = raw
            .replace(Regex("(?is)<(script|style|noscript|svg|header|footer|nav)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?is)<[^>]+>"), " ")
        val decoded = if (Build.VERSION.SDK_INT >= 24) Html.fromHtml(stripped, Html.FROM_HTML_MODE_LEGACY).toString()
        else Html.fromHtml(stripped).toString()
        return decoded.replace(Regex("\\s+"), " ").trim()
    }

    fun search(ctx: Context, query: String, maxResults: Int = 4): List<Result> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8")
        val searx = getSearxUrl(ctx)
        if (searx.isNotBlank()) {
            val out = searchSearx(searx, enc, maxResults)
            if (out.isNotEmpty()) return out
        }
        val ddg = searchDuckDuckGo(enc, maxResults)
        if (ddg.isNotEmpty()) return ddg
        val wikiTr = searchWikipedia("tr", enc, maxResults)
        return if (wikiTr.isNotEmpty()) wikiTr else searchWikipedia("en", enc, maxResults)
    }

    private fun searchSearx(base: String, encQuery: String, max: Int): List<Result> {
        val raw = httpGetText("$base/search?q=$encQuery&format=json&language=tr", 6000) ?: return emptyList()
        return try {
            val arr = JSONObject(raw).optJSONArray("results") ?: return emptyList()
            val list = mutableListOf<Result>()
            for (i in 0 until arr.length()) {
                if (list.size >= max) break
                val o = arr.getJSONObject(i)
                val title = o.optString("title").trim()
                val url = o.optString("url").trim()
                if (title.isNotEmpty() && url.startsWith("http")) {
                    list.add(Result(title, url, cleanHtml(o.optString("content")).take(260), "SearXNG"))
                }
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    private fun searchDuckDuckGo(encQuery: String, max: Int): List<Result> {
        val html = httpGetText("https://html.duckduckgo.com/html/?q=$encQuery&kl=tr-tr", 7000) ?: return emptyList()
        val linkRe = Regex("(?is)<a[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>")
        val snipRe = Regex("(?is)<(?:a|div)[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>(.*?)</(?:a|div)>")
        val links = linkRe.findAll(html).toList()
        val snips = snipRe.findAll(html).toList()
        val out = mutableListOf<Result>()
        for (i in links.indices) {
            if (out.size >= max) break
            var href = links[i].groupValues[1]
            if (href.startsWith("//")) href = "https:$href"
            Regex("[?&]uddg=([^&]+)").find(href)?.let { m ->
                href = try { URLDecoder.decode(m.groupValues[1], "UTF-8") } catch (_: Exception) { href }
            }
            val title = cleanHtml(links[i].groupValues[2])
            val snip = snips.getOrNull(i)?.let { cleanHtml(it.groupValues[1]) }.orEmpty()
            if (title.isNotEmpty() && href.startsWith("http")) out.add(Result(title, href, snip.take(260), "DDG"))
        }
        return out
    }

    private fun searchWikipedia(lang: String, encQuery: String, max: Int): List<Result> {
        val raw = httpGetText(
            "https://$lang.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encQuery&srlimit=$max&format=json&utf8=1",
            6000
        ) ?: return emptyList()
        return try {
            val arr = JSONObject(raw).optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
            val out = mutableListOf<Result>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val title = o.optString("title").trim()
                val url = "https://$lang.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(" ", "_"), "UTF-8")
                if (title.isNotEmpty()) out.add(Result(title, url, cleanHtml(o.optString("snippet")).take(260), "Wiki-$lang"))
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    fun fetchPageText(urlStr: String, maxChars: Int = 1400): String {
        if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) return ""
        return httpGetText(urlStr, 6500)?.let { cleanHtml(it).take(maxChars) }.orEmpty()
    }

    fun researchBrief(ctx: Context, query: String): ResearchPack {
        val results = search(ctx, query, 4)
        if (results.isEmpty()) {
            return ResearchPack(query, emptyList(), "", "\"$query\" için web sonucu alınamadı. Bağlantıyı kontrol edin.")
        }
        val buf = StringBuilder()
        results.forEachIndexed { idx, r ->
            buf.append("[${idx + 1}] ${r.title} (${r.url})\n${r.snippet}\n")
            if (idx < 2) {
                val page = fetchPageText(r.url, 900)
                if (page.length > r.snippet.length + 60) buf.append("İçerik özeti: $page\n")
            }
            buf.append("\n")
        }
        val plain = buildString {
            append("\"$query\" için bulduğum sonuçlar:\n")
            results.take(3).forEachIndexed { i, r ->
                append("${i + 1}. ${r.title}: ${r.snippet.ifBlank { r.url }}\n")
            }
        }.trim()
        return ResearchPack(query, results, buf.toString().trim(), plain)
    }
}
