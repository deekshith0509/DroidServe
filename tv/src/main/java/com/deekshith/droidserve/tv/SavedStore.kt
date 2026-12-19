package com.deekshith.droidserve.tv

import android.content.Context
import android.util.JsonReader
import android.util.JsonWriter
import java.io.File
import java.util.concurrent.Executors

/**
 * TV-local persistence for the saved playlists + links shown on the main screen. Saved items are
 * self-contained (external stream URLs), so they play with no phone connected.
 *
 * Backed by a JSON file in filesDir (not SharedPreferences, which isn't safe for multi-MB blobs —
 * a full IPTV index saved as a playlist can be several MB). Load and save both STREAM the file
 * (android.util.JsonReader / JsonWriter) rather than building an in-memory JSON tree: a tree over a
 * multi-MB blob used to OOM the main thread during launch (this store is created in the ViewModel
 * constructor). Load also caps each list at [MAX_CHANNELS] / [MAX_PLAYLISTS], so even a pre-existing
 * oversized file loads bounded — the first save afterwards rewrites it trimmed.
 */
class SavedStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, "saved_links.json")
    private val io = Executors.newSingleThreadExecutor()

    private val playlistList = ArrayList<SavedPlaylist>()
    private val channelList = ArrayList<StreamLink>()

    init {
        runCatching {
            if (file.exists()) file.inputStream().use { fis ->
                JsonReader(fis.reader(Charsets.UTF_8)).use { r -> readRoot(r) }
            }
        }
    }

    private fun readRoot(r: JsonReader) {
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "playlists" -> {
                    r.beginArray()
                    while (r.hasNext()) {
                        if (playlistList.size >= MAX_PLAYLISTS) { r.skipValue(); continue }
                        playlistList.add(readPlaylist(r))
                    }
                    r.endArray()
                }
                "channels" -> {
                    r.beginArray()
                    while (r.hasNext()) {
                        if (channelList.size >= MAX_CHANNELS) { r.skipValue(); continue }
                        channelList.add(readLink(r))
                    }
                    r.endArray()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
    }

    private fun readPlaylist(r: JsonReader): SavedPlaylist {
        var name = ""
        val channels = ArrayList<StreamLink>()
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "name" -> name = r.nextString()
                "channels" -> {
                    r.beginArray()
                    while (r.hasNext()) {
                        if (channels.size >= MAX_CHANNELS) { r.skipValue(); continue }
                        channels.add(readLink(r))
                    }
                    r.endArray()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
        return SavedPlaylist(name, channels)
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

    private fun writeLink(w: JsonWriter, l: StreamLink) {
        w.beginObject()
        w.name("id").value(l.id)
        w.name("url").value(l.url)
        w.name("label").value(l.label)
        w.name("addedAt").value(l.addedAt)
        w.name("playable").value(l.playable)
        l.group?.let { w.name("group").value(it) }
        l.logo?.let { w.name("logo").value(it) }
        l.tvgId?.let { w.name("tvgId").value(it) }
        l.userAgent?.let { w.name("userAgent").value(it) }
        l.referrer?.let { w.name("referrer").value(it) }
        l.tvgUrl?.let { w.name("tvgUrl").value(it) }
        w.endObject()
    }

    @Synchronized fun playlists(): List<SavedPlaylist> = ArrayList(playlistList)
    @Synchronized fun channels(): List<StreamLink> = ArrayList(channelList)
    @Synchronized fun isPlaylistSaved(name: String): Boolean = playlistList.any { it.name == name }
    @Synchronized fun isChannelSaved(id: String): Boolean = channelList.any { it.id == id }

    /** Save newest-first; re-saving a name replaces it. No-op for an empty link list. Oversized
     *  playlists are trimmed to [MAX_CHANNELS] so the saved file (and next launch's load) stays bounded. */
    @Synchronized fun savePlaylist(name: String, channels: List<StreamLink>) {
        if (channels.isEmpty()) return
        val capped = if (channels.size > MAX_CHANNELS) channels.take(MAX_CHANNELS) else channels
        playlistList.removeAll { it.name == name }
        if (playlistList.size >= MAX_PLAYLISTS) playlistList.subList(MAX_PLAYLISTS - 1, playlistList.size).clear()
        playlistList.add(0, SavedPlaylist(name, capped))
        persist()
    }

    @Synchronized fun saveChannel(link: StreamLink) {
        channelList.removeAll { it.id == link.id }
        channelList.add(0, link)
        persist()
    }

    @Synchronized fun removePlaylist(name: String) {
        if (playlistList.removeAll { it.name == name }) persist()
    }

    @Synchronized fun removeChannel(id: String) {
        if (channelList.removeAll { it.id == id }) persist()
    }

    fun close() { io.shutdown() }

    // Snapshot on the caller's thread (cheap ref copy), then STREAM-write the file off-thread with
    // JsonWriter — no intermediate JSON tree or giant String, so even a 5k-channel playlist writes
    // in bounded memory.
    private fun persist() {
        val pls = ArrayList(playlistList)
        val chs = ArrayList(channelList)
        io.execute {
            // Atomic replace: write a temp file then rename, so a kill / disk-full mid-write can't
            // truncate saved_links.json and silently wipe every saved playlist on next launch.
            runCatching {
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.bufferedWriter().use { bw ->
                    JsonWriter(bw).use { w ->
                        w.beginObject()
                        w.name("playlists").beginArray()
                        for (p in pls) {
                            w.beginObject()
                            w.name("name").value(p.name)
                            w.name("channels").beginArray()
                            for (l in p.channels) writeLink(w, l)
                            w.endArray()
                            w.endObject()
                        }
                        w.endArray()
                        w.name("channels").beginArray()
                        for (l in chs) writeLink(w, l)
                        w.endArray()
                        w.endObject()
                    }
                }
                if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
            }
        }
    }
}

// A low-RAM TV can hold only so many saved playlists; this bounds the saved file and the main-screen
// list-building. Generous — a normal user saves a handful.
private const val MAX_PLAYLISTS = 200
