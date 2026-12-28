package com.skylocal.s24

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

data class LocalDoc(
    val name: String,
    val path: String,
    val uri: Uri,
    val sizeKb: Long,
    val ext: String,
    val modifiedMs: Long
)

data class DocSummaryResult(
    val name: String,
    val summary: String,
    val charsRead: Int,
    val usedOcr: Boolean,
    val usedAi: Boolean
)

/**
 * On-device Document & PDF Studio:
 * - Finds DOCX, PDF, DOC, XLSX, PPTX, TXT across Downloads, Documents, WhatsApp & Telegram
 * - Opens files cleanly with FileProvider
 * - Extracts text from PDFs (PDFBox + PdfRenderer/ML Kit OCR fallback for scanned PDFs!) & DOCX (pure ZIP+XML)
 * - Summarizes documents using on-device Qwen2.5 (or extractive fallback if no model yet)
 * - Merges 2+ PDFs into a real combined PDF saved in Downloads/SkyLocal
 * - Prepares safe Email/Share forwarding intents with FileProvider attachments
 */
object DocumentTools {

    @Volatile private var initialized = false
    @Volatile var lastDoc: LocalDoc? = null
    @Volatile var lastSummary: String = ""
    @Volatile var lastResults: List<LocalDoc> = emptyList()

    fun ensureInit(context: Context) {
        if (!initialized) {
            try {
                PDFBoxResourceLoader.init(context.applicationContext)
                initialized = true
            } catch (_: Exception) {}
        }
    }

    fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    }

    fun getDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme == "file") return uri.lastPathSegment ?: "document"
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "document")
        } catch (_: Exception) {
            uri.lastPathSegment?.substringAfterLast('/') ?: "document"
        }
    }

    private fun normalizeName(s: String): String {
        return s.lowercase(Locale.US).replace(Regex("[_\\-.]+"), " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun matchesQuery(filename: String, rawQuery: String): Boolean {
        if (rawQuery.isBlank()) return true
        val normFile = normalizeName(filename)
        val normFileCompact = normFile.replace(" ", "")
        val normQ = normalizeName(rawQuery)
        if (normFile.contains(normQ) || normFileCompact.contains(normQ.replace(" ", ""))) return true
        val tokens = normQ.split(" ").filter { it.length >= 2 }
        return tokens.isNotEmpty() && tokens.all { normFile.contains(it) || normFileCompact.contains(it) }
    }

    /** Voice-first multi-PDF lookup: finds best matching PDF for each spoken name (e.g. ["resume", "marksheet"]). */
    fun findNamedPdfs(context: Context, names: List<String>): List<LocalDoc> {
        val picked = mutableListOf<LocalDoc>()
        val usedPaths = mutableSetOf<String>()
        for (raw in names) {
            val cleaned = raw.replace(Regex("\\b(pdf|pdfs|file|my|the)\\b", RegexOption.IGNORE_CASE), "").trim()
            if (cleaned.isEmpty()) continue
            val match = findFiles(context, cleaned, setOf("pdf")).firstOrNull { it.path !in usedPaths }
            if (match != null) {
                usedPaths.add(match.path)
                picked.add(match)
            }
        }
        return picked
    }

    fun findFiles(
        context: Context,
        query: String = "",
        extensions: Set<String> = emptySet()
    ): List<LocalDoc> {
        val q = query.trim().lowercase(Locale.US)
        val wantExts = extensions.map { it.lowercase(Locale.US).trimStart('.') }.toSet()
        val found = LinkedHashMap<String, LocalDoc>()

        fun maybeAdd(file: File) {
            if (!file.exists() || !file.isFile) return
            val name = file.name
            val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
            if (wantExts.isNotEmpty() && ext !in wantExts) return
            if (!matchesQuery(name, q)) return
            val key = file.absolutePath
            if (found.containsKey(key)) return
            val uri = try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (_: Exception) {
                Uri.fromFile(file)
            }
            found[key] = LocalDoc(
                name = name,
                path = file.absolutePath,
                uri = uri,
                sizeKb = (file.length() / 1024L).coerceAtLeast(1L),
                ext = ext,
                modifiedMs = file.lastModified()
            )
        }

        // 1) MediaStore.Files query (fast, covers indexed Downloads/Documents/etc.)
        try {
            val proj = arrayOf(
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED
            )
            context.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                proj,
                null,
                null,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val dataIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                var scanned = 0
                while (cursor.moveToNext() && scanned < 2500) {
                    scanned++
                    if (dataIdx >= 0) {
                        val p = cursor.getString(dataIdx) ?: continue
                        maybeAdd(File(p))
                        if (found.size >= 40) break
                    }
                }
            }
        } catch (_: Exception) {}

        // 2) Direct walk of common user folders (catches WhatsApp, Telegram & SkyLocal merged PDFs!)
        val roots = mutableListOf<File>()
        try { roots.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)) } catch (_: Exception) {}
        try { roots.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)) } catch (_: Exception) {}
        try {
            val extRoot = Environment.getExternalStorageDirectory()
            roots.add(File(extRoot, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"))
            roots.add(File(extRoot, "WhatsApp/Media/WhatsApp Documents"))
            roots.add(File(extRoot, "Telegram/Telegram Documents"))
        } catch (_: Exception) {}
        context.getExternalFilesDir("documents")?.let { roots.add(it) }

        fun walk(dir: File, depth: Int) {
            if (depth > 4 || !dir.exists() || !dir.isDirectory || found.size >= 60) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.isFile) maybeAdd(c)
                else if (c.isDirectory && !c.name.startsWith(".")) walk(c, depth + 1)
                if (found.size >= 60) break
            }
        }
        roots.forEach { walk(it, 0) }

        val sorted = found.values.sortedByDescending { it.modifiedMs }.take(25)
        lastResults = sorted
        if (sorted.isNotEmpty()) lastDoc = sorted.first()
        return sorted
    }

    fun openDoc(context: Context, doc: LocalDoc): String {
        return try {
            val mime = mimeForExt(doc.ext)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(doc.uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            lastDoc = doc
            "Opened ${doc.name}"
        } catch (e: Exception) {
            "No viewer app for .${doc.ext} (${e.message})"
        }
    }

    fun openUri(context: Context, uri: Uri, nameHint: String = "document.pdf"): String {
        val ext = nameHint.substringAfterLast('.', "pdf").lowercase(Locale.US)
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeForExt(ext))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened $nameHint"
        } catch (e: Exception) {
            "Could not open $nameHint: ${e.message}"
        }
    }

    fun shareOrEmailDoc(
        context: Context,
        doc: LocalDoc,
        emailTo: String? = null,
        subject: String? = null,
        body: String? = null
    ): String {
        return try {
            val mime = mimeForExt(doc.ext)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, doc.uri)
                putExtra(Intent.EXTRA_SUBJECT, subject ?: doc.name)
                if (!body.isNullOrBlank()) putExtra(Intent.EXTRA_TEXT, body)
                if (!emailTo.isNullOrBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(emailTo.trim()))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(intent, "Send ${doc.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            "Opened share sheet for ${doc.name}"
        } catch (e: Exception) {
            "Share failed: ${e.message}"
        }
    }

    suspend fun mergePdfs(context: Context, uris: List<Uri>): Result<LocalDoc> = withContext(Dispatchers.IO) {
        if (uris.size < 2) {
            return@withContext Result.failure(IllegalArgumentException("Select at least 2 PDF files to merge."))
        }
        ensureInit(context)
        val tempInputs = mutableListOf<File>()
        try {
            val merger = PDFMergerUtility()
            val outDir = try {
                val dl = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SkyLocal")
                if (dl.exists() || dl.mkdirs()) dl else (context.getExternalFilesDir("documents") ?: context.filesDir)
            } catch (_: Exception) {
                context.getExternalFilesDir("documents") ?: context.filesDir
            }
            if (!outDir.exists()) outDir.mkdirs()

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(outDir, "merged_$stamp.pdf")

            uris.forEachIndexed { idx, uri ->
                val tmp = File(context.cacheDir, "merge_in_${idx}_${System.currentTimeMillis()}.pdf")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("Could not read PDF #${idx + 1}")
                tempInputs.add(tmp)
                merger.addSource(tmp)
            }

            merger.destinationFileName = outFile.absolutePath
            merger.mergeDocuments(com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly())

            val outUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val doc = LocalDoc(
                name = outFile.name,
                path = outFile.absolutePath,
                uri = outUri,
                sizeKb = (outFile.length() / 1024L).coerceAtLeast(1L),
                ext = "pdf",
                modifiedMs = outFile.lastModified()
            )
            lastDoc = doc
            Result.success(doc)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("PDF merge failed: ${e.message}"))
        } finally {
            tempInputs.forEach { try { it.delete() } catch (_: Exception) {} }
        }
    }

    suspend fun summarizeDocument(
        context: Context,
        prefs: Prefs,
        docName: String,
        uri: Uri
    ): Result<DocSummaryResult> = withContext(Dispatchers.IO) {
        ensureInit(context)
        val ext = docName.substringAfterLast('.', "").lowercase(Locale.US)
        var usedOcr = false
        val extracted = try {
            when (ext) {
                "pdf" -> {
                    val t = extractPdfText(context, uri)
                    if (t.length < 40) {
                        usedOcr = true
                        ocrScannedPdf(context, uri)
                    } else t
                }
                "docx" -> context.contentResolver.openInputStream(uri)?.use { extractDocxText(it) }.orEmpty()
                else -> context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty().take(12_000)
            }
        } catch (e: Exception) {
            return@withContext Result.failure(IllegalStateException("Could not read $docName: ${e.message}"))
        }

        val clean = extracted.replace(Regex("\\s+"), " ").trim()
        if (clean.length < 12) {
            return@withContext Result.failure(IllegalStateException("No readable text found inside $docName."))
        }

        val promptText = clean.take(4200)
        val hasLocalBrain = OnDeviceBrain.hasModel(context)
        val canRemote = (prefs.provider == "ollama" || prefs.provider == "openai_compat") && prefs.ollamaUrl.isNotBlank()
        if (hasLocalBrain || canRemote) {
            val sys = """You are SkyLocal's document analyst.
Summarize this document clearly in 3 to 5 bullet points covering the main purpose, key numbers/dates/names, and any required actions. Be exact and do not invent details."""
            val aiRes = LocalBrainClient.analyzeTextPrompt(
                context = context,
                prefs = prefs,
                systemPrompt = sys,
                userPrompt = "DOCUMENT: $docName\n\nTEXT:\n$promptText",
                maxTokens = 260
            )
            val txt = aiRes.getOrNull()?.trim().orEmpty()
            if (txt.length >= 25) {
                val outTxt = txt.take(1200)
                lastSummary = outTxt
                return@withContext Result.success(
                    DocSummaryResult(docName, outTxt, clean.length, usedOcr, usedAi = true)
                )
            }
        }

        // Instant extractive summary fallback (works even before downloading Qwen2.5!)
        val words = clean.split(" ").size
        val sentences = clean.split(Regex("(?<=[.!?])\\s+")).filter { it.length > 25 }
        val preview = if (sentences.isNotEmpty()) {
            sentences.take(4).joinToString("\n• ", prefix = "• ")
        } else {
            clean.take(450)
        }
        val summary = "($words words${if (usedOcr) ", OCR scanned" else ""})\n$preview".take(1100)
        lastSummary = summary
        Result.success(DocSummaryResult(docName, summary, clean.length, usedOcr, usedAi = false))
    }

    private fun extractPdfText(context: Context, uri: Uri): String {
        val stream = context.contentResolver.openInputStream(uri) ?: return ""
        return stream.use { input ->
            PDDocument.load(input).use { doc ->
                val stripper = PDFTextStripper().apply {
                    startPage = 1
                    endPage = minOf(doc.numberOfPages, 12)
                }
                stripper.getText(doc).orEmpty().take(12_000)
            }
        }
    }

    private suspend fun ocrScannedPdf(context: Context, uri: Uri): String {
        val tmp = File(context.cacheDir, "ocr_scan_${System.currentTimeMillis()}.pdf")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            } ?: return ""
            val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(pfd)
            val sb = StringBuilder()
            val pages = minOf(renderer.pageCount, 4)
            for (i in 0 until pages) {
                val page = renderer.openPage(i)
                val bmp = Bitmap.createBitmap(
                    (page.width * 1.5f).toInt().coerceAtMost(1400),
                    (page.height * 1.5f).toInt().coerceAtMost(1900),
                    Bitmap.Config.ARGB_8888
                )
                bmp.eraseColor(android.graphics.Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
                val text = ScreenVision.ocrBitmap(bmp)
                bmp.recycle()
                if (text.isNotBlank()) sb.append(text).append('\n')
            }
            renderer.close()
            pfd.close()
            sb.toString().take(10_000)
        } catch (_: Exception) {
            ""
        } finally {
            try { tmp.delete() } catch (_: Exception) {}
        }
    }

    /** Pure-Kotlin DOCX text extractor (ZIP + word/document.xml) — zero heavy POI bloat! */
    private fun extractDocxText(input: InputStream): String {
        val sb = StringBuilder()
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name.equals("word/document.xml", ignoreCase = true)) {
                    val factory = XmlPullParserFactory.newInstance()
                    val parser = factory.newPullParser()
                    parser.setInput(zip, "UTF-8")
                    var event = parser.eventType
                    var inText = false
                    while (event != XmlPullParser.END_DOCUMENT && sb.length < 12_000) {
                        when (event) {
                            XmlPullParser.START_TAG -> {
                                val tag = parser.name
                                if (tag == "t" || tag.endsWith(":t")) inText = true
                                if (tag == "br" || tag.endsWith(":br") || tag == "tab" || tag.endsWith(":tab")) sb.append(' ')
                            }
                            XmlPullParser.TEXT -> if (inText) sb.append(parser.text)
                            XmlPullParser.END_TAG -> {
                                val tag = parser.name
                                if (tag == "t" || tag.endsWith(":t")) inText = false
                                if (tag == "p" || tag.endsWith(":p")) sb.append('\n')
                            }
                        }
                        event = parser.next()
                    }
                    break
                }
                entry = zip.nextEntry
            }
        }
        return sb.toString()
    }

    private fun mimeForExt(ext: String): String {
        return when (ext.lowercase(Locale.US)) {
            "pdf" -> "application/pdf"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "txt", "md", "csv" -> "text/plain"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase(Locale.US)) ?: "*/*"
        }
    }
}
