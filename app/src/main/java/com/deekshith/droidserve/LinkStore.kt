package com.deekshith.droidserve

import java.io.File

/**
 * Persisted, real-time list of external streaming links the phone pushes to the TV.
 *
 * The web UI "Links" tab adds a pasted URL here; the TV long-polls [awaitChange] and shows the
 * list, letting the user pick one to open in an external player (VLC / MX / Kodi / browser).
 * Unlike [CastQueue] (one-shot, transient commands) this is a durable collection: it is written
 * to a small tab-separated file so links survive a server/app restart.
 *
 * Process-wide singleton. The in-memory core is framework-free so it is unit-testable on the JVM;
 * on-disk persistence is enabled by [attach]ing a file.
 */
object LinkStore {

    data class Link(val id: String, val url: String, val label: String, val addedAt: Long, val playable: Boolean = true, val group: String? = null, val logo: String? = null, val tvgId: String? = null, val userAgent: String? = null, val referrer: String? = null, val tvgUrl: String? = null)

    /** One item for [addBatch]: a playlist channel with the metadata the TV player needs. */
    data class NewLink(
        val url: String,
        val label: String? = null,
        val logo: String? = null,
        val tvgId: String? = null,
        val userAgent: String? = null,
        val referrer: String? = null,
        val tvgUrl: String? = null,
    )

    private const val CAP = Int.MAX_VALUE   // no entry cap — a playlist imports in full
    private val lock = java.lang.Object()
    private val links = ArrayList<Link>()   // newest first
    private var version = 0
    private var counter = 0L
    private var file: File? = null

    /** Point the store at its backing file and load any persisted links. Call once on server start. */
    fun attach(f: File) = synchronized(lock) {
        file = f
        if (links.isEmpty()) load()
    }

    /** Current (version, links newest-first). */
    fun snapshot(): Pair<Int, List<Link>> = synchronized(lock) { version to ArrayList(links) }

    /**
     * Add a pasted URL. Blanks are ignored; an identical URL is de-duplicated (moved to the top).
     * Returns the new snapshot.
     */
    fun add(url: String, label: String? = null, playable: Boolean = true): Pair<Int, List<Link>> = synchronized(lock) {
        val clean = sanitize(url)
        if (clean.isNotEmpty()) {
            val existing = links.firstOrNull { it.url == clean }
            links.removeAll { it.url == clean }
            val lbl = sanitize(label.orEmpty()).ifEmpty { existing?.label.orEmpty() }.ifEmpty { sanitize(labelFor(clean)) }.ifEmpty { clean.take(60) }
            links.add(0, existing?.copy(id = nextId(), label = lbl, addedAt = System.currentTimeMillis(), playable = playable)
                ?: Link(nextId(), clean, lbl, System.currentTimeMillis(), playable))
            while (links.size > CAP) links.removeAt(links.size - 1)
            bump()
        }
        version to ArrayList(links)
    }

    /**
     * Add many URLs at once: one lock acquisition, one evict, one persist, one long-poll wake-up.
     * Items are deduplicated within the batch keeping the LAST occurrence in original order.
     * The batch is prepended in original M3U order (first channel first), so a playlist appears
     * on the TV in the same sequence as the source file — not reversed.
     */
    fun addBatch(items: List<NewLink>, group: String? = null): Pair<Int, List<Link>> =
        storeBatch(items, group, replaceGroup = false)

    /** Atomically replace a validated playlist group. An empty batch intentionally clears it. */
    fun replaceGroup(items: List<NewLink>, group: String): Pair<Int, List<Link>> =
        storeBatch(items, group, replaceGroup = true)

    private fun storeBatch(items: List<NewLink>, group: String?, replaceGroup: Boolean): Pair<Int, List<Link>> = synchronized(lock) {
        val grp = group?.let { sanitize(it) }?.ifEmpty { null }
        fun opt(s: String?) = s?.let { sanitize(it) }?.ifEmpty { null }

        // Deduplicate within the batch, keeping the LAST occurrence in original order.
        // Process in reverse so the last original item is seen first and retained.
        val uniqueItems = mutableListOf<NewLink>()
        val seenUrls = mutableSetOf<String>()
        for (item in items.reversed()) {
            val clean = sanitize(item.url)
            if (clean.isEmpty() || !seenUrls.add(clean)) continue
            uniqueItems.add(item)
        }
        uniqueItems.reverse()   // restore original order

        if (uniqueItems.isEmpty()) {
            if (replaceGroup && links.removeAll { it.group == grp }) bump()
            return@synchronized version to ArrayList(links)
        }

        // Build new link objects and replace any existing entries with the same URLs.
        val newLinks = uniqueItems.map { item ->
            val clean = sanitize(item.url)
            val lbl = sanitize(item.label.orEmpty()).ifEmpty { sanitize(labelFor(clean)) }.ifEmpty { clean.take(60) }
            Link(nextId(), clean, lbl, System.currentTimeMillis(), true, grp,
                opt(item.logo), opt(item.tvgId), opt(item.userAgent), opt(item.referrer), opt(item.tvgUrl))
        }
        val newUrlSet = newLinks.map { it.url }.toSet()
        links.removeAll { it.url in newUrlSet || (replaceGroup && it.group == grp) }
        links.addAll(0, newLinks)

        while (links.size > CAP) links.removeAt(links.size - 1)
        bump()
        version to ArrayList(links)
    }

    fun remove(id: String): Pair<Int, List<Link>> = synchronized(lock) {
        if (links.removeAll { it.id == id }) bump()
        version to ArrayList(links)
    }

    /** Drop every link tagged with [group] — used to replace a playlist's channels on refresh. */
    fun removeGroup(group: String): Pair<Int, List<Link>> = synchronized(lock) {
        if (links.removeAll { it.group == group }) bump()
        version to ArrayList(links)
    }

    fun clear(): Pair<Int, List<Link>> = synchronized(lock) {
        if (links.isNotEmpty()) { links.clear(); bump() }
        version to ArrayList(links)
    }

    /**
     * Block up to [timeoutMs] until [version] differs from [since], then return the snapshot.
     * Returns immediately when the caller is already behind. Powers the long-poll for web UI + TV.
     */
    fun awaitChange(since: Int, timeoutMs: Long): Pair<Int, List<Link>> = synchronized(lock) {
        if (version == since) try { lock.wait(timeoutMs) } catch (_: InterruptedException) {}
        version to ArrayList(links)
    }

    private fun bump() {
        version++
        persist()
        lock.notifyAll()
    }

    private fun nextId(): String = "l${System.currentTimeMillis()}_${counter++}"

    // Strip control chars (incl. the tab/newline the line-based persistence uses as delimiters)
    // and surrounding whitespace so a pasted value is safe to store and serialize.
    private fun sanitize(s: String): String = s.trim().filter { it >= ' ' }

    // ── Persistence: one link per tab-separated line. Columns are append-only (old rows load fine):
    // addedAt, id, url, label, playable, group, logo, tvgId, userAgent, referrer, tvgUrl ──────────
    private fun persist() {
        val f = file ?: return
        runCatching {
            val tmp = java.io.File(f.parent, f.name + ".tmp")
            tmp.writeText(links.joinToString("\n") {
                "${it.addedAt}\t${it.id}\t${it.url}\t${it.label}\t${if (it.playable) 1 else 0}\t${it.group ?: ""}\t${it.logo ?: ""}\t${it.tvgId ?: ""}\t${it.userAgent ?: ""}\t${it.referrer ?: ""}\t${it.tvgUrl ?: ""}"
            })
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        }
    }

    private fun load() {
        val f = file ?: return
        runCatching {
            if (!f.exists()) return@runCatching
            for (line in f.readLines()) {
                runCatching {
                    val p = line.split('\t', limit = 11)
                    if (p.size >= 4) {
                        fun col(i: Int) = p.getOrNull(i)?.ifEmpty { null }
                        links.add(Link(p[1], p[2], p[3], p[0].toLongOrNull() ?: 0L, if (p.size >= 5) p[4] == "1" else true,
                            col(5), col(6), col(7), col(8), col(9), col(10)))
                        p[1].substringAfterLast('_').toLongOrNull()?.let { if (it >= counter) counter = it + 1 }
                    }
                }
            }
        }
    }

    /** Human label for a URL: filename, magnet display-name, or host. Falls back to the URL. */
    internal fun labelFor(url: String): String {
        if (url.startsWith("magnet:", ignoreCase = true)) {
            val dn = Regex("[?&]dn=([^&]+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
            return dn?.let { decode(it) }?.takeIf { it.isNotBlank() } ?: "Magnet link"
        }
        val afterScheme = url.substringAfter("://", url).substringBefore('#')
        val host = afterScheme.substringBefore('/').substringBefore('?')
        val path = afterScheme.substringAfter('/', "").substringBefore('?')
        val lastSeg = path.trimEnd('/').substringAfterLast('/')
        return when {
            lastSeg.isNotBlank() -> decode(lastSeg)
            host.isNotBlank()    -> host
            else                 -> url.take(60)
        }
    }

    private fun decode(s: String): String =
        runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
