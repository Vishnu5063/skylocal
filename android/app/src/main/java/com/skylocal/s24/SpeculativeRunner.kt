package com.skylocal.s24

import java.util.Locale

sealed class SpeculativeDecision {
    object None : SpeculativeDecision()
    object InstantStop : SpeculativeDecision()
    data class ExecuteSafe(val command: String, val key: String) : SpeculativeDecision()
    data class PrewarmScreen(val key: String) : SpeculativeDecision()
}

/**
 * OpenAI Skydive-style speculative partial-transcript execution engine.
 * Starts safe, reversible, idempotent commands BEFORE the user finishes speaking
 * (saving 0.9–1.5s of dead silence wait on every voice turn!) while strictly blocking
 * premature execution of calls, messages, emails, typing, merges, notes, or chains.
 */
class SpeculativeRunner(
    private val isKnownApp: (String) -> Boolean = { false }
) {
    private var lastPartialNorm: String = ""
    private var lastPartialFirstSeenMs: Long = 0L
    private var lastPartialHits: Int = 0

    private var lastExecutedKey: String = ""
    private var lastExecutedCmd: String = ""
    private var lastExecutedAtMs: Long = 0L

    private val unsafeStarts = listOf(
        "call ", "dial ", "phone ", "text ", "sms ", "message ", "whatsapp ", "wa ",
        "email ", "mail ", "send ", "write ", "draft ", "compose ", "type ", "enter ",
        "forward ", "share ", "merge ", "combine ", "join ", "summarize ", "summarise ",
        "remember ", "note ", "take a note", "save ", "copy ", "delete ", "remove ",
        "research ", "search ", "google ", "look up ", "follow ", "track ", "stop tracking ",
        "set alarm", "alarm ", "set timer", "timer ", "add event", "schedule ",
        "navigate ", "directions ", "play ", "buy ", "pay ", "order "
    )

    private val incompleteTrailingWords = setOf(
        "and", "or", "then", "to", "the", "a", "an", "on", "in", "at", "for", "with",
        "from", "of", "by", "about", "saying", "that", "as", "into", "my", "this", "is"
    )

    private val safeExact = setOf(
        "scroll down", "swipe down", "scroll up", "swipe up", "swipe left", "swipe right",
        "home", "go home", "back", "go back", "wapas", "recents", "recent apps",
        "notifications", "quick settings", "show numbers", "numbers", "label buttons",
        "clear", "clear marks", "clear annotations", "clear drawing", "hide numbers",
        "flashlight on", "torch on", "flashlight off", "torch off",
        "volume up", "louder", "volume down", "quieter", "mute",
        "pause music", "pause song", "next song", "previous song", "battery",
        "screenshot", "take screenshot"
    )

    private val instantStops = setOf("stop", "cancel", "ruko", "halt", "abort", "never mind")

    fun resetPartial() {
        lastPartialNorm = ""
        lastPartialFirstSeenMs = 0L
        lastPartialHits = 0
    }

    /** Evaluate a streaming partial transcript and decide whether it is safe to execute right now. */
    fun evaluatePartial(rawPartial: String, nowMs: Long = System.currentTimeMillis()): SpeculativeDecision {
        val norm = rawPartial.trim().lowercase(Locale.US).replace(Regex("[.!?]+$"), "").trim()
        if (norm.length < 3) return SpeculativeDecision.None

        // Instant emergency stop even mid-sentence (zero stability wait!)
        if (norm in instantStops) {
            markExecuted("stop", norm, nowMs)
            return SpeculativeDecision.InstantStop
        }

        // Update stability tracker
        if (norm == lastPartialNorm) {
            lastPartialHits++
        } else {
            lastPartialNorm = norm
            lastPartialFirstSeenMs = nowMs
            lastPartialHits = 1
        }
        val stableMs = nowMs - lastPartialFirstSeenMs
        val isStable = lastPartialHits >= 2 || stableMs >= 280L

        // Never fire on unsafe/irreversible/dictation phrases or obvious compound chains
        if (unsafeStarts.any { norm.startsWith(it) }) return SpeculativeDecision.None
        if (norm.contains(" and ") || norm.contains(" then ") || norm.contains(",")) return SpeculativeDecision.None
        val lastWord = norm.substringAfterLast(' ')
        if (lastWord in incompleteTrailingWords) return SpeculativeDecision.None

        // Pre-warm screen capture silently as soon as user starts asking "what is on..."
        if (norm in setOf("what is on screen", "what's on screen", "what is on my screen", "analyze screen", "analyse screen", "explain screen", "explain this")) {
            val key = "prewarm:screen"
            if (!isDuplicateKey(key, nowMs)) {
                markExecuted(key, norm, nowMs)
                return SpeculativeDecision.PrewarmScreen(key)
            }
            return SpeculativeDecision.None
        }

        // 1) Safe exact command
        if (norm in safeExact && isStable) {
            val key = "exact:$norm"
            return if (isDuplicateKey(key, nowMs)) SpeculativeDecision.None else {
                markExecuted(key, norm, nowMs)
                SpeculativeDecision.ExecuteSafe(norm, key)
            }
        }

        // 2) Exact installed app open (only fires when app name matches an installed app!)
        Regex("^(?:open|launch|switch to)\\s+([a-z0-9 ]{2,24})$").find(norm)?.let { m ->
            val target = m.groupValues[1].trim()
            if (isStable && isKnownApp(target)) {
                val key = "open:$target"
                return if (isDuplicateKey(key, nowMs)) SpeculativeDecision.None else {
                    markExecuted(key, norm, nowMs)
                    SpeculativeDecision.ExecuteSafe("open $target", key)
                }
            }
        }

        // 3) Close exact known app
        Regex("^(?:close|exit|quit)\\s+([a-z0-9 ]{2,24})$").find(norm)?.let { m ->
            val target = m.groupValues[1].trim()
            if (isStable && target != "all" && target != "this" && isKnownApp(target)) {
                val key = "close:$target"
                return if (isDuplicateKey(key, nowMs)) SpeculativeDecision.None else {
                    markExecuted(key, norm, nowMs)
                    SpeculativeDecision.ExecuteSafe("close $target", key)
                }
            }
        }

        return SpeculativeDecision.None
    }

    /**
     * Suppress duplicate execution when onResults delivers the same command we already ran speculatively.
     * If the user extended the sentence (e.g. partial "open youtube" -> final "open youtube and search lofi"),
     * returns the remaining tail ("search lofi") so the extra instruction still runs!
     */
    fun resolveFinalAfterSpeculative(rawFinal: String, nowMs: Long = System.currentTimeMillis()): String? {
        resetPartial()
        val norm = rawFinal.trim().lowercase(Locale.US).replace(Regex("[.!?]+$"), "").trim()
        if (norm.isEmpty()) return null
        if (lastExecutedKey.isEmpty() || nowMs - lastExecutedAtMs > 4000L) {
            return rawFinal
        }
        if (lastExecutedKey == "prewarm:screen") {
            lastExecutedKey = ""
            return rawFinal // Pre-warm only cached pixels; still run full analysis!
        }
        if (norm == lastExecutedCmd) {
            lastExecutedKey = ""
            return null // Already executed speculatively!
        }
        // Check if user kept speaking a compound tail after the speculative prefix fired
        if (norm.startsWith(lastExecutedCmd + " and ")) {
            val tail = rawFinal.trim().substring(lastExecutedCmd.length + 5).trim()
            lastExecutedKey = ""
            return tail.ifBlank { null }
        }
        if (norm.startsWith(lastExecutedCmd + " then ")) {
            val tail = rawFinal.trim().substring(lastExecutedCmd.length + 6).trim()
            lastExecutedKey = ""
            return tail.ifBlank { null }
        }
        lastExecutedKey = ""
        return rawFinal
    }

    private fun isDuplicateKey(key: String, nowMs: Long): Boolean {
        return key == lastExecutedKey && (nowMs - lastExecutedAtMs) < 3500L
    }

    private fun markExecuted(key: String, normCmd: String, nowMs: Long) {
        lastExecutedKey = key
        lastExecutedCmd = normCmd
        lastExecutedAtMs = nowMs
    }
}
