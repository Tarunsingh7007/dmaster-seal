package com.dmaster.mobile.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsDownloader(
    private val playlistUrl: String,
    private val referer: String? = null,
    private val concurrency: Int = 4,
    private val liveMode: Boolean = false
) {
    private val stopAndSaveFlag = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val keyCache = ConcurrentHashMap<String, ByteArray>()

    data class Progress(
        val status: String, // downloading | recording | merging
        val isLive: Boolean,
        val percent: Int,
        val completedSegments: Int,
        val totalSegments: Int,
        val downloadedBytes: Long,
        val durationSec: Double,
        val speedBytesPerSec: Long
    )

    data class Output(
        val file: File,
        val extension: String,
        val mimeType: String,
        val durationSec: Double
    )

    fun requestStopAndSave() {
        stopAndSaveFlag.set(true)
    }

    fun requestCancel() {
        cancelFlag.set(true)
    }

    suspend fun downloadToFile(
        workDir: File,
        onProgress: (Progress) -> Unit
    ): Output? = withContext(Dispatchers.IO) {
        workDir.mkdirs()
        val startedAt = System.currentTimeMillis()
        var playlist = fetchPlaylist(playlistUrl)

        if (playlist is HlsParser.Playlist.Master) {
            val best = playlist.variants.firstOrNull()
                ?: throw IllegalStateException("Master playlist has no streams.")
            playlist = fetchPlaylist(best.url)
        }

        val media = playlist as HlsParser.Playlist.Media
        if (media.drmProtected) {
            throw UnsupportedOperationException(
                "This stream uses DRM protection (${media.drmMethod}) and cannot be downloaded."
            )
        }

        val isLive = liveMode || media.isLive
        val ext = if (media.isFmp4) "mp4" else "ts"
        val mime = if (media.isFmp4) "video/mp4" else "video/mp2t"
        val outFile = File(workDir, "merged_${System.currentTimeMillis()}.$ext")

        if (isLive) {
            downloadLive(media, outFile, startedAt, onProgress)
        } else {
            downloadVod(media, workDir, outFile, startedAt, onProgress)
        }

        if (cancelFlag.get()) {
            outFile.delete()
            return@withContext null
        }

        Output(
            file = outFile,
            extension = ext,
            mimeType = mime,
            durationSec = media.totalDurationSec
        )
    }

    private suspend fun downloadVod(
        media: HlsParser.Playlist.Media,
        workDir: File,
        outFile: File,
        startedAt: Long,
        onProgress: (Progress) -> Unit
    ) = withContext(Dispatchers.IO) {
        val segs = media.segments
        if (segs.isEmpty()) throw IllegalStateException("Playlist contains no segments.")

        val segFiles = Array<File?>(segs.size) { null }
        val completed = AtomicInteger(0)
        val bytes = AtomicLong(0L)
        val sem = Semaphore(concurrency.coerceIn(2, 8))

        val jobs = segs.mapIndexed { idx, seg ->
            async {
                sem.withPermit {
                    if (cancelFlag.get()) return@withPermit
                    val data = fetchAndDecryptSegment(seg)
                    val f = File(workDir, "seg_%05d.bin".format(idx))
                    f.writeBytes(data)
                    segFiles[idx] = f

                    val done = completed.incrementAndGet()
                    val totalB = bytes.addAndGet(data.size.toLong())
                    val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000.0).coerceAtLeast(0.25)
                    onProgress(
                        Progress(
                            status = "downloading",
                            isLive = false,
                            percent = ((done * 95) / segs.size).coerceIn(0, 95),
                            completedSegments = done,
                            totalSegments = segs.size,
                            downloadedBytes = totalB,
                            durationSec = media.totalDurationSec,
                            speedBytesPerSec = (totalB / elapsedSec).toLong()
                        )
                    )
                }
            }
        }
        jobs.awaitAll()

        if (cancelFlag.get()) {
            segFiles.forEach { it?.delete() }
            return@withContext
        }

        onProgress(
            Progress(
                status = "merging",
                isLive = false,
                percent = 97,
                completedSegments = completed.get(),
                totalSegments = segs.size,
                downloadedBytes = bytes.get(),
                durationSec = media.totalDurationSec,
                speedBytesPerSec = 0L
            )
        )

        val writtenMaps = mutableSetOf<String>()
        FileOutputStream(outFile).use { out ->
            for (i in segs.indices) {
                val seg = segs[i]
                val segFile = segFiles[i] ?: continue
                seg.mapUrl?.let { mapUrl ->
                    if (writtenMaps.add(mapUrl)) {
                        out.write(fetchBytes(mapUrl))
                    }
                }
                segFile.inputStream().use { it.copyTo(out) }
                segFile.delete()
            }
        }
    }

    private suspend fun downloadLive(
        initial: HlsParser.Playlist.Media,
        outFile: File,
        startedAt: Long,
        onProgress: (Progress) -> Unit
    ) = withContext(Dispatchers.IO) {
        val seen = mutableSetOf<String>()
        val writtenMaps = mutableSetOf<String>()
        var current = initial
        var firstPoll = true
        var captured = 0
        var totalBytes = 0L
        var durationSec = 0.0

        FileOutputStream(outFile).use { out ->
            while (!cancelFlag.get() && !stopAndSaveFlag.get()) {
                if (!firstPoll) {
                    val p = fetchPlaylist(playlistUrl)
                    if (p is HlsParser.Playlist.Media) current = p
                }
                firstPoll = false

                var segs = current.segments
                if (captured == 0 && segs.size > 3 && current.isLive) {
                    segs.dropLast(3).forEach { seen.add("${it.sequence}|${it.url}") }
                    segs = segs.takeLast(3)
                }

                for (seg in segs) {
                    if (cancelFlag.get() || stopAndSaveFlag.get()) break
                    val key = "${seg.sequence}|${seg.url}"
                    if (!seen.add(key)) continue

                    seg.mapUrl?.let { mapUrl ->
                        if (writtenMaps.add(mapUrl)) {
                            out.write(fetchBytes(mapUrl))
                        }
                    }

                    val data = fetchAndDecryptSegment(seg)
                    out.write(data)
                    captured++
                    totalBytes += data.size.toLong()
                    durationSec += seg.duration
                    val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000.0).coerceAtLeast(0.25)

                    onProgress(
                        Progress(
                            status = "recording",
                            isLive = true,
                            percent = 0,
                            completedSegments = captured,
                            totalSegments = 0,
                            downloadedBytes = totalBytes,
                            durationSec = durationSec,
                            speedBytesPerSec = (totalBytes / elapsedSec).toLong()
                        )
                    )
                }

                if (current.hasEndList || stopAndSaveFlag.get() || cancelFlag.get()) break
                val waitMs = ((current.targetDurationSec * 500).toLong()).coerceIn(1200L, 4000L)
                delay(waitMs)
            }
        }
    }

    private fun fetchPlaylist(url: String): HlsParser.Playlist {
        val text = String(fetchBytes(url), Charsets.UTF_8)
        return HlsParser.parse(text, url)
    }

    private fun fetchAndDecryptSegment(seg: HlsParser.Segment): ByteArray {
        val raw = fetchBytes(seg.url)
        val key = seg.key ?: return raw
        if (!key.supported || key.uri.isNullOrBlank()) {
            throw UnsupportedOperationException("Unsupported encryption (${key.method})")
        }
        val keyBytes = keyCache.getOrPut(key.uri) { fetchBytes(key.uri) }
        val iv = HlsParser.deriveIv(key.ivHex, seg.sequence)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(raw)
    }

    private fun fetchBytes(url: String): ByteArray {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            if (cancelFlag.get()) throw CancellationException("Cancelled")
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 25_000
                if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                return conn.inputStream.use { it.readBytes() }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) Thread.sleep(500L * (attempt + 1))
            } finally {
                conn.disconnect()
            }
        }
        throw lastError ?: IllegalStateException("Failed to fetch $url")
    }
}
