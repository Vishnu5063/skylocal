package com.skylocal.s24

import android.content.Context
import org.json.JSONObject

/**
 * Compound bulk task splitter + saved one-word voice workflows (inspired by Opensky workflows).
 * Splits spoken chains like:
 *   "merge resume and marksheet pdfs and email them to hr@company.com"
 *   "summarize invoice pdf, then save note"
 *   "set alarm 7 am and turn flashlight off and close all apps"
 * without accidentally breaking phrases like "merge A and B" or "remember X and Y".
 */
object TaskChain {

    private val ACTION_STARTERS = listOf(
        "open ", "close ", "exit ", "quit ", "kill ", "minimize", "launch ", "switch to ",
        "merge ", "combine ", "join ", "summarize ", "summarise ", "find ", "list ", "show ",
        "email ", "mail ", "send ", "forward ", "share ", "whatsapp ", "message ", "text ", "sms ",
        "call ", "dial ", "write ", "draft ", "type ", "compose ",
        "research ", "search ", "google ", "weather", "follow ", "track ", "brief me",
        "set alarm", "alarm ", "set timer", "timer ", "add event", "navigate ",
        "play ", "pause ", "next song", "previous song", "take selfie", "open camera",
        "flashlight ", "torch ", "volume ", "mute", "battery", "wifi", "bluetooth",
        "screenshot", "scroll ", "swipe ", "back", "home", "recents",
        "save note", "save as note", "save it as a note", "save that", "note ", "remember ", "copy ",
        "analyze screen", "explain screen", "read screen"
    )

    fun splitCompoundTasks(raw: String): List<String> {
        val text = raw.trim()
        if (text.length < 6) return listOf(text)

        // Never split inside explicit remember/note/copy/draft payloads
        val low = text.lowercase()
        if (low.startsWith("remember ") || low.startsWith("note ") || low.startsWith("take a note ") || low.startsWith("copy ")) {
            return listOf(text)
        }

        // First split on strong explicit chain markers
        val strongRegex = Regex("\\s*(?:,\\s*then\\s+|\\band\\s+then\\s+|\\bafter\\s+that\\s+|;\\s*|\\bthen\\s+)", RegexOption.IGNORE_CASE)
        val stage1 = text.split(strongRegex).map { it.trim(' ', ',') }.filter { it.isNotBlank() }

        // Next split " and <action>" / ", <action>" only when the right side starts with a known action verb!
        val result = mutableListOf<String>()
        val weakRegex = Regex("\\s+(?:and|&)\\s+|,\\s+", RegexOption.IGNORE_CASE)
        for (chunk in stage1) {
            val parts = chunk.split(weakRegex)
            if (parts.size <= 1) {
                result.add(chunk)
                continue
            }
            var current = parts[0].trim()
            for (i in 1 until parts.size) {
                val next = parts[i].trim()
                val nl = next.lowercase()
                val startsAction = ACTION_STARTERS.any { nl == it.trim() || nl.startsWith(it) }
                // Guard against breaking "email x saying hi and bye" or "merge a and b"
                val curLow = current.lowercase()
                val insideDictation = curLow.contains(" saying ") || curLow.contains(" that ")
                if (startsAction && !insideDictation) {
                    result.add(current)
                    current = next
                } else {
                    current = "$current and $next"
                }
            }
            result.add(current)
        }
        return result.map { it.trim() }.filter { it.isNotBlank() }.take(6)
    }

    /** Saved custom workflows (e.g., "morning" -> "weather in Hyderabad and latest news India and battery"). */
    fun saveWorkflow(context: Context, name: String, stepsText: String) {
        val sp = context.getSharedPreferences("skylocal_workflows", Context.MODE_PRIVATE)
        val obj = loadAllRaw(context)
        obj.put(name.trim().lowercase(), stepsText.trim())
        sp.edit().putString("map", obj.toString()).apply()
    }

    fun getWorkflow(context: Context, name: String): String? {
        val key = name.trim().lowercase()
        val obj = loadAllRaw(context)
        if (obj.has(key)) return obj.optString(key).takeIf { it.isNotBlank() }
        // Built-in ready-to-use workflows!
        return when (key) {
            "morning", "morning routine", "morning briefing" ->
                "battery, then weather in Hyderabad, then brief me"
            "clean phone", "cleanup", "night mode", "sleep mode" ->
                "flashlight off, then volume down, then close all apps"
            else -> null
        }
    }

    fun listWorkflows(context: Context): List<Pair<String, String>> {
        val obj = loadAllRaw(context)
        val out = mutableListOf(
            "morning" to "battery, weather, briefing",
            "clean phone" to "flashlight off, volume down, close all apps"
        )
        obj.keys().forEach { k -> out.add(k to obj.optString(k)) }
        return out
    }

    private fun loadAllRaw(context: Context): JSONObject {
        val sp = context.getSharedPreferences("skylocal_workflows", Context.MODE_PRIVATE)
        return try { JSONObject(sp.getString("map", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    }
}
