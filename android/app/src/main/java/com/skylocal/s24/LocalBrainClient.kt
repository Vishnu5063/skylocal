package com.skylocal.s24

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class BrainDecision(
    val thought: String,
    val status: String, // continue | done | ask_user
    val actionType: String,
    val args: JSONObject,
    val speak: String
)

object LocalBrainClient {

    private val recentTurns = ArrayDeque<String>()

    fun recordTurn(user: String, reply: String) {
        synchronized(recentTurns) {
            recentTurns.addLast("User: ${user.take(120)} -> Sky: ${reply.take(120)}")
            while (recentTurns.size > 4) recentTurns.removeFirst()
        }
    }

    private fun formatHistory(): String = synchronized(recentTurns) {
        if (recentTurns.isEmpty()) "" else recentTurns.joinToString("\n")
    }

    private const val AGENT_SYSTEM = """You are SkyLocal v4.0, a super-capable autonomous voice, screen-vision, document, and web-research AI assistant on a Samsung Galaxy S24. Work strictly in the user's best interest with zero cloud quotas.
Given GOAL, CURRENT APP, numbered UI CONTROLS `[id] label`, CONVERSATION HISTORY, and RECENT STEPS, respond with ONLY one JSON object:
{"thought":"brief reason","status":"continue"|"done"|"ask_user","action":{"type":"tap_node"|"type"|"scroll"|"swipe"|"open_app"|"close_app"|"analyze_screen"|"find_files"|"open_file"|"summarize_doc"|"merge_pdfs"|"forward_email"|"forward_message"|"research"|"track_topic"|"brief_me"|"weather"|"back"|"home"|"recents"|"notifications"|"search"|"call"|"sms"|"whatsapp"|"alarm"|"timer"|"navigate"|"battery"|"flashlight"|"volume"|"camera"|"note"|"remember"|"reply"|"wait"|"none","args":{}},"speak":"short clear spoken reply under 20 words"}
Rules:
- See/explain screen: {"thought":"analyze screen","status":"done","action":{"type":"analyze_screen","args":{"question":"..."}},"speak":"Looking at your screen"}
- Find docx/pdf: {"thought":"find documents","status":"done","action":{"type":"find_files","args":{"query":"","ext":"docx"}},"speak":"Searching files"}
- Open file: {"thought":"open pdf","status":"done","action":{"type":"open_file","args":{"query":"resume","ext":"pdf"}},"speak":"Opening file"}
- Summarize PDF/DOCX: {"thought":"summarize document","status":"done","action":{"type":"summarize_doc","args":{"query":"latest","ext":"pdf"}},"speak":"Summarizing document"}
- Merge PDFs: {"thought":"merge pdfs","status":"done","action":{"type":"merge_pdfs","args":{"count":2}},"speak":"Merging PDFs"}
- Forward email/message: {"thought":"forward with approval","status":"done","action":{"type":"forward_email","args":{"to":"","body":""}},"speak":"Preparing forward"}
- Track topic / inform later: {"thought":"follow topic","status":"done","action":{"type":"track_topic","args":{"topic":"..."}},"speak":"Tracking topic"}
- Close app or all apps: {"thought":"close app","status":"done","action":{"type":"close_app","args":{"app":"YouTube"}},"speak":"Closing YouTube"}
- Live news/prices/comparisons/facts: {"thought":"research live web","status":"done","action":{"type":"research","args":{"query":"..."}},"speak":"Researching"}
- Never invent live prices/news/scores; use "research". Always ask_user before payments, deletes, passwords, or OTPs."""

    private const val RESEARCH_SYSTEM = """You are SkyLocal's grounded web research analyst.
Answer the user's QUESTION accurately in 2 to 4 clear, concise sentences using ONLY the LIVE WEB SOURCES provided below.
Cite source numbers like [1] or [2]. Do not invent facts missing from the sources. If sources conflict or lack detail, say so plainly."""

    fun checkHealth(prefs: Prefs): Pair<Boolean, String> {
        val base = prefs.ollamaUrl.trimEnd('/')
        if (base.isBlank()) return false to "No server URL configured"
        return try {
            val endpoint = if (prefs.provider == "openai_compat") "$base/models" else "$base/api/tags"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3000
                readTimeout = 3000
                if (prefs.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${prefs.apiKey}")
            }
            val code = conn.responseCode
            val body = BufferedReader(InputStreamReader(if (code < 400) conn.inputStream else conn.errorStream)).readText()
            conn.disconnect()
            if (code in 200..299) {
                val count = try {
                    val obj = JSONObject(body)
                    obj.optJSONArray("models")?.length() ?: obj.optJSONArray("data")?.length() ?: 0
                } catch (_: Exception) { 0 }
                true to "Connected ($count model(s) ready)"
            } else {
                false to "HTTP $code from $endpoint"
            }
        } catch (e: Exception) {
            false to (e.message ?: "Unreachable")
        }
    }

    suspend fun analyzeTextPrompt(
        context: Context,
        prefs: Prefs,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 240
    ): Result<String> {
        if (prefs.provider == "on_device" || (OnDeviceBrain.hasModel(context) && prefs.provider != "ollama" && prefs.provider != "openai_compat")) {
            return OnDeviceBrain.complete(context, userPrompt, systemPrompt, maxTokens = maxTokens)
        }
        val base = prefs.ollamaUrl.trimEnd('/')
        if (base.isBlank()) return Result.failure(IllegalStateException("No LLM configured"))
        return try {
            val reply = if (prefs.provider == "openai_compat") {
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("temperature", 0.2)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                        put(JSONObject().put("role", "user").put("content", userPrompt))
                    })
                }
                val resp = postJson("$base/chat/completions", payload, prefs.apiKey)
                JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            } else {
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("stream", false)
                    put("think", false)
                    put("keep_alive", "10m")
                    put("options", JSONObject().put("temperature", 0.2).put("num_ctx", 4096))
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                        put(JSONObject().put("role", "user").put("content", userPrompt))
                    })
                }
                val resp = postJson("$base/api/chat", payload, "")
                JSONObject(resp).getJSONObject("message").getString("content")
            }
            Result.success(reply.trim())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Real multimodal Vision VLM call for PC Ollama (e.g. qwen3-vl:2b) or OpenAI-compatible vision APIs. */
    fun analyzeScreenWithVision(
        prefs: Prefs,
        appPkg: String,
        question: String,
        ocrHint: String,
        jpegBase64: String
    ): Result<String> {
        val base = prefs.ollamaUrl.trimEnd('/')
        if (base.isBlank()) return Result.failure(IllegalStateException("No vision server URL"))
        val sys = "You are SkyLocal's multimodal screen analyst. Describe and explain what is visible in the phone screenshot clearly in 3-5 concise sentences, highlighting important details, charts, icons, errors, or next steps."
        val textPrompt = "App: $appPkg\nQuestion: $question\n" + if (ocrHint.isNotBlank()) "Extracted text hint:\n$ocrHint" else ""
        return try {
            val reply = if (prefs.provider == "openai_compat") {
                val contentArr = JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", textPrompt))
                    put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64"))
                    )
                }
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("temperature", 0.2)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sys))
                        put(JSONObject().put("role", "user").put("content", contentArr))
                    })
                }
                val resp = postJson("$base/chat/completions", payload, prefs.apiKey)
                JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            } else {
                val userMsg = JSONObject()
                    .put("role", "user")
                    .put("content", textPrompt)
                    .put("images", JSONArray().put(jpegBase64))
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("stream", false)
                    put("think", false)
                    put("keep_alive", "10m")
                    put("options", JSONObject().put("temperature", 0.2).put("num_ctx", 4096))
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sys))
                        put(userMsg)
                    })
                }
                val resp = postJson("$base/api/chat", payload, "")
                JSONObject(resp).getJSONObject("message").getString("content")
            }
            Result.success(reply.trim())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun summarizeWeb(
        context: Context,
        prefs: Prefs,
        query: String,
        sourcesText: String
    ): Result<String> {
        val userPrompt = "QUESTION: $query\n\nLIVE WEB SOURCES:\n${sourcesText.take(2800)}"
        return analyzeTextPrompt(context, prefs, RESEARCH_SYSTEM, userPrompt, maxTokens = 220)
    }

    private fun appCardHint(appPkg: String): String {
        val p = appPkg.lowercase()
        return when {
            p.contains("com.google.android.gm") ->
                "APP CARD (Gmail): 'Compose' starts a new mail; fill 'To', 'Subject', 'Compose email'; tap paperclip to attach; ALWAYS ask_user before tapping Send."
            p.contains("whatsapp") ->
                "APP CARD (WhatsApp): search contact name, tap chat, type in 'Message' box, tap paperclip to attach PDF/file; ALWAYS ask_user before tapping Send."
            p.contains("youtube") ->
                "APP CARD (YouTube): tap 'Search' icon (top right), type query, tap first video result; scroll down to browse more."
            p.contains("chrome") || p.contains("browser") ->
                "APP CARD (Browser): tap address/search bar to navigate or search; scroll down to read articles."
            p.contains("messaging") || p.contains("mms") ->
                "APP CARD (Messages): open conversation, type in text box; ALWAYS ask_user before tapping Send."
            p.contains("myfiles") || p.contains("documentsui") ->
                "APP CARD (Files): tap Downloads/Documents or Search icon to locate PDF/DOCX files."
            else -> ""
        }
    }

    suspend fun planNextStep(
        context: Context,
        prefs: Prefs,
        goal: String,
        appPkg: String,
        controlsSummary: String,
        recentSteps: List<String>,
        memories: List<String>,
        step: Int,
        maxSteps: Int
    ): Result<BrainDecision> {
        val hist = formatHistory()
        val card = appCardHint(appPkg)
        val userPrompt = buildString {
            append("GOAL: ").append(goal).append('\n')
            append("STEP: ").append(step).append('/').append(maxSteps).append('\n')
            append("CURRENT APP: ").append(appPkg).append('\n')
            if (card.isNotBlank()) append(card).append('\n')
            if (hist.isNotBlank()) {
                append("RECENT CHAT:\n").append(hist).append('\n')
            }
            if (memories.isNotEmpty()) {
                append("USER MEMORY: ").append(memories.take(6).joinToString("; ")).append('\n')
            }
            if (controlsSummary.isNotBlank()) {
                append("CONTROLS:\n").append(controlsSummary.take(1800)).append('\n')
            }
            if (recentSteps.isNotEmpty()) {
                append("RECENT STEPS: ").append(recentSteps.takeLast(5).joinToString(" | "))
            }
        }

        if (prefs.provider == "on_device" || (OnDeviceBrain.hasModel(context) && prefs.provider != "ollama" && prefs.provider != "openai_compat")) {
            val res = OnDeviceBrain.complete(
                context = context,
                prompt = userPrompt,
                systemPrompt = AGENT_SYSTEM,
                maxTokens = 200
            )
            return res.map { parseDecision(it) }
        }

        val base = prefs.ollamaUrl.trimEnd('/')
        if (base.isBlank()) return Result.failure(IllegalStateException("Download the on-device brain in SkyLocal (or set a PC Ollama URL)."))

        return try {
            val rawReply = if (prefs.provider == "openai_compat") {
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("temperature", 0.1)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", AGENT_SYSTEM))
                        put(JSONObject().put("role", "user").put("content", userPrompt))
                    })
                }
                val resp = postJson("$base/chat/completions", payload, prefs.apiKey)
                JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            } else {
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("stream", false)
                    put("format", "json")
                    put("think", false)
                    put("keep_alive", "10m")
                    put("options", JSONObject().put("temperature", 0.1).put("num_ctx", 4096))
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", AGENT_SYSTEM))
                        put(JSONObject().put("role", "user").put("content", userPrompt))
                    })
                }
                val resp = postJson("$base/api/chat", payload, "")
                JSONObject(resp).getJSONObject("message").getString("content")
            }
            Result.success(parseDecision(rawReply))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun postJson(urlStr: String, body: JSONObject, bearer: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 45000
            setRequestProperty("Content-Type", "application/json")
            if (bearer.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearer")
        }
        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
        conn.disconnect()
        if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(160)}")
        return text
    }

    private fun parseDecision(raw: String): BrainDecision {
        var cleaned = raw.trim()
        val fenceIdx = cleaned.indexOf("{")
        val endIdx = cleaned.lastIndexOf("}")
        if (fenceIdx >= 0 && endIdx > fenceIdx) {
            cleaned = cleaned.substring(fenceIdx, endIdx + 1)
        }
        return try {
            val o = JSONObject(cleaned)
            val act = o.optJSONObject("action") ?: JSONObject()
            BrainDecision(
                thought = o.optString("thought", ""),
                status = o.optString("status", "done").lowercase(),
                actionType = act.optString("type", "none").lowercase(),
                args = act.optJSONObject("args") ?: JSONObject(),
                speak = o.optString("speak", "")
            )
        } catch (_: Exception) {
            val cleanText = raw.trim().take(260)
            BrainDecision(cleanText, "done", "reply", JSONObject().put("text", cleanText), cleanText)
        }
    }
}
