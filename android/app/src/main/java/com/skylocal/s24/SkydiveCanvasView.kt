package com.skylocal.s24

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class OverlayAnnotation(
    val kind: String, // circle | arrow | note | ripple
    val x: Float,
    val y: Float,
    val x2: Float = x,
    val y2: Float = y,
    val radius: Float = 68f,
    val colorHex: String = "#4B8DF8",
    val text: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val ttlMs: Long = 5500L,
    val pinned: Boolean = false
)

/**
 * Full-screen click-through Skydive Visual Overlay Canvas:
 * - Animated gliding electric-blue AI cursor with glow halo
 * - Touch ripple feedback before/on every click
 * - Curved vector arrows with crisp arrowheads
 * - Pulsing spotlight circles & rounded floating callout notes
 * - Set-of-Mark numbered pill badges
 * - Subtle screen-edge status halo while autonomous tasks execute
 */
class SkydiveCanvasView(context: Context) : View(context) {

    private var nodes: List<UiNode> = emptyList()
    private val annotations = mutableListOf<OverlayAnnotation>()
    private var highlight: UiNode? = null
    private var highlightUntilMs = 0L

    // Gliding AI cursor state
    private var cursorVisible = false
    private var cursorStartX = 0f
    private var cursorStartY = 0f
    private var cursorTargetX = 0f
    private var cursorTargetY = 0f
    private var cursorAnimStartMs = 0L
    private val cursorAnimDurationMs = 260L
    private var cursorHideAtMs = 0L

    // Screen-edge status halo: "none" | "running" | "approval" | "done"
    private var haloMode = "none"
    private var haloHideAtMs = 0L

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.parseColor("#884B8DF8")
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#4B8DF8")
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val noteBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EE141922")
    }
    private val noteBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val noteTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5F8FC")
        textSize = 30f
        isFakeBoldText = true
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f
    }

    fun showNodes(list: List<UiNode>) {
        nodes = list
        invalidate()
    }

    fun flashHighlight(node: UiNode) {
        val now = System.currentTimeMillis()
        highlight = node
        highlightUntilMs = now + 1800L
        moveCursorTo(node.bounds.centerX().toFloat(), node.bounds.centerY().toFloat(), ripple = true)
        invalidate()
    }

    fun moveCursorTo(x: Float, y: Float, ripple: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!cursorVisible) {
            cursorStartX = (if (width > 0) width / 2f else x)
            cursorStartY = (if (height > 0) height * 0.25f else y)
        } else {
            val t = ((now - cursorAnimStartMs).toFloat() / cursorAnimDurationMs).coerceIn(0f, 1f)
            val ease = 1f - (1f - t) * (1f - t) * (1f - t)
            cursorStartX += (cursorTargetX - cursorStartX) * ease
            cursorStartY += (cursorTargetY - cursorStartY) * ease
        }
        cursorTargetX = x
        cursorTargetY = y
        cursorAnimStartMs = now
        cursorHideAtMs = now + 3800L
        cursorVisible = true
        if (ripple) {
            annotations.add(OverlayAnnotation("ripple", x, y, radius = 95f, colorHex = "#4B8DF8", createdAtMs = now, ttlMs = 700L))
        }
        invalidate()
    }

    fun addCircle(x: Float, y: Float, radius: Float = 74f, label: String = "", colorHex: String = "#4B8DF8", pinned: Boolean = false) {
        moveCursorTo(x, y, ripple = false)
        annotations.add(OverlayAnnotation("circle", x, y, radius = radius, colorHex = colorHex, text = label, pinned = pinned))
        invalidate()
    }

    fun addArrow(fromX: Float, fromY: Float, toX: Float, toY: Float, label: String = "", colorHex: String = "#2EA075", pinned: Boolean = false) {
        moveCursorTo(toX, toY, ripple = false)
        annotations.add(OverlayAnnotation("arrow", fromX, fromY, x2 = toX, y2 = toY, colorHex = colorHex, text = label, pinned = pinned))
        invalidate()
    }

    fun addNote(x: Float, y: Float, text: String, colorHex: String = "#E09F3E", pinned: Boolean = false) {
        annotations.add(OverlayAnnotation("note", x, y, colorHex = colorHex, text = text.take(44), pinned = pinned, ttlMs = 8000L))
        invalidate()
    }

    fun setHalo(mode: String) {
        haloMode = mode
        haloHideAtMs = if (mode == "done") System.currentTimeMillis() + 1400L else Long.MAX_VALUE
        invalidate()
    }

    fun clearAnnotationsOnly() {
        annotations.clear()
        highlight = null
        cursorVisible = false
        invalidate()
    }

    fun clear() {
        nodes = emptyList()
        annotations.clear()
        highlight = null
        cursorVisible = false
        haloMode = "none"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        var keepAnimating = false

        // 1) Subtle Skydive edge halo while running / waiting approval / done
        if (haloMode != "none") {
            if (haloMode == "done" && now > haloHideAtMs) {
                haloMode = "none"
            } else {
                val baseColor = when (haloMode) {
                    "approval" -> Color.parseColor("#E09F3E")
                    "done" -> Color.parseColor("#2EA075")
                    else -> Color.parseColor("#4B8DF8")
                }
                val pulse = (0.45f + 0.35f * sin(now / 260.0).toFloat()).coerceIn(0.2f, 0.9f)
                haloPaint.color = baseColor
                haloPaint.alpha = (pulse * 190).toInt()
                val pad = 5f
                canvas.drawRoundRect(RectF(pad, pad, width - pad, height - pad), 44f, 44f, haloPaint)
                keepAnimating = true
            }
        }

        // 2) Set-of-Mark numbered control badges
        for (n in nodes) {
            val rf = RectF(n.bounds)
            canvas.drawRoundRect(rf, 10f, 10f, boxPaint)
            val bx = (rf.left + 22f).coerceAtLeast(22f)
            val by = (rf.top + 22f).coerceAtLeast(22f)
            canvas.drawCircle(bx, by, 20f, badgePaint)
            canvas.drawText(n.id.toString(), bx, by + 10f, badgeTextPaint)
        }

        // 3) Active node highlight ring
        highlight?.let { h ->
            if (now <= highlightUntilMs) {
                val alpha = (((highlightUntilMs - now).toFloat() / 1800f).coerceIn(0f, 1f) * 255).toInt()
                ringPaint.color = Color.parseColor("#4B8DF8")
                ringPaint.alpha = alpha
                canvas.drawRoundRect(RectF(h.bounds), 16f, 16f, ringPaint)
                keepAnimating = true
            } else {
                highlight = null
            }
        }

        // 4) Dynamic arrows, circles, ripples, and floating callout notes
        val it = annotations.iterator()
        while (it.hasNext()) {
            val a = it.next()
            val age = now - a.createdAtMs
            if (!a.pinned && age > a.ttlMs) {
                it.remove()
                continue
            }
            val fade = if (a.pinned || age < a.ttlMs - 900L) 1f else ((a.ttlMs - age).toFloat() / 900f).coerceIn(0f, 1f)
            val c = Color.parseColor(a.colorHex)
            when (a.kind) {
                "ripple" -> {
                    val p = (age.toFloat() / a.ttlMs).coerceIn(0f, 1f)
                    val r = 18f + (a.radius * p)
                    ringPaint.color = c
                    ringPaint.alpha = ((1f - p) * 220).toInt()
                    canvas.drawCircle(a.x, a.y, r, ringPaint)
                    keepAnimating = true
                }
                "circle" -> {
                    val pulse = 1f + 0.08f * sin(now / 190.0).toFloat()
                    glowPaint.color = c
                    glowPaint.alpha = (42 * fade).toInt()
                    canvas.drawCircle(a.x, a.y, a.radius * pulse, glowPaint)
                    ringPaint.color = c
                    ringPaint.alpha = (240 * fade).toInt()
                    canvas.drawCircle(a.x, a.y, a.radius * pulse, ringPaint)
                    if (a.text.isNotBlank()) {
                        drawCalloutPill(canvas, a.x, (a.y - a.radius - 30f).coerceAtLeast(120f), a.text, c, fade)
                    }
                    keepAnimating = true
                }
                "arrow" -> {
                    val ctrlX = (a.x + a.x2) / 2f
                    val ctrlY = minOf(a.y, a.y2) - 90f
                    val path = Path().apply {
                        moveTo(a.x, a.y)
                        quadTo(ctrlX, ctrlY, a.x2, a.y2)
                    }
                    arrowPaint.color = c
                    arrowPaint.alpha = (240 * fade).toInt()
                    canvas.drawPath(path, arrowPaint)

                    // Arrowhead aligned to end tangent
                    val angle = atan2((a.y2 - ctrlY).toDouble(), (a.x2 - ctrlX).toDouble())
                    val headLen = 28.0
                    val headPath = Path().apply {
                        moveTo(a.x2, a.y2)
                        lineTo((a.x2 - headLen * cos(angle - 0.5)).toFloat(), (a.y2 - headLen * sin(angle - 0.5)).toFloat())
                        lineTo((a.x2 - headLen * cos(angle + 0.5)).toFloat(), (a.y2 - headLen * sin(angle + 0.5)).toFloat())
                        close()
                    }
                    arrowHeadPaint.color = c
                    arrowHeadPaint.alpha = (255 * fade).toInt()
                    canvas.drawPath(headPath, arrowHeadPaint)
                    if (a.text.isNotBlank()) {
                        drawCalloutPill(canvas, a.x, (a.y - 36f).coerceAtLeast(110f), a.text, c, fade)
                    }
                    keepAnimating = true
                }
                "note" -> {
                    drawCalloutPill(canvas, a.x, a.y, a.text, c, fade)
                    keepAnimating = true
                }
            }
        }

        // 5) Gliding animated AI cursor
        if (cursorVisible) {
            if (now > cursorHideAtMs) {
                cursorVisible = false
            } else {
                val t = ((now - cursorAnimStartMs).toFloat() / cursorAnimDurationMs).coerceIn(0f, 1f)
                val ease = 1f - (1f - t) * (1f - t) * (1f - t)
                val cx = cursorStartX + (cursorTargetX - cursorStartX) * ease
                val cy = cursorStartY + (cursorTargetY - cursorStartY) * ease
                val alpha = if (now < cursorHideAtMs - 600L) 1f else ((cursorHideAtMs - now).toFloat() / 600f).coerceIn(0f, 1f)
                glowPaint.color = Color.parseColor("#4B8DF8")
                glowPaint.alpha = (75 * alpha).toInt()
                canvas.drawCircle(cx, cy, 34f, glowPaint)
                glowPaint.color = Color.parseColor("#4B8DF8")
                glowPaint.alpha = (240 * alpha).toInt()
                canvas.drawCircle(cx, cy, 13f, glowPaint)
                glowPaint.color = Color.WHITE
                glowPaint.alpha = (255 * alpha).toInt()
                canvas.drawCircle(cx, cy, 6f, glowPaint)
                keepAnimating = true
            }
        }

        if (keepAnimating) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawCalloutPill(canvas: Canvas, centerX: Float, centerY: Float, text: String, accentColor: Int, fade: Float) {
        val label = text.take(36)
        val tw = noteTextPaint.measureText(label)
        val padH = 22f
        val padV = 14f
        val halfW = (tw / 2f) + padH
        val clampedX = centerX.coerceIn(halfW + 16f, (width - halfW - 16f).coerceAtLeast(halfW + 16f))
        val rect = RectF(clampedX - halfW, centerY - 26f - padV, clampedX + halfW, centerY + 12f + padV)
        noteBgPaint.alpha = (238 * fade).toInt()
        noteBorderPaint.color = accentColor
        noteBorderPaint.alpha = (255 * fade).toInt()
        noteTextPaint.alpha = (255 * fade).toInt()
        canvas.drawRoundRect(rect, 24f, 24f, noteBgPaint)
        canvas.drawRoundRect(rect, 24f, 24f, noteBorderPaint)
        canvas.drawText(label, clampedX - tw / 2f, centerY + 6f, noteTextPaint)
    }
}
