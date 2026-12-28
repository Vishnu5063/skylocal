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
import androidx.activity.result.contract.ActivityResultContracts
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
    private lateinit var memory: LocalMemory
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var statusLabel: TextView
    private lateinit var brainStatus: TextView
    private lateinit var downloadBar: ProgressBar
    private lateinit var downloadLabel: TextView
    private lateinit var accBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var micBtn: Button
    private lateinit var filesBtn: Button
    private lateinit var startBarBtn: Button
    private lateinit var testOutput: TextView
    private lateinit var docOutput: TextView
    private lateinit var docActionRow: LinearLayout
    private lateinit var topicsOutput: TextView

    private var lastMergedOrFound: LocalDoc? = null

    private val pickSummarizeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        val name = DocumentTools.getDisplayName(this, uri)
        docOutput.text = "Reading & summarizing $name…"
        docActionRow.visibility = android.view.View.GONE
        uiScope.launch {
            val res = DocumentTools.summarizeDocument(this@MainActivity, prefs, name, uri)
            res.onSuccess { r ->
                val tag = buildString {
                    append(if (r.usedAi) "AI Summary" else "Key Excerpts")
                    if (r.usedOcr) append(" + OCR Scan")
                }
                docOutput.text = "$name ($tag)\n\n${r.summary}"
            }.onFailure { err ->
                docOutput.text = err.message ?: "Summary failed."
            }
        }
    }

    private val pickMergeLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.size < 2) {
            Toast.makeText(this, "Pick at least 2 PDF files to merge.", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        docOutput.text = "Merging ${uris.size} PDFs on-device…"
        docActionRow.visibility = android.view.View.GONE
        uiScope.launch {
            val res = DocumentTools.mergePdfs(this@MainActivity, uris)
            res.onSuccess { doc ->
                lastMergedOrFound = doc
                docOutput.text = "✓ Merged ${uris.size} PDFs!\n${doc.name} (${doc.sizeKb} KB)\nSaved: ${doc.path}"
                docActionRow.visibility = android.view.View.VISIBLE
            }.onFailure { err ->
                docOutput.text = err.message ?: "Merge failed."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        memory = LocalMemory(this)
        DocumentTools.ensureInit(this)
        if (prefs.researchAlertsEnabled && memory.getTopics().isNotEmpty()) {
            ResearchBriefingWorker.schedule(this)
        }
        setContentView(buildUi())
        refreshStatuses()
        refreshTopicsUi()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
        refreshTopicsUi()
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
            setPadding(dp(20), dp(24), dp(20), dp(42))
        }

        root.addView(TextView(this).apply {
            text = "SkyLocal S24  v6.0"
            setTextColor(Color.parseColor("#F2F4F7"))
            textSize = 24f
            paint.isFakeBoldText = true
        })
        root.addView(TextView(this).apply {
            text = "Skydive Real-Time Edition — acts before you finish speaking, live gliding cursor & arrows/circles overlay, voice PDF/email chains & research."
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

        // 1. On-Device AI Brain Card
        val brainCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#141922")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        brainCard.addView(sectionTitle("1. On-Device AI Brain (Zero PC, Zero Tokens)"))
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
        val testInput = styledInput("Ask AI or research web…", "").apply {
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
                    OnDeviceBrain.complete(this@MainActivity, q, "Answer concisely in 2-3 sentences.", 180)
                }
                testOutput.text = res.getOrElse { it.message ?: "Error" }
            }
        }
        val webBtn = primaryBtn("Web") {
            val q = testInput.text.toString().trim()
            if (q.isEmpty()) return@primaryBtn
            testOutput.text = "Researching live web + news…"
            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    WebResearch.researchAndSummarize(this@MainActivity, prefs, q, deepRead = true)
                }
                val srcs = res.sources.take(3).joinToString("\n") { "• ${it.title} (${Uri.parse(it.url).host ?: "web"})" }
                testOutput.text = res.summary + if (srcs.isNotBlank()) "\n\nSources:\n$srcs" else ""
            }
        }
        testRow.addView(testInput)
        testRow.addView(testBtn, wrapMarginEnd(6))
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

        // 2. Documents & PDF Studio Card
        val docCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#141C21")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        docCard.addView(sectionTitle("2. Documents & PDF Studio (Private On-Device)"))
        val docSearchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val docInput = styledInput("Search name (e.g. resume, invoice)…", "").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val findBtn = secondaryBtn("Find") {
            val q = docInput.text.toString().trim()
            docOutput.text = "Scanning Downloads, Documents, WhatsApp…"
            docActionRow.visibility = android.view.View.GONE
            uiScope.launch {
                val list = withContext(Dispatchers.IO) {
                    DocumentTools.findFiles(this@MainActivity, q, setOf("pdf", "docx", "doc", "xlsx", "pptx", "txt"))
                }
                if (list.isEmpty()) {
                    docOutput.text = "No matching documents found. Tap 'Allow All Files Access' in Permissions below to scan all folders."
                } else {
                    lastMergedOrFound = list.first()
                    docOutput.text = "Found ${list.size} file(s):\n" +
                        list.take(8).mapIndexed { i, d -> "${i + 1}. ${d.name} (${d.sizeKb} KB)" }.joinToString("\n")
                    docActionRow.visibility = android.view.View.VISIBLE
                }
            }
        }
        docSearchRow.addView(docInput)
        docSearchRow.addView(findBtn)
        docCard.addView(docSearchRow, marginBottom(8))

        val docBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val sumBtn = primaryBtn("Summarize PDF / DOCX") {
            pickSummarizeLauncher.launch(
                arrayOf(
                    "application/pdf",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "text/plain"
                )
            )
        }
        val mergeBtn = secondaryBtn("Merge 2+ PDFs") {
            pickMergeLauncher.launch(arrayOf("application/pdf"))
        }
        docBtns.addView(sumBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        docBtns.addView(mergeBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        docCard.addView(docBtns, marginBottom(8))

        docOutput = TextView(this).apply {
            text = "Find DOCX/PDF files, merge multiple PDFs into Downloads/SkyLocal, or summarize digital & scanned PDFs (via OCR)."
            setTextColor(Color.parseColor("#B8C5D4"))
            textSize = 12.2f
        }
        docCard.addView(docOutput)

        docActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = android.view.View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        docActionRow.addView(secondaryBtn("Open File") {
            lastMergedOrFound?.let { Toast.makeText(this, DocumentTools.openDoc(this, it), Toast.LENGTH_SHORT).show() }
        }, wrapMarginEnd(6))
        docActionRow.addView(primaryBtn("Email / Forward") {
            lastMergedOrFound?.let { DocumentTools.shareOrEmailDoc(this, it) }
        })
        docCard.addView(docActionRow)
        root.addView(docCard, marginBottom(14))

        // 3. Research Briefings & Tracked Topics Card
        val topicCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#171822")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        topicCard.addView(sectionTitle("3. Tracked Research Topics & Briefings"))
        val topicRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val topicInput = styledInput("Topic (e.g. AI news, gold price India)…", "").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val addTopicBtn = primaryBtn("Track") {
            val t = topicInput.text.toString().trim()
            if (t.isEmpty()) return@primaryBtn
            memory.addTopic(t)
            topicInput.setText("")
            ResearchBriefingWorker.schedule(this)
            refreshTopicsUi()
            Toast.makeText(this, "Tracking '$t' every 6 hours!", Toast.LENGTH_SHORT).show()
        }
        topicRow.addView(topicInput)
        topicRow.addView(addTopicBtn)
        topicCard.addView(topicRow, marginBottom(8))

        val checkNowBtn = secondaryBtn("Check Briefings Now") {
            val topics = memory.getTopics()
            if (topics.isEmpty()) {
                Toast.makeText(this, "Add a topic first.", Toast.LENGTH_SHORT).show()
                return@secondaryBtn
            }
            topicsOutput.text = "Fetching fresh updates for ${topics.size} topic(s)…"
            uiScope.launch {
                for (t in topics.take(3)) {
                    val res = withContext(Dispatchers.IO) {
                        WebResearch.researchAndSummarize(this@MainActivity, prefs, "latest updates $t", false)
                    }
                    if (res.sources.isNotEmpty()) memory.saveDigest(t, res.summary)
                }
                refreshTopicsUi()
            }
        }
        topicCard.addView(checkNowBtn, marginBottom(8))

        topicsOutput = TextView(this).apply {
            text = "No tracked topics yet."
            setTextColor(Color.parseColor("#B8C2D1"))
            textSize = 12.2f
        }
        topicCard.addView(topicsOutput)
        root.addView(topicCard, marginBottom(14))

        // 4. Permissions card
        val permCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        permCard.addView(sectionTitle("4. Permissions (One-Time)"))
        accBtn = secondaryBtn("Enable Screen Control & Vision (Accessibility)") {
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
        filesBtn = secondaryBtn("Allow All Files Access (Find DOCX & PDFs)") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 102)
            }
        }
        permCard.addView(accBtn, marginBottom(8))
        permCard.addView(overlayBtn, marginBottom(8))
        permCard.addView(micBtn, marginBottom(8))
        permCard.addView(filesBtn)
        root.addView(permCard, marginBottom(14))

        // 5. Voice, Safety & Optional Super-Computer / Vision Server Mode
        val cfgCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        cfgCard.addView(sectionTitle("5. Voice, Safety & Optional Vision Server"))
        val continuousSwitch = Switch(this).apply {
            text = "Continuous listening (auto-restart after tasks)"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.continuousListening
            setPadding(0, dp(4), 0, dp(4))
        }
        val wakeSwitch = Switch(this).apply {
            text = "Require wake word (\"Hey Sky ...\") in noisy rooms"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.wakeWordOnly
            setPadding(0, dp(4), 0, dp(4))
        }
        val visionSwitch = Switch(this).apply {
            text = "Send screen image when using remote/PC VLM"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.visionEnabled
            setPadding(0, dp(4), 0, dp(4))
        }
        val alertSwitch = Switch(this).apply {
            text = "Background topic briefing alerts (every 6 hrs)"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.researchAlertsEnabled
            setPadding(0, dp(4), 0, dp(4))
        }
        val speculativeSwitch = Switch(this).apply {
            text = "Act before I finish speaking (safe commands only)"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.speculativeEnabled
            setPadding(0, dp(4), 0, dp(4))
        }
        val narrateSwitch = Switch(this).apply {
            text = "Narrate every step aloud (Accessibility mode)"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.narrateSteps
            setPadding(0, dp(4), 0, dp(4))
        }
        val largeOverlaySwitch = Switch(this).apply {
            text = "Larger floating bar text (Accessibility mode)"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.largeOverlay
            setPadding(0, dp(4), 0, dp(8))
        }
        val providers = listOf("on_device", "ollama", "openai_compat")
        val provSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("On-Device llama.cpp (No PC, Unlimited)", "PC Ollama (Wi-Fi Vision e.g. qwen3-vl:2b)", "OpenAI-Compatible Remote/Cloud Server")
            )
            setSelection(providers.indexOf(prefs.provider).coerceAtLeast(0))
            setBackgroundColor(Color.parseColor("#1D232B"))
        }
        val modes = listOf("smart", "ask", "guide")
        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Smart Auto (Recommended)", "Ask Always", "Guide Only")
            )
            setSelection(modes.indexOf(prefs.approvalMode).coerceAtLeast(0))
            setBackgroundColor(Color.parseColor("#1D232B"))
        }
        val urlInput = styledInput("Optional PC/API Base URL", prefs.ollamaUrl)
        val modelInput = styledInput("Optional Server Model Name (e.g. qwen3-vl:2b)", prefs.model)
        val keyInput = styledInput("Optional API Key (stored locally)", prefs.apiKey)
        val speakSwitch = Switch(this).apply {
            text = "Speak replies aloud"
            setTextColor(Color.parseColor("#E3E8F0"))
            isChecked = prefs.speakReplies
            setPadding(0, dp(6), 0, dp(8))
        }
        cfgCard.addView(continuousSwitch)
        cfgCard.addView(wakeSwitch)
        cfgCard.addView(speculativeSwitch)
        cfgCard.addView(visionSwitch)
        cfgCard.addView(alertSwitch)
        cfgCard.addView(narrateSwitch)
        cfgCard.addView(largeOverlaySwitch)
        cfgCard.addView(provSpinner, marginBottom(8))
        cfgCard.addView(modeSpinner, marginBottom(8))
        cfgCard.addView(urlInput, marginBottom(6))
        cfgCard.addView(modelInput, marginBottom(6))
        cfgCard.addView(keyInput, marginBottom(4))
        cfgCard.addView(speakSwitch)
        cfgCard.addView(primaryBtn("Save Preferences") {
            prefs.continuousListening = continuousSwitch.isChecked
            prefs.wakeWordOnly = wakeSwitch.isChecked
            prefs.speculativeEnabled = speculativeSwitch.isChecked
            prefs.visionEnabled = visionSwitch.isChecked
            prefs.researchAlertsEnabled = alertSwitch.isChecked
            prefs.narrateSteps = narrateSwitch.isChecked
            prefs.largeOverlay = largeOverlaySwitch.isChecked
            prefs.provider = providers[provSpinner.selectedItemPosition]
            prefs.approvalMode = modes[modeSpinner.selectedItemPosition]
            prefs.ollamaUrl = urlInput.text.toString()
            prefs.model = modelInput.text.toString()
            prefs.apiKey = keyInput.text.toString()
            prefs.speakReplies = speakSwitch.isChecked
            if (prefs.researchAlertsEnabled && memory.getTopics().isNotEmpty()) ResearchBriefingWorker.schedule(this)
            else ResearchBriefingWorker.cancel(this)
            Toast.makeText(this, "Saved! Restart Floating Bar to apply live changes.", Toast.LENGTH_SHORT).show()
            refreshStatuses()
        })
        root.addView(cfgCard, marginBottom(14))

        // Cheatsheet
        val helpCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        helpCard.addView(sectionTitle("Everything You Can Say (SkyLocal v6.0 Skydive)"))
        helpCard.addView(TextView(this).apply {
            text = "• Live Visual Overlays: \"circle Search\", \"arrow to top right\", \"point to 4\", \"annotate Search saying tap here\", \"sticky note check this\", \"clear annotations\"\n" +
                "• Bulk Task Chains: \"merge resume and marksheet pdfs and email them to hr@company.com\", \"summarize invoice pdf and save as note\", \"set alarm 7 am and close all apps\"\n" +
                "• Zero-Picker PDF & DOCX: \"find docx\", \"open resume pdf\", \"summarize invoice pdf\", \"merge resume and cover letter pdfs\", \"merge latest 2 pdfs\"\n" +
                "• Email, WhatsApp & Calls: \"write an email to hr@company.com saying I need leave tomorrow\", \"whatsapp Rahul saying reached home\", \"call Mom\"\n" +
                "• Safety & Live Control: \"mute mic\" / \"unmute mic\", \"stop\" / \"ruko\" (cancels mid-sentence!), \"no, instead ...\" (live steering!)\n" +
                "• Workflows & Vision: \"morning\", \"clean phone\", \"See\" button / \"what is on screen\", \"research ...\", \"follow AI news\", \"brief me\"."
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

    private fun refreshTopicsUi() {
        val topics = memory.getTopics()
        val digests = memory.getLatestDigests()
        topicsOutput.text = when {
            topics.isEmpty() -> "No tracked topics yet. Add one above or say 'follow AI news'."
            digests.isEmpty() -> "Tracking: ${topics.joinToString(", ")}\nTap 'Check Briefings Now' to fetch updates."
            else -> "Tracking: ${topics.joinToString(", ")}\n\n" + digests.take(3).joinToString("\n\n")
        }
    }

    private fun refreshStatuses() {
        val hasAcc = SkyAccessibilityService.instance != null
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasFiles = DocumentTools.hasAllFilesAccess()
        val model = OnDeviceBrain.activeModelFile(this)

        brainStatus.text = if (model != null) {
            "✓ Ready on phone: ${model.name} (${model.length() / (1024 * 1024)} MB) — offline, unlimited!"
        } else {
            "Not downloaded yet. Built-in phone, PDF & web tools work right now; download Qwen2.5 3B for full offline AI."
        }
        brainStatus.setTextColor(Color.parseColor(if (model != null) "#2EA075" else "#E09F3E"))

        accBtn.text = if (hasAcc) "✓ Accessibility & Screen Vision ON" else "Enable Screen Control & Vision (Accessibility)"
        overlayBtn.text = if (hasOverlay) "✓ Floating Overlay Allowed" else "Allow Floating Bar Over Apps"
        micBtn.text = if (hasMic) "✓ Mic & Permissions Allowed" else "Allow Mic, Contacts & Alerts"
        filesBtn.text = if (hasFiles) "✓ All Files Access ON (DOCX/PDF scan ready)" else "Allow All Files Access (Find DOCX & PDFs)"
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

    private fun wrapMarginEnd(dpVal: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { marginEnd = dp(dpVal) }

    private fun marginBottom(dpVal: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(dpVal) }
}
