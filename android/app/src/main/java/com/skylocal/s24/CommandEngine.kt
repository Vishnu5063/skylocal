package com.skylocal.s24

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import java.util.Locale

data class CommandOutcome(
    val message: String,
    val showNumbers: List<UiNode>? = null,
    val clearMarks: Boolean = false,
    val highlightNode: UiNode? = null,
    val needsApproval: Boolean = false,
    val approvalAction: (() -> String)? = null,
    val approvalReason: String = "",
    val runGoal: String? = null,
    val wikiQuery: String? = null,
    val closeAppLabel: String? = null,
    val closeAppPkg: String? = null,
    val closeAllApps: Boolean = false,
    val researchQuery: String? = null,
    val deepResearch: Boolean = false,
    val weatherQuery: String? = null,
    val analyzeScreenQuestion: String? = null,
    val findFileQuery: String? = null,
    val findFileExts: Set<String> = emptySet(),
    val openDocQuery: String? = null,
    val openDocExts: Set<String> = emptySet(),
    val summarizeDocQuery: String? = null,
    val summarizeDocExts: Set<String> = emptySet(),
    val mergePdfsCount: Int = 0,
    val forwardEmailTo: String? = null,
    val forwardMsgTo: String? = null,
    val forwardBody: String? = null,
    val forwardTrigger: Boolean = false,
    val trackTopic: String? = null,
    val untrackTopic: String? = null,
    val checkBriefings: Boolean = false,
    val mergePdfNames: List<String> = emptyList(),
    val emailDraftTo: String? = null,
    val emailDraftInstruction: String? = null,
    val whatsappContact: String? = null,
    val whatsappMsg: String? = null,
    val saveLastNote: Boolean = false,
    val runWorkflow: String? = null,
    val saveWorkflowName: String? = null,
    val saveWorkflowSteps: String? = null,
    val annotateKind: String? = null, // circle | arrow | note
    val annotateTarget: String? = null,
    val annotateText: String? = null,
    val clearAnnotationsOnly: Boolean = false,
    val muteMicAction: String? = null // mute | unmute
)

class CommandEngine(private val context: Context, private val prefs: Prefs) {

    val memory = LocalMemory(context)
    private var lastRepeatable: (() -> CommandOutcome)? = null

    // 60-second in-memory app launcher cache for <1ms speculative & open/close lookups
    private var appCache: List<Triple<String, String, String>> = emptyList() // (label, lowerLabel, pkg)
    private var appCacheAtMs: Long = 0L

    fun executeLocal(raw: String): CommandOutcome {
        val text = raw.trim()
        val low = text.lowercase(Locale.US).trim(' ', '.', '!', '?')
        val svc = SkyAccessibilityService.instance

        if (low.isEmpty()) return CommandOutcome("Say or type anything.")

        if (low in setOf("stop", "cancel", "ruko", "band karo", "halt")) {
            return CommandOutcome("Stopped.", clearMarks = true)
        }
        if (low in setOf("mute mic", "mute background", "mute listening", "stop listening", "pause mic", "quiet mode")) {
            return CommandOutcome("Background mic muted.", muteMicAction = "mute")
        }
        if (low in setOf("unmute mic", "unmute", "resume listening", "start listening")) {
            return CommandOutcome("Live listening resumed.", muteMicAction = "unmute")
        }
        if (low in setOf("clear annotations", "clear drawing", "clear drawings", "erase drawing")) {
            return CommandOutcome("Cleared drawings.", clearAnnotationsOnly = true)
        }
        if (low in setOf("clear", "clear marks", "hide numbers", "hide marks")) {
            return CommandOutcome("Cleared marks.", clearMarks = true)
        }
        // Skydive Live Visual Annotations: circle, arrow, point to, highlight, sticky note
        Regex("^(?:circle|highlight|spotlight)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val tgt = m.groupValues[1].trim()
            return CommandOutcome("Highlighting '$tgt'", annotateKind = "circle", annotateTarget = tgt, annotateText = tgt)
        }
        Regex("^(?:point to|arrow to|draw arrow to|show me)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val tgt = m.groupValues[1].trim()
            return CommandOutcome("Pointing to '$tgt'", annotateKind = "arrow", annotateTarget = tgt, annotateText = tgt)
        }
        Regex("^(?:annotate|label)\\s+(.+?)\\s+(?:saying|with|as)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return CommandOutcome("Annotated '${m.groupValues[1].trim()}'", annotateKind = "note", annotateTarget = m.groupValues[1].trim(), annotateText = m.groupValues[2].trim())
        }
        Regex("^(?:sticky note|overlay note|draw note)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return CommandOutcome("Pinned note.", annotateKind = "note", annotateTarget = "center", annotateText = m.groupValues[1].trim())
        }
        if (low in setOf("again", "more", "a little more", "repeat", "aur")) {
            return lastRepeatable?.invoke() ?: CommandOutcome("Nothing to repeat yet.")
        }

        // Personal Memory & Notes (persisted forever on S24!)
        Regex("^(?:remember|remember that|don't forget|save memory)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                memory.addMemory(m.groupValues[1])
                return CommandOutcome("Remembered permanently on this phone.")
            }
        if (low in setOf("what do you remember", "memories", "show memory", "list memories")) {
            val mems = memory.getMemories()
            return CommandOutcome(if (mems.isEmpty()) "No memories yet. Say 'remember ...'" else mems.take(5).joinToString(" • "))
        }
        Regex("^(?:note|take a note|save note|write note)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                memory.addNote(m.groupValues[1])
                return CommandOutcome("Note saved: ${m.groupValues[1].take(45)}")
            }
        if (low in setOf("read notes", "show notes", "my notes", "list notes")) {
            val notes = memory.getNotes()
            return CommandOutcome(if (notes.isEmpty()) "No notes saved yet." else notes.take(5).joinToString(" • "))
        }

        // Clipboard
        Regex("^(?:copy)[:\\s]+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return CommandOutcome(PhoneTools.copyClipboard(context, m.groupValues[1]))
        }
        if (low in setOf("read clipboard", "what's copied", "clipboard")) {
            return CommandOutcome(PhoneTools.readClipboard(context))
        }

        // Instant math
        val mathCandidate = low.removePrefix("calculate ").removePrefix("calc ").removePrefix("what is ").removePrefix("what's ").trim()
        PhoneTools.safeCalc(mathCandidate)?.let { ans ->
            if (mathCandidate.any { it in "+-*/%×÷" }) {
                return CommandOutcome("$mathCandidate = $ans")
            }
        }

        // Battery
        if (low in setOf("battery", "battery level", "battery status", "charge")) {
            return CommandOutcome(PhoneTools.batterySummary(context))
        }

        // Screen Vision: see, read, analyze, explain, summarize, or translate what is on screen!
        if (low in setOf(
                "what is on screen", "what's on screen", "what is on my screen", "what's on my screen",
                "analyze screen", "analyse screen", "analyze my screen", "analyse my screen",
                "explain screen", "explain this screen", "explain this", "read screen", "read my screen",
                "describe screen", "summarize screen", "summarise screen", "see screen", "scan screen",
                "screen analysis", "what does this mean"
            )
        ) {
            return CommandOutcome(
                "Analyzing your screen…",
                analyzeScreenQuestion = "Explain clearly what is on this screen and highlight important details or actions."
            )
        }
        Regex("^(?:analyze|analyse|explain|read|summarize|summarise|translate|describe)\\s+(?:the\\s+|my\\s+)?(?:screen|page|this)(?:\\s+(.+))?$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val extra = m.groupValues[1].trim()
                val q = if (low.startsWith("translate")) "Translate and explain the text on this screen clearly. $extra"
                else if (extra.isNotBlank()) extra
                else "Analyze and explain clearly what is on this screen."
                return CommandOutcome("Analyzing your screen…", analyzeScreenQuestion = q)
            }
        if (low == "copy screen" || low == "copy screen text") {
            val txt = ScreenVision.lastScreenText.ifBlank { svc?.readAllScreenText(3000).orEmpty() }
            return if (txt.isNotBlank()) CommandOutcome(PhoneTools.copyClipboard(context, txt))
            else CommandOutcome("Say 'analyze screen' first or enable Accessibility.")
        }

        // Tracked Research Topics & Briefings (background WorkManager alerts!)
        Regex("^(?:stop tracking|unfollow|remove topic|forget topic)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                return CommandOutcome("Updating topics…", untrackTopic = m.groupValues[1].trim())
            }
        Regex("^(?:follow|track|monitor|inform me about|keep me updated on|keep me informed about|daily briefing on|alert me about)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val t = m.groupValues[1].trim()
                return CommandOutcome("Now tracking '$t'…", trackTopic = t)
            }
        if (low in setOf("my topics", "tracked topics", "followed topics", "list topics")) {
            val topics = memory.getTopics()
            return CommandOutcome(if (topics.isEmpty()) "No tracked topics yet. Say 'follow AI news'." else "Tracking: ${topics.joinToString(", ")}")
        }
        if (low in setOf("brief me", "my briefing", "research briefing", "check updates", "updates", "daily briefing")) {
            return CommandOutcome("Checking your latest briefings…", checkBriefings = true)
        }

        // Saved one-word bulk workflows (Opensky-style macro sequences!)
        Regex("^(?:save workflow|create workflow|workflow)\\s+([a-z0-9 ]+?)\\s+(?:as|=|:)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                return CommandOutcome(
                    "Saved workflow '${m.groupValues[1].trim()}'!",
                    saveWorkflowName = m.groupValues[1].trim(),
                    saveWorkflowSteps = m.groupValues[2].trim()
                )
            }
        if (low in setOf("my workflows", "list workflows", "workflows")) {
            val wfs = TaskChain.listWorkflows(context)
            return CommandOutcome(wfs.joinToString(" • ") { "${it.first} (${it.second})" })
        }
        Regex("^(?:run workflow|run|do routine)\\s+(.+)$", RegexOption.IGNORE_CASE).find(low)?.let { m ->
            val wf = m.groupValues[1].trim()
            if (TaskChain.getWorkflow(context, wf) != null) {
                return CommandOutcome("Running workflow '$wf'…", runWorkflow = wf)
            }
        }
        if (low in setOf("morning", "morning routine", "morning briefing", "clean phone", "cleanup", "sleep mode")) {
            return CommandOutcome("Running '$low'…", runWorkflow = low)
        }

        // Save previous step's summary / screen / research output directly as a note
        if (low in setOf("save as note", "save as a note", "save it as note", "save it as a note", "save that", "save summary", "save note")) {
            return CommandOutcome("Saving last result as note…", saveLastNote = true)
        }

        // Document & PDF Studio: merge NAMED PDFs completely by voice (zero app opening / zero picker!)
        Regex("^(?:merge|combine|join)\\s+(.+?)\\s+pdfs?$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val body = m.groupValues[1].trim()
            val bodyLow = body.lowercase(Locale.US)
            val countOnly = Regex("^(?:(?:my|the|latest|last)\\s+)?(\\d+)$").find(bodyLow)
            if (countOnly != null) {
                val cnt = countOnly.groupValues[1].toIntOrNull()?.coerceIn(2, 10) ?: 2
                return CommandOutcome("Merging latest $cnt PDFs…", mergePdfsCount = cnt)
            }
            if (bodyLow in setOf("my", "the", "latest", "last", "recent", "these", "them")) {
                return CommandOutcome("Merging latest 2 PDFs…", mergePdfsCount = 2)
            }
            val names = body.split(Regex("\\s*(?:,|&|\\band\\b|\\bwith\\b)\\s*", RegexOption.IGNORE_CASE))
                .map { it.trim() }.filter { it.isNotBlank() }
            if (names.size >= 2) {
                return CommandOutcome("Finding & merging ${names.joinToString(" + ")}…", mergePdfNames = names)
            }
        }
        Regex("^(?:merge|combine|join)\\s+(?:(?:my|the|latest|last)\\s+)?(?:(\\d+)\\s+)?pdfs?$", RegexOption.IGNORE_CASE)
            .find(low)?.let { m ->
                val cnt = m.groupValues[1].toIntOrNull()?.coerceIn(2, 10) ?: 2
                return CommandOutcome("Preparing to merge $cnt PDFs…", mergePdfsCount = cnt)
            }

        // Voice-First AI Email Composer ("write email to hr@co.com saying leave tomorrow", "email Rahul about invoice")
        Regex("^(?:write|type|draft|compose|send)\\s+(?:an?\\s+)?(?:e?mail|mail)\\s+(?:to\\s+)?([^\\s]+)(?:\\s+(?:saying|about|that|body|with)\\s+(.+))?$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val target = m.groupValues[1].trim().trimEnd(',', '.')
                val instruction = m.groupValues[2].trim()
                val email = if (target.contains("@")) target else ComposerTools.findContactEmail(context, target)?.second
                if (email != null) {
                    return CommandOutcome(
                        "Drafting email to $email…",
                        emailDraftTo = email,
                        emailDraftInstruction = instruction.ifBlank { "Include the latest summary or attached document." }
                    )
                } else {
                    return CommandOutcome("No email found for '$target'. Say the email address or add it to Contacts.")
                }
            }
        Regex("^(?:e?mail|mail)\\s+([^\\s]+)\\s+(?:saying|about|that)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val target = m.groupValues[1].trim()
                val instruction = m.groupValues[2].trim()
                val email = if (target.contains("@")) target else ComposerTools.findContactEmail(context, target)?.second
                if (email != null) {
                    return CommandOutcome(
                        "Drafting email to $email…",
                        emailDraftTo = email,
                        emailDraftInstruction = instruction
                    )
                }
            }

        // Direct WhatsApp chat to a specific contact ("whatsapp Rahul saying I reached home")
        Regex("^(?:send\\s+)?(?:whatsapp|wa)(?:\\s+message)?\\s+(?:to\\s+)?([A-Za-z0-9+]+)\\s+(?:saying|that|:)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val who = m.groupValues[1].trim()
                val msg = m.groupValues[2].trim()
                return CommandOutcome(
                    "Opening WhatsApp to $who…",
                    whatsappContact = who,
                    whatsappMsg = msg
                )
            }

        // Document & PDF Studio: summarize PDF / DOCX / latest doc
        Regex("^(?:summarize|summarise|summary of|read and summarize|explain)\\s+(?:my\\s+|the\\s+)?(?:(.+?)\\s+)?(pdf|docx|doc|document|file)s?$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val rawQ = m.groupValues[1].trim().lowercase(Locale.US)
                val extToken = m.groupValues[2].lowercase(Locale.US)
                val exts = when (extToken) {
                    "pdf" -> setOf("pdf")
                    "docx", "doc" -> setOf("docx", "doc")
                    else -> setOf("pdf", "docx", "doc", "txt")
                }
                val cleanQ = if (rawQ in setOf("latest", "last", "recent", "this", "that", "it", "")) "" else rawQ
                return CommandOutcome("Summarizing ${if (cleanQ.isBlank()) "latest $extToken" else cleanQ}…", summarizeDocQuery = cleanQ, summarizeDocExts = exts)
            }

        // Document & PDF Studio: find DOCX / PDF / files
        Regex("^(?:find|locate|list|show)\\s+(?:my\\s+|all\\s+)?(?:(.+?)\\s+)?(docx|doc|pdf|xlsx|pptx|txt|document|file)s?$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val rawQ = m.groupValues[1].trim().lowercase(Locale.US)
                val extToken = m.groupValues[2].lowercase(Locale.US)
                val exts = when (extToken) {
                    "docx", "doc" -> setOf("docx", "doc")
                    "pdf" -> setOf("pdf")
                    "xlsx" -> setOf("xlsx")
                    "pptx" -> setOf("pptx")
                    "txt" -> setOf("txt")
                    else -> setOf("pdf", "docx", "doc", "xlsx", "pptx", "txt")
                }
                val cleanQ = if (rawQ in setOf("my", "all", "the", "latest", "recent", "file", "files", "")) "" else rawQ
                return CommandOutcome("Finding ${extToken.uppercase(Locale.US)} files…", findFileQuery = cleanQ, findFileExts = exts)
            }

        // Document & PDF Studio: open PDF / DOCX / last file
        if (low in setOf("open it", "open that file", "open merged pdf", "open last file")) {
            return CommandOutcome("Opening latest document…", openDocQuery = "__last__", openDocExts = emptySet())
        }
        Regex("^(?:open|view|show)\\s+(?:my\\s+|the\\s+)?(?:(.+?)\\s+)?(pdf|docx|doc|xlsx|pptx|document)s?$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val rawQ = m.groupValues[1].trim().lowercase(Locale.US)
                val extToken = m.groupValues[2].lowercase(Locale.US)
                val exts = when (extToken) {
                    "pdf" -> setOf("pdf")
                    "docx", "doc" -> setOf("docx", "doc")
                    "xlsx" -> setOf("xlsx")
                    "pptx" -> setOf("pptx")
                    else -> setOf("pdf", "docx", "doc", "xlsx", "pptx", "txt")
                }
                val cleanQ = if (rawQ in setOf("latest", "last", "recent", "this", "that", "it", "")) "" else rawQ
                return CommandOutcome("Opening ${if (cleanQ.isBlank()) "latest $extToken" else cleanQ}…", openDocQuery = cleanQ, openDocExts = exts)
            }

        // Forwarding emails & messages (ALWAYS asks confirmation via Approval Card!)
        Regex("^(?:forward|email|mail|send email|send mail|share)\\s+(?:this|it|that|pdf|file|document|screen|message|email|mail)?\\s*(?:to\\s+)?([A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,})(?:\\s+(.+))?$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val addr = m.groupValues[1].trim()
                val body = m.groupValues[2].trim().ifBlank { null }
                return CommandOutcome(
                    message = "Preparing email to $addr…",
                    forwardEmailTo = addr,
                    forwardBody = body,
                    forwardTrigger = true
                )
            }
        Regex("^(?:forward|send)\\s+(?:this\\s+|the\\s+)?(?:message|mail|email|this|it|that|pdf|document|file)\\s+to\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val target = m.groupValues[1].trim()
                return if (target.contains("@")) {
                    CommandOutcome("Preparing email to $target…", forwardEmailTo = target, forwardTrigger = true)
                } else {
                    CommandOutcome("Preparing forward to $target…", forwardMsgTo = target, forwardTrigger = true)
                }
            }
        if (low in setOf("forward this", "forward message", "forward email", "forward mail", "share this")) {
            return CommandOutcome("Preparing to forward…", forwardTrigger = true)
        }

        // Live Weather (zero-API-key via wttr.in)
        Regex("^(?:what(?:'s| is) the )?weather(?:\\s+(?:in|at|for))?(?:\\s+(.+))?$", RegexOption.IGNORE_CASE).find(low)?.let { m ->
            val loc = m.groupValues[1].replace(Regex("\\b(today|now|outside|right now)\\b"), "").trim()
            return CommandOutcome("Checking weather…", weatherQuery = loc.ifBlank { "India" })
        }
        Regex("^(?:what(?:'s| is) the )?temperature(?:\\s+(?:in|at|for))?(?:\\s+(.+))?$", RegexOption.IGNORE_CASE).find(low)?.let { m ->
            val loc = m.groupValues[1].trim()
            return CommandOutcome("Checking temperature…", weatherQuery = loc.ifBlank { "India" })
        }

        // Close ALL recent apps
        if (low in setOf("close all", "close all apps", "clear all apps", "clear recents", "clear recent apps", "kill all apps", "sab band karo")) {
            return CommandOutcome("Closing all apps…", closeAllApps = true)
        }

        // Close current foreground app
        if (low in setOf("close this app", "close current app", "close app", "exit app", "exit this app", "close it", "quit this app", "band kar do")) {
            val curPkg = svc?.currentPackage.orEmpty()
            return CommandOutcome("Closing current app…", closeAppLabel = "__current__", closeAppPkg = curPkg.ifBlank { null })
        }

        // Close ANY named app (English + Hinglish word orders!)
        val closeTarget = Regex("^(?:close|exit|quit|kill|stop|shut down|shutdown|turn off|band karo)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.trim()
            ?: Regex("^(.+?)\\s+(?:close|exit|quit|kill|band karo|band kar do)$", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.trim()
        if (!closeTarget.isNullOrBlank()) {
            val cl = closeTarget.lowercase(Locale.US)
            val reservedNonApp = setOf("all", "it", "this", "music", "song", "video", "audio", "flashlight", "torch", "wifi", "wi-fi", "bluetooth", "listening", "mic", "recording", "alarm", "timer")
            if (cl == "flashlight" || cl == "torch") return setTorch(false)
            if (cl == "music" || cl == "song" || cl == "audio" || cl == "video") {
                return CommandOutcome(PhoneTools.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE))
            }
            if (cl !in reservedNonApp && !cl.startsWith("wifi") && !cl.startsWith("bluetooth")) {
                val resolved = resolveInstalledApp(closeTarget)
                val label = resolved?.first ?: closeTarget
                val pkg = resolved?.second
                return CommandOutcome("Closing $label…", closeAppLabel = label, closeAppPkg = pkg)
            }
        }

        // Minimize / go home
        if (low in setOf("minimize", "minimise", "minimize app", "hide app")) {
            return CommandOutcome(if (svc?.globalHome() == true) "Minimized." else "Enable Accessibility first.")
        }

        // Phone Calls (asks confirmation before opening dialer for safety!)
        Regex("^(?:call|dial|phone)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val who = m.groupValues[1].trim()
            val num = if (who.replace(" ", "").matches(Regex("[+0-9\\-]{3,}"))) {
                who
            } else {
                PhoneTools.findContactNumber(context, who)?.second ?: return CommandOutcome("Contact '$who' not found (check Contacts permission).")
            }
            return CommandOutcome(
                message = "Call $who ($num)?",
                needsApproval = true,
                approvalReason = "Confirm before calling",
                approvalAction = { PhoneTools.placeCallIntent(context, num) }
            )
        }

        // SMS / Text messaging (always confirms!)
        Regex("^(?:text|sms|message)\\s+([^\\s]+)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val who = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            val num = if (who.matches(Regex("[+0-9\\-]{3,}"))) {
                who
            } else {
                PhoneTools.findContactNumber(context, who)?.second ?: ""
            }
            return CommandOutcome(
                message = "Send SMS to $who?",
                needsApproval = true,
                approvalReason = "Confirm before opening message",
                approvalAction = { PhoneTools.sendSmsIntent(context, num, body) }
            )
        }

        // WhatsApp quick share
        Regex("^(?:whatsapp|wa)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val msg = m.groupValues[1].trim()
            return CommandOutcome(
                message = "Open WhatsApp with message?",
                needsApproval = true,
                approvalReason = "Confirm before messaging",
                approvalAction = { PhoneTools.sendWhatsAppIntent(context, msg) }
            )
        }

        // Alarms & Timers & Calendar
        Regex("^(?:set (?:an )?alarm(?: for)?|alarm)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                var hr = m.groupValues[1].toIntOrNull() ?: 7
                val min = m.groupValues[2].toIntOrNull() ?: 0
                val ampm = m.groupValues[3].lowercase(Locale.US)
                if (ampm == "pm" && hr < 12) hr += 12
                if (ampm == "am" && hr == 12) hr = 0
                return CommandOutcome(PhoneTools.setAlarm(context, hr.coerceIn(0, 23), min.coerceIn(0, 59)))
            }
        Regex("^(?:set (?:a )?timer(?: for)?|timer)\\s+(\\d+)\\s*(s|sec|seconds?|m|min|minutes?|h|hr|hours?)", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val amount = m.groupValues[1].toIntOrNull() ?: 1
                val unit = m.groupValues[2].lowercase(Locale.US)
                val secs = when {
                    unit.startsWith("s") -> amount
                    unit.startsWith("h") -> amount * 3600
                    else -> amount * 60
                }
                return startTimer(secs, "SkyLocal Timer")
            }
        Regex("^(?:add event|calendar|schedule)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return CommandOutcome(PhoneTools.addCalendarEvent(context, m.groupValues[1].trim()))
        }

        // Maps / Navigation
        Regex("^(?:navigate to|directions to|take me to|route to)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return CommandOutcome(PhoneTools.navigateMaps(context, m.groupValues[1].trim()))
        }

        // Camera & Media
        if (low in setOf("open camera", "take selfie", "take photo", "camera")) {
            return CommandOutcome(PhoneTools.openCamera(context, video = false))
        }
        if (low in setOf("record video", "video camera")) {
            return CommandOutcome(PhoneTools.openCamera(context, video = true))
        }
        Regex("^play\\s+(.+?)\\s+on\\s+(youtube|spotify)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return CommandOutcome(PhoneTools.playMediaSearch(context, m.groupValues[1].trim(), m.groupValues[2].lowercase()))
        }
        if (low in setOf("pause music", "pause song", "play music", "resume music")) {
            return CommandOutcome(PhoneTools.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        }
        if (low in setOf("next song", "next track", "skip song")) {
            return CommandOutcome(PhoneTools.mediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT))
        }
        if (low in setOf("previous song", "prev song", "previous track")) {
            return CommandOutcome(PhoneTools.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        }

        // System settings toggles/pages
        if (low in setOf("wifi", "wi-fi", "wifi settings")) return CommandOutcome(PhoneTools.openSettingsPage(context, Settings.ACTION_WIFI_SETTINGS, "Wi-Fi Settings"))
        if (low in setOf("bluetooth", "bluetooth settings")) return CommandOutcome(PhoneTools.openSettingsPage(context, Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth Settings"))
        if (low in setOf("airplane", "airplane mode", "flight mode")) return CommandOutcome(PhoneTools.openSettingsPage(context, Settings.ACTION_AIRPLANE_MODE_SETTINGS, "Airplane Mode"))
        if (low in setOf("brightness", "display", "display settings", "dark mode")) return CommandOutcome(PhoneTools.openSettingsPage(context, Settings.ACTION_DISPLAY_SETTINGS, "Display Settings"))
        if (low in setOf("hotspot", "hotspot settings", "tethering")) return CommandOutcome(PhoneTools.openSettingsPage(context, Settings.ACTION_WIRELESS_SETTINGS, "Network & Hotspot"))
        if (low.contains("flashlight on") || low.contains("torch on")) return setTorch(true)
        if (low.contains("flashlight off") || low.contains("torch off")) return setTorch(false)
        if (low.contains("volume up") || low == "louder") return adjustVolume(AudioManager.ADJUST_RAISE)
        if (low.contains("volume down") || low == "quieter") return adjustVolume(AudioManager.ADJUST_LOWER)
        if (low == "mute") return adjustVolume(AudioManager.ADJUST_MUTE)

        // System global navigation
        if (low in setOf("home", "go home")) return CommandOutcome(if (svc?.globalHome() == true) "Home" else "Enable Accessibility first.")
        if (low in setOf("back", "go back", "wapas")) return CommandOutcome(if (svc?.globalBack() == true) "Back" else "Enable Accessibility first.")
        if (low in setOf("recents", "recent apps", "switch app")) return CommandOutcome(if (svc?.globalRecents() == true) "Recents" else "Enable Accessibility first.")
        if (low in setOf("notifications", "show notifications")) return CommandOutcome(if (svc?.globalNotifications() == true) "Notifications" else "Enable Accessibility first.")
        if (low in setOf("quick settings", "control center")) return CommandOutcome(if (svc?.globalQuickSettings() == true) "Quick settings" else "Enable Accessibility first.")
        if (low in setOf("screenshot", "take screenshot", "take a screenshot")) return CommandOutcome(if (svc?.globalScreenshot() == true) "Screenshot taken!" else "Enable Accessibility first.")

        // Scroll / Swipe
        if (low in setOf("scroll down", "swipe down", "down", "neeche", "neeche scroll")) {
            val fn: () -> CommandOutcome = { CommandOutcome(if (svc?.swipe("down") == true) "Scrolled down" else "Enable Accessibility first.") }
            lastRepeatable = fn; return fn()
        }
        if (low in setOf("scroll up", "swipe up", "up", "upar", "upar scroll")) {
            val fn: () -> CommandOutcome = { CommandOutcome(if (svc?.swipe("up") == true) "Scrolled up" else "Enable Accessibility first.") }
            lastRepeatable = fn; return fn()
        }
        if (low in setOf("swipe left", "left")) {
            val fn: () -> CommandOutcome = { CommandOutcome(if (svc?.swipe("left") == true) "Swiped left" else "Enable Accessibility first.") }
            lastRepeatable = fn; return fn()
        }
        if (low in setOf("swipe right", "right")) {
            val fn: () -> CommandOutcome = { CommandOutcome(if (svc?.swipe("right") == true) "Swiped right" else "Enable Accessibility first.") }
            lastRepeatable = fn; return fn()
        }

        // Set-of-Mark numbered overlay + tap
        if (low in setOf("show numbers", "numbers", "inspect", "scan", "label buttons", "som")) {
            if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
            val nodes = svc.snapshotUi(40)
            return CommandOutcome("Numbered ${nodes.size} controls. Say 'tap <number>'!", showNumbers = nodes)
        }
        Regex("^(?:tap|click|press|select)\\s+(?:#|number\\s+)?(\\d+)$", RegexOption.IGNORE_CASE).find(low)?.let { m ->
            if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
            val id = m.groupValues[1].toIntOrNull() ?: return CommandOutcome("Invalid number.")
            val node = svc.findNodeById(id) ?: return CommandOutcome("Say 'show numbers' first — #$id not found.")
            return gatedClick(svc, node)
        }
        Regex("^(?:tap|click|press|select)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
            val node = svc.findNodeByLabel(m.groupValues[1].trim()) ?: return CommandOutcome("No button matching '${m.groupValues[1].trim()}' on screen.")
            return gatedClick(svc, node)
        }
        Regex("^(?:type|write|enter)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
            val toType = m.groupValues[1]
            if (prefs.approvalMode == "ask") {
                return CommandOutcome(
                    "Confirm typing ${toType.length} chars?",
                    needsApproval = true,
                    approvalReason = "Ask Always mode",
                    approvalAction = { if (svc.typeText(toType)) "Typed text." else "Tap a text box first." }
                )
            }
            return CommandOutcome(if (svc.typeText(toType)) "Typed ${toType.length} chars." else "Tap a text box first.")
        }

        // Open or switch to ANY installed app (supports English + Hinglish word orders)
        val openTarget = Regex("^(?:open|launch|start|switch to|go to|kholo)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.trim()
            ?: Regex("^(.+?)\\s+(?:kholo|open karo)$", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.trim()
        if (!openTarget.isNullOrBlank()) {
            // Let "open google for <query>" fall through to search!
            if (!openTarget.lowercase(Locale.US).startsWith("google for ")) {
                return openAppByName(openTarget)
            }
        }

        // Explicit deep web research & live fact queries (answered directly on screen with citations!)
        Regex("^(?:research|deep research|investigate|find out about|find out|search online for|search online|search the web for|search the web|look up|compare)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val q = m.groupValues[1].trim()
                val deep = low.startsWith("research") || low.startsWith("deep research") || low.startsWith("investigate") || low.startsWith("compare")
                return CommandOutcome("Researching '$q'…", researchQuery = q, deepResearch = deep)
            }

        Regex("^(?:(?:what(?:'s| is| are)(?: the)?|tell me(?: the)?|give me(?: the)?|check(?: the)?)\\s+)?(?:latest news(?: on| about)?|news(?: on| about)?|current price of|price of|who won|what happened(?: with| to| in)?|who is|who was|when is|where is|tell me about|define|best .+? (?:in|under|for))\\b", RegexOption.IGNORE_CASE)
            .find(text)?.let {
                return CommandOutcome("Researching live web…", researchQuery = text, deepResearch = false)
            }

        // Direct Google browser tab shortcut when explicitly requested
        Regex("^(?:google|open google for|search on browser|search|search for)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val q = m.groupValues[1].trim()
            // If user says "search ..." without "google", do live web research so they get an instant spoken answer!
            if (low.startsWith("search") && !low.startsWith("search on browser")) {
                return CommandOutcome("Researching '$q'…", researchQuery = q, deepResearch = false)
            }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return CommandOutcome("Opening Google for '$q'")
        }

        // Hand everything else to the standalone on-device llama.cpp AI brain (can also trigger close_app / research!)
        return CommandOutcome("Thinking…", runGoal = text)
    }

    private fun gatedClick(svc: SkyAccessibilityService, node: UiNode): CommandOutcome {
        val risky = SkyAccessibilityService.isRiskyLabel(node.label, node.isPassword)
        if (prefs.approvalMode == "guide") {
            return CommandOutcome("Guide: '${node.label}'", highlightNode = node)
        }
        if (prefs.approvalMode == "ask" || (prefs.approvalMode == "smart" && risky)) {
            return CommandOutcome(
                message = "Tap '${node.label}'?",
                highlightNode = node,
                needsApproval = true,
                approvalReason = if (risky) "Sensitive/risky action ('${node.label}')" else "Ask Always mode",
                approvalAction = { if (svc.clickNode(node.id)) "Tapped '${node.label}'" else "Tap failed." }
            )
        }
        val ok = svc.clickNode(node.id)
        return CommandOutcome(if (ok) "Tapped '${node.label}'" else "Could not tap '${node.label}'", highlightNode = node, clearMarks = true)
    }

    private fun normalizeAlias(name: String): String {
        val low = name.lowercase(Locale.US).trim()
        return when (low) {
            "yt", "you tube" -> "youtube"
            "wa", "whats app" -> "whatsapp"
            "ig", "insta" -> "instagram"
            "fb" -> "facebook"
            "tg" -> "telegram"
            "gmaps", "google maps" -> "maps"
            "playstore" -> "play store"
            else -> low
        }
    }

    private fun ensureAppCache(): List<Triple<String, String, String>> {
        val now = System.currentTimeMillis()
        if (appCache.isNotEmpty() && now - appCacheAtMs < 60_000L) return appCache
        return try {
            val pm = context.packageManager
            val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            val built = apps.map {
                val lbl = it.loadLabel(pm).toString()
                Triple(lbl, lbl.lowercase(Locale.US), it.activityInfo.packageName)
            }
            appCache = built
            appCacheAtMs = now
            built
        } catch (_: Exception) {
            appCache
        }
    }

    /** Ultra-fast <1ms check used by SpeculativeRunner before launching apps on partial transcripts. */
    fun isKnownAppExact(name: String): Boolean {
        val low = normalizeAlias(name)
        if (low == "settings") return true
        return ensureAppCache().any { it.second == low || (low.length >= 4 && it.second.startsWith(low)) }
    }

    fun resolveInstalledApp(name: String): Pair<String, String>? {
        val low = normalizeAlias(name)
        if (low == "settings") return "Settings" to "com.android.settings"
        val apps = ensureAppCache()
        val exact = apps.firstOrNull { it.second == low }
        val starts = exact ?: apps.firstOrNull { it.second.startsWith(low) }
        val fuzzy = starts ?: apps.firstOrNull {
            it.second.contains(low) || it.third.lowercase(Locale.US).contains(low.replace(" ", ""))
        }
        return fuzzy?.let { it.first to it.third }
    }

    fun openAppByName(name: String): CommandOutcome {
        val low = normalizeAlias(name)
        if (low == "settings") {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return CommandOutcome("Opened Settings")
        }
        val resolved = resolveInstalledApp(name)
        if (resolved != null) {
            val intent = context.packageManager.getLaunchIntentForPackage(resolved.second)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) {
                context.startActivity(intent)
                return CommandOutcome("Opened ${resolved.first}")
            }
        }
        if (low.contains(".")) {
            val url = if (low.startsWith("http")) name else "https://$name"
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return CommandOutcome("Opened $url")
        }
        return CommandOutcome("App '$name' not found.")
    }

    private fun setTorch(on: Boolean): CommandOutcome {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return CommandOutcome("No flashlight found.")
            cm.setTorchMode(id, on)
            CommandOutcome(if (on) "Flashlight ON" else "Flashlight OFF")
        } catch (e: Exception) {
            CommandOutcome("Flashlight error: ${e.message}")
        }
    }

    private fun adjustVolume(direction: Int): CommandOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        return CommandOutcome("Adjusted volume.")
    }

    private fun startTimer(seconds: Int, label: String): CommandOutcome = try {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        CommandOutcome("Timer set for ${seconds}s")
    } catch (e: Exception) {
        CommandOutcome("Timer error: ${e.message}")
    }
}
