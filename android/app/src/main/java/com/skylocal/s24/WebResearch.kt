package com.skylocal.s24

import android.text.Html
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class WebSource(
    val title: String,
    val url: String,
    val snippet: String,
    val excerpt: String = ""
)

data class ResearchResult(
    val query: String,
    val summary: String,
    val sources: List<WebSource>,
    val usedAi: Boolean
)

/**
 * Zero-API-key live internet research engine running directly on the Android device.
 * Combines Google News India RSS, DuckDuckGo Lite search, Instant Answer JSON,
 * Wikipedia Search, optional top-3 page excerpt reading, and wttr.in weather —
 * synthesized by on-device llama.cpp (or optional remote model) when available.
 */
object WebResearch {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; SM-S921B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    fun fetchWeather(rawLocation: String): String? {
        val loc = rawLocation.trim().ifBlank { "India" }
        return try {
            val encoded = URLEncoder.encode(loc, "UTF-8")
            val body = httpGet("https://wttr.in/$encoded?format=3", timeoutMs = 4500) ?: return null
            val clean = body.trim()
            if (clean.isNotBlank() && clean.length < 140 && !clean.contains("<html", ignoreCase = true)) clean else null
        } catch (_: Exception) {
            null
        }
    }

    /** Fresh Google News RSS (India English edition) for breaking news, topic tracking & updates. */
    fun fetchNewsRss(query: String, maxItems: Int = 4): List<WebSource> {
        val out = mutableListOf<WebSource>()
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val xml = httpGet(
                "https://news.google.com/rss/search?q=$q&hl=en-IN&gl=IN&ceid=IN:en",
                timeoutMs = 5500,
                maxBytes = 120_000
            ) ?: return emptyList()
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            var inItem = false
            var title = ""
            var link = ""
            var pubDate = ""
            var sourceName = ""
            var curTag = ""
            while (event != XmlPullParser.END_DOCUMENT && out.size < maxItems) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        curTag = parser.name.lowercase()
                        if (curTag == "item") {
                            inItem = true; title = ""; link = ""; pubDate = ""; sourceName = ""
                        }
                    }
                    XmlPullParser.TEXT -> if (inItem) {
                        when (curTag) {
                            "title" -> title += parser.text
                            "link" -> link += parser.text
                            "pubdate" -> pubDate += parser.text
                            "source" -> sourceName += parser.text
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.equals("item", ignoreCase = true) && inItem) {
                            val ct = cleanHtml(title)
                            val cl = link.trim()
                            if (ct.isNotBlank() && cl.startsWith("http")) {
                                val meta = listOfNotNull(
                                    sourceName.trim().takeIf { it.isNotEmpty() },
                                    pubDate.trim().take(16).takeIf { it.isNotEmpty() }
                                ).joinToString(" • ")
                                out.add(WebSource(ct.take(120), cl, if (meta.isNotEmpty()) "$ct ($meta)" else ct))
                            }
                            inItem = false
                        }
                        curTag = ""
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {}
        return out
    }

    fun searchWeb(query: String, maxResults: Int = 5): List<WebSource> {
        val out = mutableListOf<WebSource>()
        val low = query.lowercase()
        val wantsNews = low.contains("news") || low.contains("latest") || low.contains("update") || low.contains("today")

        // 0) News RSS first when asking for latest news / updates
        if (wantsNews) {
            out.addAll(fetchNewsRss(query, maxItems = 3))
        }

        // 1) Primary: DuckDuckGo Lite (fast, clean HTML, zero key)
        try {
            val form = "q=" + URLEncoder.encode(query, "UTF-8")
            val html = httpPostForm("https://lite.duckduckgo.com/lite/", form, timeoutMs = 6500)
            if (!html.isNullOrBlank()) {
                val linkRegex = Regex(
                    """<a[^>]*href=['"]([^'"]+)['"][^>]*class=['"]result-link['"][^>]*>(.*?)</a>""",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                )
                val linkRegexAlt = Regex(
                    """<a[^>]*class=['"]result-link['"][^>]*href=['"]([^'"]+)['"][^>]*>(.*?)</a>""",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                )
                val snipRegex = Regex(
                    """<td[^>]*class=['"]result-snippet['"][^>]*>(.*?)</td>""",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                )
                val links = linkRegex.findAll(html).toList().ifEmpty { linkRegexAlt.findAll(html).toList() }
                val snips = snipRegex.findAll(html).map { cleanHtml(it.groupValues[1]) }.toList()
                links.forEachIndexed { idx, match ->
                    if (out.size >= maxResults) return@forEachIndexed
                    val rawUrl = match.groupValues[1].trim()
                    val url = unwrapDdgUrl(rawUrl)
                    val title = cleanHtml(match.groupValues[2])
                    val snip = snips.getOrNull(idx).orEmpty()
                    if (url.startsWith("http") && title.isNotBlank() && !url.contains("duckduckgo.com/y.js")) {
                        if (out.none { it.url == url }) {
                            out.add(WebSource(title = title.take(110), url = url, snippet = snip.take(320)))
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // 2) Supplement: DuckDuckGo Instant Answer JSON
        if (out.size < 2) {
            try {
                val q = URLEncoder.encode(query, "UTF-8")
                val jsonStr = httpGet("https://api.duckduckgo.com/?q=$q&format=json&no_html=1&skip_disambig=1", 4500)
                if (!jsonStr.isNullOrBlank()) {
                    val o = JSONObject(jsonStr)
                    val abs = o.optString("AbstractText", "").trim()
                    val absUrl = o.optString("AbstractURL", "").trim()
                    val heading = o.optString("Heading", query).trim()
                    if (abs.isNotBlank()) {
                        out.add(0, WebSource(heading, absUrl.ifBlank { "https://duckduckgo.com/?q=$q" }, abs.take(350)))
                    }
                }
            } catch (_: Exception) {}
        }

        // 3) Supplement: Wikipedia Search
        if (out.isEmpty()) {
            val wiki = fetchWikipediaSearch(query)
            if (wiki != null) out.add(wiki)
        }
        return out.take(maxResults)
    }

    suspend fun researchAndSummarize(
        context: android.content.Context,
        prefs: Prefs,
        query: String,
        deepRead: Boolean = false
    ): ResearchResult {
        val sources = searchWeb(query, maxResults = 6).toMutableList()
        if (deepRead && sources.isNotEmpty()) {
            for (i in 0 until minOf(3, sources.size)) {
                val src = sources[i]
                if (!src.url.endsWith(".pdf", ignoreCase = true) && !src.url.contains("news.google.com/rss/articles")) {
                    val excerpt = fetchPageExcerpt(src.url, 1100)
                    if (excerpt.isNotBlank()) {
                        sources[i] = src.copy(excerpt = excerpt)
                    }
                }
            }
        }
        if (sources.isEmpty()) {
            return ResearchResult(
                query = query,
                summary = "Couldn't reach live search results right now. Check Wi-Fi/mobile data or tap Open Source.",
                sources = emptyList(),
                usedAi = false
            )
        }

        val contextPack = buildString {
            sources.forEachIndexed { idx, s ->
                append("[${idx + 1}] ${s.title}\n")
                if (s.snippet.isNotBlank()) append("Snippet: ${s.snippet}\n")
                if (s.excerpt.isNotBlank()) append("Page: ${s.excerpt.take(650)}\n")
            }
        }

        val hasLocalBrain = OnDeviceBrain.hasModel(context)
        val canUseRemote = (prefs.provider == "ollama" || prefs.provider == "openai_compat") && prefs.ollamaUrl.isNotBlank()
        if (hasLocalBrain || canUseRemote) {
            val synth = LocalBrainClient.summarizeWeb(
                context = context,
                prefs = prefs,
                query = query,
                sourcesText = contextPack
            )
            val txt = synth.getOrNull()?.trim().orEmpty()
            if (txt.length >= 20) {
                return ResearchResult(query, txt.take(780), sources, usedAi = true)
            }
        }

        val fallback = buildString {
            sources.take(3).forEachIndexed { idx, s ->
                if (idx > 0) append("\n• ") else append("• ")
                append(s.snippet.ifBlank { s.title })
            }
        }.trim()
        return ResearchResult(query, fallback.take(680), sources, usedAi = false)
    }

    private fun fetchWikipediaSearch(query: String): WebSource? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val json = httpGet(
                "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$q&utf8=&format=json&srlimit=1",
                4500
            ) ?: return null
            val arr = JSONObject(json).optJSONObject("query")?.optJSONArray("search") ?: return null
            if (arr.length() == 0) return null
            val item = arr.getJSONObject(0)
            val title = item.optString("title", query)
            val snip = cleanHtml(item.optString("snippet", ""))
            val url = "https://en.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(" ", "_"), "UTF-8")
            WebSource(title, url, snip)
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchPageExcerpt(urlStr: String, maxChars: Int): String {
        return try {
            val html = httpGet(urlStr, timeoutMs = 4200, maxBytes = 90_000) ?: return ""
            val stripped = html
                .replace(Regex("<script[^>]*>.*?</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
                .replace(Regex("<style[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
                .replace(Regex("<nav[^>]*>.*?</nav>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
                .replace(Regex("<header[^>]*>.*?</header>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
                .replace(Regex("<footer[^>]*>.*?</footer>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            cleanHtml(stripped).take(maxChars)
        } catch (_: Exception) {
            ""
        }
    }

    private fun unwrapDdgUrl(raw: String): String {
        if (raw.startsWith("//")) return "https:$raw"
        if (raw.contains("uddg=")) {
            val match = Regex("[?&]uddg=([^&]+)").find(raw)
            if (match != null) {
                return try { java.net.URLDecoder.decode(match.groupValues[1], "UTF-8") } catch (_: Exception) { raw }
            }
        }
        return raw
    }

    private fun cleanHtml(raw: String): String {
        val noTags = raw.replace(Regex("<[^>]+>"), " ")
        val decoded = Html.fromHtml(noTags, Html.FROM_HTML_MODE_LEGACY).toString()
        return decoded.replace(Regex("\\s+"), " ").trim()
    }

    private fun httpGet(urlStr: String, timeoutMs: Int, maxBytes: Int = 180_000): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { stream ->
                val buf = ByteArray(4096)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (total < maxBytes) {
                    val r = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (r <= 0) break
                    out.write(buf, 0, r)
                    total += r
                }
                out.toString("UTF-8")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostForm(urlStr: String, formBody: String, timeoutMs: Int): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
        }
        return try {
            conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).readText()
        } finally {
            conn.disconnect()
        }
    }
}
