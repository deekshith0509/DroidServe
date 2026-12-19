package com.deekshith.droidserve.tv

/**
 * Minimal pure .m3u parser for the TV — the counterpart of the phone's PlaylistImport, producing
 * [StreamLink]s the native player consumes directly. Captures group/logo/tvg-id, the per-channel
 * `#EXTVLCOPT` User-Agent/Referer, and the playlist-level `url-tvg` EPG guide. Used by the in-app
 * iptv-org catalog so the TV can load a bundle with no phone connected.
 */
object TvPlaylist {

    private fun attr(line: String, name: String): String? =
        Regex("""$name="([^"]*)"""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { null }

    /** Parse a whole in-memory playlist string (used for the small bundled offline bundle + tests). */
    fun parse(text: String, max: Int = MAX_CHANNELS): List<StreamLink> =
        parseLines(text.lineSequence(), max)

    /**
     * Streaming parse over a line [Sequence] \u2014 the caller can feed lines straight off a socket so a
     * multi-MB `index.m3u` is never materialized as one String (that doubling is what OOMed the TV).
     * Stops at [max] channels, so a huge list stops being read instead of being fully buffered.
     */
    fun parseLines(lines: Sequence<String>, max: Int = MAX_CHANNELS): List<StreamLink> {
        val out = ArrayList<StreamLink>()
        var title: String? = null; var group: String? = null; var logo: String? = null
        var tvgId: String? = null; var ua: String? = null; var ref: String? = null; var tvgUrl: String? = null
        var linesScanned = 0
        for (raw in lines) {
            if (out.size >= max) break
            if (linesScanned++ >= 1_000_000) break
            val line = raw.trim().removePrefix("\uFEFF"); if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U", ignoreCase = true) ->
                    tvgUrl = attr(line, "url-tvg") ?: attr(line, "x-tvg-url") ?: tvgUrl
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    group = attr(line, "group-title"); logo = attr(line, "tvg-logo"); tvgId = attr(line, "tvg-id")
                    title = line.substringAfterLast(',').trim().ifEmpty { null }
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) ->
                    if (group == null) group = line.substringAfter(':').trim().ifEmpty { null }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val kv = line.substringAfter(':').trim()
                    val v = kv.substringAfter('=', "").trim().ifEmpty { null }
                    when (kv.substringBefore('=').trim().lowercase()) {
                        "http-user-agent" -> ua = v
                        "http-referrer", "http-referer" -> ref = v
                    }
                }
                line.startsWith("#") -> {}
                else -> {
                    val label = title ?: line.take(60)
                    out.add(StreamLink(channelId(line, label), line, label,
                        System.currentTimeMillis(), true, group, logo, tvgId, ua, ref, tvgUrl))
                    title = null; group = null; logo = null; tvgId = null; ua = null; ref = null
                }
            }
        }
        return out
    }

    /**
     * Pure serializer: turn [channels] back into an extended-M3U playlist (inverse of [parse]).
     * Mirrors phone `M3uExport`: `#EXTM3U` (+ `url-tvg` when present), then per entry `#EXTINF`
     * with tvg-id/tvg-logo/group-title, optional `#EXTVLCOPT` UA/referrer, then the URL.
     */
    fun export(channels: List<StreamLink>): String = buildString {
        val guide = channels.firstOrNull { it.tvgUrl != null }?.tvgUrl
        append("#EXTM3U")
        guide?.let { append(" url-tvg=\"").append(san(it)).append('"') }
        append('\n')
        for (c in channels) {
            append("#EXTINF:-1")
            c.tvgId?.let { append(" tvg-id=\"").append(san(it)).append('"') }
            c.logo?.let { append(" tvg-logo=\"").append(san(it)).append('"') }
            c.group?.let { append(" group-title=\"").append(san(it)).append('"') }
            append(',').append(san(c.label)).append('\n')
            c.userAgent?.let { append("#EXTVLCOPT:http-user-agent=").append(san(it)).append('\n') }
            c.referrer?.let { append("#EXTVLCOPT:http-referrer=").append(san(it)).append('\n') }
            append(san(c.url)).append('\n')
        }
    }

    private fun san(s: String): String = s.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')

    // Deterministic, content-derived channel id. Two playlists parsed separately no longer collide
    // on "c0","c1",… (which made Discovery's distinctBy silently drop every channel of the second
    // saved playlist and made saved-channel identity cross-contaminate). The same (url,label) in two
    // sources resolves to the same id on purpose, so "saved" state follows the channel everywhere.
    private fun channelId(url: String, label: String): String =
        "ch_" + sha256Hex("${url.trim()}\u0000${label.trim()}").take(16)

    private fun sha256Hex(s: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) { val v = b.toInt() and 0xFF; sb.append("0123456789abcdef"[v ushr 4]); sb.append("0123456789abcdef"[v and 0xF]) }
        return sb.toString()
    }
}
