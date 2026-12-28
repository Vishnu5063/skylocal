package com.skylocal.s24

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

    private const val AGENT_SYSTEM = """You are SkyLocal, an Opensky/Skydive-style voice & screen assistant running natively on a Samsung Galaxy S24.
You see the user's GOAL, current APP package, numbered UI CONTROLS `[id] label (bounds/flags)`, and RECENT STEPS.
Respond with ONLY one JSON object:
{
  "thought": "short reason",
  "status": "continue" | "done" | "ask_user",
  "action": { "type": "tap_node"|"type"|"scroll"|"swipe"|"open_app"|"back"|"home"|"recents"|"notifications"|"search"|"wait"|"none", "args": {} },
  "speak": "concise spoken update under 14 words"
}
Arg formats:
- tap_node: {"id": 4, "label": "Search"}
- type: {"text": "hello", "id": 2} (id optional; uses focused input if omitted)
- scroll: {"direction": "down"|"up"}
- swipe: {"direction": "left"|"right"|"up"|"down"}
- open_app: {"app": "YouTube"}
- search: {"query": "weather today"}
- wait: {"ms": 900}
Rules:
- Prefer `tap_node` with the exact `[id]` number.
- When the goal is accomplished, return status="done" and action type="none".
- If login, password, OTP, payment, or ambiguity appears, return status="ask_user"."""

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
            false to (e.message ?: "Unreachable (offline commands still work 100%)")
        }
    }

    fun planNextStep(
        prefs: Prefs,
        goal: String,
        appPkg: String,
        controlsSummary: String,
        recentSteps: List<String>,
        step: Int,
        maxSteps: Int
    ): Result<BrainDecision> {
        val base = prefs.ollamaUrl.trimEnd('/')
        if (base.isBlank()) return Result.failure(IllegalStateException("Server URL not set"))

        val userPrompt = buildString {
            append("GOAL: ").append(goal).append('\n')
            append("STEP: ").append(step).append('/').append(maxSteps).append('\n')
            append("CURRENT APP: ").append(appPkg).append('\n')
            append("CONTROLS:\n").append(controlsSummary).append('\n')
            if (recentSteps.isNotEmpty()) {
                append("RECENT STEPS: ").append(recentSteps.takeLast(5).joinToString(" | "))
            }
        }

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
        if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(180)}")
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
                status = o.optString("status", "continue").lowercase(),
                actionType = act.optString("type", "none").lowercase(),
                args = act.optJSONObject("args") ?: JSONObject(),
                speak = o.optString("speak", "")
            )
        } catch (_: Exception) {
            BrainDecision(raw.take(120), "ask_user", "none", JSONObject(), raw.take(80))
        }
    }
}
