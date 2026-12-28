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
import android.widget.ProgressBar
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var statusLabel: TextView
    private lateinit var brainStatus: TextView
    private lateinit var downloadBar: ProgressBar
    private lateinit var downloadLabel: TextView
    private lateinit var accBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var micBtn: Button
    private lateinit var startBarBtn: Button
    private lateinit var testOutput: TextView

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

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(hex: String = "#161A1F"): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.parseColor("#1FFFFFFF"))
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0E1013")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(40))
        }

        root.addView(TextView(this).apply {
            text = "SkyLocal S24  v3.0"
            setTextColor(Color.parseColor("#F2F4F7"))
            textSize = 24f
            paint.isFakeBoldText = true
        })
        root.addView(TextView(this).apply {
            text = "Hands-free continuous voice, app open/close, live web research & offline Qwen2.5 brain — NO PC, zero token limits."
            setTextColor(Color.parseColor("#9BA5B4"))
            textSize = 13f
            setPadding(0, dp(4), 0, dp(16))
        })

        // Launch card
        val launchCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        statusLabel = TextView(this).apply {
            text = "Checking setup…"
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }
        launchCard.addView(statusLabel)
        startBarBtn = primaryBtn("Start Floating Bar") { toggleFloatingBar() }
        launchCard.addView(startBarBtn)
        root.addView(launchCard, marginBottom(14))

        // Embedded on-device llama.cpp AI brain card (ZERO PC!)
        val brainCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#141922")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        brainCard.addView(sectionTitle("1. Built-In On-Device AI Brain (No PC)"))
        brainStatus = TextView(this).apply {
            text = "Checking downloaded GGUF brain…"
            setTextColor(Color.parseColor("#A8B4C4"))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(10))
        }
        brainCard.addView(brainStatus)

        downloadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = android.view.View.GONE
        }
        downloadLabel = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#8E99A8"))
            visibility = android.view.View.GONE
            setPadding(0, dp(4), 0, dp(8))
        }
        brainCard.addView(downloadBar)
        brainCard.addView(downloadLabel)

        val btn3b = primaryBtn("Download Qwen2.5 3B (1.96 GB — Smartest for S24)") {
            startDownload(OnDeviceBrain.CATALOG[0])
        }
        val btn15 = secondaryBtn("Download Qwen2.5 1.5B (1.04 GB — Balanced / Fast)") {
            startDownload(OnDeviceBrain.CATALOG[1])
        }
        val btn05 = secondaryBtn("Download Qwen2.5 0.5B (468 MB — Ultra Fast / Tab S9 FE)") {
            startDownload(OnDeviceBrain.CATALOG[2])
        }
        brainCard.addView(btn3b, marginBottom(8))
        brainCard.addView(btn15, marginBottom(8))
        brainCard.addView(btn05, marginBottom(10))

        val testRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val testInput = styledInput("Ask brain or research web…", "").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val testBtn = secondaryBtn("Ask") {
            val q = testInput.text.toString().trim()
            if (q.isEmpty()) return@secondaryBtn
            testOutput.text = "Thinking on-device…"
            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    OnDeviceBrain.complete(this@MainActivity, q, "Answer concisely in 2 sentences.", 160)
                }
                testOutput.text = res.getOrElse { it.message ?: "Error" }
            }
        }
        val webBtn = primaryBtn("Web") {
            val q = testInput.text.toString().trim()
            if (q.isEmpty()) return@primaryBtn
            testOutput.text = "Researching live web…"
            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    WebResearch.researchAndSummarize(this@MainActivity, prefs, q, deepRead = true)
                }
                val srcs = res.sources.take(3).joinToString("\n") { "• ${it.title} (${Uri.parse(it.url).host ?: "web"})" }
                testOutput.text = res.summary + if (srcs.isNotBlank()) "\n\nSources:\n$srcs" else ""
            }
        }
        testRow.addView(testInput)
        testRow.addView(testBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        testRow.addView(webBtn)
        brainCard.addView(testRow)
        testOutput = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#C7D2E0"))
            textSize = 12.5f
            setPadding(0, dp(8), 0, 0)
        }
        brainCard.addView(testOutput)
        root.addView(brainCard, marginBottom(14))

        // Permissions card
        val permCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        permCard.addView(sectionTitle("2. Permissions (One-Time)"))
        accBtn = secondaryBtn("Enable Screen Control (Accessibility)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        overlayBtn = secondaryBtn("Allow Floating Bar Over Apps") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        micBtn = secondaryBtn("Allow Mic, Contacts & Alerts") {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
        }
        permCard.addView(accBtn, marginBottom(8))
        permCard.addView(overlayBtn, marginBottom(8))
        permCard.addView(micBtn)
        root.addView(permCard, marginBottom(14))

        // Settings & voice behavior
        val cfgCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        cfgCard.addView(sectionTitle("3. Live Voice, Safety & Optional PC Mode"))
        val continuousSwitch = Switch(this).apply {
            text = "Continuous listening (auto-restart after every task)"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.continuousListening
            setPadding(0, dp(4), 0, dp(4))
        }
        val wakeSwitch = Switch(this).apply {
            text = "Require wake word (\"Hey Sky ...\") in noisy rooms"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.wakeWordOnly
            setPadding(0, dp(4), 0, dp(8))
        }
        val providers = listOf("on_device", "ollama", "openai_compat")
        val provSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("On-Device llama.cpp (No PC)", "PC Ollama (Optional Wi-Fi)", "Custom OpenAI-Compatible URL"))
            setSelection(providers.indexOf(prefs.provider).coerceAtLeast(0))
            setBackgroundColor(Color.parseColor("#1D232B"))
        }
        val modes = listOf("smart", "ask", "guide")
        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Smart Auto (Recommended)", "Ask Always", "Guide Only"))
            setSelection(modes.indexOf(prefs.approvalMode).coerceAtLeast(0))
            setBackgroundColor(Color.parseColor("#1D232B"))
        }
        val urlInput = styledInput("Optional PC Ollama URL", prefs.ollamaUrl)
        val speakSwitch = Switch(this).apply {
            text = "Speak replies aloud"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.speakReplies
            setPadding(0, dp(6), 0, dp(8))
        }
        cfgCard.addView(continuousSwitch)
        cfgCard.addView(wakeSwitch)
        cfgCard.addView(provSpinner, marginBottom(8))
        cfgCard.addView(modeSpinner, marginBottom(8))
        cfgCard.addView(urlInput, marginBottom(4))
        cfgCard.addView(speakSwitch)
        cfgCard.addView(primaryBtn("Save Preferences") {
            prefs.continuousListening = continuousSwitch.isChecked
            prefs.wakeWordOnly = wakeSwitch.isChecked
            prefs.provider = providers[provSpinner.selectedItemPosition]
            prefs.approvalMode = modes[modeSpinner.selectedItemPosition]
            prefs.ollamaUrl = urlInput.text.toString()
            prefs.speakReplies = speakSwitch.isChecked
            Toast.makeText(this, "Saved! Restart Floating Bar to apply voice mode.", Toast.LENGTH_SHORT).show()
            refreshStatuses()
        })
        root.addView(cfgCard, marginBottom(14))

        // Capabilities cheatsheet
        val helpCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        helpCard.addView(sectionTitle("Everything You Can Say (Hands-Free)"))
        helpCard.addView(TextView(this).apply {
            text = "• Open & Close Apps: \"open YouTube\", \"close YouTube\", \"close this app\", \"close all apps\", \"switch to WhatsApp\", \"youtube band karo\"\n" +
                "• Live Web Research: \"research best phone under 30000\", \"latest news India\", \"price of iPhone 17\", \"weather in Hyderabad\", \"search ...\"\n" +
                "• Screen UI: \"show numbers\" → \"tap 4\", \"tap Search\", \"scroll down\", \"again\", \"type hello\", \"back\", \"home\", \"screenshot\"\n" +
                "• Calls & Messages: \"call Mom\", \"text Rahul on my way\", \"whatsapp hello\" (asks confirmation)\n" +
                "• Time & Travel: \"set alarm 7 am\", \"timer 10 min\", \"add event Meeting\", \"navigate to airport\"\n" +
                "• Media & System: \"play lofi on YouTube\", \"play Drake on Spotify\", \"pause music\", \"take selfie\", \"battery\", \"wifi\", \"flashlight on/off\", \"volume up\"\n" +
                "• Memory & Math: \"remember ...\", \"note ...\", \"read notes\", \"calc 18% of 2450\", \"clipboard\"\n" +
                "• Stop anytime: say \"stop\" / \"ruko\" or tap Stop on the floating bar."
            setTextColor(Color.parseColor("#B8C2D1"))
            textSize = 12.2f
            setLineSpacing(dp(4).toFloat(), 1.0f)
        })
        root.addView(helpCard)

        scroll.addView(root)
        return scroll
    }

    private fun startDownload(spec: OnDeviceModelSpec) {
        downloadBar.visibility = android.view.View.VISIBLE
        downloadLabel.visibility = android.view.View.VISIBLE
        downloadBar.progress = 0
        downloadLabel.text = "Downloading ${spec.label} (${spec.sizeLabel})…"
        uiScope.launch {
            val res = OnDeviceBrain.downloadModel(this@MainActivity, spec) { pct, dlMb, totalMb ->
                runOnUiThread {
                    downloadBar.progress = pct
                    downloadLabel.text = "${spec.label}: $dlMb / $totalMb MB ($pct%)"
                }
            }
            if (res.isSuccess) {
                prefs.provider = "on_device"
                downloadLabel.text = "Downloaded! Ready offline — zero PC & zero tokens."
                downloadLabel.setTextColor(Color.parseColor("#2EA075"))
                refreshStatuses()
            } else {
                downloadLabel.text = "Download failed: ${res.exceptionOrNull()?.message}"
                downloadLabel.setTextColor(Color.parseColor("#E05252"))
            }
        }
    }

    private fun toggleFloatingBar() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Tap 'Allow Floating Bar Over Apps' first.", Toast.LENGTH_LONG).show()
            return
        }
        val svcIntent = Intent(this, FloatingOverlayService::class.java)
        if (FloatingOverlayService.isRunning) {
            stopService(svcIntent)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent) else startService(svcIntent)
        }
        refreshStatuses()
    }

    private fun refreshStatuses() {
        val hasAcc = SkyAccessibilityService.instance != null
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val model = OnDeviceBrain.activeModelFile(this)

        brainStatus.text = if (model != null) {
            "✓ Ready on phone: ${model.name} (${model.length() / (1024 * 1024)} MB) — offline, unlimited!"
        } else {
            "Not downloaded yet. Built-in phone commands work right now; download Qwen2.5 below for full standalone AI."
        }
        brainStatus.setTextColor(Color.parseColor(if (model != null) "#2EA075" else "#E09F3E"))

        accBtn.text = if (hasAcc) "✓ Accessibility Screen Control ON" else "Enable Screen Control (Accessibility)"
        overlayBtn.text = if (hasOverlay) "✓ Floating Overlay Allowed" else "Allow Floating Bar Over Apps"
        micBtn.text = if (hasMic) "✓ Mic & Permissions Allowed" else "Allow Mic, Contacts & Alerts"
        startBarBtn.text = if (FloatingOverlayService.isRunning) "Stop Floating Bar" else "Start Floating Bar"

        val missing = mutableListOf<String>()
        if (!hasAcc) missing.add("Accessibility")
        if (!hasOverlay) missing.add("Overlay")
        if (!hasMic) missing.add("Mic")
        statusLabel.text = if (missing.isEmpty()) "All set — tap Start Floating Bar!" else "Turn on: ${missing.joinToString(", ")}"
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
