package com.skylocal.s24

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class FloatingOverlayService : Service(), TextToSpeech.OnInitListener {

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var engine: CommandEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var pillView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var liveBtn: Button? = null
    private var statusText: TextView? = null
    private var inputRow: LinearLayout? = null
    private var inputBox: EditText? = null
    private var approvalCard: LinearLayout? = null
    private var answerCard: LinearLayout? = null
    private var badgesView: SkydiveCanvasView? = null
    private lateinit var speculative: SpeculativeRunner
    private val steeringQueue = ArrayDeque<String>()

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var agentJob: Job? = null

    @Volatile private var listening = false
    @Volatile private var continuousMode = false
    @Volatile private var speakingTts = false
    @Volatile private var lastSpokenText = ""
    @Volatile private var lastSpokenAtMs = 0L

    private val restartListenRunnable = Runnable {
        if (continuousMode && isRunning && !speakingTts && !listening) {
            startListeningOnce()
        }
    }

    companion object {
        @Volatile var isRunning = false
        private const val CH_ID = "skylocal_overlay_ch"
        private const val NOTIF_ID = 2401
        private val WAKE_PREFIXES = listOf("hey sky", "hi sky", "ok sky", "okay sky", "hey local", "sky ")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        engine = CommandEngine(this, prefs)
        speculative = SpeculativeRunner(isKnownApp = { name -> engine.isKnownAppExact(name) })
        tts = TextToSpeech(this, this)
        startForegroundNotif()
        buildSomOverlay()
        buildFloatingPill()

        continuousMode = prefs.continuousListening && hasMicPermission()
        updateLiveButtonUi()
        if (continuousMode) {
            setStatus("Live listening on — say any task")
            scheduleRestartListen(650L)
        } else if (!hasMicPermission()) {
            setStatus("Allow Mic in SkyLocal app for voice")
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    speakingTts = true
                }
                override fun onDone(utteranceId: String?) {
                    speakingTts = false
                    lastSpokenAtMs = System.currentTimeMillis()
                    if (continuousMode) scheduleRestartListen(420L)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    speakingTts = false
                    if (continuousMode) scheduleRestartListen(600L)
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    speakingTts = false
                    if (continuousMode) scheduleRestartListen(600L)
                }
            })
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        continuousMode = false
        mainHandler.removeCallbacks(restartListenRunnable)
        agentJob?.cancel()
        scope.cancel()
        destroyRecognizer()
        try { tts?.shutdown() } catch (_: Exception) {}
        pillView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        badgesView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        approvalCard?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        answerCard?.let { try { wm.removeView(it) } catch (_: Exception) {} }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun startForegroundNotif() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CH_ID, "SkyLocal Live Assistant", NotificationManager.IMPORTANCE_LOW))
        }
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CH_ID)
            .setContentTitle("SkyLocal v3.0 is active")
            .setContentText(if (prefs.continuousListening) "Hands-free live voice & screen control" else "Tap Live on the floating bar to speak")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (hasMicPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            try {
                startForeground(NOTIF_ID, notif, fgsType)
            } catch (_: Exception) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun buildSomOverlay() {
        val view = SkydiveCanvasView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        badgesView = view
        wm.addView(view, params)
    }

    private fun buildFloatingPill() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (prefs.largeOverlay) 14 else 10), dp(if (prefs.largeOverlay) 11 else 8), dp(if (prefs.largeOverlay) 14 else 10), dp(if (prefs.largeOverlay) 11 else 8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE14181E"))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val live = makeChipButton("Live", "#4B8DF8", "#FFFFFF") { toggleLiveMode() }
        liveBtn = live
        val seeBtn = makeChipButton("See", "#242B35", "#EAF2FF") { handleCommand("analyze screen") }
        val somBtn = makeChipButton("#", "#242B35", "#EAF2FF") { handleCommand("show numbers") }
        val typeBtn = makeChipButton("Type", "#242B35", "#EAF2FF") { toggleInputRow() }
        val stopBtn = makeChipButton("Stop", "#3D1F22", "#FF8A8A") { stopAll() }

        bar.addView(live, lpWrap(marginEnd = 5))
        bar.addView(seeBtn, lpWrap(marginEnd = 5))
        bar.addView(somBtn, lpWrap(marginEnd = 5))
        bar.addView(typeBtn, lpWrap(marginEnd = 5))
        bar.addView(stopBtn, lpWrap())

        val status = TextView(this).apply {
            text = "SkyLocal v6.0 Skydive ready  •  drag to move"
            setTextColor(Color.parseColor("#A5B0BF"))
            textSize = if (prefs.largeOverlay) 13.5f else 11f
            setPadding(dp(4), dp(4), dp(4), 0)
            maxLines = 2
        }
        statusText = status

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        val edit = EditText(this).apply {
            hint = "Command, close app, or research…"
            setHintTextColor(Color.parseColor("#778394"))
            setTextColor(Color.WHITE)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1D232B"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(200), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            setOnEditorActionListener { _, _, _ ->
                val txt = text.toString().trim()
                if (txt.isNotEmpty()) {
                    setText("")
                    row.visibility = View.GONE
                    setFocusable(false)
                    handleCommand(txt)
                }
                true
            }
        }
        inputBox = edit
        val goBtn = makeChipButton("Go", "#4B8DF8", "#FFFFFF") {
            val txt = edit.text.toString().trim()
            if (txt.isNotEmpty()) {
                edit.setText("")
                row.visibility = View.GONE
                setFocusable(false)
                handleCommand(txt)
            }
        }
        row.addView(edit)
        row.addView(goBtn, lpWrap())
        inputRow = row

        container.addView(bar)
        container.addView(status)
        container.addView(row)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(78)
        }
        pillParams = params

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        container.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (ev.rawX - touchX).toInt()
                    params.y = initY + (ev.rawY - touchY).toInt()
                    wm.updateViewLayout(container, params)
                    true
                }
                else -> false
            }
        }

        pillView = container
        wm.addView(container, params)
    }

    private fun updateLiveButtonUi() {
        mainHandler.post {
            val btn = liveBtn ?: return@post
            val bgHex = when {
                continuousMode -> "#1E7F58" // Live hands-free active
                listening -> "#4B8DF8"      // Single-shot listening
                else -> "#2C3542"           // Paused
            }
            btn.text = when {
                continuousMode -> "Live ●"
                listening -> "Mic…"
                else -> "Live"
            }
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(999).toFloat()
            }
        }
    }

    private fun setFocusable(focusable: Boolean) {
        val p = pillParams ?: return
        val v = pillView ?: return
        p.flags = if (focusable) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        wm.updateViewLayout(v, p)
    }

    private fun toggleInputRow() {
        val row = inputRow ?: return
        val show = row.visibility != View.VISIBLE
        row.visibility = if (show) View.VISIBLE else View.GONE
        setFocusable(show)
        if (show) inputBox?.requestFocus()
    }

    private fun makeChipButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            minHeight = dp(32)
            minimumHeight = dp(32)
            minWidth = dp(40)
            minimumWidth = dp(40)
            setPadding(dp(11), dp(4), dp(11), dp(4))
            setTextColor(Color.parseColor(fgHex))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(999).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun lpWrap(marginEnd: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            this.marginEnd = dp(marginEnd)
        }
    }

    private fun setStatus(msg: String, speakIt: Boolean = false) {
        mainHandler.post { statusText?.text = msg.take(120) }
        if (speakIt && prefs.speakReplies && msg.isNotBlank()) {
            speakReply(msg.take(220))
        }
    }

    private fun speakReply(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        mainHandler.post {
            mainHandler.removeCallbacks(restartListenRunnable)
            if (listening) {
                try { recognizer?.cancel() } catch (_: Exception) {}
                listening = false
                updateLiveButtonUi()
            }
            lastSpokenText = clean.lowercase(Locale.US)
            lastSpokenAtMs = System.currentTimeMillis()
            speakingTts = true
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "sky_${System.currentTimeMillis()}")
            // Safety watchdog in case a TTS engine forgets onDone
            mainHandler.postDelayed({
                if (speakingTts && System.currentTimeMillis() - lastSpokenAtMs > 8000L) {
                    speakingTts = false
                    if (continuousMode) scheduleRestartListen(450L)
                }
            }, 8500L)
        }
    }

    private fun stopAll() {
        agentJob?.cancel()
        agentJob = null
        continuousMode = false
        mainHandler.removeCallbacks(restartListenRunnable)
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { tts?.stop() } catch (_: Exception) {}
        speakingTts = false
        listening = false
        badgesView?.clear()
        dismissApproval()
        dismissAnswer()
        updateLiveButtonUi()
        setStatus("Stopped — tap Live to resume")
    }

    private fun toggleLiveMode() {
        if (!hasMicPermission()) {
            setStatus("Allow Mic permission in SkyLocal app first")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("Speech recognizer unavailable — use Type")
            return
        }
        if (continuousMode || listening) {
            continuousMode = false
            mainHandler.removeCallbacks(restartListenRunnable)
            try { recognizer?.cancel() } catch (_: Exception) {}
            listening = false
            updateLiveButtonUi()
            setStatus("Live paused — tap Live to listen")
        } else {
            continuousMode = true
            prefs.continuousListening = true
            try { tts?.stop() } catch (_: Exception) {}
            speakingTts = false
            updateLiveButtonUi()
            setStatus("Live listening on…")
            startListeningOnce()
        }
    }

    private fun scheduleRestartListen(delayMs: Long) {
        mainHandler.removeCallbacks(restartListenRunnable)
        if (continuousMode && isRunning) {
            mainHandler.postDelayed(restartListenRunnable, delayMs)
        }
    }

    private fun destroyRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        listening = false
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (recognizer != null) return recognizer
        return try {
            SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        listening = true
                        updateLiveButtonUi()
                        if (!speakingTts && statusText?.text?.startsWith("Heard:") != true) {
                            mainHandler.post { statusText?.text = if (prefs.wakeWordOnly) "Live (say 'Hey Sky …')" else "Listening…" }
                        }
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        listening = false
                    }
                    override fun onError(error: Int) {
                        listening = false
                        updateLiveButtonUi()
                        when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                continuousMode = false
                                updateLiveButtonUi()
                                setStatus("Mic permission needed in SkyLocal app")
                            }
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                scheduleRestartListen(360L)
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                try { recognizer?.cancel() } catch (_: Exception) {}
                                scheduleRestartListen(750L)
                            }
                            SpeechRecognizer.ERROR_AUDIO,
                            SpeechRecognizer.ERROR_CLIENT,
                            SpeechRecognizer.ERROR_SERVER -> {
                                destroyRecognizer()
                                scheduleRestartListen(950L)
                            }
                            else -> {
                                scheduleRestartListen(1400L)
                            }
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        listening = false
                        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (heard.isNotEmpty() && !isSelfEcho(heard)) {
                            val filtered = applyWakeWord(heard)
                            if (filtered != null) {
                                val remaining = if (prefs.speculativeEnabled) {
                                    speculative.resolveFinalAfterSpeculative(filtered)
                                } else filtered
                                if (!remaining.isNullOrBlank()) {
                                    mainHandler.post { statusText?.text = "Heard: $remaining" }
                                    routeVoiceInput(remaining)
                                }
                            }
                        } else {
                            speculative.resetPartial()
                        }
                        if (continuousMode && !speakingTts) {
                            scheduleRestartListen(300L)
                        } else {
                            updateLiveButtonUi()
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (part.isNotEmpty() && !isSelfEcho(part)) {
                            mainHandler.post { statusText?.text = "…${part.take(55)}" }
                            if (prefs.speculativeEnabled) {
                                val filtered = applyWakeWord(part) ?: return
                                when (val dec = speculative.evaluatePartial(filtered)) {
                                    is SpeculativeDecision.InstantStop -> {
                                        mainHandler.post { statusText?.text = "⚡ Stopped mid-sentence" }
                                        stopAll()
                                    }
                                    is SpeculativeDecision.PrewarmScreen -> {
                                        scope.launch(Dispatchers.IO) {
                                            SkyAccessibilityService.instance?.readAllScreenText(1600)
                                        }
                                    }
                                    is SpeculativeDecision.ExecuteSafe -> {
                                        mainHandler.post { statusText?.text = "⚡ ${dec.command}" }
                                        dispatchSingleCommand(dec.command, speculativeTag = true)
                                    }
                                    is SpeculativeDecision.None -> {}
                                }
                            }
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }.also { recognizer = it }
        } catch (_: Exception) {
            null
        }
    }

    /** Route voice input as live steering if an autonomous loop is running, otherwise execute normally. */
    private fun routeVoiceInput(cmd: String) {
        val low = cmd.lowercase(Locale.US).trim(' ', '.', '!', '?')
        if (low in setOf("stop", "cancel", "ruko", "halt", "abort")) {
            stopAll()
            return
        }
        if (agentJob?.isActive == true && !low.startsWith("mute") && !low.startsWith("unmute")) {
            // Live mid-task guidance: inject into running autonomous agent loop!
            if (low.startsWith("no ") || low.startsWith("instead ") || low.startsWith("actually ") || low.contains("wait") || low.contains("faster")) {
                synchronized(steeringQueue) { steeringQueue.addLast(cmd) }
                setStatus("↪ Steering live: $cmd")
                return
            }
        }
        handleCommand(cmd)
    }

    private fun isSelfEcho(heard: String): Boolean {
        if (speakingTts) return true
        if (lastSpokenText.isBlank()) return false
        if (System.currentTimeMillis() - lastSpokenAtMs > 3600L) return false
        val h = heard.lowercase(Locale.US).trim()
        return h.length >= 6 && (lastSpokenText.contains(h) || h.contains(lastSpokenText.take(24)))
    }

    private fun applyWakeWord(heard: String): String? {
        if (!prefs.wakeWordOnly) return heard
        val low = heard.lowercase(Locale.US).trim()
        for (p in WAKE_PREFIXES) {
            if (low.startsWith(p)) {
                val cmd = heard.substring(p.length).trim(' ', ',', '.', '!')
                return cmd.ifBlank { null }
            }
        }
        return if (low in setOf("stop", "ruko", "cancel")) heard else null
    }

    private fun startListeningOnce() {
        mainHandler.post {
            if (!isRunning || speakingTts || !hasMicPermission()) return@post
            val rec = ensureRecognizer() ?: run {
                setStatus("Speech recognizer unavailable")
                return@post
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
            }
            try {
                listening = true
                updateLiveButtonUi()
                rec.startListening(intent)
            } catch (_: Exception) {
                listening = false
                destroyRecognizer()
                scheduleRestartListen(800L)
            }
        }
    }

    @Volatile private var lastResearchSummary: String = ""

    private fun handleCommand(cmd: String) {
        val low = cmd.lowercase(Locale.US).trim(' ', '.', '!', '?')
        if (low in setOf("stop", "cancel", "ruko", "halt", "stop listening", "pause mic")) {
            stopAll()
            return
        }

        // Split compound bulk commands ("merge A and B pdfs and email to hr@co.com", "set alarm 7 am and close all apps")
        val parts = TaskChain.splitCompoundTasks(cmd)
        if (parts.size > 1) {
            agentJob?.cancel()
            agentJob = scope.launch {
                runTaskChain(parts)
            }
            return
        }

        dispatchSingleCommand(cmd)
    }

    private suspend fun runTaskChain(steps: List<String>) {
        setStatus("Running ${steps.size}-step task…")
        for ((idx, step) in steps.withIndex()) {
            setStatus("Task ${idx + 1}/${steps.size}: ${step.take(36)}…")
            val out = engine.executeLocal(step)
            if (out.clearMarks) mainHandler.post { badgesView?.clear() }
            out.showNumbers?.let { n -> mainHandler.post { badgesView?.showNodes(n) } }
            out.highlightNode?.let { n -> mainHandler.post { badgesView?.flashHighlight(n) } }

            if (out.needsApproval && out.approvalAction != null) {
                showApproval(out.message, out.approvalReason) {
                    val res = out.approvalAction.invoke()
                    setStatus(res, true)
                }
                return // Pause chain cleanly on confirmation gate
            }
            when {
                out.saveWorkflowName != null && out.saveWorkflowSteps != null -> {
                    TaskChain.saveWorkflow(this, out.saveWorkflowName, out.saveWorkflowSteps)
                    setStatus(out.message, true)
                }
                out.runWorkflow != null -> {
                    val wfSteps = TaskChain.getWorkflow(this, out.runWorkflow)
                    if (wfSteps != null) runTaskChain(TaskChain.splitCompoundTasks(wfSteps))
                }
                out.saveLastNote -> saveLastResultAsNote()
                out.mergePdfNames.isNotEmpty() -> mergeNamedPdfsSuspend(out.mergePdfNames)
                out.mergePdfsCount > 0 -> mergeLatestPdfsSuspend(out.mergePdfsCount)
                out.summarizeDocQuery != null -> summarizeDocSuspend(out.summarizeDocQuery, out.summarizeDocExts)
                out.findFileQuery != null -> findFilesSuspend(out.findFileQuery, out.findFileExts)
                out.openDocQuery != null -> openDocSuspend(out.openDocQuery, out.openDocExts)
                out.emailDraftTo != null -> {
                    draftEmailSuspend(out.emailDraftTo, out.emailDraftInstruction.orEmpty())
                    return // Wait for user to review & tap Allow/Send
                }
                out.whatsappContact != null && out.whatsappMsg != null -> {
                    openWhatsAppDirectGated(out.whatsappContact, out.whatsappMsg)
                    return
                }
                out.forwardTrigger -> {
                    runForwardTask(out.forwardEmailTo, out.forwardMsgTo, out.forwardBody)
                    return
                }
                out.analyzeScreenQuestion != null -> analyzeScreenSuspend(out.analyzeScreenQuestion)
                out.weatherQuery != null -> {
                    val w = withContext(Dispatchers.IO) { WebResearch.fetchWeather(out.weatherQuery) }
                    val msg = w ?: "Couldn't fetch weather right now."
                    lastResearchSummary = msg
                    setStatus(msg, speakIt = idx == steps.lastIndex)
                }
                out.researchQuery != null -> researchSuspend(out.researchQuery, out.deepResearch)
                out.trackTopic != null -> trackTopicSuspend(out.trackTopic)
                out.checkBriefings -> checkBriefingsSuspend()
                out.closeAllApps || out.closeAppLabel != null -> closeAppSuspend(out.closeAppLabel, out.closeAppPkg, out.closeAllApps)
                out.runGoal != null -> {
                    runAutonomousGoal(out.runGoal)
                    return
                }
                else -> {
                    LocalBrainClient.recordTurn(step, out.message)
                    setStatus(out.message, speakIt = idx == steps.lastIndex)
                }
            }
            delay(280)
        }
    }

    private fun muteBackgroundMic() {
        continuousMode = false
        mainHandler.removeCallbacks(restartListenRunnable)
        try { recognizer?.cancel() } catch (_: Exception) {}
        listening = false
        updateLiveButtonUi()
        setStatus("Mic muted — tap Live to resume")
    }

    private fun unmuteBackgroundMic() {
        if (!hasMicPermission()) {
            setStatus("Allow Mic in SkyLocal app first")
            return
        }
        continuousMode = true
        updateLiveButtonUi()
        startListeningOnce()
        setStatus("Live listening resumed")
    }

    private suspend fun waitForUiChange(svc: SkyAccessibilityService?, prevSig: Int, maxMs: Long = 600L) {
        if (svc == null) {
            delay(260L)
            return
        }
        var elapsed = 0L
        while (elapsed < maxMs) {
            delay(80L)
            elapsed += 80L
            if (svc.uiSignature() != prevSig) {
                delay(100L) // Brief settle so new controls render
                return
            }
        }
    }

    private fun drawAnnotationOnCanvas(kind: String, targetRaw: String, label: String) {
        val canvas = badgesView ?: return
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val low = targetRaw.lowercase(Locale.US).trim()
        val svc = SkyAccessibilityService.instance

        val numMatch = Regex("^(?:#|number\\s+)?(\\d+)$").find(low)
        val node = when {
            numMatch != null -> svc?.findNodeById(numMatch.groupValues[1].toIntOrNull() ?: -1)
            else -> svc?.findNodeByLabel(targetRaw)
        }

        val (tx, ty) = when {
            node != null -> node.bounds.centerX().toFloat() to node.bounds.centerY().toFloat()
            low.contains("top left") -> (w * 0.18f) to (h * 0.16f)
            low.contains("top right") -> (w * 0.82f) to (h * 0.16f)
            low.contains("bottom left") -> (w * 0.18f) to (h * 0.82f)
            low.contains("bottom right") -> (w * 0.82f) to (h * 0.82f)
            low.contains("top") -> (w * 0.50f) to (h * 0.16f)
            low.contains("bottom") -> (w * 0.50f) to (h * 0.82f)
            low.contains("left") -> (w * 0.18f) to (h * 0.50f)
            low.contains("right") -> (w * 0.82f) to (h * 0.50f)
            else -> (w * 0.50f) to (h * 0.48f)
        }
        val radius = if (node != null) (maxOf(node.bounds.width(), node.bounds.height()) * 0.55f).coerceIn(58f, 160f) else 88f
        mainHandler.post {
            when (kind) {
                "arrow" -> canvas.addArrow(w * 0.5f, (ty + 210f).coerceAtMost(h * 0.84f), tx, ty, label = label)
                "note" -> canvas.addNote(tx, (ty - 60f).coerceAtLeast(150f), label)
                else -> canvas.addCircle(tx, ty, radius = radius, label = label)
            }
        }
    }

    private fun dispatchSingleCommand(cmd: String, speculativeTag: Boolean = false) {
        val t0 = System.nanoTime()
        val out = engine.executeLocal(cmd)
        if (out.clearAnnotationsOnly) badgesView?.clearAnnotationsOnly()
        if (out.clearMarks) badgesView?.clear()
        out.showNumbers?.let { badgesView?.showNodes(it) }
        out.highlightNode?.let { badgesView?.flashHighlight(it) }

        if (out.muteMicAction == "mute") {
            muteBackgroundMic()
            return
        }
        if (out.muteMicAction == "unmute") {
            unmuteBackgroundMic()
            return
        }

        if (out.annotateKind != null) {
            drawAnnotationOnCanvas(out.annotateKind, out.annotateTarget ?: "center", out.annotateText.orEmpty())
            val ms = (System.nanoTime() - t0) / 1_000_000L
            setStatus("${out.message} • ${ms}ms", speakIt = true)
            return
        }

        if (out.needsApproval && out.approvalAction != null) {
            badgesView?.setHalo("approval")
            showApproval(out.message, out.approvalReason) {
                badgesView?.setHalo("none")
                val res = out.approvalAction.invoke()
                setStatus(res, true)
            }
            return
        }

        if (out.saveWorkflowName != null && out.saveWorkflowSteps != null) {
            TaskChain.saveWorkflow(this, out.saveWorkflowName, out.saveWorkflowSteps)
            setStatus(out.message, true)
            return
        }

        if (out.runWorkflow != null) {
            val wf = TaskChain.getWorkflow(this, out.runWorkflow)
            if (wf == null) {
                setStatus("Workflow '${out.runWorkflow}' not found.", true)
                return
            }
            agentJob?.cancel()
            agentJob = scope.launch { runTaskChain(TaskChain.splitCompoundTasks(wf)) }
            return
        }

        if (out.saveLastNote) {
            saveLastResultAsNote()
            return
        }

        if (out.mergePdfNames.isNotEmpty()) {
            agentJob?.cancel()
            agentJob = scope.launch { mergeNamedPdfsSuspend(out.mergePdfNames) }
            return
        }

        if (out.emailDraftTo != null) {
            agentJob?.cancel()
            agentJob = scope.launch { draftEmailSuspend(out.emailDraftTo, out.emailDraftInstruction.orEmpty()) }
            return
        }

        if (out.whatsappContact != null && out.whatsappMsg != null) {
            openWhatsAppDirectGated(out.whatsappContact, out.whatsappMsg)
            return
        }

        if (out.closeAllApps || out.closeAppLabel != null) {
            runCloseAppTask(out.closeAppLabel, out.closeAppPkg, out.closeAllApps)
            return
        }

        if (out.analyzeScreenQuestion != null) {
            runAnalyzeScreenTask(out.analyzeScreenQuestion)
            return
        }

        if (out.trackTopic != null) {
            runTrackTopicTask(out.trackTopic)
            return
        }

        if (out.untrackTopic != null) {
            val removed = engine.memory.removeTopic(out.untrackTopic)
            setStatus(if (removed) "Stopped tracking '${out.untrackTopic}'." else "Topic '${out.untrackTopic}' not found.", true)
            return
        }

        if (out.checkBriefings) {
            runCheckBriefingsTask()
            return
        }

        if (out.mergePdfsCount > 0) {
            runMergeLatestPdfsTask(out.mergePdfsCount)
            return
        }

        if (out.summarizeDocQuery != null) {
            runSummarizeDocTask(out.summarizeDocQuery, out.summarizeDocExts)
            return
        }

        if (out.findFileQuery != null) {
            runFindFilesTask(out.findFileQuery, out.findFileExts)
            return
        }

        if (out.openDocQuery != null) {
            runOpenDocTask(out.openDocQuery, out.openDocExts)
            return
        }

        if (out.forwardTrigger) {
            runForwardTask(out.forwardEmailTo, out.forwardMsgTo, out.forwardBody)
            return
        }

        if (out.weatherQuery != null) {
            runWeatherTask(out.weatherQuery)
            return
        }

        if (out.researchQuery != null) {
            runWebResearchTask(out.researchQuery, out.deepResearch)
            return
        }

        if (out.runGoal != null) {
            runAutonomousGoal(out.runGoal)
            return
        }

        LocalBrainClient.recordTurn(cmd, out.message)
        val ms = (System.nanoTime() - t0) / 1_000_000L
        val prefix = if (speculativeTag) "⚡ " else ""
        setStatus("$prefix${out.message} • ${ms}ms", speakIt = true)
    }

    private fun saveLastResultAsNote() {
        val text = DocumentTools.lastSummary.ifBlank {
            lastResearchSummary.ifBlank { ScreenVision.lastScreenText }
        }.trim()
        if (text.isBlank()) {
            setStatus("Nothing to save yet — summarize a PDF, research, or analyze screen first.", true)
            return
        }
        engine.memory.addNote(text.take(500))
        setStatus("Saved as note (${text.take(40)}…)", true)
    }

    private suspend fun mergeNamedPdfsSuspend(names: List<String>) {
        setStatus("Finding ${names.joinToString(" & ")} PDFs…")
        val docs = withContext(Dispatchers.IO) { DocumentTools.findNamedPdfs(this@FloatingOverlayService, names) }
        if (docs.size < 2) {
            val foundStr = docs.joinToString(", ") { it.name }.ifBlank { "none" }
            val hint = if (!DocumentTools.hasAllFilesAccess()) " Enable All Files Access in SkyLocal once." else ""
            setStatus("Found ${docs.size}/${names.size} PDFs ($foundStr). Need at least 2.$hint", true)
            return
        }
        setStatus("Merging ${docs.joinToString(" + ") { it.name }}…")
        val res = DocumentTools.mergePdfs(this@FloatingOverlayService, docs.map { it.uri })
        res.onSuccess { merged ->
            val joined = docs.joinToString(" + ") { it.name }
            showAnswerCard("Merged PDF Ready", "Combined: $joined\n\nSaved: ${merged.path}\n(${merged.sizeKb} KB)", null)
            setStatus("Merged into ${merged.name}!", false)
            speakReply("Merged ${docs.size} PDFs into ${merged.name}.")
        }.onFailure { err ->
            setStatus(err.message ?: "Merge failed.", true)
        }
    }

    private suspend fun mergeLatestPdfsSuspend(count: Int) {
        val pdfs = withContext(Dispatchers.IO) {
            DocumentTools.findFiles(this@FloatingOverlayService, "", setOf("pdf")).take(count)
        }
        if (pdfs.size < 2) {
            setStatus("Need at least 2 PDFs found (check All Files Access).", true)
            return
        }
        setStatus("Merging ${pdfs.size} PDFs…")
        val res = DocumentTools.mergePdfs(this@FloatingOverlayService, pdfs.map { it.uri })
        res.onSuccess { merged ->
            showAnswerCard("Merged PDF Ready", "Combined: ${pdfs.joinToString(" + ") { it.name }}\nSaved: ${merged.path}", null)
            setStatus("Merged into ${merged.name}!", false)
            speakReply("Merged ${pdfs.size} PDFs into ${merged.name}.")
        }.onFailure { err ->
            setStatus(err.message ?: "Merge failed.", true)
        }
    }

    private suspend fun draftEmailSuspend(toEmail: String, instruction: String) {
        setStatus("Drafting email to $toEmail…")
        val lowInst = instruction.lowercase(Locale.US)
        val wantsAttach = lowInst.contains("pdf") || lowInst.contains("file") || lowInst.contains("attach") ||
            lowInst.contains("resume") || lowInst.contains("merged") || lowInst.contains("document") ||
            (lowInst.contains("them") && DocumentTools.lastDoc != null)
        val attach = if (wantsAttach) DocumentTools.lastDoc else null
        val ctxText = when {
            lowInst.contains("summary") || lowInst.contains("this") -> DocumentTools.lastSummary.ifBlank { lastResearchSummary.ifBlank { ScreenVision.lastScreenText } }
            else -> ""
        }
        val draft = withContext(Dispatchers.IO) {
            ComposerTools.buildEmailDraft(this@FloatingOverlayService, prefs, toEmail, instruction, ctxText, attach)
        }
        val preview = "To: ${draft.toEmail}\nSubject: ${draft.subject}\n\n${draft.body.take(260)}" +
            (if (draft.attachment != null) "\n\n📎 ${draft.attachment.name}" else "")
        showApproval("Ready to open email draft?", preview.take(360)) {
            val msg = ComposerTools.openEmailCompose(this, draft)
            setStatus(msg, true)
        }
    }

    private fun openWhatsAppDirectGated(who: String, msg: String) {
        val phone = if (who.replace(" ", "").matches(Regex("[+0-9\\-]{8,}"))) {
            who
        } else {
            PhoneTools.findContactNumber(this, who)?.second.orEmpty()
        }
        showApproval("WhatsApp to $who?", "Message: ${msg.take(120)}") {
            val res = if (phone.isNotBlank()) ComposerTools.openWhatsAppDirect(this, phone, msg)
            else PhoneTools.sendWhatsAppIntent(this, msg)
            setStatus(res, true)
        }
    }

    private suspend fun findFilesSuspend(query: String, exts: Set<String>) {
        val list = withContext(Dispatchers.IO) { DocumentTools.findFiles(this@FloatingOverlayService, query, exts) }
        if (list.isEmpty()) {
            setStatus("No matching files found.", true)
            return
        }
        showAnswerCard("Found ${list.size} file(s)", list.take(10).mapIndexed { i, d -> "${i + 1}. ${d.name} (${d.sizeKb} KB)" }.joinToString("\n"), null)
        setStatus("Found ${list.size} file(s)", false)
    }

    private suspend fun openDocSuspend(query: String, exts: Set<String>) {
        val target = if (query == "__last__") DocumentTools.lastDoc else withContext(Dispatchers.IO) {
            DocumentTools.findFiles(this@FloatingOverlayService, query, exts).firstOrNull()
        }
        if (target == null) setStatus("Document not found.", true)
        else setStatus(DocumentTools.openDoc(this@FloatingOverlayService, target), true)
    }

    private suspend fun summarizeDocSuspend(query: String, exts: Set<String>) {
        val target = withContext(Dispatchers.IO) {
            if (query.isBlank() && DocumentTools.lastDoc != null && (exts.isEmpty() || DocumentTools.lastDoc!!.ext in exts)) DocumentTools.lastDoc
            else DocumentTools.findFiles(this@FloatingOverlayService, query, exts).firstOrNull()
        }
        if (target == null) { setStatus("Document not found.", true); return }
        val res = DocumentTools.summarizeDocument(this@FloatingOverlayService, prefs, target.name, target.uri)
        res.onSuccess { r ->
            showAnswerCard(r.name, r.summary, null)
            setStatus("Summarized ${r.name}", false)
            speakReply(r.summary.take(180))
        }.onFailure { err -> setStatus(err.message ?: "Summary failed.", true) }
    }

    private suspend fun analyzeScreenSuspend(question: String) {
        val svc = SkyAccessibilityService.instance
        mainHandler.post { pillView?.visibility = View.INVISIBLE }
        delay(140)
        val result = withContext(Dispatchers.IO) {
            ScreenVision.captureAndAnalyze(this@FloatingOverlayService, svc, prefs, question)
        }
        mainHandler.post { pillView?.visibility = View.VISIBLE }
        lastResearchSummary = result.explanation
        showAnswerCard("Screen Analysis", result.explanation, null)
        speakReply(result.explanation.take(190))
    }

    private suspend fun researchSuspend(query: String, deep: Boolean) {
        val res = withContext(Dispatchers.IO) {
            WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, query, deep)
        }
        lastResearchSummary = res.summary
        showAnswerCard(query.take(42), res.summary, res.sources.firstOrNull()?.url)
        speakReply(res.summary.take(180))
    }

    private suspend fun trackTopicSuspend(topic: String) {
        engine.memory.addTopic(topic)
        ResearchBriefingWorker.schedule(this@FloatingOverlayService)
        val res = withContext(Dispatchers.IO) {
            WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, "latest news $topic", false)
        }
        if (res.sources.isNotEmpty()) {
            engine.memory.saveDigest(topic, res.summary)
            lastResearchSummary = res.summary
            showAnswerCard("Tracking: $topic", res.summary, res.sources.first().url)
        } else setStatus("Now tracking '$topic'.", false)
    }

    private suspend fun checkBriefingsSuspend() {
        val topics = engine.memory.getTopics()
        if (topics.isEmpty()) { setStatus("No tracked topics yet.", false); return }
        val parts = mutableListOf<String>()
        for (t in topics.take(3)) {
            val res = withContext(Dispatchers.IO) { WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, "latest updates $t", false) }
            if (res.sources.isNotEmpty()) {
                engine.memory.saveDigest(t, res.summary)
                parts.add("• $t: ${res.summary.take(200)}")
            }
        }
        val msg = parts.joinToString("\n\n").ifBlank { "No updates reachable right now." }
        lastResearchSummary = msg
        showAnswerCard("Your Research Briefing", msg, null)
        speakReply(msg.take(180))
    }

    private suspend fun closeAppSuspend(label: String?, pkg: String?, closeAll: Boolean) {
        val svc = SkyAccessibilityService.instance ?: return
        val dm = resources.displayMetrics
        if (closeAll) {
            svc.globalRecents()
            delay(560)
            if (!svc.tapCloseAllInRecents()) { delay(300); svc.tapCloseAllInRecents() }
            setStatus("Closed all recent apps.", false)
        } else {
            val prevPkg = svc.currentPackage
            val wasFg = pkg != null && prevPkg.equals(pkg, ignoreCase = true)
            svc.globalRecents()
            delay(560)
            val card = if (!label.isNullOrBlank() && label != "__current__") svc.findRecentsCardBounds(label) else null
            if (card != null) svc.flingUpAt(card.centerX().toFloat(), maxOf(card.centerY().toFloat(), dm.heightPixels * 0.54f))
            else if (wasFg || label == "__current__") svc.flingUpAt(dm.widthPixels * 0.5f, dm.heightPixels * 0.56f)
            delay(320)
            svc.globalHome()
        }
    }

    private fun runAnalyzeScreenTask(question: String) {
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus("Seeing & analyzing screen…")
            val svc = SkyAccessibilityService.instance
            // Temporarily hide our floating bar so screenshots capture clean underlying app pixels!
            mainHandler.post { pillView?.visibility = View.INVISIBLE }
            delay(140)
            val result = withContext(Dispatchers.IO) {
                ScreenVision.captureAndAnalyze(this@FloatingOverlayService, svc, prefs, question)
            }
            mainHandler.post { pillView?.visibility = View.VISIBLE }

            val modeTag = when {
                result.usedVisionModel -> "Vision AI"
                result.usedOcr -> "OCR + Local AI"
                else -> "UI Text"
            }
            LocalBrainClient.recordTurn(question, result.explanation.take(140))
            showAnswerCard("Screen Analysis  •  $modeTag", result.explanation, null)
            setStatus("Analyzed screen ($modeTag)", speakIt = false)
            speakReply(result.explanation.take(210))
        }
    }

    private fun runFindFilesTask(query: String, exts: Set<String>) {
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus("Scanning phone for files…")
            val list = withContext(Dispatchers.IO) {
                DocumentTools.findFiles(this@FloatingOverlayService, query, exts)
            }
            if (list.isEmpty()) {
                val hint = if (!DocumentTools.hasAllFilesAccess()) " Allow All Files Access in SkyLocal app." else ""
                setStatus("No matching files found.$hint", true)
                return@launch
            }
            val body = list.take(10).mapIndexed { i, d -> "${i + 1}. ${d.name} (${d.sizeKb} KB)" }.joinToString("\n") +
                "\n\nSay 'open it', 'summarize latest pdf', or 'merge 2 pdfs'."
            showAnswerCard("Found ${list.size} file(s)", body, null)
            setStatus("Found ${list.size} file(s) — say 'open it'", speakIt = false)
            speakReply("Found ${list.size} files. Latest is ${list.first().name}.")
        }
    }

    private fun runOpenDocTask(query: String, exts: Set<String>) {
        agentJob?.cancel()
        agentJob = scope.launch {
            val target = if (query == "__last__") {
                DocumentTools.lastDoc
            } else {
                withContext(Dispatchers.IO) { DocumentTools.findFiles(this@FloatingOverlayService, query, exts).firstOrNull() }
            }
            if (target == null) {
                setStatus("No matching document found. Check All Files Access.", true)
                return@launch
            }
            val msg = DocumentTools.openDoc(this@FloatingOverlayService, target)
            LocalBrainClient.recordTurn("open doc", msg)
            setStatus(msg, true)
        }
    }

    private fun runSummarizeDocTask(query: String, exts: Set<String>) {
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus("Finding document to summarize…")
            val target = withContext(Dispatchers.IO) {
                if (query.isBlank() && DocumentTools.lastDoc != null && (exts.isEmpty() || DocumentTools.lastDoc!!.ext in exts)) {
                    DocumentTools.lastDoc
                } else {
                    DocumentTools.findFiles(this@FloatingOverlayService, query, exts).firstOrNull()
                }
            }
            if (target == null) {
                setStatus("Document not found. Open SkyLocal → Summarize PDF / DOCX or allow All Files Access.", true)
                return@launch
            }
            setStatus("Reading & summarizing ${target.name}…")
            val res = DocumentTools.summarizeDocument(this@FloatingOverlayService, prefs, target.name, target.uri)
            res.onSuccess { r ->
                val tag = (if (r.usedAi) "AI Summary" else "Key Excerpts") + (if (r.usedOcr) " + OCR" else "")
                showAnswerCard("${r.name.take(34)}  •  $tag", r.summary, null)
                setStatus("Summarized ${r.name}", speakIt = false)
                speakReply(r.summary.take(210))
                LocalBrainClient.recordTurn("summarize ${r.name}", r.summary.take(120))
            }.onFailure { err ->
                setStatus(err.message ?: "Summary failed.", true)
            }
        }
    }

    private fun runMergeLatestPdfsTask(count: Int) {
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus("Finding latest $count PDFs to merge…")
            val pdfs = withContext(Dispatchers.IO) {
                DocumentTools.findFiles(this@FloatingOverlayService, "", setOf("pdf")).take(count)
            }
            if (pdfs.size < 2) {
                setStatus("Need at least 2 PDFs found. Open SkyLocal → Merge 2+ PDFs picker!", true)
                return@launch
            }
            setStatus("Merging ${pdfs.size} PDFs…")
            val res = DocumentTools.mergePdfs(this@FloatingOverlayService, pdfs.map { it.uri })
            res.onSuccess { merged ->
                val names = pdfs.joinToString(" + ") { it.name }
                showAnswerCard("Merged PDF Ready", "Combined: $names\n\nSaved: ${merged.path}\n(${merged.sizeKb} KB)\n\nSay 'open it' or 'forward this'.", null)
                setStatus("Merged into ${merged.name}!", speakIt = false)
                speakReply("Merged ${pdfs.size} PDFs into ${merged.name}. Say open it or forward this.")
            }.onFailure { err ->
                setStatus(err.message ?: "Merge failed.", true)
            }
        }
    }

    private fun runForwardTask(emailTo: String?, msgTo: String?, explicitBody: String?) {
        val lastFile = DocumentTools.lastDoc
        val screenBody = ScreenVision.lastScreenText.ifBlank { SkyAccessibilityService.instance?.readAllScreenText(1800).orEmpty() }
        val payloadText = explicitBody?.ifBlank { null } ?: screenBody.take(1500)

        if (lastFile == null && payloadText.isBlank()) {
            setStatus("Nothing to forward yet — open a message/PDF or say 'analyze screen' first.", true)
            return
        }

        val targetDesc = emailTo ?: msgTo ?: "Share Sheet"
        val preview = if (lastFile != null) "Attach ${lastFile.name}" else "Text (${payloadText.length} chars)"
        showApproval("Forward to $targetDesc?", "Confirm before opening Mail/Share • $preview") {
            val res = when {
                !emailTo.isNullOrBlank() && lastFile != null ->
                    DocumentTools.shareOrEmailDoc(this, lastFile, emailTo = emailTo, subject = lastFile.name, body = payloadText.ifBlank { "Shared via SkyLocal." })
                !emailTo.isNullOrBlank() -> try {
                    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(emailTo)}")).apply {
                        putExtra(Intent.EXTRA_SUBJECT, "Forwarded via SkyLocal")
                        putExtra(Intent.EXTRA_TEXT, payloadText)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    "Opened email draft to $emailTo"
                } catch (e: Exception) {
                    "Email app error: ${e.message}"
                }
                !msgTo.isNullOrBlank() && lastFile == null -> {
                    val num = PhoneTools.findContactNumber(this, msgTo)?.second ?: ""
                    if (num.isNotBlank()) PhoneTools.sendSmsIntent(this, num, payloadText)
                    else PhoneTools.sendWhatsAppIntent(this, payloadText)
                }
                lastFile != null -> DocumentTools.shareOrEmailDoc(this, lastFile, body = payloadText.ifBlank { null })
                else -> try {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, payloadText)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(Intent.createChooser(share, "Forward via…").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Opened share sheet."
                } catch (e: Exception) {
                    "Share error: ${e.message}"
                }
            }
            setStatus(res, true)
        }
    }

    private fun runTrackTopicTask(topic: String) {
        agentJob?.cancel()
        agentJob = scope.launch {
            engine.memory.addTopic(topic)
            ResearchBriefingWorker.schedule(this@FloatingOverlayService)
            setStatus("Tracking '$topic' — fetching first briefing…")
            val res = withContext(Dispatchers.IO) {
                WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, "latest news $topic", false)
            }
            if (res.sources.isNotEmpty()) {
                engine.memory.saveDigest(topic, res.summary)
                showAnswerCard("Tracking: $topic", res.summary, res.sources.first().url)
                speakReply("Now tracking $topic. ${res.summary.take(150)}")
            } else {
                setStatus("Now tracking '$topic' (alerts every 6 hours).", true)
            }
        }
    }

    private fun runCheckBriefingsTask() {
        val topics = engine.memory.getTopics()
        if (topics.isEmpty()) {
            setStatus("No tracked topics yet. Say 'follow AI news'.", true)
            return
        }
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus("Updating ${topics.size} briefing topic(s)…")
            val parts = mutableListOf<String>()
            for (t in topics.take(3)) {
                val res = withContext(Dispatchers.IO) {
                    WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, "latest updates $t", false)
                }
                if (res.sources.isNotEmpty()) {
                    engine.memory.saveDigest(t, res.summary)
                    parts.add("• $t: ${res.summary.take(210)}")
                }
            }
            val msg = if (parts.isNotEmpty()) parts.joinToString("\n\n") else "No fresh updates reachable right now."
            showAnswerCard("Your Research Briefing", msg, null)
            setStatus("Briefing updated!", false)
            speakReply(msg.take(210))
        }
    }

    private fun runCloseAppTask(label: String?, pkg: String?, closeAll: Boolean) {
        val svc = SkyAccessibilityService.instance
        if (svc == null) {
            setStatus("Enable Screen Control (Accessibility) to close apps.", true)
            return
        }
        agentJob?.cancel()
        agentJob = scope.launch {
            val prevPkg = svc.currentPackage
            val dm = resources.displayMetrics
            val w = dm.widthPixels.toFloat()
            val h = dm.heightPixels.toFloat()

            if (closeAll) {
                setStatus("Closing all recent apps…")
                svc.globalRecents()
                delay(560)
                var clicked = svc.tapCloseAllInRecents()
                if (!clicked) {
                    delay(320)
                    clicked = svc.tapCloseAllInRecents()
                }
                if (clicked) {
                    setStatus("Closed all recent apps.", true)
                    LocalBrainClient.recordTurn("close all apps", "Closed all apps")
                } else {
                    setStatus("Opened Recents — tap Close all.", true)
                }
                return@launch
            }

            val cleanLabel = label.orEmpty()
            val isCurrent = cleanLabel == "__current__"
            val wasForeground = pkg != null && prevPkg.equals(pkg, ignoreCase = true)

            setStatus(if (isCurrent) "Closing current app…" else "Closing $cleanLabel…")
            svc.globalRecents()
            delay(560)

            var closed = false
            if (isCurrent) {
                svc.flingUpAt(w * 0.5f, h * 0.56f)
                delay(320)
                closed = true
            } else {
                for (attempt in 0..4) {
                    val card = svc.findRecentsCardBounds(cleanLabel)
                    if (card != null) {
                        val cx = card.centerX().toFloat().coerceIn(w * 0.15f, w * 0.85f)
                        val sy = maxOf(card.centerY().toFloat(), h * 0.54f)
                        svc.flingUpAt(cx, sy)
                        delay(340)
                        closed = true
                        break
                    }
                    // On some One UI builds, the foreground app sits centered without a visible text label
                    if (attempt == 0 && wasForeground) {
                        svc.flingUpAt(w * 0.5f, h * 0.56f)
                        delay(340)
                        closed = true
                        break
                    }
                    svc.swipeRecents(toPrevious = true)
                    delay(340)
                }
            }

            if (pkg != null) {
                try {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    am.killBackgroundProcesses(pkg)
                } catch (_: Exception) {}
            }

            delay(180)
            svc.globalHome()
            val display = if (isCurrent) "current app" else cleanLabel
            val msg = if (closed) "Closed $display." else "$display wasn't open in Recents — went Home."
            LocalBrainClient.recordTurn("close $display", msg)
            setStatus(msg, speakIt = true)
        }
    }

    private fun runWeatherTask(location: String) {
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus("Checking weather for $location…")
            val w = withContext(Dispatchers.IO) { WebResearch.fetchWeather(location) }
            val msg = w ?: "Couldn't fetch weather right now. Check internet."
            LocalBrainClient.recordTurn("weather $location", msg)
            setStatus(msg, speakIt = true)
        }
    }

    private fun runWebResearchTask(query: String, deepRead: Boolean) {
        agentJob?.cancel()
        agentJob = scope.launch {
            setStatus(if (deepRead) "Deep-researching '$query'…" else "Searching web for '$query'…")
            val result = withContext(Dispatchers.IO) {
                WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, query, deepRead)
            }
            LocalBrainClient.recordTurn(query, result.summary.take(140))
            lastResearchSummary = result.summary
            val tag = if (result.usedAi) "Web + Local AI" else "Live Web Snippets"
            showAnswerCard(
                title = "${result.query.take(42)}  •  $tag",
                body = result.summary,
                sourceUrl = result.sources.firstOrNull()?.url
                    ?: "https://www.google.com/search?q=" + Uri.encode(query)
            )
            setStatus("Done: ${result.sources.size} source(s) found", speakIt = false)
            speakReply(result.summary.take(200))
        }
    }

    private fun runAutonomousGoal(goal: String) {
        agentJob?.cancel()
        synchronized(steeringQueue) { steeringQueue.clear() }
        agentJob = scope.launch {
            val svc = SkyAccessibilityService.instance
            val recent = mutableListOf<String>()
            val memories = engine.memory.getMemories()
            badgesView?.setHalo("running")
            for (step in 1..8) {
                val pkg = svc?.currentPackage.orEmpty()
                if (pkg.isNotEmpty() && SkyAccessibilityService.isSensitivePackage(pkg)) {
                    badgesView?.setHalo("approval")
                    setStatus("Paused on sensitive app ($pkg)", true)
                    return@launch
                }
                val steers = synchronized(steeringQueue) {
                    val copy = steeringQueue.toList()
                    steeringQueue.clear()
                    copy
                }
                val effectiveGoal = if (steers.isEmpty()) goal else "$goal [USER LIVE GUIDANCE: ${steers.joinToString("; ")}]"
                val prevSig = svc?.uiSignature() ?: 0
                val stepStartMs = System.currentTimeMillis()
                val nodes = svc?.snapshotUi(28).orEmpty()
                val summary = nodes.filter { it.clickable || it.editable || it.label.length >= 3 }
                    .joinToString("\n") { n ->
                        "[${n.id}] \"${n.label}\"" +
                            (if (n.editable) " (input)" else "") +
                            (if (n.isPassword) " (PW)" else "")
                    }
                val modeTag = if (prefs.provider == "on_device") "local" else "srv"
                setStatus("Step $step/8 ($modeTag)…")
                val res = withContext(Dispatchers.IO) {
                    LocalBrainClient.planNextStep(
                        context = this@FloatingOverlayService,
                        prefs = prefs,
                        goal = effectiveGoal,
                        appPkg = pkg.ifBlank { "launcher" },
                        controlsSummary = summary,
                        recentSteps = recent,
                        memories = memories,
                        step = step,
                        maxSteps = 8
                    )
                }
                val stepSec = String.format(Locale.US, "%.1fs", (System.currentTimeMillis() - stepStartMs) / 1000.0)
                val dec = res.getOrElse { err ->
                    // Even without a downloaded GGUF, try live web research so questions still get answered!
                    val web = withContext(Dispatchers.IO) {
                        WebResearch.researchAndSummarize(this@FloatingOverlayService, prefs, goal, deepRead = false)
                    }
                    if (web.sources.isNotEmpty()) {
                        showAnswerCard("Live Web • ${goal.take(40)}", web.summary, web.sources.first().url)
                        speakReply(web.summary.take(190))
                    } else {
                        setStatus(err.message ?: "Download Qwen2.5 3B or 1.5B in SkyLocal app!", true)
                    }
                    return@launch
                }

                when (dec.actionType) {
                    "reply" -> {
                        val text = dec.args.optString("text", dec.speak.ifBlank { dec.thought })
                        LocalBrainClient.recordTurn(goal, text)
                        if (text.length > 90) {
                            showAnswerCard("SkyLocal", text, null)
                            speakReply(text.take(200))
                        } else {
                            setStatus(text, true)
                        }
                        return@launch
                    }
                    "research" -> {
                        val q = dec.args.optString("query", goal)
                        runWebResearchTask(q, deepRead = true)
                        return@launch
                    }
                    "weather" -> {
                        val loc = dec.args.optString("location", "India")
                        runWeatherTask(loc)
                        return@launch
                    }
                    "close_app" -> {
                        val app = dec.args.optString("app", "").trim()
                        if (app.equals("all", ignoreCase = true)) {
                            runCloseAppTask(null, null, closeAll = true)
                        } else {
                            val resolved = engine.resolveInstalledApp(app)
                            runCloseAppTask(resolved?.first ?: app, resolved?.second, closeAll = false)
                        }
                        return@launch
                    }
                    "analyze_screen" -> {
                        val q = dec.args.optString("question", goal)
                        runAnalyzeScreenTask(q)
                        return@launch
                    }
                    "find_files" -> {
                        val q = dec.args.optString("query", "")
                        val ext = dec.args.optString("ext", "").trim().lowercase(Locale.US)
                        val exts = if (ext.isNotBlank()) setOf(ext) else setOf("pdf", "docx", "doc", "xlsx", "pptx", "txt")
                        runFindFilesTask(q, exts)
                        return@launch
                    }
                    "open_file" -> {
                        val q = dec.args.optString("query", "")
                        val ext = dec.args.optString("ext", "").trim().lowercase(Locale.US)
                        runOpenDocTask(q, if (ext.isNotBlank()) setOf(ext) else emptySet())
                        return@launch
                    }
                    "summarize_doc" -> {
                        val q = dec.args.optString("query", "")
                        val ext = dec.args.optString("ext", "").trim().lowercase(Locale.US)
                        runSummarizeDocTask(if (q == "latest") "" else q, if (ext.isNotBlank()) setOf(ext) else setOf("pdf", "docx", "txt"))
                        return@launch
                    }
                    "merge_pdfs" -> {
                        val cnt = dec.args.optInt("count", 2).coerceIn(2, 10)
                        runMergeLatestPdfsTask(cnt)
                        return@launch
                    }
                    "forward_email" -> {
                        runForwardTask(dec.args.optString("to", "").ifBlank { null }, null, dec.args.optString("body", "").ifBlank { null })
                        return@launch
                    }
                    "forward_message" -> {
                        runForwardTask(null, dec.args.optString("to", "").ifBlank { null }, dec.args.optString("body", "").ifBlank { null })
                        return@launch
                    }
                    "track_topic" -> {
                        runTrackTopicTask(dec.args.optString("topic", goal))
                        return@launch
                    }
                    "brief_me" -> {
                        runCheckBriefingsTask()
                        return@launch
                    }
                    "tap_node" -> {
                        val id = dec.args.optInt("id", -1)
                        val node = svc?.findNodeById(id)
                        if (svc != null && node != null) {
                            val risky = SkyAccessibilityService.isRiskyLabel(node.label, node.isPassword)
                            if (prefs.approvalMode == "guide") {
                                badgesView?.flashHighlight(node)
                                setStatus("Guide: tap '${node.label}'", true)
                                return@launch
                            }
                            if (prefs.approvalMode == "ask" || risky) {
                                badgesView?.flashHighlight(node)
                                setStatus("Paused — confirm '${node.label}'", true)
                                showApproval("Tap '${node.label}'?", if (risky) "Sensitive/risky action" else "Ask Always mode") {
                                    svc.clickNode(node.id)
                                    recent.add("tap '${node.label}'")
                                }
                                return@launch
                            }
                            badgesView?.flashHighlight(node)
                            delay(250)
                            svc.clickNode(node.id)
                            recent.add("tap '${node.label}'")
                            setStatus(dec.speak.ifBlank { "Tapped '${node.label}'" })
                        }
                    }
                    "type" -> {
                        val txt = dec.args.optString("text", "")
                        val id = if (dec.args.has("id")) dec.args.optInt("id") else null
                        svc?.typeText(txt, id)
                        recent.add("typed ${txt.length} chars")
                        setStatus(dec.speak.ifBlank { "Typed text" })
                    }
                    "scroll", "swipe" -> {
                        val dir = dec.args.optString("direction", "down")
                        svc?.swipe(dir)
                        recent.add("swipe $dir")
                        setStatus(dec.speak.ifBlank { "Swiped $dir" })
                    }
                    "open_app" -> {
                        val app = dec.args.optString("app", "")
                        val o = engine.openAppByName(app)
                        recent.add(o.message)
                        setStatus(dec.speak.ifBlank { o.message })
                    }
                    "back" -> { svc?.globalBack(); recent.add("back") }
                    "home" -> { svc?.globalHome(); recent.add("home") }
                    "recents" -> { svc?.globalRecents(); recent.add("recents") }
                    "notifications" -> { svc?.globalNotifications(); recent.add("notifications") }
                    "battery" -> { setStatus(PhoneTools.batterySummary(this@FloatingOverlayService), true); return@launch }
                    "flashlight" -> {
                        val on = dec.args.optBoolean("on", true)
                        setStatus(engine.executeLocal(if (on) "flashlight on" else "flashlight off").message, true)
                        return@launch
                    }
                    "camera" -> {
                        setStatus(PhoneTools.openCamera(this@FloatingOverlayService, false), true)
                        return@launch
                    }
                    "alarm" -> {
                        val hr = dec.args.optInt("hour", 7).coerceIn(0, 23)
                        val min = dec.args.optInt("minute", 0).coerceIn(0, 59)
                        setStatus(PhoneTools.setAlarm(this@FloatingOverlayService, hr, min), true)
                        return@launch
                    }
                    "note" -> {
                        val txt = dec.args.optString("text", goal)
                        engine.memory.addNote(txt)
                        setStatus("Saved note: ${txt.take(40)}", true)
                        return@launch
                    }
                    "remember" -> {
                        val txt = dec.args.optString("text", goal)
                        engine.memory.addMemory(txt)
                        setStatus("Remembered!", true)
                        return@launch
                    }
                    "search" -> {
                        val q = dec.args.optString("query", goal)
                        runWebResearchTask(q, deepRead = false)
                        return@launch
                    }
                    "navigate" -> {
                        setStatus(PhoneTools.navigateMaps(this@FloatingOverlayService, dec.args.optString("to", goal)), true)
                        return@launch
                    }
                    "wait" -> delay(dec.args.optLong("ms", 900L).coerceIn(200L, 4000L))
                }

                if (dec.status == "done" || dec.actionType == "none") {
                    LocalBrainClient.recordTurn(goal, dec.speak.ifBlank { "Done!" })
                    badgesView?.setHalo("done")
                    setStatus("${dec.speak.ifBlank { "Done!" }} • $stepSec", true)
                    badgesView?.clearAnnotationsOnly()
                    return@launch
                }
                if (dec.status == "ask_user") {
                    badgesView?.setHalo("approval")
                    setStatus(dec.speak.ifBlank { dec.thought }, true)
                    return@launch
                }
                if (prefs.narrateSteps && dec.speak.isNotBlank()) {
                    setStatus("${dec.speak} • $stepSec", speakIt = true)
                }
                waitForUiChange(svc, prevSig, 600L)
            }
            badgesView?.setHalo("none")
            setStatus("Finished 8 steps — say next command.", true)
        }
    }

    private fun dismissAnswer() {
        answerCard?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        answerCard = null
    }

    private fun showAnswerCard(title: String, body: String, sourceUrl: String?) {
        mainHandler.post {
            dismissAnswer()
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F5141922"))
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), Color.parseColor("#4B8DF8"))
                }
            }
            card.addView(TextView(this).apply {
                text = title
                setTextColor(Color.parseColor("#8DBBFF"))
                textSize = 12f
                paint.isFakeBoldText = true
                setPadding(0, 0, 0, dp(6))
            })
            val sv = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    dp(310),
                    WindowManager.LayoutParams.WRAP_CONTENT
                ).apply {
                    height = WindowManager.LayoutParams.WRAP_CONTENT
                }
            }
            val tv = TextView(this).apply {
                text = body.take(900)
                setTextColor(Color.parseColor("#F0F4F8"))
                textSize = 13f
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            sv.addView(tv)
            card.addView(sv, LinearLayout.LayoutParams(dp(310), minOf(dp(210), dp(180))))

            val btns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            btns.addView(makeChipButton("Copy", "#242B35", "#EAF2FF") {
                PhoneTools.copyClipboard(this, body)
                setStatus("Copied answer.")
            }, lpWrap(marginEnd = 6))
            if (!sourceUrl.isNullOrBlank()) {
                btns.addView(makeChipButton("Open Source", "#4B8DF8", "#FFFFFF") {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sourceUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {}
                }, lpWrap(marginEnd = 6))
            }
            btns.addView(makeChipButton("Close", "#3D1F22", "#FF8A8A") {
                dismissAnswer()
            }, lpWrap())
            card.addView(btns)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(90)
            }
            answerCard = card
            wm.addView(card, params)
        }
    }

    private fun dismissApproval() {
        approvalCard?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        approvalCard = null
    }

    private fun showApproval(title: String, reason: String, onAllow: () -> Unit) {
        dismissApproval()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5181D24"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#E09F3E"))
            }
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 14f
        })
        card.addView(TextView(this).apply {
            text = reason
            setTextColor(Color.parseColor("#E09F3E"))
            textSize = 12f
            setPadding(0, dp(2), 0, dp(10))
        })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(makeChipButton("Allow", "#2EA075", "#FFFFFF") {
            dismissApproval()
            onAllow()
        }, lpWrap(marginEnd = 8))
        btns.addView(makeChipButton("Deny", "#3D1F22", "#FF8A8A") {
            dismissApproval()
            badgesView?.clear()
            setStatus("Cancelled by you.")
        }, lpWrap())
        card.addView(btns)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(90)
        }
        approvalCard = card
        wm.addView(card, params)
    }
}
