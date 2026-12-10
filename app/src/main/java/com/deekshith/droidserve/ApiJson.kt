package com.deekshith.droidserve

/**
 * Pure, framework-free JSON serialization for the native-client API
 * (`/api/info`, `/api/list`). Extracted from HttpServer so the exact wire format the
 * Android TV app parses can be unit-tested on the JVM with no Android Context.
 *
 * Hand-rolled to keep the app dependency-free, matching the rest of the project.
 */
object ApiJson {

    /** Minimal shape needed to serialize a listing row (mirrors FileEntry + resolved mime). */
    data class Row(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long,
        val mime: String,
        /** Cached-thumbnail URL (/thumb/…) for image/video rows, or null. */
        val thumbUrl: String? = null,
        /** Absolute-from-root subtitle URL (WebVTT via ?vtt=1) for a video, or null. */
        val subUrl: String? = null
    )

    fun escape(s: String): String {
        val out = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '"'  -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
        }
        return out.toString()
    }

    fun info(
        name: String,
        ip: String,
        port: Int,
        device: String,
        auth: Boolean,
        tokenQuery: String,
        apiVersion: Int = 1,
        poolActive: Int = 0,
        poolRejected: Long = 0,
        poolPeak: Int = 0,
        poolQueueSize: Int = 0
    ): String = buildString {
        append('{')
        append("\"name\":\"").append(escape(name)).append("\",")
        append("\"ip\":\"").append(escape(ip)).append("\",")
        append("\"port\":").append(port).append(',')
        append("\"device\":\"").append(escape(device)).append("\",")
        append("\"auth\":").append(auth).append(',')
        append("\"tokenQuery\":\"").append(escape(tokenQuery)).append("\",")
        append("\"apiVersion\":").append(apiVersion).append(',')
        append("\"pool\":{")
        append("\"active\":").append(poolActive).append(',')
        append("\"rejected\":").append(poolRejected).append(',')
        append("\"peak\":").append(poolPeak).append(',')
        append("\"queueSize\":").append(poolQueueSize)
        append('}')
        append('}')
    }

    /**
     * @param urlPath server-relative folder path (empty for root)
     * @param tokQ auth query suffix (e.g. "?tok=..."), or "" when auth is off
     */
    fun list(urlPath: String, rows: List<Row>, tokQ: String): String {
        val base = if (urlPath.isEmpty()) "" else "/" + urlPath.split('/')
            .filter { it.isNotEmpty() }.joinToString("/") { FileUtils.encodeSeg(it) }
        return buildString {
            append("{\"path\":\"").append(escape(urlPath)).append("\",\"entries\":[")
            for ((i, e) in rows.withIndex()) {
                if (i > 0) append(',')
                val href = "$base/${FileUtils.encodeSeg(e.name)}"
                append('{')
                append("\"name\":\"").append(escape(e.name)).append("\",")
                append("\"isDir\":").append(e.isDir).append(',')
                append("\"size\":").append(e.size).append(',')
                append("\"modified\":").append(e.modified).append(',')
                append("\"mime\":\"").append(escape(e.mime)).append("\",")
                append("\"url\":\"").append(escape(href + tokQ)).append('"')
                if (e.thumbUrl != null) append(",\"thumbUrl\":\"").append(escape(e.thumbUrl)).append('"')
                if (e.subUrl != null) append(",\"subUrl\":\"").append(escape(e.subUrl)).append('"')
                append('}')
            }
            append("]}")
        }
    }

    // One link object. Null metadata keys are omitted (never serialized as "null"). Shared by the
    // links list, the import result, and anything else returning links, so the wire shape is one place.
    private fun appendLink(sb: StringBuilder, l: LinkStore.Link) {
        sb.append("{\"id\":\"").append(escape(l.id)).append("\",")
        sb.append("\"url\":\"").append(escape(l.url)).append("\",")
        sb.append("\"label\":\"").append(escape(l.label)).append("\",")
        sb.append("\"addedAt\":").append(l.addedAt).append(',')
        sb.append("\"playable\":").append(l.playable)
        if (l.group != null) { sb.append(",\"group\":\""); sb.append(escape(l.group)); sb.append('"') }
        if (l.logo != null) { sb.append(",\"logo\":\""); sb.append(escape(l.logo)); sb.append('"') }
        if (l.tvgId != null) { sb.append(",\"tvgId\":\""); sb.append(escape(l.tvgId)); sb.append('"') }
        if (l.userAgent != null) { sb.append(",\"userAgent\":\""); sb.append(escape(l.userAgent)); sb.append('"') }
        if (l.referrer != null) { sb.append(",\"referrer\":\""); sb.append(escape(l.referrer)); sb.append('"') }
        if (l.tvgUrl != null) { sb.append(",\"tvgUrl\":\""); sb.append(escape(l.tvgUrl)); sb.append('"') }
        sb.append('}')
    }

    /** Serialize the external-links list (version + newest-first links) for the web UI and TV. */
    fun links(version: Int, links: List<LinkStore.Link>): String = buildString {
        append("{\"version\":").append(version).append(",\"links\":[")
        for ((i, l) in links.withIndex()) {
            if (i > 0) append(',')
            appendLink(this, l)
        }
        append("]}")
    }

    /** Response shape for api/links/import — extends the links list with import statistics. */
    fun importResult(version: Int, links: List<LinkStore.Link>, added: Int, skipped: Int): String = buildString {
        append("{\"version\":").append(version)
        append(",\"added\":").append(added)
        append(",\"skipped\":").append(skipped)
        append(",\"links\":[")
        for ((i, l) in links.withIndex()) {
            if (i > 0) append(',')
            appendLink(this, l)
        }
        append("]}")
    }

    /** Preview response for api/links/import/preview — count + first few titles, no store write. */
    fun importPreview(count: Int, sample: List<String>): String = buildString {
        append("{\"count\":").append(count).append(",\"sample\":[")
        for ((i, t) in sample.withIndex()) { if (i > 0) append(','); append('"').append(escape(t)).append('"') }
        append("]}")
    }

    /** Serialize a cast command for the TV long-poll response. */
    fun castCommand(action: String, url: String, mime: String, subUrl: String? = null): String = buildString {
        append('{')
        append("\"action\":\"").append(escape(action)).append("\",")
        append("\"url\":\"").append(escape(url)).append("\",")
        append("\"mime\":\"").append(escape(mime)).append('"')
        if (subUrl != null) append(",\"subUrl\":\"").append(escape(subUrl)).append('"')
        append('}')
    }
}
