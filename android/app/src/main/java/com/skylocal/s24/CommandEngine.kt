package com.skylocal.s24

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import java.util.Locale

data class CommandOutcome(
    val message: String,
    val showNumbers: List<UiNode>? = null,
    val clearMarks: Boolean = false,
    val highlightNode: UiNode? = null,
    val needsApproval: Boolean = false,
    val approvalAction: (() -> String)? = null,
    val approvalReason: String = "",
    val runGoal: String? = null
)

class CommandEngine(private val context: Context, private val prefs: Prefs) {

    private var lastRepeatable: (() -> CommandOutcome)? = null

    fun executeLocal(raw: String): CommandOutcome {
        val text = raw.trim()
        val low = text.lowercase(Locale.US).trim(' ', '.', '!', '?')
        val svc = SkyAccessibilityService.instance

        if (low.isEmpty()) return CommandOutcome("Say or type a command.")

        if (low in setOf("stop", "cancel", "ruko", "band karo", "halt")) {
            return CommandOutcome("Stopped.", clearMarks = true)
        }

        if (low in setOf("clear", "clear marks", "hide numbers", "hide marks")) {
            return CommandOutcome("Cleared marks.", clearMarks = true)
        }

        if (low in setOf("again", "more", "a little more", "repeat", "aur")) {
            return lastRepeatable?.invoke() ?: CommandOutcome("Nothing to repeat yet.")
        }

        // System actions (work even on home screen!)
        if (low in setOf("home", "go home")) {
            val ok = svc?.globalHome() ?: false
            return CommandOutcome(if (ok) "Home" else "Enable SkyLocal Screen Control in Accessibility.")
        }
        if (low in setOf("back", "go back", "wapas")) {
            val ok = svc?.globalBack() ?: false
            return CommandOutcome(if (ok) "Back" else "Enable Accessibility first.")
        }
        if (low in setOf("recents", "recent apps", "switch app")) {
            val ok = svc?.globalRecents() ?: false
            return CommandOutcome(if (ok) "Recents" else "Enable Accessibility first.")
        }
        if (low in setOf("notifications", "show notifications")) {
            val ok = svc?.globalNotifications() ?: false
            return CommandOutcome(if (ok) "Notifications opened" else "Enable Accessibility first.")
        }
        if (low in setOf("quick settings", "control center")) {
            val ok = svc?.globalQuickSettings() ?: false
            return CommandOutcome(if (ok) "Quick settings opened" else "Enable Accessibility first.")
        }
        if (low in setOf("screenshot", "take screenshot", "take a screenshot")) {
            val ok = svc?.globalScreenshot() ?: false
            return CommandOutcome(if (ok) "Screenshot taken!" else "Enable Accessibility first.")
        }

        // Hardware controls (flashlight, volume, timer)
        if (low.contains("flashlight on") || low.contains("torch on")) return setTorch(true)
        if (low.contains("flashlight off") || low.contains("torch off")) return setTorch(false)
        if (low.contains("volume up") || low == "louder") return adjustVolume(AudioManager.ADJUST_RAISE)
        if (low.contains("volume down") || low == "quieter") return adjustVolume(AudioManager.ADJUST_LOWER)
        if (low == "mute") return adjustVolume(AudioManager.ADJUST_MUTE)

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

        // Scroll / Swipe (English + Hindi)
        if (low in setOf("scroll down", "swipe down", "down", "neeche", "neeche scroll")) {
            val fn: () -> CommandOutcome = {
                val ok = svc?.swipe("down") ?: false
                CommandOutcome(if (ok) "Scrolled down" else "Enable Accessibility first.")
            }
            lastRepeatable = fn
            return fn()
        }
        if (low in setOf("scroll up", "swipe up", "up", "upar", "upar scroll")) {
            val fn: () -> CommandOutcome = {
                val ok = svc?.swipe("up") ?: false
                CommandOutcome(if (ok) "Scrolled up" else "Enable Accessibility first.")
            }
            lastRepeatable = fn
            return fn()
        }
        if (low in setOf("swipe left", "left")) {
            val fn: () -> CommandOutcome = {
                val ok = svc?.swipe("left") ?: false
                CommandOutcome(if (ok) "Swiped left" else "Enable Accessibility first.")
            }
            lastRepeatable = fn
            return fn()
        }
        if (low in setOf("swipe right", "right")) {
            val fn: () -> CommandOutcome = {
                val ok = svc?.swipe("right") ?: false
                CommandOutcome(if (ok) "Swiped right" else "Enable Accessibility first.")
            }
            lastRepeatable = fn
            return fn()
        }

        // Set-of-Mark numbered badges overlay (signature Opensky feature!)
        if (low in setOf("show numbers", "numbers", "inspect", "scan", "label buttons", "som")) {
            if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
            val nodes = svc.snapshotUi(40)
            return CommandOutcome(
                message = "Numbered ${nodes.size} controls. Say 'tap <number>'!",
                showNumbers = nodes
            )
        }

        // Tap by badge number
        Regex("^(?:tap|click|press|select)\\s+(?:#|number\\s+)?(\\d+)$", RegexOption.IGNORE_CASE)
            .find(low)?.let { m ->
                if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
                val id = m.groupValues[1].toIntOrNull() ?: return CommandOutcome("Invalid number.")
                val node = svc.findNodeById(id) ?: return CommandOutcome("Say 'show numbers' first — #$id not found.")
                return gatedClick(svc, node)
            }

        // Tap by visible button text
        Regex("^(?:tap|click|press|select)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
                val label = m.groupValues[1].trim()
                val node = svc.findNodeByLabel(label) ?: return CommandOutcome("No button matching '$label' on screen.")
                return gatedClick(svc, node)
            }

        // Type text into focused input
        Regex("^(?:type|write|enter)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                if (svc == null) return CommandOutcome("Enable Accessibility Service first.")
                val toType = m.groupValues[1]
                if (prefs.approvalMode == "ask") {
                    return CommandOutcome(
                        message = "Confirm typing ${toType.length} chars?",
                        needsApproval = true,
                        approvalReason = "Ask Always mode: type into focused field",
                        approvalAction = { if (svc.typeText(toType)) "Typed text." else "No input field focused." }
                    )
                }
                val ok = svc.typeText(toType)
                return CommandOutcome(if (ok) "Typed ${toType.length} chars." else "Tap a text box first.")
            }

        // Open ANY installed app by fuzzy name
        Regex("^(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val target = m.groupValues[1].trim()
                return openAppByName(target)
            }

        // Web search
        Regex("^(?:search|search for|google|look up)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val q = m.groupValues[1].trim()
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return try {
                    context.startActivity(intent)
                    CommandOutcome("Searching '$q'")
                } catch (e: Exception) {
                    CommandOutcome("Could not open browser: ${e.message}")
                }
            }

        // Not a direct fast command -> hand over to multi-step Local Ollama AI loop!
        return CommandOutcome(message = "Thinking…", runGoal = text)
    }

    private fun gatedClick(svc: SkyAccessibilityService, node: UiNode): CommandOutcome {
        val risky = SkyAccessibilityService.isRiskyLabel(node.label, node.isPassword)
        val mustAsk = prefs.approvalMode == "ask" || (prefs.approvalMode == "smart" && risky)
        if (prefs.approvalMode == "guide") {
            return CommandOutcome("Pointing to '${node.label}' (Guide mode)", highlightNode = node)
        }
        if (mustAsk) {
            return CommandOutcome(
                message = "Approve tapping '${node.label}'?",
                highlightNode = node,
                needsApproval = true,
                approvalReason = if (risky) "Sensitive/irreversible control ('${node.label}')" else "Ask Always mode",
                approvalAction = { if (svc.clickNode(node.id)) "Tapped '${node.label}'" else "Tap failed." }
            )
        }
        val ok = svc.clickNode(node.id)
        return CommandOutcome(
            message = if (ok) "Tapped '${node.label}'" else "Could not tap '${node.label}'",
            highlightNode = node,
            clearMarks = true
        )
    }

    fun openAppByName(name: String): CommandOutcome {
        val low = name.lowercase(Locale.US).trim()
        if (low == "settings") {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return CommandOutcome("Opened Settings")
        }
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
        val exact = apps.firstOrNull { it.loadLabel(pm).toString().lowercase(Locale.US) == low }
        val fuzzy = exact ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase(Locale.US).contains(low) }
        if (fuzzy != null) {
            val pkg = fuzzy.activityInfo.packageName
            val intent = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) {
                context.startActivity(intent)
                return CommandOutcome("Opened ${fuzzy.loadLabel(pm)}")
            }
        }
        // Website fallback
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

    private fun startTimer(seconds: Int, label: String): CommandOutcome {
        return try {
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
}
