package com.dmaster.mobile.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.dmaster.mobile.DmasterApp
import com.dmaster.mobile.R
import com.dmaster.mobile.core.HlsDownloader
import com.dmaster.mobile.core.MediaMuxerHelper
import com.dmaster.mobile.model.DownloadStatus
import com.dmaster.mobile.model.DownloadTask
import com.dmaster.mobile.model.Formatters
import com.dmaster.mobile.model.MediaQuality
import com.dmaster.mobile.model.ResolvedMedia
import com.dmaster.mobile.model.StreamKind
import com.dmaster.mobile.ui.DownloadsActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeHls = ConcurrentHashMap<String, HlsDownloader>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY

        when (action) {
            ACTION_START -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                val task = DmasterApp.instance.downloads.getTask(taskId) ?: return START_NOT_STICKY
                startForegroundCompat(buildNotification(task.id, "Preparing download…", task.title, 0, true))
                launchTask(task)
            }
            ACTION_CANCEL -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                activeHls[taskId]?.requestCancel()
                activeJobs[taskId]?.cancel()
                DmasterApp.instance.downloads.updateTask(taskId) {
                    it.copy(status = DownloadStatus.CANCELLED)
                }
                maybeStopSelf()
            }
            ACTION_STOP_AND_SAVE -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                activeHls[taskId]?.requestStopAndSave()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun launchTask(task: DownloadTask) {
        val repo = DmasterApp.instance.downloads
        val settings = DmasterApp.instance.settings.current

        if (settings.wifiOnly && !isOnWifi()) {
            repo.updateTask(task.id) {
                it.copy(status = DownloadStatus.FAILED, error = "Wi-Fi Only mode is ON in Settings.")
            }
            maybeStopSelf()
            return
        }

        val job = scope.launch {
            val workDir = File(cacheDir, "dm_${task.id}").apply { mkdirs() }
            try {
                val outputFile: File
                val ext: String
                val mime: String
                var duration = task.durationSec
                val referer = if (settings.sendReferer) task.pageUrl.ifBlank { null } else null

                when (task.kind) {
                    StreamKind.DIRECT -> {
                        outputFile = File(workDir, "video.mp4")
                        ext = "mp4"
                        mime = "video/mp4"
                        downloadFileFast(task.url, outputFile, referer, workDir, settings.parallelConnections) { loaded, total, speed ->
                            val pct = if (total > 0) ((loaded * 98) / total).toInt().coerceIn(0, 98) else 0
                            repo.updateTask(task.id) {
                                it.copy(
                                    status = DownloadStatus.DOWNLOADING,
                                    percent = pct,
                                    downloadedBytes = loaded,
                                    totalBytes = total,
                                    speedBytesPerSec = speed
                                )
                            }
                            updateNotification(task.id, task.title, "${Formatters.formatBytes(loaded)} • $pct%", pct, total <= 0)
                        }
                    }

                    StreamKind.AUDIO -> {
                        // Download audio source (either standalone AAC/M4A track or full MP4 -> extract audio losslessly)
                        val srcAudioUrl = task.audioUrl?.ifBlank { null } ?: task.url
                        val rawFile = File(workDir, "audio_src.mp4")
                        downloadFileFast(srcAudioUrl, rawFile, referer, workDir, settings.parallelConnections) { loaded, total, speed ->
                            val pct = if (total > 0) ((loaded * 92) / total).toInt().coerceIn(0, 92) else 0
                            repo.updateTask(task.id) {
                                it.copy(
                                    status = DownloadStatus.DOWNLOADING,
                                    percent = pct,
                                    downloadedBytes = loaded,
                                    totalBytes = total,
                                    speedBytesPerSec = speed
                                )
                            }
                            updateNotification(task.id, task.title, "Extracting Audio (M4A)… $pct%", pct, total <= 0)
                        }
                        repo.updateTask(task.id) { it.copy(status = DownloadStatus.MERGING, percent = 96) }
                        val m4aFile = File(workDir, "audio.m4a")
                        try {
                            MediaMuxerHelper.extractAudioToM4a(rawFile, m4aFile)
                            outputFile = m4aFile
                        } catch (_: Exception) {
                            outputFile = rawFile
                        }
                        ext = "m4a"
                        mime = "audio/mp4"
                    }

                    StreamKind.MUX -> {
                        val audioUrl = task.audioUrl
                            ?: throw IllegalStateException("Missing paired audio track URL.")
                        val vFile = File(workDir, "v.mp4")
                        val aFile = File(workDir, "a.m4a")

                        var vLoaded = 0L
                        var vTotal = 0L
                        var aLoaded = 0L
                        var aTotal = 0L
                        val startMs = System.currentTimeMillis()

                        val pushMuxProgress = {
                            val loaded = vLoaded + aLoaded
                            val total = vTotal + aTotal
                            val elapsed = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.25)
                            val pct = if (total > 0) ((loaded * 92) / total).toInt().coerceIn(0, 92) else 0
                            repo.updateTask(task.id) {
                                it.copy(
                                    status = DownloadStatus.DOWNLOADING,
                                    percent = pct,
                                    downloadedBytes = loaded,
                                    totalBytes = total,
                                    speedBytesPerSec = (loaded / elapsed).toLong()
                                )
                            }
                            updateNotification(task.id, task.title, "Downloading Video + Audio… $pct%", pct, total <= 0)
                        }

                        val vJob = async {
                            downloadFileSingle(task.url, vFile, referer) { l, t, _ ->
                                vLoaded = l
                                vTotal = t
                                pushMuxProgress()
                            }
                        }
                        val aJob = async {
                            downloadFileSingle(audioUrl, aFile, referer) { l, t, _ ->
                                aLoaded = l
                                aTotal = t
                                pushMuxProgress()
                            }
                        }
                        vJob.await()
                        aJob.await()

                        repo.updateTask(task.id) { it.copy(status = DownloadStatus.MERGING, percent = 95) }
                        updateNotification(task.id, task.title, "Combining Video + Audio…", 95, true)

                        outputFile = File(workDir, "combined.mp4")
                        MediaMuxerHelper.muxVideoAndAudio(vFile, aFile, outputFile)
                        ext = "mp4"
                        mime = "video/mp4"
                    }

                    StreamKind.HLS -> {
                        val hls = HlsDownloader(
                            playlistUrl = task.url,
                            referer = referer,
                            concurrency = settings.hlsConcurrency,
                            liveMode = task.isLive
                        )
                        activeHls[task.id] = hls
                        val out = hls.downloadToFile(workDir) { p ->
                            val st = when (p.status) {
                                "recording" -> DownloadStatus.RECORDING
                                "merging" -> DownloadStatus.MERGING
                                else -> DownloadStatus.DOWNLOADING
                            }
                            repo.updateTask(task.id) {
                                it.copy(
                                    status = st,
                                    isLive = p.isLive,
                                    percent = p.percent,
                                    completedSegments = p.completedSegments,
                                    totalSegments = p.totalSegments,
                                    downloadedBytes = p.downloadedBytes,
                                    durationSec = p.durationSec,
                                    speedBytesPerSec = p.speedBytesPerSec
                                )
                            }
                            val text = if (p.isLive) {
                                "Recording live • ${Formatters.formatDuration(p.durationSec)}"
                            } else {
                                "${p.completedSegments}/${p.totalSegments} segs • ${p.percent}%"
                            }
                            updateNotification(task.id, task.title, text, p.percent, p.isLive)
                        } ?: throw CancellationException("Cancelled")
                        outputFile = out.file
                        ext = out.extension
                        mime = out.mimeType
                        duration = out.durationSec
                    }
                }

                // Seal-style custom filename template
                val baseName = Formatters.buildOutputName(
                    task.title,
                    task.qualityLabel,
                    settings.filenameTemplate
                )
                val fileName = "$baseName.$ext"

                val (savedUri, savedPath) = MediaMuxerHelper.saveToGallery(
                    context = this@DownloadService,
                    sourceFile = outputFile,
                    displayName = fileName,
                    mimeType = mime,
                    subfolder = settings.subfolder
                )

                // Optional Seal feature: Save thumbnail alongside video in Pictures/<subfolder>/
                if (settings.saveThumbnail && task.thumbnailUrl.startsWith("http")) {
                    runCatching {
                        val imgBytes = fetchSmallBytes(task.thumbnailUrl)
                        if (imgBytes != null && imgBytes.isNotEmpty()) {
                            MediaMuxerHelper.saveThumbnail(
                                this@DownloadService,
                                imgBytes,
                                "$baseName.jpg",
                                settings.subfolder
                            )
                        }
                    }
                }

                // Optional Seal feature: Save subtitle (.vtt) alongside video in Download/<subfolder>/
                if (settings.downloadSubtitles && !task.subtitleUrl.isNullOrBlank()) {
                    runCatching {
                        val subBytes = fetchSmallBytes(task.subtitleUrl)
                        if (subBytes != null && subBytes.isNotEmpty()) {
                            MediaMuxerHelper.saveSubtitle(
                                this@DownloadService,
                                subBytes,
                                "$baseName.vtt",
                                settings.subfolder
                            )
                        }
                    }
                }

                repo.updateTask(task.id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        percent = 100,
                        downloadedBytes = outputFile.length(),
                        totalBytes = outputFile.length(),
                        durationSec = duration,
                        savedUri = savedUri.toString(),
                        savedPath = savedPath
                    )
                }
                showCompleteNotification(task.title, savedPath)
            } catch (_: CancellationException) {
                repo.updateTask(task.id) { it.copy(status = DownloadStatus.CANCELLED) }
            } catch (e: Exception) {
                repo.updateTask(task.id) {
                    it.copy(
                        status = DownloadStatus.FAILED,
                        error = e.message ?: "Download failed"
                    )
                }
            } finally {
                activeJobs.remove(task.id)
                activeHls.remove(task.id)
                workDir.deleteRecursively()
                maybeStopSelf()
            }
        }
        activeJobs[task.id] = job
    }

    /**
     * Multi-connection parallel byte-range downloader (aria2c-style speed boost) for large direct
     * MP4 files (> 2 MB) when the server supports Accept-Ranges: bytes. Falls back cleanly to
     * single-stream download otherwise.
     */
    private suspend fun downloadFileFast(
        url: String,
        dest: File,
        referer: String?,
        workDir: File,
        connections: Int,
        onProgress: (loaded: Long, total: Long, speed: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val conns = connections.coerceIn(1, 8)
        if (conns <= 1) {
            downloadFileSingle(url, dest, referer, onProgress)
            return@withContext
        }

        val probe = runCatching {
            val c = openGet(url, referer, isHead = true)
            try {
                val ok = c.responseCode in 200..299
                val len = if (ok) c.contentLengthLong else -1L
                val acceptRanges = c.getHeaderField("Accept-Ranges").orEmpty()
                if (ok && len > 2L * 1024L * 1024L && acceptRanges.contains("bytes", true)) len else -1L
            } finally {
                c.disconnect()
            }
        }.getOrDefault(-1L)

        if (probe <= 0L) {
            downloadFileSingle(url, dest, referer, onProgress)
            return@withContext
        }

        val chunkSize = (probe + conns - 1) / conns
        val downloaded = AtomicLong(0L)
        val start = System.currentTimeMillis()
        val lastEmit = AtomicLong(0L)
        val partFiles = Array(conns) { i -> File(workDir, "part_$i.bin") }

        val jobs = (0 until conns).map { idx ->
            val rangeStart = idx * chunkSize
            val rangeEnd = minOf(probe - 1, rangeStart + chunkSize - 1)
            async {
                val c = openGet(url, referer, isHead = false).apply {
                    setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
                }
                try {
                    if (c.responseCode != HttpURLConnection.HTTP_PARTIAL && c.responseCode != HttpURLConnection.HTTP_OK) {
                        throw IllegalStateException("Range HTTP ${c.responseCode}")
                    }
                    val buf = ByteArray(32 * 1024)
                    c.inputStream.use { inp ->
                        FileOutputStream(partFiles[idx]).use { out ->
                            while (true) {
                                val r = inp.read(buf)
                                if (r == -1) break
                                out.write(buf, 0, r)
                                val cur = downloaded.addAndGet(r.toLong())
                                val now = System.currentTimeMillis()
                                val prev = lastEmit.get()
                                if (now - prev >= 250L && lastEmit.compareAndSet(prev, now)) {
                                    val elapsed = ((now - start) / 1000.0).coerceAtLeast(0.25)
                                    onProgress(cur, probe, (cur / elapsed).toLong())
                                }
                            }
                        }
                    }
                } finally {
                    c.disconnect()
                }
            }
        }

        try {
            jobs.awaitAll()
            FileOutputStream(dest).use { out ->
                for (part in partFiles) {
                    if (!part.exists()) continue
                    part.inputStream().use { it.copyTo(out, 64 * 1024) }
                    part.delete()
                }
            }
            val elapsed = ((System.currentTimeMillis() - start) / 1000.0).coerceAtLeast(0.25)
            onProgress(dest.length(), probe, (dest.length() / elapsed).toLong())
        } catch (_: Exception) {
            partFiles.forEach { it.delete() }
            downloadFileSingle(url, dest, referer, onProgress)
        }
    }

    private suspend fun downloadFileSingle(
        url: String,
        dest: File,
        referer: String?,
        onProgress: (loaded: Long, total: Long, speed: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val conn = openGet(url, referer, isHead = false)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Server returned HTTP $code")
            }
            val total = conn.contentLengthLong.coerceAtLeast(0L)
            val start = System.currentTimeMillis()
            var loaded = 0L
            var lastEmit = 0L
            val buf = ByteArray(32 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        loaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 250L) {
                            lastEmit = now
                            val elapsed = ((now - start) / 1000.0).coerceAtLeast(0.25)
                            onProgress(loaded, total, (loaded / elapsed).toLong())
                        }
                    }
                }
            }
            val elapsed = ((System.currentTimeMillis() - start) / 1000.0).coerceAtLeast(0.25)
            onProgress(loaded, total.coerceAtLeast(loaded), (loaded / elapsed).toLong())
        } finally {
            conn.disconnect()
        }
    }

    private fun openGet(url: String, referer: String?, isHead: Boolean): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = if (isHead) "HEAD" else "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
    }

    private fun fetchSmallBytes(url: String): ByteArray? {
        val conn = openGet(url, null, isHead = false)
        return try {
            if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun buildNotification(
        taskId: String,
        title: String,
        content: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, DownloadsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = PendingIntent.getService(
            this,
            taskId.hashCode(),
            Intent(this, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_TASK_ID, taskId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, DmasterApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, indeterminate)
            .build()
    }

    private fun updateNotification(taskId: String, title: String, content: String, progress: Int, indeterminate: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(taskId, title, content, progress, indeterminate))
    }

    private fun showCompleteNotification(title: String, savedPath: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, DownloadsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, DmasterApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Saved: $title")
            .setContentText(savedPath)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(System.currentTimeMillis().toInt(), notif)
    }

    private fun maybeStopSelf() {
        if (activeJobs.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4102
        const val ACTION_START = "com.dmaster.mobile.ACTION_START_DOWNLOAD"
        const val ACTION_CANCEL = "com.dmaster.mobile.ACTION_CANCEL_DOWNLOAD"
        const val ACTION_STOP_AND_SAVE = "com.dmaster.mobile.ACTION_STOP_AND_SAVE"
        const val EXTRA_TASK_ID = "task_id"

        fun enqueue(context: Context, media: ResolvedMedia, quality: MediaQuality): DownloadTask {
            val task = DownloadTask(
                title = media.title,
                url = quality.url,
                audioUrl = quality.audioUrl,
                subtitleUrl = quality.subtitleUrl ?: media.subtitleUrl.ifBlank { null },
                pageUrl = media.sourcePageUrl,
                kind = quality.kind,
                qualityLabel = quality.label,
                thumbnailUrl = media.thumbnailUrl,
                width = quality.width,
                height = quality.height,
                isLive = quality.isLive || media.isLive,
                durationSec = media.durationSec,
                status = DownloadStatus.PREPARING
            )
            DmasterApp.instance.downloads.addTask(task)

            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK_ID, task.id)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return task
        }

        fun retry(context: Context, old: DownloadTask): DownloadTask {
            val task = old.copy(
                id = java.util.UUID.randomUUID().toString(),
                status = DownloadStatus.PREPARING,
                percent = 0,
                downloadedBytes = 0L,
                error = "",
                createdAt = System.currentTimeMillis()
            )
            DmasterApp.instance.downloads.addTask(task)
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK_ID, task.id)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return task
        }

        fun cancel(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_TASK_ID, taskId)
            }
            context.startService(intent)
        }

        fun stopAndSave(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_STOP_AND_SAVE
                putExtra(EXTRA_TASK_ID, taskId)
            }
            context.startService(intent)
        }
    }
}
