package com.skylocal.s24

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

data class ScreenAnalysisResult(
    val appPkg: String,
    val explanation: String,
    val rawText: String,
    val usedVisionModel: Boolean,
    val usedOcr: Boolean
)

/**
 * Live Screen Vision & Analysis engine:
 * 1. Captures real screen pixels via Android 11+ AccessibilityService.takeScreenshot() (no popup!)
 * 2. Runs on-device ML Kit OCR to read images, charts, PDFs, thumbnails & non-accessible text
 * 3. Extracts structured Accessibility text (redacting passwords & blocking banking apps)
 * 4. Sends real JPEG image to a multimodal VLM when PC Ollama (qwen3-vl) / Vision API is configured,
 *    or analyzes OCR + UI text completely offline with on-device Qwen2.5 3B/1.5B!
 */
object ScreenVision {

    @Volatile var lastScreenText: String = ""

    suspend fun ocrBitmap(bitmap: Bitmap): String = suspendCancellableCoroutine { cont ->
        try {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result.text?.trim().orEmpty())
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("")
                }
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume("")
        }
    }

    suspend fun captureAndAnalyze(
        context: Context,
        svc: SkyAccessibilityService?,
        prefs: Prefs,
        userQuestion: String = "Explain clearly what is on this screen and highlight the most important details or actions."
    ): ScreenAnalysisResult {
        if (svc == null) {
            return ScreenAnalysisResult(
                appPkg = "",
                explanation = "Enable Screen Control (Accessibility) in SkyLocal so I can see and analyze your screen.",
                rawText = "",
                usedVisionModel = false,
                usedOcr = false
            )
        }

        val pkg = svc.currentPackage
        if (pkg.isNotEmpty() && SkyAccessibilityService.isSensitivePackage(pkg)) {
            return ScreenAnalysisResult(
                appPkg = pkg,
                explanation = "Screen reading is paused inside sensitive banking/password apps ($pkg) for your protection.",
                rawText = "",
                usedVisionModel = false,
                usedOcr = false
            )
        }

        val uiText = svc.readAllScreenText(3800)
        val bmp = svc.captureScreenBitmap()
        val ocrText = if (bmp != null) ocrBitmap(bmp) else ""

        // Build clean combined screen transcript (OCR catches images/charts/PDFs that UI tree misses!)
        val combined = buildString {
            if (uiText.isNotBlank()) append("UI TEXT:\n").append(uiText.take(2200)).append("\n\n")
            if (ocrText.isNotBlank() && ocrText != uiText) append("OCR FROM PIXELS:\n").append(ocrText.take(2200))
        }.trim()
        lastScreenText = (ocrText.ifBlank { uiText }).take(4500)

        // Real multimodal Vision VLM path when optional PC Ollama (qwen3-vl) or OpenAI-compat vision server is active
        val canRemoteVision = prefs.visionEnabled &&
            (prefs.provider == "ollama" || prefs.provider == "openai_compat") &&
            prefs.ollamaUrl.isNotBlank() && bmp != null
        if (canRemoteVision && bmp != null) {
            val jpegB64 = encodeScaledJpegBase64(bmp, maxWidth = 1024, quality = 78)
            bmp.recycle()
            val vlmRes = LocalBrainClient.analyzeScreenWithVision(
                prefs = prefs,
                appPkg = pkg,
                question = userQuestion,
                ocrHint = combined.take(1500),
                jpegBase64 = jpegB64
            )
            val txt = vlmRes.getOrNull()?.trim().orEmpty()
            if (txt.isNotBlank()) {
                return ScreenAnalysisResult(pkg, txt.take(1100), lastScreenText, usedVisionModel = true, usedOcr = ocrText.isNotBlank())
            }
        } else {
            bmp?.recycle()
        }

        if (combined.isBlank()) {
            return ScreenAnalysisResult(
                appPkg = pkg,
                explanation = "Screen appears blank or protected (DRM/secure screen blocks capture).",
                rawText = "",
                usedVisionModel = false,
                usedOcr = false
            )
        }

        // Offline standalone S24 path: Qwen2.5 3B/1.5B analyzes structured UI + ML Kit OCR text!
        val hasLocalBrain = OnDeviceBrain.hasModel(context)
        val canRemoteText = (prefs.provider == "ollama" || prefs.provider == "openai_compat") && prefs.ollamaUrl.isNotBlank()
        if (hasLocalBrain || canRemoteText) {
            val sys = """You are SkyLocal's screen analyst on a Samsung Galaxy S24.
Given the CURRENT APP and text extracted from the screen pixels (OCR) + UI controls, answer the user's question clearly in 3 to 5 concise sentences.
Identify the app/page, key facts/numbers/messages/buttons, and suggest the best next action if helpful. Never invent text not present on screen."""
            val prompt = "APP: ${pkg.ifBlank { "unknown" }}\nUSER QUESTION: $userQuestion\n\n$combined"
            val aiRes = LocalBrainClient.analyzeTextPrompt(context, prefs, sys, prompt, maxTokens = 240)
            val txt = aiRes.getOrNull()?.trim().orEmpty()
            if (txt.length >= 16) {
                return ScreenAnalysisResult(pkg, txt.take(1100), lastScreenText, usedVisionModel = false, usedOcr = ocrText.isNotBlank())
            }
        }

        // Instant zero-model fallback so screen reading works even before downloading a GGUF!
        val fallback = "App: ${pkg.substringAfterLast('.').ifBlank { "Screen" }}\n" +
            lastScreenText.take(650)
        return ScreenAnalysisResult(pkg, fallback, lastScreenText, usedVisionModel = false, usedOcr = ocrText.isNotBlank())
    }

    private fun encodeScaledJpegBase64(bmp: Bitmap, maxWidth: Int, quality: Int): String {
        val scaled = if (bmp.width > maxWidth) {
            val ratio = maxWidth.toFloat() / bmp.width.toFloat()
            Bitmap.createScaledBitmap(bmp, maxWidth, (bmp.height * ratio).toInt().coerceAtLeast(1), true)
        } else {
            bmp
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== bmp) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
