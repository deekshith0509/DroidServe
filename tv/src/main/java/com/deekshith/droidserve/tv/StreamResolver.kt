package com.deekshith.droidserve.tv

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * TV port of phone StreamResolver: best-effort resolver for pasted/watch-page links.
 */
object StreamResolver {

    data class Resolved(val url: String, val title: String?, val playable: Boolean)

    sealed interface Outcome {
        data class Single(val url: String, val title: String?, val playable: Boolean, val referrer: String? = null) : Outcome
        data class Collection(val entries: List<StreamLink>) : Outcome
    }

    private const val MAX_HTML = 512 * 1024
    private const val MAX_M3U = 64 * 1024 * 1024
    private const val MEDIA_EXT = "m3u8|mpd|mkv|mp4|m4v|webm|ts|mov|avi|flv"

    fun classify(url: String, maxEntries: Int = 500): Outcome {
        if (!url.startsWith("http", ignoreCase = true)) return Outcome.Single(url, null, true)
        return try {
            val conn = open(url)
            try {
                val finalUrl = conn.url.toString()
                val ctype = (conn.contentType ?: "").lowercase()
                when {
                    ctype.contains("mpegurl") -> {
                        val body = readCapped(conn.inputStream, MAX_M3U)
                        classifyM3u(finalUrl, body, maxEntries)
                    }
                    ctype.startsWith("video/") || ctype.startsWith("audio/") || ctype.contains("dash+xml") ->
                        Outcome.Single(url, null, true)
                    ctype.contains("html") || ctype.contains("xml") || ctype.startsWith("text/plain") ||
                        ctype.contains("octet-stream") || ctype.isEmpty() -> {
                        val generic = ctype.startsWith("text/plain") || ctype.contains("octet-stream")
                        val input = conn.inputStream.buffered()
                        val body = if (generic) {
                            input.mark(4096)
                            val prefix = readCapped(input, 4096)
                            if (!LinkClassifier.looksLikeM3u(prefix)) {
                                return Outcome.Single(url, null, true)
                            }
                            input.reset()
                            readCapped(input, MAX_M3U)
                        } else readCapped(input, MAX_HTML)
                        if (LinkClassifier.looksLikeM3u(body)) classifyM3u(finalUrl, body, maxEntries)
                        else {
                            val media = extractMediaUrl(body, finalUrl)
                            if (media != null) {
                                val ok = probePlayable(media, finalUrl)
                                Outcome.Single(media, extractTitle(body), ok, finalUrl)
                            } else Outcome.Single(url, extractTitle(body), false)
                        }
                    }
                    else -> Outcome.Single(url, null, true)
                }
            } finally { conn.disconnect() }
        } catch (_: Exception) { Outcome.Single(url, null, false) }
    }

    fun resolve(url: String): Resolved = when (val o = classify(url)) {
        is Outcome.Single -> Resolved(o.url, o.title, o.playable)
        is Outcome.Collection -> Resolved(url, null, true)
    }

    private fun classifyM3u(url: String, body: String, maxEntries: Int): Outcome =
        when (LinkClassifier.classify(body)) {
            LinkClassifier.Kind.COLLECTION -> {
                val entries = TvPlaylist.parse(body, maxEntries)
                    .map { it.copy(url = absolutize(it.url, url), logo = it.logo?.let { lg -> absolutize(lg, url) },
                        tvgUrl = it.tvgUrl?.let { guide -> absolutize(guide, url) }) }
                    .filter { isSupportedLink(it.url) }
                if (entries.size >= 2) Outcome.Collection(entries) else Outcome.Single(url, null, true)
            }
            else -> Outcome.Single(url, null, true)
        }

    /** Pure: pull the most likely direct media URL out of an HTML page. Null if none found. */
    fun extractMediaUrl(html: String, baseUrl: String): String? {
        // Collect candidates in priority tiers; first non-empty tier wins.
        val candidates = linkedSetOf<String>()
        fun add(raw: String?) {
            val t = raw?.let { unescapeHtml(it) }?.trim().orEmpty()
            if (t.isEmpty()) return
            if (Regex("\\.(js|css)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(t)) return
            candidates.add(absolutize(t, baseUrl))
        }

        // Tier 1: static tags
        val tagPatterns = listOf(
            Regex("""<source\b[^>]*\bsrc=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<video\b[^>]*\bsrc=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<audio\b[^>]*\bsrc=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+(?:property|name)=["'](?:og:video(?::secure_url|:url)?|twitter:player:stream)["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:video(?::secure_url|:url)?|twitter:player:stream)["']""", RegexOption.IGNORE_CASE),
            Regex("""<link[^>]+rel=["']preload["'][^>]+as=["']video["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<link[^>]+href=["']([^"']+)["'][^>]+as=["']video["']""", RegexOption.IGNORE_CASE),
            Regex("""<[^>]+type=["']application/vnd\.apple\.mpegurl["'][^>]*src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        )
        for (p in tagPatterns) for (m in p.findAll(html)) add(m.groupValues.getOrNull(1))

        // Tier 2: JSON/JS literals
        if (candidates.isEmpty()) {
            val jsonPatterns = listOf(
                Regex(""""(?:file|src|source|sources|hls|url|manifest|playlist|stream|m3u8|mpd)"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE),
                Regex(""""(?:file|src|source|sources|hls|url|manifest|playlist|stream|m3u8|mpd)"\s*:\s*'([^']+)'""", RegexOption.IGNORE_CASE)
            )
            for (p in jsonPatterns) for (m in p.findAll(html)) add(m.groupValues.getOrNull(1))
            // sources:[{file|src}]
            Regex("""sources\s*:\s*\[\s*\{[^}]*?(?:file|src)\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(html).forEach { add(it.groupValues.getOrNull(1)) }
            // JSON-LD contentUrl
            Regex(""""contentUrl"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
                .findAll(html).forEach { add(it.groupValues.getOrNull(1)) }
        }

        // Tier 3: decode layer (unescape + base64 blobs + percent)
        if (candidates.isEmpty()) {
            val decoded = unescapeHtml(html)
            for (p in tagPatterns + listOf(
                Regex(""""(?:file|src|source|sources|hls|url|manifest|playlist|stream|m3u8|mpd)"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
            )) for (m in p.findAll(decoded)) add(m.groupValues.getOrNull(1))
            // base64 blobs
            Regex("""[A-Za-z0-9+/]{24,}={0,2}""").findAll(html).forEach { m ->
                val dec = base64Decode(m.value)
                if (dec != null && dec.contains("http")) {
                    // extract any media url from decoded
                    Regex("""https?://[^"'<>\s]+""").findAll(dec).forEach { add(it.value) }
                }
            }
            // atob("...")
            Regex("""atob\(\s*["']([^"']+)["']\s*\)""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
                val dec = base64Decode(m.groupValues.getOrNull(1).orEmpty())
                if (dec != null) Regex("""https?://[^"'<>\s]+""").findAll(dec).forEach { add(it.value) }
            }
        }

        // Tier 4: manifest sniff (ranked)
        if (candidates.isEmpty()) {
            val sniff = Regex("""https?://[^"'<>\s\\]+\.(?:m3u8|mpd|ts|mp4|m4v|webm|mov|aac|mp3)(?:\?[^"'<>\s\\]*)?""", RegexOption.IGNORE_CASE)
                .findAll(html).map { it.value }.toList()
            // rank m3u8 > mpd > mp4 > other
            val ranked = sniff.sortedBy { u ->
                when {
                    u.contains(".m3u8", true) -> 0
                    u.contains(".mpd", true) -> 1
                    u.contains(".mp4", true) -> 2
                    else -> 3
                }
            }
            ranked.forEach { add(it) }
        }

        if (candidates.isEmpty()) return null
        // pick best by rank
        return candidates.sortedBy { u ->
            when {
                u.contains(".m3u8", true) -> 0
                u.contains(".mpd", true) -> 1
                u.contains(".mp4", true) -> 2
                else -> 3
            }
        }.first()
    }

    private fun unescapeHtml(s: String): String {
        var t = s.replace("\\/", "/")
        // unicode escapes
        t = Regex("""\\u([0-9a-fA-F]{4})""").replace(t) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        // html entities
        t = t.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
        // URL percent escapes and literal + belong to the media URL, not form data.
        return t
    }

    private fun base64Decode(s: String): String? = try {
        val clean = s.trim()
        val bytes = java.util.Base64.getDecoder().decode(clean)
        String(bytes, Charsets.UTF_8)
    } catch (_: Exception) { null }

    private fun extractTitle(html: String): String? {
        val t = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.trim() ?: return null
        return t.removePrefix("Watch ").trim().ifEmpty { null }
    }

    private fun absolutize(raw: String, baseUrl: String): String = try {
        when {
            raw.startsWith("http", ignoreCase = true) -> raw
            raw.startsWith("//") -> baseUrl.substringBefore(":") + ":" + raw
            else -> URL(URL(baseUrl), raw).toString()
        }
    } catch (_: Exception) { raw }

    private fun open(url: String, hops: Int = 0, method: String = "GET", headers: Map<String, String> = emptyMap()): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = method
            headers.forEach { (name, value) -> setRequestProperty(name, value) }
            connectTimeout = 6000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android) DroidServe")
            setRequestProperty("Accept", "text/html,*/*")
        }
        if (hops >= 5) return conn
        val code = try { conn.responseCode } catch (_: Exception) { return conn }
        if (code in 301..308) {
            val loc = conn.getHeaderField("Location")?.let {
                if (it.startsWith("http")) it else try { URL(URL(url), it).toString() } catch (_: Exception) { null }
            }
            conn.disconnect()
            if (!loc.isNullOrEmpty()) return open(loc, hops + 1, method, headers)
        }
        return conn
    }

    private fun readCapped(input: java.io.InputStream, max: Int): String {
        val out = java.io.ByteArrayOutputStream(minOf(max, 64 * 1024))
        val chunk = ByteArray(64 * 1024)
        var total = 0
        while (total < max) {
            val n = input.read(chunk, 0, minOf(chunk.size, max - total))
            if (n < 0) break
            out.write(chunk, 0, n)
            total += n
        }
        return out.toString("UTF-8")
    }

    private fun probePlayable(candidate: String, pageUrl: String): Boolean = try {
        val origin = try { java.net.URL(pageUrl).let { it.protocol + "://" + it.host } } catch (_: Exception) { "" }
        fun probe(method: String): Pair<Int, String> {
            val headers = buildMap {
                if (method == "GET") put("Range", "bytes=0-1023")
                if (origin.isNotEmpty()) put("Referer", pageUrl)
            }
            val conn = open(candidate, method = method, headers = headers)
            val code = conn.responseCode
            val ctype = (conn.contentType ?: "").lowercase()
            conn.disconnect()
            return code to ctype
        }
        val (code, ctype) = try {
            val r = probe("HEAD")
            if (r.first in listOf(405, 501)) probe("GET") else r
        } catch (_: Exception) { probe("GET") }
        code in 200..206 && (ctype.contains("video") || ctype.contains("audio") || ctype.contains("mpegurl") || ctype.contains("dash") || ctype.contains("octet-stream"))
    } catch (_: Exception) { false }

    private fun isSupportedLink(url: String): Boolean {
        return url.isNotEmpty() && Regex("^(https?|rtsps?|rtmps?|mms|ftp|magnet):", RegexOption.IGNORE_CASE).containsMatchIn(url)
    }

    private val resolveCache = LinkedHashMap<StreamLink, Pair<Long, StreamLink>>()
    private const val RESOLVE_TTL_MS = 2 * 60 * 1000L

    /** Just-in-time resolve a channel for playback (IO, short-TTL cached, headers preserved). */
    suspend fun resolveForPlay(context: Context, link: StreamLink): StreamLink =
        resolveForPlay(link) { WebViewResolver.extract(context, it) }

    internal suspend fun resolveForPlay(link: StreamLink, fallback: suspend (String) -> String?): StreamLink = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val now = System.currentTimeMillis()
        synchronized(resolveCache) {
            resolveCache[link]?.let { (at, v) -> if (now - at < RESOLVE_TTL_MS) return@withContext v }
        }
        val outcome = classify(link.url)
        var resolved = when (outcome) {
            is Outcome.Single -> link.copy(url = outcome.url, playable = outcome.playable, referrer = link.referrer ?: outcome.referrer)
            is Outcome.Collection -> link
        }
        // WebView fallback for JS-computed streams.
        if (!resolved.playable && link.url.startsWith("http", true)) {
            val wv = fallback(link.url)
            if (wv != null) resolved = link.copy(url = wv, playable = true)
        }
        synchronized(resolveCache) { resolveCache[link] = now to resolved }
        resolved
    }
}
