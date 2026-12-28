package com.skylocal.s24

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Full native Android tools so standalone SkyLocal S24 can handle everyday tasks with zero PC. */
object PhoneTools {

    fun findContactNumber(context: Context, query: String): Pair<String, String>? {
        val clean = query.trim().lowercase(Locale.US)
        return try {
            val cr = context.contentResolver
            cr.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { c ->
                var partial: Pair<String, String>? = null
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val num = c.getString(1) ?: continue
                    if (name.lowercase(Locale.US) == clean) return name to num
                    if (partial == null && name.lowercase(Locale.US).contains(clean)) partial = name to num
                }
                partial
            }
        } catch (_: Exception) {
            null
        }
    }

    fun placeCallIntent(context: Context, number: String): String {
        return try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "Opened dialer for $number"
        } catch (e: Exception) {
            "Call error: ${e.message}"
        }
    }

    fun sendSmsIntent(context: Context, number: String, body: String): String {
        return try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).apply {
                putExtra("sms_body", body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Prepared SMS to $number"
        } catch (e: Exception) {
            "SMS error: ${e.message}"
        }
    }

    fun sendWhatsAppIntent(context: Context, message: String): String {
        return try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                `package` = "com.whatsapp"
                putExtra(Intent.EXTRA_TEXT, message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened WhatsApp with your message."
        } catch (_: Exception) {
            sendSmsIntent(context, "", message)
        }
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, label: String = "SkyLocal Alarm"): String {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            String.format(Locale.US, "Alarm set for %02d:%02d", hour, minute)
        } catch (e: Exception) {
            "Alarm error: ${e.message}"
        }
    }

    fun addCalendarEvent(context: Context, title: String): String {
        return try {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened calendar event '$title'"
        } catch (e: Exception) {
            "Calendar error: ${e.message}"
        }
    }

    fun navigateMaps(context: Context, destination: String): String {
        return try {
            val uri = Uri.parse("google.navigation:q=" + Uri.encode(destination))
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "Navigating to $destination"
        } catch (_: Exception) {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=" + Uri.encode(destination)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(web)
            "Opened Maps for $destination"
        }
    }

    fun openCamera(context: Context, video: Boolean = false): String {
        return try {
            val action = if (video) MediaStore.INTENT_ACTION_VIDEO_CAMERA else MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (video) "Opened video camera" else "Opened camera"
        } catch (e: Exception) {
            "Camera error: ${e.message}"
        }
    }

    fun playMediaSearch(context: Context, query: String, app: String): String {
        return try {
            val url = if (app.contains("spotify")) {
                "https://open.spotify.com/search/" + URLEncoder.encode(query, "UTF-8")
            } else {
                "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8")
            }
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Searching '$query' on $app"
        } catch (e: Exception) {
            "Media error: ${e.message}"
        }
    }

    fun mediaKey(context: Context, keyCode: Int): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return "Media control sent."
    }

    fun batterySummary(context: Context): String {
        val bm = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = bm?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return if (pct >= 0) "Battery is at $pct%${if (charging) " (charging)" else ""}." else "Battery info unavailable."
    }

    fun openSettingsPage(context: Context, action: String, label: String): String {
        return try {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Opened $label"
        } catch (e: Exception) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Opened Settings"
        }
    }

    fun copyClipboard(context: Context, text: String): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("SkyLocal", text))
        return "Copied to clipboard."
    }

    fun readClipboard(context: Context): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val txt = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
        return if (!txt.isNullOrBlank()) "Clipboard: ${txt.take(200)}" else "Clipboard is empty."
    }

    /** Safe zero-eval arithmetic parser supporting +, -, *, /, %, and parentheses. */
    fun safeCalc(raw: String): String? {
        val expr = raw.replace("×", "*").replace("÷", "/").replace(" ", "")
            .replace(Regex("(\\d+(?:\\.\\d+)?)%of(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)) { m ->
                "((${m.groupValues[1]}/100)*${m.groupValues[2]})"
            }
        if (expr.isBlank() || !expr.matches(Regex("[0-9.+\\-*/()]+"))) return null
        return try {
            val parser = object {
                var pos = 0
                fun parseExpr(): Double {
                    var x = parseTerm()
                    while (pos < expr.length) {
                        x = when (expr[pos]) {
                            '+' -> { pos++; x + parseTerm() }
                            '-' -> { pos++; x - parseTerm() }
                            else -> break
                        }
                    }
                    return x
                }
                fun parseTerm(): Double {
                    var x = parseFactor()
                    while (pos < expr.length) {
                        x = when (expr[pos]) {
                            '*' -> { pos++; x * parseFactor() }
                            '/' -> { pos++; x / parseFactor() }
                            else -> break
                        }
                    }
                    return x
                }
                fun parseFactor(): Double {
                    if (pos < expr.length && expr[pos] == '+') { pos++; return parseFactor() }
                    if (pos < expr.length && expr[pos] == '-') { pos++; return -parseFactor() }
                    if (pos < expr.length && expr[pos] == '(') {
                        pos++
                        val x = parseExpr()
                        if (pos < expr.length && expr[pos] == ')') pos++
                        return x
                    }
                    val start = pos
                    while (pos < expr.length && (expr[pos].isDigit() || expr[pos] == '.')) pos++
                    return expr.substring(start, pos).toDouble()
                }
            }
            val result = parser.parseExpr()
            if (result == result.toLong().toDouble()) result.toLong().toString()
            else String.format(Locale.US, "%.4f", result).trimEnd('0').trimEnd('.')
        } catch (_: Exception) {
            null
        }
    }

    /** Free zero-API-key Wikipedia concise summary when the phone has internet. */
    fun fetchQuickAnswer(query: String): String? {
        return try {
            val encoded = URLEncoder.encode(query.trim().replace(" ", "_"), "UTF-8")
            val conn = (URL("https://en.wikipedia.org/api/rest_v1/page/summary/$encoded").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", "SkyLocal-S24/2.0")
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).readText()
            conn.disconnect()
            val extract = JSONObject(text).optString("extract", "").trim()
            if (extract.isNotBlank()) extract.take(260) else null
        } catch (_: Exception) {
            null
        }
    }
}
