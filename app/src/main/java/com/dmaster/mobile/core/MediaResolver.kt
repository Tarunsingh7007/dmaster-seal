package com.dmaster.mobile.core

import com.dmaster.mobile.model.Formatters
import com.dmaster.mobile.model.MediaQuality
import com.dmaster.mobile.model.ResolvedMedia
import com.dmaster.mobile.model.StreamKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

object MediaResolver {

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val DIRECT_EXTS = setOf("mp4", "webm", "mov", "m4v", "mkv", "ogv", "flv")

    fun extractFirstUrl(text: String): String? {
        val m = Regex("""https?://[^\s<>"')]+""").find(text)
        return m?.value?.trimEnd('.', ',', ';', '!')
    }

    fun isYouTubeUrl(url: String): Boolean {
        val h = hostOf(url)
        return h == "youtube.com" || h.endsWith(".youtube.com") || h == "youtu.be"
    }

    fun isInstagramUrl(url: String): Boolean {
        val h = hostOf(url)
        return h == "instagram.com" || h.endsWith(".instagram.com") || h == "instagr.am"
    }

    fun hostOf(url: String): String = try {
        URI(url).host.orEmpty().lowercase().removePrefix("www.")
    } catch (_: Exception) {
        ""
    }

    fun cleanMediaUrl(url: String): String {
        return try {
            val uri = URI(url)
            val query = uri.rawQuery ?: return url
            val kept = query.split('&')
                .filter { param ->
                    val k = param.substringBefore('=').lowercase()
                    k != "bytestart" && k != "byteend" && k != "range"
                }
            if (kept.size == query.split('&').size) return url
            URI(uri.scheme, uri.authority, uri.path, kept.joinToString("&").ifEmpty { null }, uri.fragment).toString()
        } catch (_: Exception) {
            url
        }
    }

    private fun extOf(url: String): String {
        val path = try { URI(url).path.orEmpty() } catch (_: Exception) { url.substringBefore('?') }
        val seg = path.substringAfterLast('/')
        return if ('.' in seg) seg.substringAfterLast('.').lowercase() else ""
    }

    private fun extractInstagramShortcode(url: String): String? {
        val m = Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(url)
        return m?.groupValues?.get(1)
    }

    private fun fetchText(url: String, referer: String? = null): Pair<String, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", DESKTOP_UA)
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            setRequestProperty("Sec-Fetch-Dest", "document")
            setRequestProperty("Sec-Fetch-Mode", "navigate")
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Server returned HTTP $code")
            }
            val finalUrl = conn.url?.toString() ?: url
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return finalUrl to body
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Resolve a URL (direct MP4/WebM, HLS/M3U8, or public Instagram/web page) into
     * a ResolvedMedia object with Video+Audio qualities sorted strictly HIGHEST -> LOWEST.
     */
    suspend fun resolve(rawUrl: String): Result<ResolvedMedia> = withContext(Dispatchers.IO) {
        runCatching {
            val cleaned = cleanMediaUrl(rawUrl.trim())
            require(cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                "Please provide a valid http/https video link."
            }
            if (isYouTubeUrl(cleaned)) {
                throw UnsupportedOperationException(
                    "YouTube isn't supported in Dmaster. Use YouTube's built-in Download button or YouTube Studio for your own videos."
                )
            }

            val ext = extOf(cleaned)
            val host = hostOf(cleaned)

            // 1) Direct HLS / M3U8 playlist
            if (ext == "m3u8" || ext == "m3u" || cleaned.contains(".m3u8", ignoreCase = true)) {
                return@runCatching resolveHls(cleaned, host, cleaned, "", "")
            }

            // 2) Direct video file (MP4, WebM, MOV, ...)
            if (ext in DIRECT_EXTS) {
                val label = extractQualityHint(cleaned).ifBlank { ext.uppercase() }
                return@runCatching ResolvedMedia(
                    sourcePageUrl = cleaned,
                    title = deriveTitle(cleaned, host),
                    host = host,
                    qualities = listOf(
                        MediaQuality(
                            url = cleaned,
                            kind = StreamKind.DIRECT,
                            label = label,
                            isProgressive = true
                        )
                    )
                )
            }

            // 3) For public Instagram links, also try the official public /embed/captioned/ page
            //    (which avoids heavy JS shell pages and exposes public video_url / thumbnail cleanly).
            val isIg = isInstagramUrl(cleaned)
            var finalUrl = cleaned
            var html = ""
            var redirectedToLogin = false

            if (isIg) {
                // First follow redirects if it's a /share/reel/... short link to get the real shortcode
                var shortcode = extractInstagramShortcode(cleaned)
                if (shortcode == null) {
                    runCatching {
                        val (resolved, pageHtml) = fetchText(cleaned)
                        finalUrl = resolved
                        html = pageHtml
                        redirectedToLogin = finalUrl.contains("/accounts/login", ignoreCase = true)
                        shortcode = extractInstagramShortcode(finalUrl)
                    }
                }

                // Try public Instagram embed endpoints first if we have a shortcode
                if (shortcode != null) {
                    val embedCandidates = listOf(
                        "https://www.instagram.com/reel/$shortcode/embed/captioned/",
                        "https://www.instagram.com/p/$shortcode/embed/captioned/",
                        "https://www.instagram.com/p/$shortcode/embed/"
                    )
                    for (embedUrl in embedCandidates) {
                        val fetched = runCatching { fetchText(embedUrl, referer = "https://www.instagram.com/") }.getOrNull()
                            ?: continue
                        val parsed = extractMediaFromHtml(fetched.second, finalUrl, host)
                        if (parsed != null && parsed.qualities.isNotEmpty()) {
                            return@runCatching parsed
                        }
                    }
                }

                // Also inspect the main public page HTML (if not already fetched)
                if (html.isEmpty()) {
                    val fetched = fetchText(cleaned)
                    finalUrl = fetched.first
                    html = fetched.second
                    redirectedToLogin = finalUrl.contains("/accounts/login", ignoreCase = true)
                }

                extractMediaFromHtml(html, finalUrl, host)?.let { return@runCatching it }

                if (redirectedToLogin) {
                    throw IllegalStateException(
                        "This Instagram post requires login or is private. Dmaster only downloads publicly accessible videos."
                    )
                }
                throw IllegalStateException(
                    "Instagram didn't expose a downloadable public video for this link. Try opening the link in Dmaster Browser."
                )
            }

            // 4) Standard public webpage (HTML5 <video> / og:video / embedded HLS / DASH)
            val fetched = fetchText(cleaned)
            finalUrl = fetched.first
            html = fetched.second

            extractMediaFromHtml(html, finalUrl, host)?.let { return@runCatching it }

            throw IllegalStateException(
                "No downloadable video found at this link. Try opening the page inside Dmaster Browser."
            )
        }
    }

    private fun extractMediaFromHtml(html: String, finalUrl: String, host: String): ResolvedMedia? {
        if (html.isBlank()) return null

        val title = decodeHtml(
            extractMetaContent(html, "og:title")
                ?: Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim()
                ?: host
        ).take(90).ifBlank { "Video ($host)" }

        var thumb = decodeHtml(
            extractMetaContent(html, "og:image")
                ?: extractMetaContent(html, "twitter:image")
                ?: ""
        )
        if (thumb.isBlank()) {
            // Instagram public embed thumbnail fallback
            val embedImg = Regex("""class=["']EmbeddedMediaImage["'][^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
                ?: Regex(""""display_url"\s*:\s*"(https?:(?:\\.|[^"\\])+)"""")
                    .find(html)?.groupValues?.get(1)?.let { unescapeJsonString(it) }
            if (!embedImg.isNullOrBlank()) thumb = decodeHtml(embedImg)
        }

        // Check embedded HLS URLs
        val m3u8Hits = Regex("""https?:\\?/\\?/[^\s"'<>\\]+\.m3u8(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { unescapeJsonString(it.value) }
            .distinct()
            .take(3)
            .toList()

        if (m3u8Hits.isNotEmpty()) {
            val hlsUrl = m3u8Hits.firstOrNull { it.contains("master", true) || it.contains("playlist", true) }
                ?: m3u8Hits.first()
            runCatching { return resolveHls(hlsUrl, host, finalUrl, title, thumb) }
        }

        // Collect progressive (Video+Audio) and DASH (paired Video+Audio) candidates
        val progressive = mutableListOf<MediaQuality>()
        val muxed = mutableListOf<MediaQuality>()

        // Normalize double-escaped JSON embedded inside Instagram embed scripts (e.g. \"video_url\":\"https:\\/\\/...\" )
        val candidatesHtml = if (html.contains("\\\"video_url\\\"") || html.contains("\\\"video_versions\\\"")) {
            listOf(html, unescapeDoubleEscaped(html))
        } else {
            listOf(html)
        }

        for (source in candidatesHtml) {
            // a) og:video / og:video:secure_url / twitter:player:stream
            listOf("og:video:secure_url", "og:video", "twitter:player:stream").forEach { prop ->
                extractMetaContent(source, prop)?.let { raw ->
                    val u = cleanMediaUrl(decodeHtml(raw))
                    if (u.startsWith("http") && !u.contains(".m3u8", true)) {
                        progressive.add(
                            MediaQuality(
                                url = u,
                                kind = StreamKind.DIRECT,
                                label = extractQualityHint(u).ifBlank { "HD" },
                                isProgressive = true
                            )
                        )
                    }
                }
            }

            // b) Direct <video src="..."> / <source src="..."> in HTML
            val tagRe = Regex("""<(?:video|source)[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            for (m in tagRe.findAll(source).take(8)) {
                val u = cleanMediaUrl(decodeHtml(m.groupValues[1]))
                if (u.startsWith("http") && !u.contains(".m3u8", true)) {
                    progressive.add(
                        MediaQuality(
                            url = u,
                            kind = StreamKind.DIRECT,
                            label = extractQualityHint(u).ifBlank { "MP4" },
                            codec = "H.264",
                            isProgressive = true
                        )
                    )
                }
            }

            // c) Meta/Instagram JSON progressive keys (including embed `video_url`)
            val progKeyRe = Regex(
                """"(?:video_url|playable_url_quality_hd|playable_url|browser_native_hd_url|browser_native_sd_url)"\s*:\s*"(https?:(?:\\.|[^"\\])+)""""
            )
            for (m in progKeyRe.findAll(source).take(20)) {
                val u = cleanMediaUrl(unescapeJsonString(m.groupValues[1]))
                if (!u.startsWith("http")) continue
                val isHd = m.value.contains("_hd")
                progressive.add(
                    MediaQuality(
                        url = u,
                        kind = StreamKind.DIRECT,
                        label = extractQualityHint(u).ifBlank { if (isHd) "HD" else "MP4" },
                        codec = "H.264",
                        isProgressive = true
                    )
                )
            }

            // d) Instagram `video_versions` JSON array (already combined Video+Audio!)
            val vvRe = Regex(""""video_versions"\s*:\s*(\[[\s\S]*?\])""")
            for (m in vvRe.findAll(source).take(6)) {
                runCatching {
                    val arr = JSONArray(m.groupValues[1])
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val u = cleanMediaUrl(obj.optString("url"))
                        if (!u.startsWith("http")) continue
                        val w = obj.optInt("width", 0)
                        val h = obj.optInt("height", 0)
                        progressive.add(
                            MediaQuality(
                                url = u,
                                kind = StreamKind.DIRECT,
                                label = Formatters.formatQualityLabel(w, h, 0),
                                width = w,
                                height = h,
                                codec = "H.264",
                                isProgressive = true
                            )
                        )
                    }
                }
            }

            // e) Embedded DASH MPD manifest -> pair every video resolution with best AAC audio!
            val dashRe = Regex(""""(?:video_dash_manifest|dash_manifest)"\s*:\s*"((?:\\.|[^"\\])+)"""")
            for (m in dashRe.findAll(source).take(3)) {
                val xml = runCatching { JSONObject("""{"x":"${m.groupValues[1]}"}""").getString("x") }.getOrNull()
                    ?: continue
                val parsed = DashParser.parse(xml)
                val bestAudio = parsed.audioTracks.firstOrNull()
                if (bestAudio != null) {
                    for (v in parsed.videoTracks) {
                        muxed.add(
                            MediaQuality(
                                url = v.url,
                                audioUrl = bestAudio.url,
                                kind = StreamKind.MUX,
                                label = v.qualityLabel,
                                width = v.width,
                                height = v.height,
                                bandwidth = v.bandwidth,
                                codec = v.codec,
                                frameRate = v.frameRate,
                                isProgressive = false
                            )
                        )
                    }
                }
            }
        }

        // Combine & sort strictly HIGHEST quality first (preferring progressive Video+Audio & H.264)
        val all = (progressive + muxed)
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<MediaQuality> { it.qualityArea }
                    .thenByDescending { if (it.isProgressive) 1 else 0 }
                    .thenByDescending { codecRank(it.codec) }
                    .thenByDescending { it.bandwidth }
            )

        // Deduplicate identical resolution tiers so users get one clean ladder: 1080p -> 720p -> 540p -> 360p
        val seenTier = mutableSetOf<String>()
        val ladder = all.filter { q ->
            val tier = q.label.ifBlank { q.resolutionText }.ifBlank { q.url }
            seenTier.add(tier)
        }

        if (ladder.isEmpty()) return null

        return ResolvedMedia(
            sourcePageUrl = finalUrl,
            title = title,
            host = host,
            thumbnailUrl = thumb,
            qualities = ladder
        )
    }

    private fun resolveHls(
        hlsUrl: String,
        host: String,
        pageUrl: String,
        pageTitle: String,
        thumb: String
    ): ResolvedMedia {
        val (resolvedUrl, body) = fetchText(hlsUrl, referer = pageUrl.ifBlank { null })
        return when (val parsed = HlsParser.parse(body, resolvedUrl)) {
            is HlsParser.Playlist.Master -> {
                val qualities = parsed.variants.map { v ->
                    MediaQuality(
                        url = v.url,
                        kind = StreamKind.HLS,
                        label = v.label,
                        width = v.width,
                        height = v.height,
                        bandwidth = v.bandwidth,
                        frameRate = v.frameRate,
                        codec = v.codecs.substringBefore(',').substringBefore('.').uppercase(),
                        isProgressive = true,
                        subtitleUrl = parsed.subtitleUrl
                    )
                }
                ResolvedMedia(
                    sourcePageUrl = pageUrl,
                    title = pageTitle.ifBlank { deriveTitle(hlsUrl, host) },
                    host = host,
                    thumbnailUrl = thumb,
                    subtitleUrl = parsed.subtitleUrl.orEmpty(),
                    qualities = qualities
                )
            }
            is HlsParser.Playlist.Media -> {
                if (parsed.drmProtected) {
                    throw UnsupportedOperationException(
                        "This stream uses DRM protection (${parsed.drmMethod}) and cannot be downloaded."
                    )
                }
                ResolvedMedia(
                    sourcePageUrl = pageUrl,
                    title = pageTitle.ifBlank { deriveTitle(hlsUrl, host) },
                    host = host,
                    thumbnailUrl = thumb,
                    durationSec = if (parsed.isLive) 0.0 else parsed.totalDurationSec,
                    isLive = parsed.isLive,
                    qualities = listOf(
                        MediaQuality(
                            url = parsed.url,
                            kind = StreamKind.HLS,
                            label = if (parsed.isLive) "LIVE" else "Best",
                            isLive = parsed.isLive,
                            isFmp4 = parsed.isFmp4,
                            isProgressive = true
                        )
                    )
                )
            }
        }
    }

    private fun codecRank(codec: String): Int = when {
        codec.contains("H.264", true) || codec.contains("AVC", true) -> 3
        codec.contains("VP9", true) -> 2
        codec.contains("HEVC", true) -> 1
        else -> 0
    }

    private fun extractMetaContent(html: String, key: String): String? {
        val esc = Regex.escape(key)
        val r1 = Regex("""<meta[^>]+(?:property|name)\s*=\s*["']$esc["'][^>]+content\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val r2 = Regex("""<meta[^>]+content\s*=\s*["']([^"']+)["'][^>]+(?:property|name)\s*=\s*["']$esc["']""", RegexOption.IGNORE_CASE)
        return r1.find(html)?.groupValues?.get(1) ?: r2.find(html)?.groupValues?.get(1)
    }

    private fun decodeHtml(str: String): String = str
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&#x3d;", "=")
        .replace("&#x2F;", "/")

    private fun unescapeJsonString(raw: String): String = runCatching {
        JSONObject("""{"s":"$raw"}""").getString("s")
    }.getOrElse {
        raw.replace("\\/", "/").replace("\\u0026", "&").replace("\\u003d", "=")
    }

    private fun unescapeDoubleEscaped(raw: String): String = raw
        .replace("\\\\\"", "\"")
        .replace("\\\"", "\"")
        .replace("\\\\/", "/")
        .replace("\\/", "/")
        .replace("\\u0026", "&")

    private fun extractQualityHint(url: String): String {
        val dim = Regex("""(?:^|[/_.\s?&=-])(\d{3,4})x(\d{3,4})(?:$|[/_.\s?&-])""", RegexOption.IGNORE_CASE).find(url)
        if (dim != null) {
            val w = dim.groupValues[1].toIntOrNull() ?: 0
            val h = dim.groupValues[2].toIntOrNull() ?: 0
            return Formatters.formatQualityLabel(w, h, 0)
        }
        val p = Regex("""(?:^|[/_.-])(2160|1440|1080|720|540|480|360|240)p(?:$|[/_.-?&])""", RegexOption.IGNORE_CASE).find(url)
        if (p != null) return if (p.groupValues[1] == "2160") "4K" else "${p.groupValues[1]}p"
        return ""
    }

    private fun deriveTitle(url: String, fallbackHost: String): String {
        val seg = try {
            URI(url).path.substringAfterLast('/').substringBeforeLast('.')
        } catch (_: Exception) {
            ""
        }
        val isGeneric = seg.length < 3 ||
            Regex("""^(index|master|playlist|manifest|video|stream|media|AQ[A-Za-z0-9_-]{18,})$""", RegexOption.IGNORE_CASE)
                .matches(seg)
        return if (!isGeneric) seg.replace('_', ' ').take(80) else "Video ($fallbackHost)"
    }
}
