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

    private const val AGENT_SYSTEM = """You are SkyLocal, an autonomous voice, screen, and web-research AI assistant running on a Samsung Galaxy S24. Work strictly in the user's best interest with zero cloud quotas.
Given GOAL, CURRENT APP, numbered UI CONTROLS `[id] label`, CONVERSATION HISTORY, and RECENT STEPS, respond with ONLY one JSON object:
{"thought":"brief reason","status":"continue"|"done"|"ask_user","action":{"type":"tap_node"|"type"|"scroll"|"swipe"|"open_app"|"close_app"|"research"|"weather"|"back"|"home"|"recents"|"notifications"|"search"|"call"|"sms"|"whatsapp"|"alarm"|"timer"|"navigate"|"battery"|"flashlight"|"volume"|"camera"|"note"|"remember"|"reply"|"wait"|"none","args":{}},"speak":"short clear spoken reply under 20 words"}
Rules:
- To close an app: {"thought":"close youtube","status":"done","action":{"type":"close_app","args":{"app":"YouTube"}},"speak":"Closing YouTube"}
- To close ALL apps: {"thought":"close all","status":"done","action":{"type":"close_app","args":{"app":"all"}},"speak":"Closing all apps"}
- For current news, facts, prices, comparisons, or anything needing live internet: {"thought":"research live web","status":"done","action":{"type":"research","args":{"query":"..."}},"speak":"Searching the web"}
- For weather: {"thought":"live weather","status":"done","action":{"type":"weather","args":{"location":"..."}},"speak":"Checking weather"}
- To tap button #4: {"thought":"open search","status":"continue","action":{"type":"tap_node","args":{"id":4}},"speak":"Tapping Search"}
- To type text: {"thought":"type query","status":"continue","action":{"type":"type","args":{"text":"cats"}},"speak":"Typing cats"}
- To open/switch app: {"thought":"open app","status":"continue","action":{"type":"open_app","args":{"app":"YouTube"}},"speak":"Opening YouTube"}
- For general chat/advice: {"thought":"answering directly","status":"done","action":{"type":"reply","args":{"text":"..."}},"speak":"concise answer"}
- Never invent live prices/news/scores; use "research" instead. Always ask_user before payments, deletes, passwords, or OTPs."""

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

    suspend fun summarizeWeb(
        context: Context,
        prefs: Prefs,
        query: String,
        sourcesText: String
    ): Result<String> {
        val userPrompt = "QUESTION: $query\n\nLIVE WEB SOURCES:\n${sourcesText.take(2600)}"
        if (prefs.provider == "on_device" || (OnDeviceBrain.hasModel(context) && prefs.provider != "ollama" && prefs.provider != "openai_compat")) {
            return OnDeviceBrain.complete(context, userPrompt, RESEARCH_SYSTEM, maxTokens = 200)
        }
        val base = prefs.ollamaUrl.trimEnd('/')
        if (base.isBlank()) return Result.failure(IllegalStateException("No LLM configured"))
        return try {
            val reply = if (prefs.provider == "openai_compat") {
                val payload = JSONObject().apply {
                    put("model", prefs.model)
                    put("temperature", 0.2)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", RESEARCH_SYSTEM))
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
                        put(JSONObject().put("role", "system").put("content", RESEARCH_SYSTEM))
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
        val userPrompt = buildString {
            append("GOAL: ").append(goal).append('\n')
            append("STEP: ").append(step).append('/').append(maxSteps).append('\n')
            append("CURRENT APP: ").append(appPkg).append('\n')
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
