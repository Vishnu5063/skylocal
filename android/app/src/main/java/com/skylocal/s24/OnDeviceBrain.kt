package com.skylocal.s24

import android.content.Context
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class OnDeviceModelSpec(
    val id: String,
    val label: String,
    val filename: String,
    val sizeLabel: String,
    val url: String
)

object OnDeviceBrain {

    val CATALOG = listOf(
        OnDeviceModelSpec(
            id = "qwen2.5-1.5b",
            label = "Qwen2.5 1.5B (Best for S24)",
            filename = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            sizeLabel = "1.04 GB",
            url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf"
        ),
        OnDeviceModelSpec(
            id = "qwen2.5-0.5b",
            label = "Qwen2.5 0.5B (Ultra Fast / Tab S9 FE)",
            filename = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            sizeLabel = "468 MB",
            url = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"
        )
    )

    private val mutex = Mutex()
    private var loadedHandle: Any? = null
    private var loadedPath: String? = null

    fun modelsDir(context: Context): File {
        val dir = File(context.getExternalFilesDir("models") ?: File(context.filesDir, "models"), "")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listDownloaded(context: Context): List<File> {
        val files = mutableListOf<File>()
        modelsDir(context).listFiles()?.filter { it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 50_000_000L }?.let {
            files.addAll(it)
        }
        return files.sortedByDescending { it.length() }
    }

    fun hasModel(context: Context): Boolean = listDownloaded(context).isNotEmpty()

    fun activeModelFile(context: Context): File? {
        val prefs = Prefs(context)
        val preferred = prefs.localModelPath
        if (preferred.isNotBlank()) {
            val f = File(preferred)
            if (f.exists() && f.length() > 50_000_000L) return f
        }
        return listDownloaded(context).firstOrNull()
    }

    suspend fun downloadModel(
        context: Context,
        spec: OnDeviceModelSpec,
        onProgress: (percent: Int, downloadedMb: Long, totalMb: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val dest = File(modelsDir(context), spec.filename)
            if (dest.exists() && dest.length() > 200_000_000L) {
                Prefs(context).localModelPath = dest.absolutePath
                return@withContext Result.success(dest)
            }
            val tmp = File(modelsDir(context), "${spec.filename}.part")

            var conn = (URL(spec.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 30000
            }
            conn.connect()
            // Follow manual cross-protocol redirects if HuggingFace redirects to CDN
            var redirects = 0
            while (conn.responseCode in listOf(301, 302, 303, 307, 308) && redirects < 6) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                conn = (URL(loc).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                conn.connect()
                redirects++
            }
            if (conn.responseCode !in 200..299) {
                val code = conn.responseCode
                conn.disconnect()
                return@withContext Result.failure(IllegalStateException("Download HTTP $code"))
            }

            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct, downloaded / (1024 * 1024), total / (1024 * 1024))
                        }
                    }
                }
            }
            conn.disconnect()
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            Prefs(context).localModelPath = dest.absolutePath
            Result.success(dest)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ensureLoaded(context: Context): Result<Any> = mutex.withLock {
        val file = activeModelFile(context)
            ?: return@withLock Result.failure(IllegalStateException("No on-device model downloaded yet. Tap Download Brain in SkyLocal."))
        if (loadedHandle != null && loadedPath == file.absolutePath) {
            return@withLock Result.success(loadedHandle!!)
        }
        return@withLock try {
            releaseInternal()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            val model = Llama.loadModel(
                modelPath = file.absolutePath,
                config = LlamaConfig(contextSize = 2048, threads = threads)
            )
            loadedHandle = model
            loadedPath = file.absolutePath
            Result.success(model)
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("Failed to load model: ${e.message}"))
        }
    }

    suspend fun complete(
        context: Context,
        prompt: String,
        systemPrompt: String,
        maxTokens: Int = 220
    ): Result<String> {
        val loaded = ensureLoaded(context).getOrElse { return Result.failure(it) }
        return try {
            @Suppress("UNCHECKED_CAST")
            val result = Llama.complete(
                loaded as dev.ffmpegkit.llama.LlamaModel,
                prompt = prompt,
                systemPrompt = systemPrompt,
                maxTokens = maxTokens
            )
            Result.success(result.text.trim())
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("On-device inference error: ${e.message}"))
        }
    }

    private fun releaseInternal() {
        val cur = loadedHandle ?: return
        try {
            Llama.releaseModel(cur as dev.ffmpegkit.llama.LlamaModel)
        } catch (_: Throwable) {}
        loadedHandle = null
        loadedPath = null
    }
}
