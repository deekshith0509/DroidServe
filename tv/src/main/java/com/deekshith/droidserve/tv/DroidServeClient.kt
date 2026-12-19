package com.deekshith.droidserve.tv

import android.util.JsonReader
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Thin HTTP client for the DroidServe JSON API. Uses org.json (bundled with Android)
 * and HttpURLConnection so the TV app carries no networking dependencies.
 *
 * Password-protected servers: pass a non-null [password] (username may be blank — the
 * phone accepts any username). We send HTTP Basic auth on API calls. Media/file URLs
 * returned by the server already carry a `?tok=` query param, so ExoPlayer and the image
 * viewer stream them directly without needing to replay the auth header.
 *
 * All calls block and must run off the main thread.
 */
class DroidServeClient(
    private val baseUrl: String,
    private val username: String = "",
    private val password: String? = null
) {

    private val authHeader: String? = password?.takeIf { it.isNotEmpty() }?.let {
        val raw = "${username.ifBlank { "tv" }}:$it"
        "Basic " + base64(raw.toByteArray(Charsets.UTF_8))
    }

    fun fetchInfo(): ServerInfo {
        val o = getJson("$baseUrl/api/info")
        return ServerInfo(
            name = o.optString("name", "DroidServe"),
            device = o.optString("device", ""),
            auth = o.optBoolean("auth", false),
            tokenQuery = o.optString("tokenQuery", ""),
            apiVersion = o.optInt("apiVersion", 1)
        )
    }

    /** [path] is the server-relative folder path, empty for root. */
    fun listDir(path: String): Listing {
        // Percent-encode each segment: navigation builds paths from raw (decoded) folder names,
        // so a folder like "My Vids" or "a&b" would otherwise produce an invalid/misrouted URL.
        val encoded = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { encodeSeg(it) }
        val suffix = if (encoded.isEmpty()) "/api/list" else "/api/list/$encoded"
        val o = getJson(baseUrl + suffix)
        val arr = o.optJSONArray("entries")
        val list = ArrayList<RemoteEntry>(arr?.length() ?: 0)
        if (arr != null) for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            list.add(
                RemoteEntry(
                    name = e.optString("name"),
                    isDir = e.optBoolean("isDir"),
                    size = e.optLong("size"),
                    modified = e.optLong("modified"),
                    mime = e.optString("mime"),
                    url = baseUrl + e.optString("url"),
                    thumbUrl = e.optString("thumbUrl", "").takeIf { it.isNotEmpty() }?.let { baseUrl + it },
                    subUrl = e.optString("subUrl", "").takeIf { it.isNotEmpty() }?.let { baseUrl + it }
                )
            )
        }
        return Listing(o.optString("path", path), list)
    }

    /** Fetch the recursive, folder-grouped music library (albums + songs). Blocks; run off-main. */
    fun fetchMusic(): List<MusicAlbum> {
        val o = getJson("$baseUrl/api/music")
        val arr = o.optJSONArray("albums") ?: return emptyList()
        val out = ArrayList<MusicAlbum>(arr.length())
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val sArr = a.optJSONArray("songs")
            val songs = ArrayList<RemoteEntry>(sArr?.length() ?: 0)
            if (sArr != null) for (j in 0 until sArr.length()) {
                val s = sArr.optJSONObject(j) ?: continue
                songs.add(
                    RemoteEntry(
                        name = s.optString("name"), isDir = false, size = 0, modified = 0,
                        mime = "audio/x-generic", url = baseUrl + s.optString("url"),
                        thumbUrl = s.optString("thumbUrl", "").takeIf { it.isNotEmpty() }?.let { baseUrl + it }
                    )
                )
            }
            out.add(
                MusicAlbum(
                    path = a.optString("path"),
                    name = a.optString("name"),
                    cover = a.optString("cover").takeIf { it.isNotEmpty() }?.let { baseUrl + it } ?: "",
                    songs = songs
                )
            )
        }
        return out
    }

    /**
     * Long-poll the phone for the next cast command. The server blocks up to ~25s, then
     * returns 204 (no command) so we immediately re-poll. Returns null on 204/timeout.
     */
    fun pollCast(): CastCommand? {
        val conn = open("$baseUrl/api/tv/poll").apply {
            readTimeout = 30_000   // longer than the server's block window
        }
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code == 204) return null
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return CastCommand(
                action = o.optString("action", "play"),
                url = o.optString("url"),
                mime = o.optString("mime"),
                subUrl = o.optString("subUrl", "").takeIf { it.isNotEmpty() }
            )
        } finally { conn.disconnect() }
    }

    /** Fetch the current streaming-links list. Returns (version, links newest-first). Blocks; run off-main. */
    fun fetchLinks(): Pair<Int, List<StreamLink>> {
        val conn = open("$baseUrl/api/links").apply { setRequestProperty("Accept", "application/json") }
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            return conn.inputStream.use { parseLinksStream(it) }
        } finally { conn.disconnect() }
    }

    /**
     * Long-poll for the next change to the links list. The server blocks up to ~25s, then returns
     * 204 (unchanged) so we re-poll. Returns null on 204/timeout, else the new (version, links).
     */
    fun pollLinks(since: Int): Pair<Int, List<StreamLink>>? {
        val conn = open("$baseUrl/api/links/poll?since=$since").apply { readTimeout = 30_000 }
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code == 204) return null
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            return conn.inputStream.use { parseLinksStream(it) }
        } finally { conn.disconnect() }
    }

    /** Report the TV's currently-playing channel to the phone (phone-as-remote "now playing"). */
    fun reportNowPlaying(label: String, idx: Int, total: Int) {
        val conn = open("$baseUrl/api/remote/set?label=${encodeSeg(label)}&idx=$idx&total=$total")
        try { conn.responseCode } finally { conn.disconnect() }
    }

    /** Long-poll for the next remote command (up/down/number) from the phone. Null on 204/timeout. */
    fun pollRemote(since: Int): Pair<Int, String>? {
        val conn = open("$baseUrl/api/remote/poll?since=$since").apply { readTimeout = 30_000 }
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code == 204) return null
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return o.optInt("version") to o.optString("cmd")
        } finally { conn.disconnect() }
    }

    // Stream the /api/links payload with JsonReader and stop at MAX_CHANNELS, so a phone serving a
    // huge imported index can never hand the TV more objects than it can hold. (Building a full
    // org.json tree over a multi-MB body is itself an OOM risk on a low-RAM stick.)
    private fun parseLinksStream(input: InputStream): Pair<Int, List<StreamLink>> {
        var version = 0
        val out = ArrayList<StreamLink>()
        JsonReader(input.reader(Charsets.UTF_8)).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "version" -> version = r.nextInt()
                    "links" -> {
                        r.beginArray()
                        while (r.hasNext()) {
                            if (out.size >= MAX_CHANNELS) { r.skipValue(); continue }
                            out.add(readLink(r))
                        }
                        r.endArray()
                    }
                    else -> r.skipValue()
                }
            }
            r.endObject()
        }
        return version to out
    }

    private fun readLink(r: JsonReader): StreamLink {
        var id = ""; var url = ""; var label = ""; var addedAt = 0L; var playable = true
        var group: String? = null; var logo: String? = null; var tvgId: String? = null
        var ua: String? = null; var ref: String? = null; var tvgUrl: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "id" -> id = r.nextString()
                "url" -> url = r.nextString()
                "label" -> label = r.nextString()
                "addedAt" -> addedAt = r.nextLong()
                "playable" -> playable = r.nextBoolean()
                "group" -> group = r.nextString().ifEmpty { null }
                "logo" -> logo = r.nextString().ifEmpty { null }
                "tvgId" -> tvgId = r.nextString().ifEmpty { null }
                "userAgent" -> ua = r.nextString().ifEmpty { null }
                "referrer" -> ref = r.nextString().ifEmpty { null }
                "tvgUrl" -> tvgUrl = r.nextString().ifEmpty { null }
                else -> r.skipValue()
            }
        }
        r.endObject()
        return StreamLink(id, url, label, addedAt, playable, group, logo, tvgId, ua, ref, tvgUrl)
    }

    private fun getJson(url: String): JSONObject {
        val conn = open(url).apply { setRequestProperty("Accept", "application/json") }
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code !in 200..299) throw RuntimeException("HTTP $code for $url")
            return JSONObject(conn.inputStream.use { it.readCapped(MAX_JSON_BYTES) })
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Fetch a text file's contents for the in-app viewer. [absoluteUrl] is the full, already
     * token-carrying URL from a RemoteEntry. Bounded to [maxBytes] so a huge/mis-typed file can't
     * exhaust memory on a low-RAM TV. Runs off the main thread.
     */
    fun fetchText(absoluteUrl: String, maxBytes: Int = 1_000_000): String {
        val conn = open(absoluteUrl)
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val buf = ByteArray(maxBytes)
            var total = 0
            conn.inputStream.use { input ->
                while (total < maxBytes) {
                    val n = input.read(buf, total, maxBytes - total)
                    if (n < 0) break
                    total += n
                }
            }
            val truncated = total >= maxBytes
            val cs = conn.contentType
                ?.substringAfter("charset=", "")?.substringBefore(';')?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() }
                ?: Charsets.UTF_8
            val body = String(buf, 0, total, cs)
            return if (truncated) "$body\n\n… (truncated)" else body
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Stream a (possibly large) file to [dest] on disk — used to pull an APK local before handing
     * it to the system installer (the installer cannot read a remote http URL). [onProgress] gets
     * (bytesSoFar, totalBytesOrMinus1). Runs off the main thread.
     */
    fun downloadTo(absoluteUrl: String, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val conn = open(absoluteUrl).apply { readTimeout = 30_000 }   // large payloads over flaky Wi-Fi
        try {
            val code = conn.responseCode
            if (code == 401) throw AuthException()
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val total = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
            dest.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        onProgress(done, total)
                    }
                }
            }
        } finally { conn.disconnect() }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 8000
            requestMethod = "GET"
            authHeader?.let { setRequestProperty("Authorization", it) }
        }
}

/** Thrown when the server rejects credentials (HTTP 401). */
class AuthException : RuntimeException("Authentication required")

// Cap on a JSON API body. shortcut: a library/index larger than this degrades to empty rather than
// loading; raise the cap or switch to a streaming parser if real libraries ever approach it.
private const val MAX_JSON_BYTES = 16 * 1024 * 1024

/**
 * Read up to [maxBytes] of this stream as UTF-8, growing the buffer instead of pre-allocating the
 * cap — a bounded read that never allocates more than the response needs (matters on low-RAM TVs).
 */
internal fun InputStream.readCapped(maxBytes: Int): String {
    val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val chunk = ByteArray(64 * 1024)
    var total = 0
    while (total < maxBytes) {
        val n = read(chunk, 0, minOf(chunk.size, maxBytes - total))
        if (n < 0) break
        out.write(chunk, 0, n)
        total += n
    }
    return out.toString("UTF-8")
}

// RFC 3986 percent-encoding of a single path segment. Self-contained (no android.net.Uri) so it
// behaves identically on the JVM unit-test classpath and matches the phone's FileUtils.encodeSeg.
private val HEXCHARS = "0123456789ABCDEF".toCharArray()
internal fun encodeSeg(s: String): String {
    val bytes = s.toByteArray(Charsets.UTF_8)
    val out = StringBuilder(bytes.size + 8)
    for (b in bytes) {
        val c = b.toInt() and 0xFF
        val unreserved = c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A ||
            c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
        if (unreserved) out.append(c.toChar())
        else out.append('%').append(HEXCHARS[c shr 4]).append(HEXCHARS[c and 0x0F])
    }
    return out.toString()
}

// Standard Base64 (RFC 4648). Self-contained so it behaves identically on Android and on
// the JVM unit-test classpath (android.util.Base64 is a no-op stub in local unit tests).
private val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
private fun base64(data: ByteArray): String {
    val out = StringBuilder((data.size + 2) / 3 * 4)
    var i = 0
    while (i < data.size) {
        val b0 = data[i].toInt() and 0xFF
        val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
        val n = (b0 shl 16) or (b1 shl 8) or b2
        out.append(B64[(n shr 18) and 0x3F])
        out.append(B64[(n shr 12) and 0x3F])
        out.append(if (i + 1 < data.size) B64[(n shr 6) and 0x3F] else '=')
        out.append(if (i + 2 < data.size) B64[n and 0x3F] else '=')
        i += 3
    }
    return out.toString()
}

/** Bound compressed image bytes before decoding, including responses without Content-Length. */
internal fun InputStream.readBoundedBytes(maxBytes: Int): ByteArray {
    require(maxBytes > 0)
    val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val chunk = ByteArray(minOf(maxBytes, 64 * 1024))
    var total = 0
    while (total < maxBytes) {
        val n = read(chunk, 0, minOf(chunk.size, maxBytes - total))
        if (n < 0) return out.toByteArray()
        out.write(chunk, 0, n)
        total += n
    }
    if (read() != -1) throw java.io.IOException("Image exceeds $maxBytes bytes")
    return out.toByteArray()
}
