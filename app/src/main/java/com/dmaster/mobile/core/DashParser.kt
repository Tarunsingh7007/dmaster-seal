package com.dmaster.mobile.core

import com.dmaster.mobile.model.Formatters

object DashParser {

    data class Track(
        val url: String,
        val width: Int,
        val height: Int,
        val bandwidth: Long,
        val codec: String,
        val frameRate: Int,
        val qualityLabel: String
    )

    data class Result(
        val videoTracks: List<Track>,
        val audioTracks: List<Track>
    )

    private fun decodeXml(str: String): String = str
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    private fun parseAttrs(raw: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val re = Regex("""([A-Za-z0-9_:-]+)\s*=\s*"([^"]*)"""")
        for (m in re.findAll(raw)) {
            out[m.groupValues[1]] = decodeXml(m.groupValues[2])
        }
        return out
    }

    private fun friendlyCodec(raw: String): String {
        val c = raw.lowercase()
        return when {
            c.startsWith("avc1") || c.startsWith("avc3") -> "H.264"
            c.startsWith("vp09") || c == "vp9" -> "VP9"
            c.startsWith("av01") || c == "av1" -> "AV1"
            c.startsWith("hvc1") || c.startsWith("hev1") -> "HEVC"
            c.startsWith("mp4a") -> "AAC"
            c.startsWith("opus") -> "OPUS"
            else -> raw.substringBefore('.').uppercase()
        }
    }

    private fun codecRank(codec: String): Int = when (codec) {
        "H.264" -> 3
        "VP9" -> 2
        "HEVC" -> 1
        else -> 0
    }

    fun parse(xml: String): Result {
        if (!xml.contains("<MPD", ignoreCase = true)) return Result(emptyList(), emptyList())

        val videos = mutableListOf<Track>()
        val audios = mutableListOf<Track>()

        val adaptRe = Regex("""<AdaptationSet\b([^>]*)>([\s\S]*?)</AdaptationSet>""", RegexOption.IGNORE_CASE)
        val repRe = Regex("""<Representation\b([^>]*)>([\s\S]*?)</Representation>""", RegexOption.IGNORE_CASE)
        val baseUrlRe = Regex("""<BaseURL[^>]*>([\s\S]*?)</BaseURL>""", RegexOption.IGNORE_CASE)

        for (am in adaptRe.findAll(xml)) {
            val aAttrs = parseAttrs(am.groupValues[1])
            val aMime = aAttrs["mimeType"].orEmpty().lowercase()
            val aType = aAttrs["contentType"].orEmpty().lowercase()

            for (rm in repRe.findAll(am.groupValues[2])) {
                val rAttrs = parseAttrs(rm.groupValues[1])
                val baseMatch = baseUrlRe.find(rm.groupValues[2]) ?: continue
                val cleanUrl = MediaResolver.cleanMediaUrl(decodeXml(baseMatch.groupValues[1].trim()))
                if (!cleanUrl.startsWith("http", ignoreCase = true)) continue

                val mime = (rAttrs["mimeType"] ?: aMime).lowercase()
                val rawCodec = rAttrs["codecs"] ?: aAttrs["codecs"].orEmpty()
                val codec = friendlyCodec(rawCodec)
                val bw = rAttrs["bandwidth"]?.toLongOrNull() ?: 0L
                val w = (rAttrs["width"] ?: aAttrs["width"])?.toIntOrNull() ?: 0
                val h = (rAttrs["height"] ?: aAttrs["height"])?.toIntOrNull() ?: 0
                val fpsRaw = rAttrs["frameRate"] ?: aAttrs["frameRate"].orEmpty()
                val fps = if ('/' in fpsRaw) {
                    val parts = fpsRaw.split('/')
                    val n = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                    val d = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                    if (d > 0) (n / d).toInt() else 0
                } else {
                    fpsRaw.toDoubleOrNull()?.toInt() ?: 0
                }

                val isVideo = aType == "video" || mime.startsWith("video/") || (w > 0 && h > 0)
                val isAudio = !isVideo && (aType == "audio" || mime.startsWith("audio/") || Regex("^mp4a|opus", RegexOption.IGNORE_CASE).containsMatchIn(rawCodec))

                if (isVideo) {
                    videos.add(
                        Track(
                            url = cleanUrl,
                            width = w,
                            height = h,
                            bandwidth = bw,
                            codec = codec,
                            frameRate = fps,
                            qualityLabel = Formatters.formatQualityLabel(w, h, bw)
                        )
                    )
                } else if (isAudio) {
                    audios.add(
                        Track(
                            url = cleanUrl,
                            width = 0,
                            height = 0,
                            bandwidth = bw,
                            codec = codec,
                            frameRate = 0,
                            qualityLabel = "Audio"
                        )
                    )
                }
            }
        }

        val uniqueVideos = videos
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<Track> { it.width.toLong() * it.height.toLong() }
                    .thenByDescending { codecRank(it.codec) }
                    .thenByDescending { it.bandwidth }
            )

        val uniqueAudios = audios
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<Track> { if (it.codec == "AAC") 1 else 0 }
                    .thenByDescending { it.bandwidth }
            )

        return Result(uniqueVideos, uniqueAudios)
    }
}
