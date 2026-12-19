package com.deekshith.droidserve

/**
 * One smart entry point for a pasted/shared URL: fetch + classify once, then dispatch.
 *
 * A direct stream, HLS manifest, or watch page becomes a single link; a multi-channel playlist
 * (IPTV `.m3u`) auto-expands into one named group of channels. This is what lets a user paste any
 * link without first deciding "single link vs. playlist import" — the classification is automatic
 * (see [StreamResolver.classify] / [LinkClassifier]). Shared by the web `add` route, the Share
 * sheet, and the in-app field so all three behave identically.
 */
/**
 * Max channels one import / paste expands into. Bounds the phone's own memory while building the
 * batch AND the `/api/links` payload it then serves — so a full global `index.m3u` (10k+ channels)
 * can't be handed to a low-RAM Android TV in one shot (where it OOMs). Matches the TV-side ceiling.
 * Every realistic regional/language/country playlist is far smaller, so this only trims the largest
 * global dumps.
 */
const val MAX_IMPORT_ENTRIES = 5_000

object LinkIngest {

    data class Result(
        val version: Int,
        val links: List<LinkStore.Link>,
        val added: Int,
        /** Non-null when the URL expanded into a channel group. */
        val group: String?,
        val playable: Boolean
    )

    fun ingest(url: String, maxEntries: Int = MAX_IMPORT_ENTRIES): Result =   // in-app card + share sheet use this
        when (val o = StreamResolver.classify(url, maxEntries)) {
            is StreamResolver.Outcome.Single -> {
                val (v, list) = LinkStore.add(o.url, o.title, o.playable)
                Result(v, list, 1, null, o.playable)
            }
            is StreamResolver.Outcome.Collection -> {
                val group = groupNameFor(url)
                val (v, list) = LinkStore.addBatch(o.entries.map { LinkStore.NewLink(it.url, it.title, it.logo, it.tvgId, it.userAgent, it.referrer, it.tvgUrl) }, group)
                Result(v, list, o.entries.size, group, true)
            }
        }

    /** Short display name for an auto-expanded playlist group: its file base name, else host. */
    internal fun groupNameFor(url: String): String {
        val afterScheme = url.substringAfter("://", url).substringBefore('#').substringBefore('?')
        val host = afterScheme.substringBefore('/')
        // Only treat the last path segment as a filename when there's an actual path component;
        // a bare host like "host.tv" must not be truncated to "host".
        val pathPart = afterScheme.substringAfter('/', "")
        val lastSeg = pathPart.trimEnd('/').substringAfterLast('/')
        val base = if (pathPart.isNotEmpty() && lastSeg.isNotBlank()) lastSeg.substringBeforeLast('.', lastSeg) else host
        return base.ifBlank { "Playlist" }.take(40)
    }
}
