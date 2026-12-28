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
    private var badgesView: SomOverlayView? = null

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
        val view = SomOverlayView(this)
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
            setPadding(dp(10), dp(8), dp(10), dp(8))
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
        val somBtn = makeChipButton("#", "#242B35", "#EAF2FF") { handleCommand("show numbers") }
        val typeBtn = makeChipButton("Type", "#242B35", "#EAF2FF") { toggleInputRow() }
        val stopBtn = makeChipButton("Stop", "#3D1F22", "#FF8A8A") { stopAll() }

        bar.addView(live, lpWrap(marginEnd = 6))
        bar.addView(somBtn, lpWrap(marginEnd = 6))
        bar.addView(typeBtn, lpWrap(marginEnd = 6))
        bar.addView(stopBtn, lpWrap())

        val status = TextView(this).apply {
            text = "SkyLocal v3.0 ready  •  drag to move"
            setTextColor(Color.parseColor("#A5B0BF"))
            textSize = 11f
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
                                mainHandler.post { statusText?.text = "Heard: $filtered" }
                                handleCommand(filtered)
                            }
                        }
                        if (continuousMode && !speakingTts) {
                            scheduleRestartListen(420L)
                        } else {
                            updateLiveButtonUi()
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (part.isNotEmpty() && !isSelfEcho(part)) {
                            mainHandler.post { statusText?.text = "…${part.take(55)}" }
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }.also { recognizer = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun isSelfEcho(heard: String): Boolean {
        if (speakingTts) return true
        if (lastSpokenText.isBlank()) return false
        if (System.currentTimeMillis() - lastSpokenAtMs > 3800L) return false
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
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
            }
            try {
                listening = true
                updateLiveButtonUi()
                rec.startListening(intent)
            } catch (_: Exception) {
                listening = false
                destroyRecognizer()
                scheduleRestartListen(900L)
            }
        }
    }

    private fun handleCommand(cmd: String) {
        val low = cmd.lowercase(Locale.US).trim(' ', '.', '!', '?')
        if (low in setOf("stop", "cancel", "ruko", "halt", "stop listening", "pause mic")) {
            stopAll()
            return
        }

        val out = engine.executeLocal(cmd)
        if (out.clearMarks) badgesView?.clear()
        out.showNumbers?.let { badgesView?.showNodes(it) }
        out.highlightNode?.let { badgesView?.flashHighlight(it) }

        if (out.needsApproval && out.approvalAction != null) {
            showApproval(out.message, out.approvalReason) {
                val res = out.approvalAction.invoke()
                setStatus(res, true)
            }
            return
        }

        if (out.closeAllApps || out.closeAppLabel != null) {
            runCloseAppTask(out.closeAppLabel, out.closeAppPkg, out.closeAllApps)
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
        setStatus(out.message, speakIt = true)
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
        agentJob = scope.launch {
            val svc = SkyAccessibilityService.instance
            val recent = mutableListOf<String>()
            val memories = engine.memory.getMemories()
            for (step in 1..8) {
                val pkg = svc?.currentPackage.orEmpty()
                if (pkg.isNotEmpty() && SkyAccessibilityService.isSensitivePackage(pkg)) {
                    setStatus("Paused on sensitive app ($pkg)", true)
                    return@launch
                }
                val nodes = svc?.snapshotUi(36).orEmpty()
                val summary = nodes.joinToString("\n") { n ->
                    "[${n.id}] \"${n.label}\"" +
                        (if (n.editable) " (input)" else "") +
                        (if (n.isPassword) " (PASSWORD)" else "")
                }
                val modeTag = if (prefs.provider == "on_device") "on-device" else "server"
                setStatus("Step $step/8: thinking ($modeTag)…")
                val res = withContext(Dispatchers.IO) {
                    LocalBrainClient.planNextStep(
                        context = this@FloatingOverlayService,
                        prefs = prefs,
                        goal = goal,
                        appPkg = pkg.ifBlank { "launcher" },
                        controlsSummary = summary,
                        recentSteps = recent,
                        memories = memories,
                        step = step,
                        maxSteps = 8
                    )
                }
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
                    setStatus(dec.speak.ifBlank { "Done!" }, true)
                    badgesView?.clear()
                    return@launch
                }
                if (dec.status == "ask_user") {
                    setStatus(dec.speak.ifBlank { dec.thought }, true)
                    return@launch
                }
                delay(650)
            }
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

private class SomOverlayView(context: Context) : View(context) {
    private var nodes: List<UiNode> = emptyList()
    private var highlight: UiNode? = null

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#4B8DF8")
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#4B8DF8")
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f
        color = Color.parseColor("#4B8DF8")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun showNodes(list: List<UiNode>) {
        nodes = list
        invalidate()
    }

    fun flashHighlight(node: UiNode) {
        highlight = node
        invalidate()
        postDelayed({
            if (highlight === node) {
                highlight = null
                invalidate()
            }
        }, 1200)
    }

    fun clear() {
        nodes = emptyList()
        highlight = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (n in nodes) {
            val rf = RectF(n.bounds)
            canvas.drawRoundRect(rf, 10f, 10f, boxPaint)
            val bx = (rf.left + 22f).coerceAtLeast(22f)
            val by = (rf.top + 22f).coerceAtLeast(22f)
            canvas.drawCircle(bx, by, 21f, badgePaint)
            canvas.drawText(n.id.toString(), bx, by + 10f, textPaint)
        }
        highlight?.let { h ->
            canvas.drawRoundRect(RectF(h.bounds), 16f, 16f, ringPaint)
        }
    }
}
