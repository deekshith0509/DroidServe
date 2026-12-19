package com.deekshith.droidserve.tv

/**
 * Hard ceiling on how many channels the TV will hold from any single source (a catalog bundle, a
 * saved playlist, or the phone's `/api/links`). A low-RAM stick (Fire TV) runs out of heap well
 * before a full global `index.m3u` (10k+ channels) fits, so every ingest point stops here. Every
 * realistic regional/language/country bundle is far smaller, so in practice this only trims the
 * largest global dumps — the exact file that used to OOM the app on launch.
 */
const val MAX_CHANNELS = 5_000

/** A DroidServe phone server discovered on the LAN. */
data class DiscoveredServer(
    val name: String,
    val host: String,
    val port: Int,
    val device: String = ""
) {
    val baseUrl: String get() = "http://$host:$port"
    val displayName: String get() = device.ifEmpty { name }
}

/** Result of GET /api/info. */
data class ServerInfo(
    val name: String,
    val device: String,
    val auth: Boolean,
    val tokenQuery: String,
    val apiVersion: Int
)

/** One row in a directory listing. */
data class RemoteEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long,
    val mime: String,
    /** Absolute-from-root href (already token-suffixed) for fetching this resource. */
    val url: String,
    /** Absolute cached-thumbnail URL (/thumb/…) for image/video rows, or null. */
    val thumbUrl: String? = null,
    /** Absolute subtitle URL (WebVTT) for a video, or null. Handed to the external player. */
    val subUrl: String? = null
) {
    val isVideo: Boolean get() = mime.startsWith("video/")
    val isAudio: Boolean get() = mime.startsWith("audio/")
    val isImage: Boolean get() = mime.startsWith("image/")
    // Text-ish types that render fine in the in-app viewer. Includes common non-"text/*" MIME
    // types the server assigns (JSON/XML/JS) and subtitle files (.srt = application/x-subrip,
    // .vtt = text/vtt) — otherwise clicking a subtitle would be punted to an external player,
    // which on some TVs has no text handler (or a buggy one that crashes).
    val isText: Boolean get() = mime.startsWith("text/") ||
        mime == "application/json" || mime == "application/xml" || mime == "application/javascript" ||
        mime == "application/x-subrip" || mime == "application/x-subtitle" || mime == "application/octet-stream" &&
        name.substringAfterLast('.', "").lowercase() in TEXTISH_EXTS
    val isPlayable: Boolean get() = isVideo || isAudio
    val isThumbnailable: Boolean get() = isImage || isVideo
    val isApk: Boolean get() = mime == "application/vnd.android.package-archive" || name.endsWith(".apk", ignoreCase = true)
}

// Extensionless or octet-stream files that are really plain text (the web UI treats these inline
// too). Used as a fallback when the MIME type is uninformative.
private val TEXTISH_EXTS = setOf(
    "srt","vtt","txt","md","log","csv","ini","conf","cfg","json","xml","yaml","yml","toml",
    "kt","java","py","js","ts","c","h","cpp","sh","gradle","properties"
)

data class Listing(
    val path: String,
    val entries: List<RemoteEntry>
)

/** One folder-grouped album from /api/music. [cover] and song URLs are absolute (token-carrying). */
data class MusicAlbum(
    val path: String,
    val name: String,
    val cover: String,
    val songs: List<RemoteEntry>
)

/** One external streaming link the phone pushed to this TV (opened on demand in a native player). */
data class StreamLink(
    val id: String,
    val url: String,
    val label: String,
    val addedAt: Long,
    /** True = a direct stream (open in a video player); false = a web page (open in a browser). */
    val playable: Boolean = true,
    /** Non-null when this link is one channel of an auto-expanded playlist group. */
    val group: String? = null,
    /** Channel logo URL (IPTV tvg-logo), or null. Loaded lazily into the tile. */
    val logo: String? = null,
    /** IPTV `tvg-id`, used to match this channel against an EPG guide. */
    val tvgId: String? = null,
    /** Per-channel `#EXTVLCOPT:http-user-agent` — set on the player's data source so gated streams play. */
    val userAgent: String? = null,
    /** Per-channel `#EXTVLCOPT:http-referrer` — sent as the `Referer` header. */
    val referrer: String? = null,
    /** Playlist-level EPG guide URL (`url-tvg`), shared by every channel of the playlist, or null. */
    val tvgUrl: String? = null,
)

/** A playlist the user saved to the TV Home: a name plus the links captured at save time. */
data class SavedPlaylist(
    val name: String,
    val channels: List<StreamLink>
)

/** A saved-search result: a link plus the playlist it came from ([from] is null for a standalone link). */
data class SavedHit(
    val link: StreamLink,
    val from: String?
)

/** A real-time command pushed from the phone (controller) to this TV (player). */
data class CastCommand(
    val action: String,
    val url: String,
    val mime: String,
    val subUrl: String? = null
)
