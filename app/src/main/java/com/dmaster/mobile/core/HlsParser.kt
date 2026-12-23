package com.dmaster.mobile.core

import com.dmaster.mobile.model.Formatters
import java.net.URI

object HlsParser {

    data class Variant(
        val url: String,
        val width: Int,
        val height: Int,
        val label: String,
        val bandwidth: Long,
        val frameRate: Int,
        val codecs: String
    )

    data class KeyInfo(
        val encrypted: Boolean = false,
        val supported: Boolean = true,
        val method: String = "NONE",
        val uri: String? = null,
        val ivHex: String? = null
    )

    data class Segment(
        val index: Int,
        val sequence: Long,
        val url: String,
        val duration: Double,
        val mapUrl: String? = null,
        val key: KeyInfo? = null
    )

    sealed class Playlist {
        data class Master(
            val url: String,
            val variants: List<Variant>,
            val subtitleUrl: String? = null
        ) : Playlist()
        data class Media(
            val url: String,
            val isLive: Boolean,
            val hasEndList: Boolean,
            val targetDurationSec: Double,
            val totalDurationSec: Double,
            val isFmp4: Boolean,
            val drmProtected: Boolean,
            val drmMethod: String,
            val segments: List<Segment>
        ) : Playlist()
    }

    fun parse(text: String, baseUrl: String): Playlist {
        val lines = text.removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        require(lines.isNotEmpty() && lines[0].startsWith("#EXTM3U")) {
            "Not a valid M3U8 playlist"
        }

        val isMaster = lines.any {
            it.startsWith("#EXT-X-STREAM-INF") || it.startsWith("#EXT-X-I-FRAME-STREAM-INF")
        }
        return if (isMaster) parseMaster(lines, baseUrl) else parseMedia(lines, baseUrl)
    }

    private fun parseMaster(lines: List<String>, baseUrl: String): Playlist.Master {
        val variants = mutableListOf<Variant>()
        var firstSubtitleUrl: String? = null
        var pending: Map<String, String>? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA:")) {
                val attrs = parseAttributes(line.removePrefix("#EXT-X-MEDIA:"))
                if (attrs["TYPE"].equals("SUBTITLES", true) && !attrs["URI"].isNullOrBlank() && firstSubtitleUrl == null) {
                    firstSubtitleUrl = resolveUrl(attrs["URI"]!!, baseUrl)
                }
                continue
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pending = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
                continue
            }
            if (line.startsWith("#")) continue
            val attrs = pending ?: continue
            pending = null

            val uri = resolveUrl(line, baseUrl)
            var width = 0
            var height = 0
            attrs["RESOLUTION"]?.let { res ->
                val m = Regex("^(\\d+)x(\\d+)$").find(res.trim())
                if (m != null) {
                    width = m.groupValues[1].toIntOrNull() ?: 0
                    height = m.groupValues[2].toIntOrNull() ?: 0
                }
            }
            val bw = attrs["BANDWIDTH"]?.toLongOrNull()
                ?: attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                ?: 0L
            val fps = attrs["FRAME-RATE"]?.toDoubleOrNull()?.toInt() ?: 0
            val codecs = attrs["CODECS"].orEmpty()
            val label = Formatters.formatQualityLabel(width, height, bw)
            variants.add(Variant(uri, width, height, label, bw, fps, codecs))
        }

        val unique = variants
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<Variant> { it.width.toLong() * it.height.toLong() }
                    .thenByDescending { it.bandwidth }
            )
        return Playlist.Master(baseUrl, unique, firstSubtitleUrl)
    }

    private fun parseMedia(lines: List<String>, baseUrl: String): Playlist.Media {
        val segments = mutableListOf<Segment>()
        var hasEndList = false
        var playlistType = ""
        var targetDuration = 6.0
        var seq = 0L
        var pendingDur = 0.0
        var totalDur = 0.0
        var currentMapUrl: String? = null
        var currentKey = KeyInfo()
        var isFmp4 = false
        var drmProtected = false
        var drmMethod = ""

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-TARGETDURATION:") -> {
                    targetDuration = line.removePrefix("#EXT-X-TARGETDURATION:").toDoubleOrNull() ?: 6.0
                }
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    seq = line.removePrefix("#EXT-X-MEDIA-SEQUENCE:").toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-PLAYLIST-TYPE:") -> {
                    playlistType = line.removePrefix("#EXT-X-PLAYLIST-TYPE:").trim().uppercase()
                }
                line == "#EXT-X-ENDLIST" -> hasEndList = true
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-MAP:"))
                    attrs["URI"]?.let {
                        currentMapUrl = resolveUrl(it, baseUrl)
                        isFmp4 = true
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-KEY:"))
                    val method = (attrs["METHOD"] ?: "NONE").uppercase()
                    val fmt = (attrs["KEYFORMAT"] ?: "identity").lowercase()
                    when {
                        method == "NONE" -> currentKey = KeyInfo()
                        method == "AES-128" && (fmt.isEmpty() || fmt == "identity") -> {
                            currentKey = KeyInfo(
                                encrypted = true,
                                supported = true,
                                method = "AES-128",
                                uri = attrs["URI"]?.let { resolveUrl(it, baseUrl) },
                                ivHex = attrs["IV"]
                            )
                        }
                        else -> {
                            drmProtected = true
                            drmMethod = method
                            currentKey = KeyInfo(encrypted = true, supported = false, method = method)
                        }
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    val durStr = line.removePrefix("#EXTINF:").substringBefore(',')
                    pendingDur = durStr.toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#") -> Unit
                else -> {
                    val segUrl = resolveUrl(line, baseUrl)
                    if (!isFmp4 && Regex("\\.(m4s|m4f|mp4|cmfv|cmfa)(?:[?#]|$)", RegexOption.IGNORE_CASE).containsMatchIn(segUrl)) {
                        isFmp4 = true
                    }
                    segments.add(
                        Segment(
                            index = segments.size,
                            sequence = seq++,
                            url = segUrl,
                            duration = pendingDur,
                            mapUrl = currentMapUrl,
                            key = if (currentKey.encrypted) currentKey else null
                        )
                    )
                    totalDur += pendingDur
                    pendingDur = 0.0
                }
            }
        }

        val isLive = !hasEndList && playlistType != "VOD"
        return Playlist.Media(
            url = baseUrl,
            isLive = isLive,
            hasEndList = hasEndList,
            targetDurationSec = targetDuration,
            totalDurationSec = totalDur,
            isFmp4 = isFmp4,
            drmProtected = drmProtected,
            drmMethod = drmMethod,
            segments = segments
        )
    }

    fun parseAttributes(raw: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val re = Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,]*)""")
        for (m in re.findAll(raw)) {
            val k = m.groupValues[1]
            val v = if (m.groups[3] != null) m.groupValues[3] else m.groupValues[2]
            map[k] = v
        }
        return map
    }

    fun resolveUrl(uri: String, baseUrl: String): String = try {
        URI(baseUrl).resolve(uri).toString()
    } catch (_: Exception) {
        uri
    }

    fun deriveIv(ivHex: String?, sequence: Long): ByteArray {
        val iv = ByteArray(16)
        if (!ivHex.isNullOrBlank()) {
            val clean = ivHex.trim().removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            for (i in 0 until 16) {
                iv[i] = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
            }
            return iv
        }
        var seq = sequence.coerceAtLeast(0L)
        for (i in 15 downTo 8) {
            iv[i] = (seq and 0xFFL).toByte()
            seq = seq ushr 8
        }
        return iv
    }
}
