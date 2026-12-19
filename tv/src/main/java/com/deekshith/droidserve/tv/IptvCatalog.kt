package com.deekshith.droidserve.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The in-app "Discover" catalog: free IPTV bundles grouped into Featured / Languages / Countries /
 * Categories tabs. Featured + Languages are instant (static, no network); Countries/Categories are
 * fetched from iptv-org's API JSON. The **Featured** tab leads with a built-in, fully-offline
 * curated bundle shipped in the app (`res/raw/hyderabad_telugu.m3u`) — lift-and-shift, zero setup —
 * followed by one-tap picks that fetch iptv-org playlists. Everything parses on the TV with no phone.
 */
object IptvCatalog {
    private const val API = "https://iptv-org.github.io/api"
    private const val PL = "https://iptv-org.github.io/iptv"
    // Byte ceiling only as a safety net against a pathological newline-free response; a real playlist
    // stops being read much earlier, once MAX_CHANNELS is reached (see fetchBundle). The index/catalog
    // JSON (countries/categories) is tiny, so it gets a far smaller cap.
    private const val MAX_BUNDLE_BYTES = 64L * 1024 * 1024
    private const val MAX_JSON_BYTES = 8 * 1024 * 1024

    /** [builtin] entries load from `res/raw/<code>.m3u`; the rest fetch [url]. */
    data class Entry(val label: String, val url: String, val code: String = "", val builtin: Boolean = false)
    data class Data(val featured: List<Entry>, val languages: List<Entry>, val countries: List<Entry>, val categories: List<Entry>)

    // iptv-org uses ISO-639-3 language codes. Curated + ordered for an Indian/Telugu-first audience.
    private val LANGS = listOf(
        "tel" to "Telugu", "hin" to "Hindi", "eng" to "English", "tam" to "Tamil",
        "kan" to "Kannada", "mal" to "Malayalam", "ben" to "Bengali", "mar" to "Marathi",
        "guj" to "Gujarati", "urd" to "Urdu", "pan" to "Punjabi", "ori" to "Odia",
        "ara" to "Arabic", "spa" to "Spanish", "fra" to "French", "por" to "Portuguese",
        "rus" to "Russian", "zho" to "Chinese", "jpn" to "Japanese", "kor" to "Korean", "deu" to "German",
    )
    private val FEATURED_COUNTRIES = listOf("IN", "US", "GB", "CA", "AE", "AU", "SG")

    /** Instant, no-network. Leads with the shipped offline bundle, then popular one-tap iptv-org picks. */
    fun featured(): List<Entry> = listOf(
        Entry("⭐ Hyderabad Telugu — built-in (offline)", "builtin:hyderabad_telugu", "hyderabad_telugu", builtin = true),
        // Indian regional languages
        Entry("Telugu", "$PL/languages/tel.m3u", "tel"),
        Entry("Hindi", "$PL/languages/hin.m3u", "hin"),
        Entry("Tamil", "$PL/languages/tam.m3u", "tam"),
        Entry("Kannada", "$PL/languages/kan.m3u", "kan"),
        Entry("Malayalam", "$PL/languages/mal.m3u", "mal"),
        Entry("Bengali", "$PL/languages/ben.m3u", "ben"),
        Entry("Marathi", "$PL/languages/mar.m3u", "mar"),
        // Country bundle
        Entry("India — all channels", "$PL/countries/in.m3u", "IN"),
        // Global categories
        Entry("News", "$PL/categories/news.m3u", "news"),
        Entry("Entertainment", "$PL/categories/entertainment.m3u", "entertainment"),
        Entry("Movies", "$PL/categories/movies.m3u", "movies"),
        Entry("Kids", "$PL/categories/kids.m3u", "kids"),
        Entry("Sports", "$PL/categories/sports.m3u", "sports"),
        Entry("Music", "$PL/categories/music.m3u", "music"),
        Entry("Religious", "$PL/categories/religious.m3u", "religious"),
        Entry("Documentary", "$PL/categories/documentary.m3u", "documentary"),
        Entry("English", "$PL/languages/eng.m3u", "eng"),
    )

    fun languages(): List<Entry> = LANGS.map { (c, n) -> Entry(n, "$PL/languages/$c.m3u", c) }

    /** Fetch the Countries + Categories index lists from iptv-org (in parallel). */
    suspend fun fetchRemote(): Pair<List<Entry>, List<Entry>> = withContext(Dispatchers.IO) {
        val countriesD = async { runCatching { parseCountries(fetchJson("$API/countries.json")) }.getOrDefault(emptyList()) }
        val categoriesD = async { runCatching { parseCategories(fetchJson("$API/categories.json")) }.getOrDefault(emptyList()) }
        countriesD.await() to categoriesD.await()
    }

    // Stream the playlist off the socket line-by-line and stop at MAX_CHANNELS — a full index.m3u is
    // never buffered whole (reading it as one String, then re-copying to UTF-16, is what OOMed the TV).
    suspend fun fetchBundle(url: String): List<StreamLink> = withContext(Dispatchers.IO) {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) throw RuntimeException("HTTP ${conn.responseCode}")
            val gz = conn.contentEncoding?.contains("gzip", true) == true
            val raw = if (gz) java.util.zip.GZIPInputStream(conn.inputStream) else conn.inputStream
            raw.limited(MAX_BUNDLE_BYTES).bufferedReader().use { TvPlaylist.parseLines(it.lineSequence()) }
        } finally { conn.disconnect() }
    }

    private fun parseCountries(json: String): List<Entry> {
        val arr = JSONArray(json)
        val list = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val code = o.optString("code"); if (code.isEmpty()) continue
            val flag = o.optString("flag", "")
            list.add(Entry("$flag ${o.optString("name")}".trim(), "$PL/countries/${code.lowercase()}.m3u", code))
        }
        return list.sortedWith(compareBy(
            { FEATURED_COUNTRIES.indexOf(it.code).let { x -> if (x < 0) Int.MAX_VALUE else x } },
            { it.label },
        ))
    }

    private fun parseCategories(json: String): List<Entry> {
        val arr = JSONArray(json)
        val list = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.optString("id"); if (id.isEmpty()) continue
            list.add(Entry(o.optString("name").ifEmpty { id }, "$PL/categories/$id.m3u", id))
        }
        return list.sortedBy { it.label }
    }

    // Small index JSON (countries/categories) — bounded read; these are tens of KB, never huge.
    private fun fetchJson(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) throw RuntimeException("HTTP ${conn.responseCode}")
            val gz = conn.contentEncoding?.contains("gzip", true) == true
            val input = if (gz) java.util.zip.GZIPInputStream(conn.inputStream) else conn.inputStream
            return input.use { it.readCapped(MAX_JSON_BYTES) }
        } finally { conn.disconnect() }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 20000
            setRequestProperty("User-Agent", "DroidServe-TV")
            setRequestProperty("Accept-Encoding", "gzip")
        }
}

/** Wrap a stream so it reports EOF after at most [max] bytes — a safety net for a response that
 *  never sends a newline (so line-streaming can't be bounded by the channel cap alone). */
private fun InputStream.limited(max: Long): InputStream = object : InputStream() {
    private var remaining = max
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = this@limited.read()
        if (b >= 0) remaining--
        return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val n = this@limited.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }
    override fun close() = this@limited.close()
}
