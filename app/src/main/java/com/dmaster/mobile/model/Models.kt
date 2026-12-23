package com.dmaster.mobile.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class StreamKind {
    DIRECT,
    HLS,
    MUX,
    AUDIO
}

enum class DownloadStatus {
    PREPARING,
    DOWNLOADING,
    RECORDING,
    MERGING,
    COMPLETED,
    FAILED,
    CANCELLED
}

enum class FilenameTemplate(val label: String) {
    TITLE_QUALITY("Title + Quality"),
    TITLE_ONLY("Title only"),
    DATE_TITLE("Date + Title")
}

data class MediaQuality(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val audioUrl: String? = null,
    val kind: StreamKind,
    val label: String,           // e.g. "1080p", "720p", "540p", "LIVE", "M4A"
    val width: Int = 0,
    val height: Int = 0,
    val bandwidth: Long = 0,
    val codec: String = "",
    val frameRate: Int = 0,
    val sizeBytes: Long = 0,
    val isLive: Boolean = false,
    val isFmp4: Boolean = false,
    val isProgressive: Boolean = false,
    val subtitleUrl: String? = null
) {
    val isCombinedVideoAudio: Boolean
        get() = kind != StreamKind.AUDIO && (isProgressive || !audioUrl.isNullOrBlank() || kind == StreamKind.HLS)

    val resolutionText: String
        get() = if (width > 0 && height > 0) "${width}×${height}" else ""

    val qualityArea: Long
        get() {
            if (width > 0 && height > 0) return width.toLong() * height.toLong()
            val u = label.uppercase()
            return when {
                "4K" in u || "2160" in u -> 3840L * 2160L
                "1440" in u -> 2560L * 1440L
                "1080" in u -> 1920L * 1080L
                "720" in u -> 1280L * 720L
                "540" in u -> 960L * 540L
                "480" in u -> 854L * 480L
                "360" in u -> 640L * 360L
                "240" in u -> 426L * 240L
                else -> 0L
            }
        }
}

data class ResolvedMedia(
    val id: String = UUID.randomUUID().toString(),
    val sourcePageUrl: String,
    val title: String,
    val host: String,
    val thumbnailUrl: String = "",
    val subtitleUrl: String = "",
    val durationSec: Double = 0.0,
    val isLive: Boolean = false,
    val qualities: List<MediaQuality> = emptyList(),
    val detectedAt: Long = System.currentTimeMillis()
) {
    /** Highest available video quality (first non-audio entry, always sorted highest -> lowest). */
    val bestQuality: MediaQuality?
        get() = qualities.firstOrNull { it.kind != StreamKind.AUDIO } ?: qualities.firstOrNull()

    /** Select preferred quality matching user setting (falls back to highest available). */
    fun pickPreferred(preferred: String): MediaQuality? {
        val videoList = qualities.filter { it.kind != StreamKind.AUDIO }
        if (videoList.isEmpty()) return qualities.firstOrNull()
        if (preferred.isBlank() || preferred.equals("Highest", true)) return videoList.first()
        return videoList.firstOrNull { it.label.equals(preferred, true) }
            ?: videoList.firstOrNull { it.height > 0 && "${it.height}p" == preferred }
            ?: videoList.first()
    }
}

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val audioUrl: String? = null,
    val subtitleUrl: String? = null,
    val pageUrl: String = "",
    val kind: StreamKind,
    val qualityLabel: String,
    val thumbnailUrl: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val isLive: Boolean = false,
    val durationSec: Double = 0.0,
    val status: DownloadStatus = DownloadStatus.PREPARING,
    val percent: Int = 0,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val completedSegments: Int = 0,
    val totalSegments: Int = 0,
    val speedBytesPerSec: Long = 0,
    val savedUri: String = "",
    val savedPath: String = "",
    val error: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

data class AppSettings(
    /** Clicking the hovering Dmaster logo once immediately downloads highest quality. */
    val oneTapHighestQuality: Boolean = false,
    /** Auto-show hovering logo only while Instagram is open. */
    val autoShowOverInstagramOnly: Boolean = true,
    /** Subfolder inside Movies/ (or Music/ for audio, Pictures/ for thumbnails). */
    val subfolder: String = "Dmaster",
    /** Preferred default quality ("Highest", "1080p", "720p", "480p", "360p"). */
    val preferredQuality: String = "Highest",
    /** Filename naming template (Seal-inspired). */
    val filenameTemplate: FilenameTemplate = FilenameTemplate.TITLE_QUALITY,
    /** Save video cover thumbnail into Pictures/<subfolder>/. */
    val saveThumbnail: Boolean = false,
    /** Save HLS/web subtitles (.vtt) when available. */
    val downloadSubtitles: Boolean = false,
    /** Multi-connection parallel range downloads for large direct MP4s (aria2c-style). */
    val parallelConnections: Int = 4,
    /** Number of parallel HLS segment downloads (2..8). */
    val hlsConcurrency: Int = 4,
    /** Restrict downloads to Wi-Fi only. */
    val wifiOnly: Boolean = false,
    /** Send page Referer header for CDN compatibility. */
    val sendReferer: Boolean = true,
    /** Material You dynamic color theme on Android 12+. */
    val dynamicColor: Boolean = false,
    /** Dark theme toggle. */
    val darkTheme: Boolean = false
)

object Formatters {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "—"
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var idx = 0
        while (v >= 1024.0 && idx < units.lastIndex) {
            v /= 1024.0
            idx++
        }
        return if (idx == 0 || v >= 100) "${v.toInt()} ${units[idx]}" else String.format("%.1f %s", v, units[idx])
    }

    fun formatDuration(seconds: Double): String {
        if (seconds <= 0) return ""
        val total = seconds.toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    fun formatQualityLabel(width: Int, height: Int, bandwidth: Long): String {
        val minDim = if (width > 0 && height > 0) minOf(width, height) else maxOf(width, height)
        return when {
            minDim >= 2160 || maxOf(width, height) >= 3840 -> "4K"
            minDim >= 1440 -> "1440p"
            minDim >= 1080 -> "1080p"
            minDim >= 720 -> "720p"
            minDim >= 540 -> "540p"
            minDim >= 480 -> "480p"
            minDim >= 360 -> "360p"
            minDim >= 240 -> "240p"
            bandwidth >= 1_000_000 -> String.format("%.1f Mbps", bandwidth / 1_000_000.0)
            bandwidth >= 1_000 -> "${bandwidth / 1_000} Kbps"
            else -> "Best"
        }
    }

    fun sanitizeFilename(name: String, fallback: String = "dmaster-video"): String {
        val cleaned = name
            .replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1F]"), " ")
            .replace(Regex("\\.+$"), "")
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\s+\\."), ".")
            .trim()
            .take(90)
        return cleaned.ifEmpty { fallback }
    }

    fun buildOutputName(title: String, quality: String, template: FilenameTemplate): String {
        val datePrefix = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val raw = when (template) {
            FilenameTemplate.TITLE_ONLY -> title
            FilenameTemplate.DATE_TITLE -> "$datePrefix $title"
            FilenameTemplate.TITLE_QUALITY ->
                if (quality.isNotBlank() && quality !in setOf("Best", "MP4", "Auto")) "$title $quality" else title
        }
        return sanitizeFilename(raw)
    }
}
