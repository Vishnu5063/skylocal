package com.skylocal.s24

import android.text.Html
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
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
 * Combines DuckDuckGo Lite search, Wikipedia REST/Search, optional top-page excerpt reading,
 * and wttr.in live weather — synthesized by on-device llama.cpp when available.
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

    fun searchWeb(query: String, maxResults: Int = 5): List<WebSource> {
        val out = mutableListOf<WebSource>()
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
                        out.add(WebSource(title = title.take(110), url = url, snippet = snip.take(320)))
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

        // 3) Supplement: Wikipedia concise summary / search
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
        val sources = searchWeb(query, maxResults = 5).toMutableList()
        if (deepRead && sources.isNotEmpty()) {
            for (i in 0 until minOf(2, sources.size)) {
                val src = sources[i]
                if (!src.url.endsWith(".pdf", ignoreCase = true)) {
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
                summary = "Couldn't reach live search results right now. Check Wi-Fi/mobile data or tap Open in Browser.",
                sources = emptyList(),
                usedAi = false
            )
        }

        // Synthesize with on-device LLM (or optional PC Ollama) when available
        val contextPack = buildString {
            sources.forEachIndexed { idx, s ->
                append("[${idx + 1}] ${s.title}\n")
                if (s.snippet.isNotBlank()) append("Snippet: ${s.snippet}\n")
                if (s.excerpt.isNotBlank()) append("Page: ${s.excerpt.take(700)}\n")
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
                return ResearchResult(query, txt.take(650), sources, usedAi = true)
            }
        }

        // Clean instant non-LLM fallback so web research always gives useful real answers!
        val fallback = buildString {
            val lead = sources.first()
            append(lead.snippet.ifBlank { lead.title })
            if (sources.size > 1) {
                val second = sources[1]
                val s2 = second.snippet.ifBlank { second.title }
                if (s2.isNotBlank() && s2 != lead.snippet) {
                    append("\n\n• ").append(s2)
                }
            }
        }.trim()
        return ResearchResult(query, fallback.take(550), sources, usedAi = false)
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
