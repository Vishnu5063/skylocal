package com.skylocal.s24

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var statusLabel: TextView
    private lateinit var accBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var micBtn: Button
    private lateinit var startBarBtn: Button
    private lateinit var serverStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
        refreshStatuses()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(hex: String = "#161A1F"): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.parseColor("#1FFFFFFF"))
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0E1013"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(36))
        }

        root.addView(TextView(this).apply {
            text = "SkyLocal for S24"
            setTextColor(Color.parseColor("#F2F4F7"))
            textSize = 24f
            paint.isFakeBoldText = true
        })
        root.addView(TextView(this).apply {
            text = "Opensky-style voice & screen agent for your Samsung Galaxy S24 and Tab S9 FE — zero token limits."
            setTextColor(Color.parseColor("#9BA5B4"))
            textSize = 13.5f
            setPadding(0, dp(4), 0, dp(16))
        })

        // Status & launch card
        val launchCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#161A1F")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        statusLabel = TextView(this).apply {
            text = "Checking permissions…"
            setTextColor(Color.parseColor("#E3E8F0"))
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }
        launchCard.addView(statusLabel)

        startBarBtn = primaryBtn("Start Floating Bar") { toggleFloatingBar() }
        launchCard.addView(startBarBtn)
        root.addView(launchCard, marginBottom(14))

        // 3-step permissions card
        val permCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        permCard.addView(sectionTitle("1. One-Time Permissions"))
        accBtn = secondaryBtn("Enable Screen Control (Accessibility)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        overlayBtn = secondaryBtn("Allow Floating Bar Over Apps") {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
        }
        micBtn = secondaryBtn("Allow Microphone (Voice)") {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
        }
        permCard.addView(accBtn, marginBottom(8))
        permCard.addView(overlayBtn, marginBottom(8))
        permCard.addView(micBtn)
        root.addView(permCard, marginBottom(14))

        // Local AI brain config card
        val aiCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        aiCard.addView(sectionTitle("2. Optional: Connect PC Ollama (qwen3-vl:2b)"))
        aiCard.addView(TextView(this).apply {
            text = "All built-in voice commands (open apps, tap text, show numbers, scroll, search, timer, flashlight) work offline on your S24 with NO PC. Connect Ollama on Wi-Fi/Tailscale for multi-step AI tasks."
            setTextColor(Color.parseColor("#8E99A8"))
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        })

        val urlInput = styledInput("Ollama URL (e.g. http://192.168.0.105:11434)", prefs.ollamaUrl)
        val modelInput = styledInput("Model (default qwen3-vl:2b)", prefs.model)
        val modeSpinner = Spinner(this).apply {
            val modes = listOf("smart", "ask", "guide")
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Smart Auto (Recommended)", "Ask Always", "Guide Only"))
            setSelection(modes.indexOf(prefs.approvalMode).coerceAtLeast(0))
            setBackgroundColor(Color.parseColor("#1D232B"))
        }
        val speakSwitch = Switch(this).apply {
            text = "Speak replies aloud"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.speakReplies
            setPadding(0, dp(8), 0, dp(8))
        }

        serverStatus = TextView(this).apply {
            text = "Not tested yet"
            setTextColor(Color.parseColor("#8E99A8"))
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }

        aiCard.addView(urlInput, marginBottom(8))
        aiCard.addView(modelInput, marginBottom(8))
        aiCard.addView(modeSpinner, marginBottom(4))
        aiCard.addView(speakSwitch)

        val saveBtn = primaryBtn("Save & Test PC Connection") {
            prefs.ollamaUrl = urlInput.text.toString()
            prefs.model = modelInput.text.toString().ifBlank { "qwen3-vl:2b" }
            prefs.approvalMode = listOf("smart", "ask", "guide")[modeSpinner.selectedItemPosition]
            prefs.speakReplies = speakSwitch.isChecked
            serverStatus.text = "Testing ${prefs.ollamaUrl}…"
            CoroutineScope(Dispatchers.Main).launch {
                val (ok, msg) = withContext(Dispatchers.IO) { LocalBrainClient.checkHealth(prefs) }
                serverStatus.text = msg
                serverStatus.setTextColor(Color.parseColor(if (ok) "#2EA075" else "#E09F3E"))
            }
        }
        aiCard.addView(saveBtn)
        aiCard.addView(serverStatus)
        root.addView(aiCard, marginBottom(14))

        // Quick command examples
        val helpCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        helpCard.addView(sectionTitle("Voice Commands You Can Say Right Away"))
        helpCard.addView(TextView(this).apply {
            text = "• \"open YouTube\" / \"open WhatsApp\" / \"open Settings\"\n" +
                "• \"show numbers\" → \"tap 4\"  (exact Set-of-Mark badges!)\n" +
                "• \"tap Search\" / \"scroll down\" / \"again\"\n" +
                "• \"type hello\" / \"home\" / \"back\" / \"screenshot\"\n" +
                "• \"flashlight on\" / \"volume up\" / \"timer 5 min\"\n" +
                "• \"search weather today\" / \"stop\" (or \"ruko\")"
            setTextColor(Color.parseColor("#B8C2D1"))
            textSize = 12.5f
            setLineSpacing(dp(4).toFloat(), 1.0f)
        })
        root.addView(helpCard)

        scroll.addView(root)
        return scroll
    }

    private fun toggleFloatingBar() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Tap 'Allow Floating Bar Over Apps' first.", Toast.LENGTH_LONG).show()
            return
        }
        val svcIntent = Intent(this, FloatingOverlayService::class.java)
        if (FloatingOverlayService.isRunning) {
            stopService(svcIntent)
            Toast.makeText(this, "Floating bar stopped.", Toast.LENGTH_SHORT).show()
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
            Toast.makeText(this, "Floating bar launched! Open any app and speak.", Toast.LENGTH_SHORT).show()
        }
        refreshStatuses()
    }

    private fun refreshStatuses() {
        val hasAcc = SkyAccessibilityService.instance != null
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val barOn = FloatingOverlayService.isRunning

        accBtn.text = if (hasAcc) "✓ Accessibility Screen Control ON" else "Enable Screen Control (Accessibility)"
        overlayBtn.text = if (hasOverlay) "✓ Floating Overlay Allowed" else "Allow Floating Bar Over Apps"
        micBtn.text = if (hasMic) "✓ Microphone Allowed" else "Allow Microphone (Voice)"
        startBarBtn.text = if (barOn) "Stop Floating Bar" else "Start Floating Opensky Bar"

        val missing = mutableListOf<String>()
        if (!hasAcc) missing.add("Accessibility")
        if (!hasOverlay) missing.add("Floating overlay")
        if (!hasMic) missing.add("Microphone")
        statusLabel.text = if (missing.isEmpty()) {
            "Ready — tap Start Floating Bar to use SkyLocal over any app on your S24."
        } else {
            "Turn on: ${missing.joinToString(", ")}"
        }
        statusLabel.setTextColor(Color.parseColor(if (missing.isEmpty()) "#2EA075" else "#E09F3E"))
    }

    private fun sectionTitle(title: String) = TextView(this).apply {
        text = title
        setTextColor(Color.parseColor("#F2F4F7"))
        textSize = 15f
        paint.isFakeBoldText = true
        setPadding(0, 0, 0, dp(8))
    }

    private fun styledInput(hintText: String, value: String) = EditText(this).apply {
        hint = hintText
        setText(value)
        setHintTextColor(Color.parseColor("#737E8E"))
        setTextColor(Color.WHITE)
        textSize = 13.5f
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#1D232B"))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#22FFFFFF"))
        }
    }

    private fun primaryBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#4B8DF8"))
            cornerRadius = dp(10).toFloat()
        }
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun secondaryBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#E3E8F0"))
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#232933"))
            cornerRadius = dp(10).toFloat()
        }
        setOnClickListener { onClick() }
    }

    private fun marginBottom(dpVal: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(dpVal) }
}
