package com.skylocal.s24

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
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
    private var statusText: TextView? = null
    private var inputRow: LinearLayout? = null
    private var inputBox: EditText? = null
    private var approvalCard: LinearLayout? = null
    private var badgesView: SomOverlayView? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var agentJob: Job? = null
    private var listening = false

    companion object {
        @Volatile var isRunning = false
        private const val CH_ID = "skylocal_overlay_ch"
        private const val NOTIF_ID = 2401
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
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        agentJob?.cancel()
        scope.cancel()
        try { recognizer?.destroy() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        pillView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        badgesView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        approvalCard?.let { try { wm.removeView(it) } catch (_: Exception) {} }
    }

    private fun startForegroundNotif() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CH_ID, "SkyLocal Floating Bar", NotificationManager.IMPORTANCE_LOW))
        }
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CH_ID)
            .setContentTitle("SkyLocal is ready")
            .setContentText("Floating voice & screen bar active on S24")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildSomOverlay() {
        val view = SomOverlayView(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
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

        val micBtn = makeChipButton("Mic", "#4B8DF8", "#FFFFFF") { toggleVoice() }
        val somBtn = makeChipButton("#", "#242B35", "#EAF2FF") { handleCommand("show numbers") }
        val typeBtn = makeChipButton("Type", "#242B35", "#EAF2FF") { toggleInputRow() }
        val stopBtn = makeChipButton("Stop", "#3D1F22", "#FF8A8A") { stopAll() }

        bar.addView(micBtn, lpWrap(marginEnd = 6))
        bar.addView(somBtn, lpWrap(marginEnd = 6))
        bar.addView(typeBtn, lpWrap(marginEnd = 6))
        bar.addView(stopBtn, lpWrap())

        val status = TextView(this).apply {
            text = "SkyLocal ready  •  drag to move"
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
            hint = "Command or goal…"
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
            layoutParams = LinearLayout.LayoutParams(dp(190), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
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

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(90)
        }
        pillParams = params

        // Smooth drag-to-move anywhere on the S24 screen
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
        mainHandler.post { statusText?.text = msg }
        if (speakIt && prefs.speakReplies) {
            tts?.speak(msg.take(160), TextToSpeech.QUEUE_FLUSH, null, "sky_tts")
        }
    }

    private fun stopAll() {
        agentJob?.cancel()
        agentJob = null
        try { recognizer?.stopListening() } catch (_: Exception) {}
        try { tts?.stop() } catch (_: Exception) {}
        listening = false
        badgesView?.clear()
        dismissApproval()
        setStatus("Stopped.")
    }

    private fun toggleVoice() {
        if (listening) {
            try { recognizer?.stopListening() } catch (_: Exception) {}
            listening = false
            setStatus("Mic paused")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("Speech recognizer unavailable — use Type")
            return
        }
        try { tts?.stop() } catch (_: Exception) {}
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { setStatus("Listening…") }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { listening = false }
                    override fun onError(error: Int) {
                        listening = false
                        setStatus("Tap Mic and try again")
                    }
                    override fun onResults(results: Bundle?) {
                        listening = false
                        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!heard.isNullOrBlank()) {
                            setStatus("Heard: $heard")
                            handleCommand(heard)
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!part.isNullOrBlank()) setStatus("…$part")
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        }
        listening = true
        recognizer?.startListening(intent)
    }

    private fun handleCommand(cmd: String) {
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

        if (out.runGoal != null) {
            runAutonomousGoal(out.runGoal, out.wikiQuery)
            return
        }

        setStatus(out.message, speakIt = true)
    }

    private fun runAutonomousGoal(goal: String, wikiQuery: String? = null) {
        agentJob?.cancel()
        agentJob = scope.launch {
            // Try free concise Wikipedia summary first for factual "who is / define" lookups
            if (wikiQuery != null && !OnDeviceBrain.hasModel(this@FloatingOverlayService)) {
                val ans = withContext(Dispatchers.IO) { PhoneTools.fetchQuickAnswer(wikiQuery) }
                if (ans != null) {
                    setStatus(ans, true)
                    return@launch
                }
            }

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
                val modeTag = if (prefs.provider == "on_device") "on-device" else "local server"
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
                    // Fallback to free Wikipedia summary if brain not yet downloaded
                    if (wikiQuery != null) {
                        val ans = withContext(Dispatchers.IO) { PhoneTools.fetchQuickAnswer(wikiQuery) }
                        if (ans != null) { setStatus(ans, true); return@launch }
                    }
                    setStatus(err.message ?: "Download On-Device Brain in SkyLocal app!", true)
                    return@launch
                }

                when (dec.actionType) {
                    "reply" -> {
                        val text = dec.args.optString("text", dec.speak.ifBlank { dec.thought })
                        setStatus(text.take(220), true)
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
                        engine.executeLocal("search $q")
                        return@launch
                    }
                    "navigate" -> {
                        setStatus(PhoneTools.navigateMaps(this@FloatingOverlayService, dec.args.optString("to", goal)), true)
                        return@launch
                    }
                    "wait" -> delay(dec.args.optLong("ms", 900L).coerceIn(200L, 4000L))
                }

                if (dec.status == "done" || dec.actionType == "none") {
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
            setStatus("Finished 8 steps — tap Mic to continue.", true)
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

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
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
