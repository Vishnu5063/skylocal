package com.skylocal.s24

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import java.net.URLEncoder

data class EmailDraft(
    val toEmail: String,
    val subject: String,
    val body: String,
    val attachment: LocalDoc? = null
)

/**
 * Voice-first Email, WhatsApp, SMS & Call composer.
 * Looks up both phone numbers AND email addresses from Android Contacts,
 * uses on-device Qwen2.5 to draft clean subject + body from brief voice cues,
 * opens direct WhatsApp chats to specific contacts, and supports in-app compose typing.
 */
object ComposerTools {

    fun findContactEmail(context: Context, nameQuery: String): Pair<String, String>? {
        val q = nameQuery.trim().lowercase()
        if (q.isEmpty()) return null
        return try {
            val uri = ContactsContract.CommonDataKinds.Email.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            )
            context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                var best: Pair<String, String>? = null
                while (c.moveToNext()) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val email = c.getString(1)?.trim().orEmpty()
                    if (email.contains("@")) {
                        if (name.equals(q, ignoreCase = true)) return name to email
                        if (best == null && name.lowercase().contains(q)) best = name to email
                    }
                }
                best
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Draft a crisp email subject + body from a spoken instruction using on-device AI (with fast template fallback). */
    suspend fun buildEmailDraft(
        context: Context,
        prefs: Prefs,
        toEmail: String,
        instruction: String,
        contextText: String,
        attachment: LocalDoc?
    ): EmailDraft {
        val cleanInst = instruction.trim()
        val hasLocalBrain = OnDeviceBrain.hasModel(context)
        val canRemote = (prefs.provider == "ollama" || prefs.provider == "openai_compat") && prefs.ollamaUrl.isNotBlank()

        if ((hasLocalBrain || canRemote) && cleanInst.isNotBlank()) {
            val sys = """You draft short, polite, clear emails. Output EXACTLY two parts:
SUBJECT: <5-9 word subject>
BODY:
<concise ready-to-send email body under 110 words>
Do not add commentary or markdown fences."""
            val user = buildString {
                append("Recipient: ").append(toEmail).append('\n')
                append("User request: ").append(cleanInst).append('\n')
                if (attachment != null) append("Attached file: ").append(attachment.name).append('\n')
                if (contextText.isNotBlank()) append("Context/summary to include:\n").append(contextText.take(1200))
            }
            val aiRes = LocalBrainClient.analyzeTextPrompt(context, prefs, sys, user, maxTokens = 200)
            val txt = aiRes.getOrNull()?.trim().orEmpty()
            val subjMatch = Regex("(?im)^SUBJECT:\\s*(.+)$").find(txt)
            val bodyMatch = Regex("(?is)BODY:\\s*(.+)$").find(txt)
            if (subjMatch != null && bodyMatch != null) {
                return EmailDraft(
                    toEmail = toEmail,
                    subject = subjMatch.groupValues[1].trim().take(120),
                    body = bodyMatch.groupValues[1].trim().take(1800),
                    attachment = attachment
                )
            }
        }

        val fallbackSubject = when {
            attachment != null -> attachment.name.substringBeforeLast('.').replace('_', ' ').replace('-', ' ')
            cleanInst.length in 4..60 -> cleanInst.replaceFirstChar { it.uppercase() }
            else -> "Quick note"
        }
        val fallbackBody = buildString {
            append("Hi,\n\n")
            if (cleanInst.isNotBlank()) append(cleanInst.replaceFirstChar { it.uppercase() }).append("\n\n")
            if (contextText.isNotBlank()) append(contextText.take(1000)).append("\n\n")
            if (attachment != null) append("Please find attached: ").append(attachment.name).append(".\n\n")
            append("Best regards")
        }.trim()
        return EmailDraft(toEmail, fallbackSubject, fallbackBody, attachment)
    }

    /** Launch Gmail / default email client pre-filled with recipient, subject, body, and optional FileProvider attachment. */
    fun openEmailCompose(context: Context, draft: EmailDraft): String {
        return try {
            if (draft.attachment != null) {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    if (draft.attachment.ext.equals("docx", true)) {
                        type = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    }
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(draft.toEmail))
                    putExtra(Intent.EXTRA_SUBJECT, draft.subject)
                    putExtra(Intent.EXTRA_TEXT, draft.body)
                    putExtra(Intent.EXTRA_STREAM, draft.attachment.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(intent, "Send email to ${draft.toEmail}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                val uri = Uri.parse(
                    "mailto:${Uri.encode(draft.toEmail)}" +
                        "?subject=${Uri.encode(draft.subject)}" +
                        "&body=${Uri.encode(draft.body)}"
                )
                val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
                    putExtra(Intent.EXTRA_SUBJECT, draft.subject)
                    putExtra(Intent.EXTRA_TEXT, draft.body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
            "Opened email draft to ${draft.toEmail} — review & tap Send!"
        } catch (e: Exception) {
            "Email app error: ${e.message}"
        }
    }

    /** Jump straight into a specific contact's WhatsApp chat with text pre-typed (zero chooser needed!). */
    fun openWhatsAppDirect(context: Context, phoneRaw: String, message: String): String {
        return try {
            val digits = phoneRaw.replace(Regex("[^0-9+]"), "")
            val normalized = when {
                digits.startsWith("+") -> digits.removePrefix("+")
                digits.length == 10 -> "91$digits" // India default country code
                else -> digits
            }
            val url = "https://api.whatsapp.com/send?phone=$normalized&text=" + URLEncoder.encode(message, "UTF-8")
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Opened WhatsApp chat — tap Send!"
        } catch (e: Exception) {
            PhoneTools.sendWhatsAppIntent(context, message)
        }
    }
}
