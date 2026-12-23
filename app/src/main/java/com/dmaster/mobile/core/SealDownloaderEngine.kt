package com.dmaster.mobile.core

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

data class SealDownloadResult(
    val fileName: String,
    val sizeBytes: Long,
    val savedUri: Uri?,
    val savedPath: String
)

/**
 * Seal-powered extractor/downloader bridge for sites supported by yt-dlp.
 *
 * Downloads into a temporary app-specific folder, merges with FFmpeg if needed,
 * and saves the final video into Movies/<subfolder>/ via MediaStore so it appears
 * immediately in the Gallery and Dmaster's Videos screen.
 */
object SealDownloaderEngine {
    private val initMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var initializationError: String? = null

    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        if (initialized) return@withContext
        initMutex.withLock {
            if (initialized) return@withLock
            try {
                val appContext = context.applicationContext
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                Aria2c.getInstance().init(appContext)
                initialized = true
                initializationError = null
            } catch (t: Throwable) {
                initializationError = t.message ?: t.javaClass.simpleName
                throw t
            }
        }
    }

    suspend fun downloadBest(
        context: Context,
        url: String,
        subfolder: String = "Dmaster",
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): SealDownloadResult = withContext(Dispatchers.IO) {
        if (!initialized) {
            initialize(context)
        }
        check(initialized) {
            initializationError?.let { "yt-dlp initialization failed: $it" }
                ?: "Downloader is still initializing. Try again in a moment."
        }

        val appContext = context.applicationContext
        val outputDir = File(
            appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appContext.filesDir,
            "Dmaster-tmp"
        ).apply { mkdirs() }

        val existing = outputDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val request = YoutubeDLRequest(url).apply {
            addOption("-f", "bestvideo*+bestaudio/best")
            addOption("--merge-output-format", "mp4")
            addOption("--no-playlist")
            addOption("--newline")
            addOption("--no-warnings")
            addOption("-o", File(outputDir, "%(title).180B [%(id)s].%(ext)s").absolutePath)
        }

        val response = YoutubeDL.getInstance().execute(
            request,
            "dmaster-seal-${url.hashCode()}"
        ) { progress, _, line ->
            onProgress(progress.coerceIn(0f, 100f) / 100f, line)
        }

        val newest = outputDir.listFiles()
            ?.filter { it.isFile && it.length() > 0L && it.name !in existing }
            ?.maxByOrNull { it.lastModified() }

        checkNotNull(newest) {
            val detail = response.out.trim()
            if (detail.isNotBlank()) detail else "yt-dlp finished but no output file was found."
        }

        val fileName = newest.name
        val sizeBytes = newest.length()
        val mime = when (newest.extension.lowercase()) {
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }

        val saved = runCatching {
            MediaMuxerHelper.saveToGallery(
                context = appContext,
                sourceFile = newest,
                displayName = fileName,
                mimeType = mime,
                subfolder = subfolder
            )
        }.getOrNull()

        if (saved != null) {
            runCatching { newest.delete() }
            SealDownloadResult(
                fileName = fileName,
                sizeBytes = sizeBytes,
                savedUri = saved.first,
                savedPath = saved.second
            )
        } else {
            val fallbackDir = File(
                appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appContext.filesDir,
                "Dmaster"
            ).apply { mkdirs() }
            val fallbackFile = File(fallbackDir, fileName)
            newest.copyTo(fallbackFile, overwrite = true)
            runCatching { newest.delete() }
            SealDownloadResult(
                fileName = fileName,
                sizeBytes = sizeBytes,
                savedUri = null,
                savedPath = fallbackFile.absolutePath
            )
        }
    }

    fun isReady(): Boolean = initialized
}
