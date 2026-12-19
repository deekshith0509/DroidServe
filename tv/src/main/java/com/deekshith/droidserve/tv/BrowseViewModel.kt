package com.deekshith.droidserve.tv

import android.app.Application
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.deekshith.droidserve.tv.ui.GridDensity
import org.json.JSONObject

enum class SortMode { DEFAULT, NAME, SIZE }

enum class ViewerKind { TEXT, IMAGE }

enum class ApkPhase { DOWNLOADING, READY, FAILED }

enum class CatalogTab { FEATURED, LANGUAGES, COUNTRIES, CATEGORIES }

/** One row of the TV guide: a channel plus its now/next programme (null when no guide data). */
data class GuideRow(val index: Int, val channel: StreamLink, val epg: EpgNowNext?)

/** A newer GitHub release available for self-install. */
data class UpdateInfo(val tag: String, val url: String)

/** A media stream to hand to the OS default player (VLC/MX/etc) via ACTION_VIEW. */
data class OpenRequest(
    val url: String,
    val mime: String,
    val subUrl: String? = null,
    /** Resume position in ms to hand the external player, or 0 to start from the beginning. */
    val resumeMs: Long = 0L,
    /** Always show the "Open with" chooser (used for pasted links so the user picks their player). */
    val forceChooser: Boolean = false
)

/** The screen the UI is currently showing. */
sealed interface UiScreen {
    data class Discovery(
        val servers: List<DiscoveredServer> = emptyList(),
        val error: String? = null,
        val connecting: Boolean = false,
        val scanning: Boolean = false,
        val savedPlaylists: List<SavedPlaylist> = emptyList(),
        val savedChannels: List<StreamLink> = emptyList(),
        val filter: String = "",
        val showAll: Boolean = false,
        val lastChannel: StreamLink? = null,
        val recentChannels: List<StreamLink> = emptyList(),
    ) : UiScreen {
        private val f get() = filter.trim().lowercase()
        // Flat "All" view: every link (standalone + inside every playlist), each tagged with its
        // source playlist, deduped, filtered (label OR url) and sorted A–Z.
        val allLinks: List<SavedHit> get() =
            (savedChannels.map { SavedHit(it, null) } +
                savedPlaylists.flatMap { p -> p.channels.map { SavedHit(it, p.name) } })
                .let { list -> if (f.isEmpty()) list else list.filter { it.link.label.lowercase().contains(f) || it.link.url.lowercase().contains(f) } }
                .distinctBy { it.link.id }
                .sortedBy { it.link.label.lowercase() }
        val shownPlaylists: List<SavedPlaylist> get() =
            (if (f.isEmpty()) savedPlaylists else savedPlaylists.filter { it.name.lowercase().contains(f) })
                .sortedBy { it.name.lowercase() }
        // When searching, surface matching links from INSIDE saved playlists too (recursive), each
        // tagged with its source playlist ([SavedHit.from]) so the result shows where it lives.
        // Matches label OR url so playlists with URL-ish labels are still searchable; auto-sorted.
        val shownChannels: List<SavedHit> get() =
            if (f.isEmpty()) savedChannels.map { SavedHit(it, null) }.sortedBy { it.link.label.lowercase() }
            else {
                val standalone = savedChannels
                    .filter { it.label.lowercase().contains(f) || it.url.lowercase().contains(f) }
                    .map { SavedHit(it, null) }
                val inPlaylists = savedPlaylists.flatMap { p ->
                    p.channels
                        .filter { it.label.lowercase().contains(f) || it.url.lowercase().contains(f) }
                        .map { SavedHit(it, p.name) }
                }
                (standalone + inPlaylists).distinctBy { it.link.id }.sortedBy { it.link.label.lowercase() }
            }
    }

    /**
     * Password prompt for a protected server.
     * @param savedUsername/savedPassword non-null when we remember a prior successful login for
     *   this server, so the UI can offer "Use saved password" instead of forcing a re-type.
     */
    data class Auth(
        val server: DiscoveredServer,
        val error: String? = null,
        val savedUsername: String? = null,
        val savedPassword: String? = null
    ) : UiScreen {
        val hasSaved: Boolean get() = savedPassword != null
    }

    data class Browse(
        val server: DiscoveredServer,
        val path: String,
        val entries: List<RemoteEntry>,   // filtered + sorted for display
        val total: Int,
        val fileCount: Int,
        val dirCount: Int,
        val totalBytes: Long,
        val filter: String = "",
        val sort: SortMode = SortMode.DEFAULT,
        val loading: Boolean = false,
        val error: String? = null,
        val casting: OpenRequest? = null,  // transient toast when a phone casts to us
        val gridMode: Boolean = true,      // poster grid vs list in the browse screen
        val focusIndex: Int = 0            // item to focus on (re)entry — the one last opened in this folder
    ) : UiScreen

    /**
     * In-app viewer for text and images. Rendering these in-app (instead of firing an external
     * ACTION_VIEW) means a TV with no text/image app — or a buggy one — never breaks the flow,
     * and there's no jarring app switch on a 10-foot UI. Only video delegates to a native
     * player, where hardware decoding actually matters.
     */
    data class Viewer(
        val server: DiscoveredServer,
        val name: String,
        val kind: ViewerKind,
        val imageUrl: String? = null,      // for images
        val text: String? = null,          // for text (loaded)
        val loading: Boolean = false,
        val error: String? = null
    ) : UiScreen

    /**
     * In-app audio player. Audio decoding is cheap and MediaPlayer handles mp3/aac/ogg/wav/flac
     * natively on every Android version, so we play songs in-app rather than handing them to an
     * external app (which may be missing or buggy). [queue] is the folder's audio files so the
     * user gets prev/next; [index] is the currently-playing track.
     */
    data class AudioPlayer(
        val server: DiscoveredServer,
        val queue: List<RemoteEntry>,
        val index: Int
    ) : UiScreen {
        val current: RemoteEntry get() = queue[index]
        val hasPrev: Boolean get() = index > 0
        val hasNext: Boolean get() = index < queue.lastIndex
    }

    /** Downloading an APK from the phone, then handing it to the system installer (no ADB). */
    data class ApkInstall(
        val server: DiscoveredServer,
        val name: String,
        val phase: ApkPhase,
        val progress: Int = 0,
        val error: String? = null
    ) : UiScreen

    /** Recursive, folder-grouped music library (albums grid, searchable). */
    data class MusicLibrary(
        val server: DiscoveredServer,
        val albums: List<MusicAlbum>,
        val loading: Boolean = false,
        val error: String? = null,
        val filter: String = ""
    ) : UiScreen {
        val shown: List<MusicAlbum> get() =
            if (filter.isBlank()) albums else filter.trim().lowercase().let { f ->
                albums.filter { it.name.lowercase().contains(f) || it.songs.any { s -> s.name.lowercase().contains(f) } }
            }
    }

    /** One album's song list. */
    data class AlbumSongs(
        val server: DiscoveredServer,
        val album: MusicAlbum
    ) : UiScreen

    /**
     * Streaming links the phone pushed. Updated live via long-poll; the user picks one with the
     * remote to open in an external player. We never auto-launch — the list is the whole point.
     */
    data class Links(
        val server: DiscoveredServer,
        val links: List<StreamLink>,
        val loading: Boolean = false,
        val error: String? = null
    ) : UiScreen

    /** Channels of one auto-expanded playlist group, drilled into from [Links]. */
    data class LinkGroup(
        val server: DiscoveredServer,
        val group: String,
        val links: List<StreamLink>
    ) : UiScreen

    /** A saved playlist's channels, opened from the saved list on [Discovery]. */
    data class PlaylistDetail(
        val name: String,
        val links: List<StreamLink>,
        val filter: String = ""
    ) : UiScreen {
        val shown: List<StreamLink> get() = filter.trim().lowercase().let { f ->
            (if (f.isEmpty()) links else links.filter { it.label.lowercase().contains(f) || it.url.lowercase().contains(f) })
                .sortedBy { it.label.lowercase() }
        }
    }

    /**
     * Full-screen native player (Media3/ExoPlayer) with D-pad channel flipping over [channels],
     * a toggleable overlay channel list, number-zapping, and an optional now/next EPG bar. This is
     * what lets the user flip IPTV channels in-app instead of bouncing out to VLC per channel.
     */
    data class ChannelPlayer(
        val channels: List<StreamLink>,
        val index: Int,
        val overlayOpen: Boolean = false,
        val numberInput: String = "",
        val epg: EpgNowNext? = null,
        /** The channel we were on before this one, for the remote's "last channel" flip-back. */
        val prevIndex: Int? = null,
        /** Non-null when these channels came from a named source (catalog bundle), enabling "Save to Home". */
        val title: String? = null,
        /** Resolver state for the current channel (Idle/Resolving/Ready/Failed). */
        val resolve: ResolveState = ResolveState.Idle,
    ) : UiScreen {
        val current: StreamLink get() = channels[index]
        val canGuide: Boolean get() = channels.any { it.tvgUrl != null } || channels.any { it.tvgId != null }
    }

    /** The in-app iptv-org "Discover" catalog: browse Language/Country/Category bundles and load one. */
    data class Catalog(
        val tab: CatalogTab = CatalogTab.FEATURED,
        val data: IptvCatalog.Data? = null,
        val loading: Boolean = true,
        val error: String? = null,
        /** Label of a bundle currently being fetched, for a loading overlay. */
        val loadingBundle: String? = null,
    ) : UiScreen {
        val entries: List<IptvCatalog.Entry> get() = when (tab) {
            CatalogTab.FEATURED -> data?.featured ?: emptyList()
            CatalogTab.LANGUAGES -> data?.languages ?: emptyList()
            CatalogTab.COUNTRIES -> data?.countries ?: emptyList()
            CatalogTab.CATEGORIES -> data?.categories ?: emptyList()
        }
    }

    /** The now/next TV guide for the current playlist (built from its XMLTV `url-tvg`, when present). */
    data class EpgGuide(
        val channels: List<StreamLink>,
        val rows: List<GuideRow>,
        val loading: Boolean,
        val title: String?,
        val currentIndex: Int,
    ) : UiScreen
}

class BrowseViewModel(app: Application) : AndroidViewModel(app) {

    @OptIn(UnstableApi::class)
    val exoPlayer: ExoPlayer = run {
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 2_500, 2_500)
            .build()
        ExoPlayer.Builder(app)
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setLoadControl(loadControl)
            .build()
            .apply {
                playWhenReady = true
                setWakeMode(C.WAKE_MODE_NETWORK)
            }
    }

    private val discovery = ServerDiscovery(app)
    private val scanner = SubnetScanner(app)
    private val creds = CredentialStore(app)
    private val playback = PlaybackStore(app)
    private val saved = SavedStore(app)
    private val history = HistoryStore(app)
    private val prefs = app.getSharedPreferences("ds_tv", android.content.Context.MODE_PRIVATE)
    // Default to the list view: DroidServe serves arbitrary files that usually have no artwork, so
    // a list reads better than a poster wall. Users can switch to the grid, which is then remembered.
    private var gridMode = prefs.getBoolean("grid", false)
    private var showAll = prefs.getBoolean("showall", false)   // main-screen flat "All links" view

    // Launch at Home (saved playlists/channels). Discovery is reached via "Connect PC".
    // Launch at the device picker (Discovery), which also surfaces saved playlists/channels below
    // the servers so they're reachable without connecting to a phone.
    private val _screen = MutableStateFlow<UiScreen>(UiScreen.Discovery(savedPlaylists = saved.playlists(), savedChannels = saved.channels(), showAll = showAll, lastChannel = loadLastChannel(), recentChannels = history.get()))
    val screen: StateFlow<UiScreen> = _screen.asStateFlow()

    private val _connection = MutableStateFlow(ConnectionState.Live)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    val vlcInstalled: Boolean get() = VlcLauncher.isInstalled(getApplication())

    // One-shot events telling the Activity to fire an ACTION_VIEW intent (open in native player).
    private val _open = MutableSharedFlow<OpenRequest>(extraBufferCapacity = 4)
    val open: SharedFlow<OpenRequest> = _open.asSharedFlow()

    // One-shot events telling the Activity to launch the system package installer on a local APK.
    private val _install = MutableSharedFlow<java.io.File>(extraBufferCapacity = 2)
    val install: SharedFlow<java.io.File> = _install.asSharedFlow()

    // One-shot user-facing status messages the Activity shows as a Toast.
    private val _toast = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val toast: SharedFlow<String> = _toast.asSharedFlow()

    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo: StateFlow<UpdateInfo?> = _updateInfo.asStateFlow()

    private val _updateDownloading = MutableStateFlow(false)
    val updateDownloading: StateFlow<Boolean> = _updateDownloading.asStateFlow()

    private val _updateProgress = MutableStateFlow(0)
    val updateProgress: StateFlow<Int> = _updateProgress.asStateFlow()

    private var lastApkFile: java.io.File? = null

    private var musicAlbums: List<MusicAlbum> = emptyList()
    private var musicFilter: String = ""   // persist so AlbumSongs→Back restores search
    private var musicContext: MusicAlbum? = null   // set when a song is played from the music UI

    private var client: DroidServeClient? = null
    private var rawEntries: List<RemoteEntry> = emptyList()
    private var currentPath: String = ""     // last opened folder, so the viewer can return to it
    private var browseFilter: String = ""    // persist filter so Back from viewer/player preserves search
    private var browseSort: SortMode = SortMode.DEFAULT
    private val folderFocus = HashMap<String, String>()  // path → name of the entry last opened there, to restore focus on Back
    private var pollJob: Job? = null
    private var linksJob: Job? = null
    private var streamLinks: List<StreamLink> = emptyList()
    private var linkVersion = -1
    private var connectedBase: String? = null
    private var connectedCreds: Pair<String, String?>? = null

    // Merged results keyed by "host:port" so mDNS + subnet-probe fallback never duplicate.
    private val discovered = LinkedHashMap<String, DiscoveredServer>()
    private var scanJob: Job? = null

    // Native channel player: the screen to return to on Back, plus the EPG/number-zap jobs.
    private var playerReturn: UiScreen? = null
    private var epgJob: Job? = null
    private var zapJob: Job? = null
    private var catalogData: IptvCatalog.Data? = null   // cached iptv-org index, loaded once
    private var guidePlayer: UiScreen.ChannelPlayer? = null   // player to restore when leaving the TV guide
    private var remoteJob: Job? = null   // phone-as-remote: poll the phone for channel commands
    private var reportJob: Job? = null   // single-flight now-playing POST (dropped on rapid channel flips)
    private var apkJob: Job? = null      // in-flight APK download (cancel on Back so the installer can't fire late)
    private var connectJob: Job? = null
    private val connectionRequests = NavigationRequests()
    private val folderRequests = NavigationRequests()
    private var browseJob: Job? = null   // in-flight folder load (cancel on Back / new open so paths can't race)

    init {
        GridDensity.intValue = prefs.getInt("density", 1)   // restore app-wide grid density
        // Primary: live mDNS/NSD — every phone advertising _droidserve._tcp appears here,
        // at near-zero cost (no polling, no sockets). This is the whole discovery story on
        // networks that allow multicast.
        viewModelScope.launch {
            discovery.discover().collect { servers ->
                servers.forEach { discovered["${it.host}:${it.port}"] = it }
                publish()
            }
        }
        // Fallback: ONE subnet probe on launch, for networks that block mDNS multicast so a
        // reachable phone would otherwise never appear. Deliberately not a loop — continuous
        // scanning saturates a weak TV's single Wi-Fi NIC and starves other tools (adb /
        // atvtools). The user can re-scan on demand from the picker.
        scanOnce()
        viewModelScope.launch(Dispatchers.IO) { checkForUpdate() }
    }

    /** Run a single polite subnet sweep. No-op if one is already in flight. */
    fun scanOnce() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            (_screen.value as? UiScreen.Discovery)?.let { _screen.value = it.copy(scanning = true) }
            try {
                val found = withContext(Dispatchers.IO) { scanner.scan() }
                found.forEach { discovered["${it.host}:${it.port}"] = it }
            } catch (_: Exception) {}
            (_screen.value as? UiScreen.Discovery)?.let {
                _screen.value = it.copy(servers = discovered.values.toList(), scanning = false)
            }
        }
    }

    /** User-triggered rescan from the picker. */
    fun rescan() = scanOnce()

    private fun publish() {
        (_screen.value as? UiScreen.Discovery)?.let { cur ->
            _screen.value = cur.copy(servers = discovered.values.toList())
        }
    }

    fun connect(server: DiscoveredServer) {
        clearConnection()
        val request = connectionRequests.begin()
        _screen.value = discoveryScreen(connecting = true)
        connectJob = viewModelScope.launch {
            try {
                val probe = DroidServeClient(server.baseUrl)
                val info = withContext(Dispatchers.IO) { probe.fetchInfo() }
                if (!connectionRequests.isCurrent(request)) return@launch
                val enriched = server.copy(device = info.device)
                if (info.auth) {
                    promptOrUseSaved(enriched)
                } else {
                    client = probe
                    connectedBase = server.baseUrl
                    connectedCreds = "" to null
                    startPollLoop()
                    openFolder(enriched, "")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthException) {
                if (!connectionRequests.isCurrent(request)) return@launch
                // A properly-secured server requires credentials even for /api/info, so the
                // probe itself 401s. That is NOT an error — it means "log in". If we already
                // remember a working password for this server, try it automatically; otherwise
                // show the prompt (pre-filled with any saved value).
                promptOrUseSaved(server)
            } catch (e: Exception) {
                if (!connectionRequests.isCurrent(request)) return@launch
                val msg = when (e) {
                    is java.net.SocketTimeoutException -> "Connection timed out — is the phone on the same Wi-Fi?"
                    is java.net.ConnectException -> "Connection refused — is DroidServe running on the phone?"
                    else -> e.message ?: "Unknown error"
                }
                _screen.value = discoveryScreen(error = "Could not reach ${server.host}:${server.port} — $msg")
            }
        }
    }

    // Decide what to show for a protected server: silently reuse a remembered password when we
    // have one (so a returning user isn't asked again), else present the password prompt.
    private fun promptOrUseSaved(server: DiscoveredServer) {
        val saved = creds.get(server.host, server.port)
        if (saved != null) {
            // Try the saved password automatically first.
            attemptAuth(server, saved.username, saved.password, remember = true, fromSaved = true)
        } else {
            _screen.value = UiScreen.Auth(server)
        }
    }

    fun connectManual(host: String, port: Int) =
        connect(DiscoveredServer("$host:$port", host, port))

    /** Called from the Auth screen's Connect button. [remember] persists creds on success. */
    fun submitAuth(server: DiscoveredServer, username: String, password: String, remember: Boolean = true) =
        attemptAuth(server, username, password, remember, fromSaved = false)

    // Shared auth attempt used by both a fresh login and an automatic saved-password retry.
    // On success: opens the server (and optionally remembers the credentials). On failure:
    // shows the password prompt. When a *saved* password fails (server password changed), the
    // stale entry is forgotten and the prompt explains why.
    private fun attemptAuth(
        server: DiscoveredServer, username: String, password: String,
        remember: Boolean, fromSaved: Boolean
    ) {
        connectJob?.cancel()
        val request = connectionRequests.begin()
        connectJob = viewModelScope.launch {
            try {
                val c = DroidServeClient(server.baseUrl, username, password)
                withContext(Dispatchers.IO) { c.listDir("") }
                if (!connectionRequests.isCurrent(request)) return@launch
                client = c
                connectedBase = server.baseUrl
                connectedCreds = username to password
                if (remember) creds.save(server.host, server.port, username, password)
                startPollLoop()
                openFolder(server, "")
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthException) {
                if (!connectionRequests.isCurrent(request)) return@launch
                if (fromSaved) {
                    // The remembered password no longer works (server password changed). Drop it
                    // and ask the user for the new one, pre-filling the old username.
                    creds.forget(server.host, server.port)
                    _screen.value = UiScreen.Auth(server,
                        error = "Saved password no longer works — enter the new one",
                        savedUsername = username)
                } else {
                    _screen.value = UiScreen.Auth(server, error = "Wrong password, try again",
                        savedUsername = username)
                }
            } catch (e: Exception) {
                if (!connectionRequests.isCurrent(request)) return@launch
                _screen.value = UiScreen.Auth(server, error = e.message ?: "Failed",
                    savedUsername = username)
            }
        }
    }

    /** Forget the saved password for a server (offered from the Auth screen). */
    fun forgetSaved(server: DiscoveredServer) {
        connectJob?.cancel()
        connectionRequests.invalidate()
        creds.forget(server.host, server.port)
        _screen.value = UiScreen.Auth(server)
    }

    fun openFolder(server: DiscoveredServer, path: String) {
        val request = folderRequests.begin()
        _screen.value = UiScreen.Browse(server, path, emptyList(), 0, 0, 0, 0, loading = true)
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            try {
                val listing = withContext(Dispatchers.IO) {
                    // Reuse the authenticated client from connect()/submitAuth(). The fallback
                    // rebuilds it from the stored creds (not a bare, credential-less client) so a
                    // protected server never 401s just because `client` was lost.
                    val c = client ?: run {
                        val (u, p) = connectedCreds ?: ("" to null)
                        DroidServeClient(connectedBase ?: server.baseUrl, u, p).also { client = it }
                    }
                    c.listDir(path)
                }
                if (!folderRequests.isCurrent(request)) return@launch
                rawEntries = listing.entries
                currentPath = path
                browseFilter = ""           // new folder: clear filter/sort so we don't carry a stale query
                browseSort = SortMode.DEFAULT
                _screen.value = render(server, path, "", SortMode.DEFAULT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthException) {
                if (!folderRequests.isCurrent(request)) return@launch
                // Credentials went stale (server restarted with a new token) — re-prompt.
                _screen.value = UiScreen.Auth(server, error = "Session expired, sign in again")
            } catch (e: Exception) {
                if (!folderRequests.isCurrent(request)) return@launch
                _screen.value = UiScreen.Browse(server, path, emptyList(), 0, 0, 0, 0,
                    error = e.message ?: "Failed to load")
            }
        }
    }

    fun setFilter(text: String) {
        val cur = _screen.value as? UiScreen.Browse ?: return
        browseFilter = text
        _screen.value = render(cur.server, cur.path, text, cur.sort)
    }

    fun setSort(mode: SortMode) {
        val cur = _screen.value as? UiScreen.Browse ?: return
        browseSort = mode
        _screen.value = render(cur.server, cur.path, cur.filter, mode)
    }

    private fun render(server: DiscoveredServer, path: String, filter: String, sort: SortMode): UiScreen.Browse {
        val f = filter.trim().lowercase()
        var shown = if (f.isEmpty()) rawEntries else rawEntries.filter { it.name.lowercase().contains(f) }
        shown = when (sort) {
            SortMode.DEFAULT -> shown
            SortMode.NAME -> shown.sortedWith(compareBy({ if (it.isDir) 0 else 1 }, { it.name.lowercase() }))
            SortMode.SIZE -> shown.sortedWith(compareBy({ if (it.isDir) 0 else 1 }, { -it.size }))
        }
        val focusName = folderFocus[path]
        return UiScreen.Browse(
            server = server, path = path, entries = shown,
            total = rawEntries.size,
            fileCount = rawEntries.count { !it.isDir },
            dirCount = rawEntries.count { it.isDir },
            totalBytes = rawEntries.filter { !it.isDir }.sumOf { it.size },
            filter = filter, sort = sort,
            gridMode = gridMode,
            focusIndex = focusName?.let { n -> shown.indexOfFirst { it.name == n } }?.coerceAtLeast(0) ?: 0,
        )
    }

    fun toggleView() {
        gridMode = !gridMode
        prefs.edit().putBoolean("grid", gridMode).apply()
        (_screen.value as? UiScreen.Browse)?.let { _screen.value = it.copy(gridMode = gridMode) }
    }

    /** Cycle the app-wide grid density (cozy → compact → dense); every grid re-adapts immediately. */
    fun cycleDensity() {
        GridDensity.intValue = (GridDensity.intValue + 1) % 3
        prefs.edit().putInt("density", GridDensity.intValue).apply()
    }

    /** Re-fire the install intent for the already-downloaded APK (e.g. after granting unknown sources). */
    fun installReady() { lastApkFile?.let { _install.tryEmit(it) } }

    // ── Music library ─────────────────────────────────────────────────────
    fun openMusic() {
        val server = (_screen.value as? UiScreen.Browse)?.server ?: return
        val request = connectionRequests.current()
        musicContext = null
        _screen.value = UiScreen.MusicLibrary(server, musicAlbums, loading = musicAlbums.isEmpty(), filter = musicFilter)
        viewModelScope.launch {
            try {
                val albums = withContext(Dispatchers.IO) {
                    val c = client ?: run {
                        val (u, p) = connectedCreds ?: ("" to null)
                        DroidServeClient(connectedBase ?: server.baseUrl, u, p)
                    }
                    c.fetchMusic()
                }
                if (!connectionRequests.isCurrent(request)) return@launch
                musicAlbums = albums
                (_screen.value as? UiScreen.MusicLibrary)?.let { _screen.value = it.copy(albums = albums, loading = false) }
            } catch (e: Exception) {
                if (!connectionRequests.isCurrent(request)) return@launch
                (_screen.value as? UiScreen.MusicLibrary)?.let { _screen.value = it.copy(loading = false, error = e.message ?: "Failed to load music") }
            }
        }
    }

    fun setMusicFilter(text: String) {
        musicFilter = text
        (_screen.value as? UiScreen.MusicLibrary)?.let { _screen.value = it.copy(filter = text) }
    }

    fun openAlbum(album: MusicAlbum) {
        (_screen.value as? UiScreen.MusicLibrary)?.let { _screen.value = UiScreen.AlbumSongs(it.server, album) }
    }

    fun playSong(album: MusicAlbum, index: Int) {
        val server = (_screen.value as? UiScreen.AlbumSongs)?.server ?: return
        musicContext = album
        _screen.value = UiScreen.AudioPlayer(server, album.songs, index)
    }

    // ── Streaming links ────────────────────────────────────────────────────
    fun openLinks() {
        val request = connectionRequests.current()
        val server = (_screen.value as? UiScreen.Browse)?.server ?: return
        _screen.value = UiScreen.Links(server, streamLinks, loading = streamLinks.isEmpty() && linkVersion < 0)
        // Refresh now so an opened tab is never stale, even if the background poll just missed one.
        viewModelScope.launch {
            try {
                val (v, list) = withContext(Dispatchers.IO) { linksClient().fetchLinks() }
                if (!connectionRequests.isCurrent(request)) return@launch
                linkVersion = v; streamLinks = list
                (_screen.value as? UiScreen.Links)?.let { _screen.value = it.copy(links = list, loading = false) }
            } catch (e: Exception) {
                if (!connectionRequests.isCurrent(request)) return@launch
                (_screen.value as? UiScreen.Links)?.let { _screen.value = it.copy(loading = false, error = e.message ?: "Failed to load") }
            }
        }
    }

    /**
     * Open a pasted link via the chooser. A resolved direct stream is typed as video/audio so the
     * native players (VLC/MX/Kodi) are offered; a page we couldn't resolve is left untyped so the
     * chooser offers a browser (which runs the page's own JS player) instead of bouncing a player.
     */
    fun onLinkClick(link: StreamLink) {
        // A link that was sent individually (not a channel of an auto-expanded m3u/IPTV playlist)
        // is a standalone third-party stream — hand it to a dedicated external player (VLC/MX) via
        // VlcLauncher so its per-channel UA/Referer survive the handoff. Only channels that came
        // from a bulk playlist (group != null) play in the in-app Media3 player.
        // A link sent individually (not a channel of a bulk m3u/IPTV playlist) is a standalone
        // third-party stream → always an external video player; group channels play in-app.
        if (link.group == null) { playExternally(link); return }
        if (!link.playable && !link.url.startsWith("http", true)) {
            _open.tryEmit(OpenRequest(link.url, "", forceChooser = true)); return
        }
        if (!link.playable) {
            viewModelScope.launch {
                _toast.tryEmit("Resolving stream…")
                val resolved = StreamResolver.resolveForPlay(getApplication(), link)
                if (resolved.playable) {
                    val ctx = channelContext()
                    val queue = if (ctx.any { it.id == link.id }) ctx else listOf(resolved)
                    openChannelPlayer(queue, queue.indexOfFirst { it.id == resolved.id }.coerceAtLeast(0))
                } else {
                    _open.tryEmit(OpenRequest(link.url, "", forceChooser = true))
                }
            }
            return
        }
        val ctx = channelContext()
        val queue = if (ctx.any { it.id == link.id }) ctx else listOf(link)
        openChannelPlayer(queue, queue.indexOfFirst { it.id == link.id }.coerceAtLeast(0))
    }

    // The ordered, playable channels of whichever list the click came from, so the player flips
    // through exactly what the user was looking at.
    private fun channelContext(): List<StreamLink> = when (val s = _screen.value) {
        is UiScreen.LinkGroup -> s.links.filter { it.playable }
        is UiScreen.PlaylistDetail -> s.shown.filter { it.playable }
        is UiScreen.Links -> s.links.filter { it.group == null && it.playable }
        is UiScreen.Discovery -> s.savedChannels.filter { it.playable }
        else -> emptyList()
    }

    // ── Native channel player ──────────────────────────────────────────────
    fun openChannelPlayer(channels: List<StreamLink>, index: Int, title: String? = null) {
        if (channels.isEmpty()) return
        val i = index.coerceIn(0, channels.lastIndex)
        playerReturn = _screen.value
        _screen.value = UiScreen.ChannelPlayer(channels, i, title = title)
        history.record(channels[i])
        loadEpg(channels[i])
        startRemoteLoop(); reportNowPlaying()
    }

    // ── Phone-as-remote: report now-playing + apply channel commands from the phone web UI ──
    private fun reportNowPlaying() {
        val base = connectedBase ?: return
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        val (u, p) = connectedCreds ?: ("" to null)
        val label = s.current.label; val idx = s.index; val total = s.channels.size
        reportJob?.cancel()
        reportJob = viewModelScope.launch { withContext(Dispatchers.IO) { runCatching { DroidServeClient(base, u, p).reportNowPlaying(label, idx, total) } } }
    }

    // Leaving the player entirely (Back): release the stream + hardware codecs so audio never keeps
    // playing on the Home/Browse screen, and clear the phone's "now playing" so the web UI doesn't
    // show a stale channel forever. NOT called when entering the EPG guide — that keeps audio warm.
    private fun stopPlayer() {
        runCatching { exoPlayer.stop(); exoPlayer.clearMediaItems() }
        val base = connectedBase ?: return
        val (u, p) = connectedCreds ?: ("" to null)
        reportJob?.cancel()
        reportJob = viewModelScope.launch { withContext(Dispatchers.IO) { runCatching { DroidServeClient(base, u, p).reportNowPlaying("", 0, 0) } } }
    }

    private fun startRemoteLoop() {
        val request = connectionRequests.current()
        remoteJob?.cancel()
        val base = connectedBase ?: return   // only when connected to a phone
        val (u, p) = connectedCreds ?: ("" to null)
        remoteJob = viewModelScope.launch {
            val c = DroidServeClient(base, u, p)
            var since = -1
            while (isActive) {
                val res = try { withContext(Dispatchers.IO) { c.pollRemote(since) } }
                catch (e: Exception) { kotlinx.coroutines.delay(3000); null }
                if (!connectionRequests.isCurrent(request)) return@launch
                if (res != null) {
                    since = res.first
                    if (_screen.value is UiScreen.ChannelPlayer) when (val cmd = res.second) {
                        "up" -> channelPrev()
                        "down" -> channelNext()
                        else -> cmd.toIntOrNull()?.let { jumpToChannel(it - 1) }
                    }
                }
            }
        }
    }

    private fun stopRemoteLoop() { remoteJob?.cancel(); remoteJob = null }

    /** Save the current player's channels to the TV Home (a named catalog bundle). */
    fun saveCurrentPlayerToHome() {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        val name = s.title ?: return
        saved.savePlaylist(name, s.channels)
        refreshDiscovery()
    }

    // ── iptv-org Discover catalog ──────────────────────────────────────────
    fun openCatalog() {
        // Featured + Languages are instant (static); only Countries/Categories need a fetch.
        val data = catalogData ?: IptvCatalog.Data(IptvCatalog.featured(), IptvCatalog.languages(), emptyList(), emptyList())
        _screen.value = UiScreen.Catalog(data = data, loading = catalogData == null)
        if (catalogData == null) viewModelScope.launch {
            try {
                val (countries, categories) = IptvCatalog.fetchRemote()
                val full = IptvCatalog.Data(IptvCatalog.featured(), IptvCatalog.languages(), countries, categories)
                catalogData = full
                (_screen.value as? UiScreen.Catalog)?.let { _screen.value = it.copy(data = full, loading = false) }
            } catch (e: Exception) {
                (_screen.value as? UiScreen.Catalog)?.let { _screen.value = it.copy(loading = false, error = e.message ?: "Couldn't load catalog") }
            }
        }
    }

    fun selectCatalogTab(tab: CatalogTab) {
        (_screen.value as? UiScreen.Catalog)?.let { if (it.tab != tab) _screen.value = it.copy(tab = tab, error = null) }
    }

    fun loadBundle(entry: IptvCatalog.Entry) {
        val cat = _screen.value as? UiScreen.Catalog ?: return
        _screen.value = cat.copy(loadingBundle = entry.label)
        viewModelScope.launch {
            val result = runCatching {
                if (entry.builtin) withContext(Dispatchers.IO) { readBuiltinBundle(entry.code) }
                else IptvCatalog.fetchBundle(entry.url)
            }
            val cur = _screen.value as? UiScreen.Catalog ?: return@launch
            val channels = result.getOrElse { e ->
                _screen.value = cur.copy(loadingBundle = null, error = "Failed to load “${entry.label}”: ${e.message}")
                return@launch
            }
            if (channels.isEmpty()) {
                _screen.value = cur.copy(loadingBundle = null, error = "No channels found in “${entry.label}”")
            } else {
                if (channels.size >= MAX_CHANNELS)
                    _toast.tryEmit("Large list — showing the first $MAX_CHANNELS channels to keep this TV responsive")
                _screen.value = cur.copy(loadingBundle = null)   // clean catalog is the player's return target
                openChannelPlayer(channels, 0, title = entry.label)
            }
        }
    }

    // Load a bundle shipped inside the app (res/raw) — fully offline, no network. The R.raw
    // reference is static so release resource-shrinking keeps the file (name lookup wouldn't).
    private fun readBuiltinBundle(rawName: String): List<StreamLink> {
        val app = getApplication<Application>()
        val id = when (rawName) {
            "my_channels" -> R.raw.my_channels
            else -> app.resources.getIdentifier(rawName, "raw", app.packageName)
        }
        if (id == 0) return emptyList()
        val text = app.resources.openRawResource(id).bufferedReader().use { it.readText() }
        return TvPlaylist.parse(text)
    }

    fun channelNext() = shiftChannel(1)
    fun channelPrev() = shiftChannel(-1)
    private fun shiftChannel(delta: Int) {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        val n = s.channels.size; if (n == 0) return
        val idx = ((s.index + delta) % n + n) % n   // wrap both directions
        _screen.value = s.copy(index = idx, numberInput = "", epg = null, prevIndex = s.index)
        history.record(s.channels[idx])
        loadEpg(s.channels[idx]); reportNowPlaying()
    }

    fun jumpToChannel(index: Int) {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        if (index !in s.channels.indices || index == s.index) { setChannelOverlay(false); return }
        _screen.value = s.copy(index = index, overlayOpen = false, numberInput = "", epg = null, prevIndex = s.index)
        history.record(s.channels[index])
        loadEpg(s.channels[index]); reportNowPlaying()
    }

    /** Remote "last channel" button — flip back to the previously-watched channel. */
    fun previousChannel() {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        s.prevIndex?.takeIf { it in s.channels.indices }?.let { jumpToChannel(it) }
    }

    fun setChannelOverlay(open: Boolean) {
        (_screen.value as? UiScreen.ChannelPlayer)?.let { if (it.overlayOpen != open) _screen.value = it.copy(overlayOpen = open) }
    }

    /** Remote digit → build a channel number, commit after a short pause (zapping). */
    fun pushZapDigit(d: Int) {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        _screen.value = s.copy(numberInput = (s.numberInput + d).takeLast(4))
        zapJob?.cancel()
        zapJob = viewModelScope.launch {
            kotlinx.coroutines.delay(1800)
            val cur = _screen.value as? UiScreen.ChannelPlayer ?: return@launch
            val n = cur.numberInput.toIntOrNull()
            _screen.value = cur.copy(numberInput = "")
            if (n != null && n in 1..cur.channels.size) jumpToChannel(n - 1)
        }
    }

    /** Copy a streaming link URL to the clipboard. */
    fun copyLinkUrl(link: StreamLink) {
        val cm = getApplication<android.app.Application>().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("url", link.url))
    }

    /** "Open in browser": offer the link to a browser via an untyped ACTION_VIEW chooser. Untyped
     *  http(s) resolves to browsers (not video players) — the menu's "Play in VLC" covers players. */
    fun openLinkInBrowser(link: StreamLink) = _open.tryEmit(OpenRequest(link.url, "", forceChooser = true))

    /** Hand the current channel to an external player for codecs ExoPlayer can't handle. */
    fun openCurrentExternally() {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        playExternally(s.current)
    }

    /** Explicit "open in VLC" from the player MENU — preferred path: m3u headers, then typed URL fallback. */
    fun playCurrentInVlc() {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        playExternally(s.current)
    }

    /** Play all channels in VLC (multi-channel m3u export — headers survive for every channel). */
    fun playAllInVlc() {
        val s = _screen.value as? UiScreen.ChannelPlayer ?: return
        viewModelScope.launch { VlcLauncher.launch(getApplication(), s.channels) }
    }

    /** Play a streaming link from the Links/LinkGroup list in an external player. */
    fun playLinkInVlc(link: StreamLink) = playExternally(link)

    // Unified external-player handoff for a single streaming link.
    // Strategy (most reliable to least):
    //  1. VLC/MX installed or link has UA/Referer headers: wrap in 1-entry EXTVLCOPT m3u via
    //     FileProvider and target the known player — headers survive the handoff.
    //  2. (1) fails: emit a typed "video/*" ACTION_VIEW so the OS picks any installed video player.
    //  3. No video handler: openInDefaultApp falls through to the OS chooser.
    //  Non-http schemes (magnet/rtsp/etc.) go straight to the OS chooser.
    private fun playExternally(link: StreamLink) {
        if (!link.url.startsWith("http", true)) {
            _open.tryEmit(OpenRequest(link.url, "", forceChooser = true)); return
        }
        viewModelScope.launch {
            if (!link.playable) _toast.tryEmit("Resolving stream…")
            val resolved = StreamResolver.resolveForPlay(getApplication(), link)
            val hasHeaders = !resolved.userAgent.isNullOrBlank() || !resolved.referrer.isNullOrBlank()
            val launched = if (hasHeaders || VlcLauncher.isInstalled(getApplication())) {
                VlcLauncher.launch(getApplication(), listOf(resolved))
            } else false
            if (!launched) {
                // Fallback: typed ACTION_VIEW — routes to any video player the device has.
                _open.tryEmit(OpenRequest(resolved.url, "video/*", forceChooser = false))
            }
        }
    }

    /** Open the now/next TV guide for the current player's channels. */
    fun openEpgGuide() {
        val request = connectionRequests.current()
        val p = _screen.value as? UiScreen.ChannelPlayer ?: return
        guidePlayer = p
        _screen.value = UiScreen.EpgGuide(p.channels, emptyList(), loading = true, title = p.title, currentIndex = p.index)
        val guide = p.channels.firstNotNullOfOrNull { it.tvgUrl }
        val wanted = p.channels.mapNotNull { it.tvgId }.toSet()
        viewModelScope.launch {
            // Load + parse the guide ONCE on IO (Epg single-flights the actual download), then resolve
            // every channel's now/next from the in-memory map. Previously this fanned out one IO
            // coroutine per channel (up to ~5000), all missing a cold cache at once and each pulling
            // the multi-MB guide in parallel -> memory blow-up / OOM on a low-RAM TV.
            val rows = withContext(Dispatchers.IO) {
                val grouped = if (guide != null) Epg.programmes(guide, wanted) else null
                val atMs = System.currentTimeMillis()
                p.channels.mapIndexed { i, ch ->
                    val nn = if (grouped != null && !ch.tvgId.isNullOrBlank())
                        Epg.nowNextFrom(grouped, ch.tvgId, atMs) else null
                    GuideRow(i, ch, nn)
                }
            }
            if (!connectionRequests.isCurrent(request)) return@launch
            (_screen.value as? UiScreen.EpgGuide)?.let { _screen.value = it.copy(rows = rows, loading = false) }
        }
    }

    /** Pick a channel from the guide — return to the player on that channel. */
    fun pickGuideChannel(index: Int) {
        val p = (_screen.value as? UiScreen.ChannelPlayer) ?: guidePlayer ?: return
        if (index !in p.channels.indices) return
        _screen.value = p.copy(index = index, epg = null, overlayOpen = false, numberInput = "", prevIndex = p.index)
        loadEpg(p.channels[index]); reportNowPlaying()
    }

    private fun loadEpg(ch: StreamLink) {
        val request = connectionRequests.current()
        epgJob?.cancel()
        val guide = ch.tvgUrl; val id = ch.tvgId
        if (guide.isNullOrBlank() || id.isNullOrBlank()) return
        val wanted = (_screen.value as? UiScreen.ChannelPlayer)?.channels?.mapNotNull { it.tvgId }?.toSet() ?: emptySet()
        epgJob = viewModelScope.launch {
            // Refresh now/next while this channel stays open, so the info bar rolls over to the next
            // programme instead of freezing on whatever was airing when we tuned in. The guide is
            // parsed once and cached, so each re-query is cheap (no refetch).
            while (isActive) {
                val nn = runCatching { Epg.nowNextFor(guide, id, wanted) }.getOrNull()
                if (!connectionRequests.isCurrent(request)) return@launch
                val s = _screen.value as? UiScreen.ChannelPlayer ?: break
                if (s.current.id != ch.id) break
                if (s.epg != nn) _screen.value = s.copy(epg = nn)
                // Wake when the current programme ends (+2s slack); floored to 30s, capped at 10min.
                val now = System.currentTimeMillis()
                val until = nn?.nowStopMs?.takeIf { it > now }?.minus(now)?.plus(2_000) ?: 600_000L
                kotlinx.coroutines.delay(until.coerceIn(30_000L, 600_000L))
            }
        }
    }

    // Known media extensions get a typed intent (so players register as handlers); everything else
    // (magnet, web pages, third-party stream endpoints) is opened untyped so the OS resolves it by
    // scheme and offers whatever can handle it.
    private fun mimeForUrl(url: String): String {
        if (url.startsWith("magnet:", ignoreCase = true)) return ""   // torrent apps match the scheme, not a MIME
        val u = url.substringBefore('#').substringBefore('?').lowercase()
        // Streaming / movie links are the common case, so default to video/*. An UNTYPED http URL
        // only matches browsers (Silk); video/* is what VLC / MX / Kodi register for, so they get
        // offered. Audio files are typed audio/*; magnet stays untyped for torrent clients.
        return if (Regex("\\.(mp3|flac|aac|ogg|wav|m4a|opus)$").containsMatchIn(u)) "audio/*" else "video/*"
    }

    private fun linksClient(): DroidServeClient {
        val (u, p) = connectedCreds ?: ("" to null)
        return client ?: DroidServeClient(connectedBase ?: "", u, p)
    }

    // Keep the links list fresh in the background so opening the tab is instant and updates arrive
    // live. Runs whenever connected (alongside the cast poll); self-heals on transient failures.
    private fun startLinksPoll() {
        val request = connectionRequests.current()
        linksJob?.cancel()
        val base = connectedBase ?: return
        val (user, pass) = connectedCreds ?: ("" to null)
        linksJob = viewModelScope.launch {
            val c = DroidServeClient(base, user, pass)
            try {
                val (v, list) = withContext(Dispatchers.IO) { c.fetchLinks() }
                if (!connectionRequests.isCurrent(request)) return@launch
                linkVersion = v; streamLinks = list; pushLinks()
            } catch (_: Exception) {}
            while (isActive) {
                try {
                    val res = withContext(Dispatchers.IO) { c.pollLinks(linkVersion) }
                    if (!connectionRequests.isCurrent(request)) return@launch
                    if (res != null) { linkVersion = res.first; streamLinks = res.second; pushLinks() }
                } catch (e: Exception) {
                    kotlinx.coroutines.delay(3000)
                }
            }
        }
    }

    /** Drill into one playlist group's channels. Called from the Links screen. */
    fun openLinkGroup(group: String) {
        val server = (_screen.value as? UiScreen.Links)?.server ?: return
        _screen.value = UiScreen.LinkGroup(server, group, streamLinks.filter { it.group == group })
    }

    private fun pushLinks() {
        when (val s = _screen.value) {
            is UiScreen.Links -> _screen.value = s.copy(links = streamLinks, loading = false)
            is UiScreen.LinkGroup -> _screen.value = s.copy(links = streamLinks.filter { it.group == s.group })
            else -> {}
        }
    }

    /**
     * Click a row: folders navigate; text & images open in the IN-APP viewer (robust, no app
     * switch, works even if the TV has no/only-broken text/image apps); video & audio delegate
     * to the device's native player (where hardware decoding matters).
     */
    fun onEntryClick(entry: RemoteEntry) {
        val cur = _screen.value as? UiScreen.Browse ?: return
        folderFocus[cur.path] = entry.name   // remember what we opened, to restore focus when Back returns here
        when {
            entry.isDir -> {
                val childPath = if (cur.path.isEmpty()) entry.name else "${cur.path}/${entry.name}"
                openFolder(cur.server, childPath)
            }
            entry.isImage -> {
                _screen.value = UiScreen.Viewer(cur.server, entry.name, ViewerKind.IMAGE, imageUrl = entry.url)
            }
            entry.isText -> {
                _screen.value = UiScreen.Viewer(cur.server, entry.name, ViewerKind.TEXT, loading = true)
                viewModelScope.launch {
                    try {
                        val body = withContext(Dispatchers.IO) {
                            val c = client ?: run {
                                val (u, p) = connectedCreds ?: ("" to null)
                                DroidServeClient(connectedBase ?: cur.server.baseUrl, u, p)
                            }
                            c.fetchText(entry.url)
                        }
                        (_screen.value as? UiScreen.Viewer)?.let {
                            if (it.name == entry.name) _screen.value = it.copy(text = body, loading = false)
                        }
                    } catch (e: Exception) {
                        (_screen.value as? UiScreen.Viewer)?.let {
                            if (it.name == entry.name) _screen.value = it.copy(error = e.message ?: "Failed to load", loading = false)
                        }
                    }
                }
            }
            entry.isAudio -> {
                // In-app audio player with the folder's other songs as a prev/next queue.
                musicContext = null
                val queue = rawEntries.filter { it.isAudio }
                val idx = queue.indexOfFirst { it.name == entry.name }.coerceAtLeast(0)
                _screen.value = UiScreen.AudioPlayer(cur.server, queue, idx)
            }
            entry.isApk -> downloadAndInstallApk(cur.server, entry)
            else -> {
                // Video (or anything else) → native player via ACTION_VIEW, where hardware
                // decoding and broad codec support matter. Hand it the last resume position so
                // playback continues where it stopped.
                _open.tryEmit(OpenRequest(entry.url, entry.mime, entry.subUrl, playback.get(entry.url), forceChooser = false))
            }
        }
    }

    // Pull an APK local (the system installer cannot read a remote URL), stream with progress,
    // then emit an install event the Activity turns into a FileProvider ACTION_VIEW install intent.
    private fun downloadAndInstallApk(server: DiscoveredServer, entry: RemoteEntry) {
        _screen.value = UiScreen.ApkInstall(server, entry.name, ApkPhase.DOWNLOADING, 0)
        apkJob?.cancel()
        apkJob = viewModelScope.launch {
            try {
                val dir = java.io.File(getApplication<Application>().cacheDir, "apk")
                // Clean up stale APKs from previous downloads before writing a new one.
                dir.mkdirs(); dir.listFiles()?.forEach { it.delete() }
                val dest = java.io.File(dir, entry.name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                withContext(Dispatchers.IO) {
                    val c = client ?: run {
                        val (u, p) = connectedCreds ?: ("" to null)
                        DroidServeClient(connectedBase ?: server.baseUrl, u, p)
                    }
                    c.downloadTo(entry.url, dest) { done, total ->
                        val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                        (_screen.value as? UiScreen.ApkInstall)?.let {
                            if (it.name == entry.name && it.progress != pct) _screen.value = it.copy(progress = pct)
                        }
                    }
                }
                lastApkFile = dest
                (_screen.value as? UiScreen.ApkInstall)?.let {
                    if (it.name == entry.name) {
                        _screen.value = it.copy(phase = ApkPhase.READY, progress = 100)
                        _install.tryEmit(dest)   // only auto-open the installer if the user didn't Back out mid-download
                    }
                }
            } catch (e: Exception) {
                (_screen.value as? UiScreen.ApkInstall)?.let {
                    if (it.name == entry.name) _screen.value = it.copy(phase = ApkPhase.FAILED, error = e.message ?: "Download failed")
                }
            }
        }
    }

    /**
     * Record where an external video player stopped so the next play resumes there. Called by the
     * Activity when the player returns a result (VLC/MX report extra_position / position in ms).
     * A non-positive value means "start over".
     */
    fun recordPlaybackPosition(url: String, positionMs: Long) {
        if (positionMs > 0) playback.save(url, positionMs) else playback.clear(url)
    }

    fun getPlaybackPosition(url: String): Long = playback.get(url)

    fun savePlaybackPosition(url: String, positionMs: Long) = playback.save(url, positionMs)

    // ── Audio player controls ─────────────────────────────────────────────
    fun audioNext() {
        (_screen.value as? UiScreen.AudioPlayer)?.let {
            if (it.hasNext) _screen.value = it.copy(index = it.index + 1)
        }
    }

    fun audioPrev() {
        (_screen.value as? UiScreen.AudioPlayer)?.let {
            if (it.hasPrev) _screen.value = it.copy(index = it.index - 1)
        }
    }

    /** Track finished on its own — auto-advance if there's a next song. */
    fun audioCompleted() = audioNext()

    // ── Real-time cast: long-poll the phone; when it casts, open in the native player ──
    private fun startPollLoop() {
        val request = connectionRequests.current()
        startLinksPoll()
        pollJob?.cancel()
        val base = connectedBase ?: return
        val (user, pass) = connectedCreds ?: ("" to null)
        pollJob = viewModelScope.launch {
            val poller = DroidServeClient(base, user, pass)
            while (isActive) {
                try {
                    val cmd = withContext(Dispatchers.IO) { poller.pollCast() }
                    if (!connectionRequests.isCurrent(request)) return@launch
                    if (cmd != null) {
                        // A phone cast hands playback to an external player — pause any in-app stream
                        // so we don't play two audio tracks at once.
                        runCatching { if (exoPlayer.isPlaying) exoPlayer.pause() }
                        val req = OpenRequest(cmd.url, cmd.mime, cmd.subUrl)
                        _open.tryEmit(req)
                        (_screen.value as? UiScreen.Browse)?.let {
                            _screen.value = it.copy(casting = req)
                        }
                    }
                } catch (e: Exception) {
                    // Server asleep/unreachable — back off, then keep trying (self-heal).
                    kotlinx.coroutines.delay(3000)
                }
            }
        }
    }

    fun clearCastToast() {
        (_screen.value as? UiScreen.Browse)?.let {
            if (it.casting != null) _screen.value = it.copy(casting = null)
        }
    }

    // ── Home / saved items ────────────────────────────────────────────────────
    // Preserve the Discovery screen's filter when returning from a sub-screen so the user's search
    // query survives navigation (PlaylistDetail / Catalog / Auth → Back).
    private fun discoveryScreen(error: String? = null, connecting: Boolean = false, scanning: Boolean = false) =
        UiScreen.Discovery(
            servers = discovered.values.toList(), error = error, connecting = connecting, scanning = scanning,
            savedPlaylists = saved.playlists(), savedChannels = saved.channels(), showAll = showAll,
            filter = (_screen.value as? UiScreen.Discovery)?.filter ?: "",
            lastChannel = loadLastChannel(), recentChannels = history.get(),
        )

    private fun saveLastChannel(link: StreamLink) = runCatching {
        prefs.edit().putString("last_channel", JSONObject().apply {
            put("id", link.id); put("url", link.url); put("label", link.label)
            put("addedAt", link.addedAt); put("playable", link.playable)
            link.group?.let { put("group", it) }; link.logo?.let { put("logo", it) }
            link.tvgId?.let { put("tvgId", it) }; link.userAgent?.let { put("userAgent", it) }
            link.referrer?.let { put("referrer", it) }; link.tvgUrl?.let { put("tvgUrl", it) }
        }.toString()).apply()
    }

    private fun loadLastChannel(): StreamLink? = runCatching {
        val s = prefs.getString("last_channel", null) ?: return null
        val o = JSONObject(s)
        fun str(k: String) = o.optString(k, "").takeIf { it.isNotEmpty() }
        StreamLink(o.optString("id"), o.optString("url"), o.optString("label"),
            o.optLong("addedAt"), o.optBoolean("playable", true),
            str("group"), str("logo"), str("tvgId"), str("userAgent"), str("referrer"), str("tvgUrl"))
    }.getOrNull()

    fun toggleShowAll() {
        showAll = !showAll
        prefs.edit().putBoolean("showall", showAll).apply()
        (_screen.value as? UiScreen.Discovery)?.let { _screen.value = it.copy(showAll = showAll) }
    }

    fun setDiscoveryFilter(text: String) {
        (_screen.value as? UiScreen.Discovery)?.let { _screen.value = it.copy(filter = text) }
    }

    fun setPlaylistFilter(text: String) {
        (_screen.value as? UiScreen.PlaylistDetail)?.let { _screen.value = it.copy(filter = text) }
    }

    fun openSavedPlaylist(p: SavedPlaylist) { _screen.value = UiScreen.PlaylistDetail(p.name, p.channels) }

    /** Re-open a saved playlist after a background process-kill (see MainActivity.onSaveInstanceState). */
    fun restorePlaylist(name: String) {
        saved.playlists().firstOrNull { it.name == name }?.let { _screen.value = UiScreen.PlaylistDetail(it.name, it.channels) }
    }

    fun isGroupSaved(group: String): Boolean = saved.isPlaylistSaved(group)
    fun isChannelSaved(id: String): Boolean = saved.isChannelSaved(id)

    fun saveLinkGroupToHome(group: String) {
        saved.savePlaylist(group, streamLinks.filter { it.group == group })
        refreshDiscovery()
    }

    fun saveChannelToHome(link: StreamLink) { saved.saveChannel(link); refreshDiscovery() }

    fun removeSavedPlaylist(name: String) {
        saved.removePlaylist(name)
        if (_screen.value is UiScreen.PlaylistDetail) _screen.value = discoveryScreen() else refreshDiscovery()
    }

    fun removeSavedChannel(id: String) { saved.removeChannel(id); refreshDiscovery() }

    private fun refreshDiscovery() {
        (_screen.value as? UiScreen.Discovery)?.let {
            _screen.value = it.copy(savedPlaylists = saved.playlists(), savedChannels = saved.channels(), recentChannels = history.get())
        }
    }

    fun onBack(): Boolean {
        when (val cur = _screen.value) {
            is UiScreen.PlaylistDetail -> { _screen.value = discoveryScreen(); return true }
            is UiScreen.Auth -> { _screen.value = backToDiscovery(); return true }
            is UiScreen.Viewer -> {
                // Return to the folder listing we came from, from cache (no refetch).
                _screen.value = render(cur.server, currentPath, browseFilter, browseSort)
                return true
            }
            is UiScreen.AudioPlayer -> {
                val mc = musicContext
                _screen.value = if (mc != null) UiScreen.AlbumSongs(cur.server, mc)
                                else render(cur.server, currentPath, browseFilter, browseSort)
                return true
            }
            is UiScreen.AlbumSongs -> {
                _screen.value = UiScreen.MusicLibrary(cur.server, musicAlbums, loading = false, filter = musicFilter)
                return true
            }
            is UiScreen.MusicLibrary -> {
                musicContext = null
                _screen.value = render(cur.server, currentPath, browseFilter, browseSort)
                return true
            }
            is UiScreen.Links -> {
                _screen.value = render(cur.server, currentPath, browseFilter, browseSort)
                return true
            }
            is UiScreen.LinkGroup -> {
                _screen.value = UiScreen.Links(cur.server, streamLinks, loading = false)
                return true
            }
            is UiScreen.ChannelPlayer -> {
                // Back closes the overlay first, then leaves the player for the screen we came from.
                if (cur.overlayOpen) { _screen.value = cur.copy(overlayOpen = false); return true }
                saveLastChannel(cur.current)
                epgJob?.cancel(); zapJob?.cancel(); stopRemoteLoop()
                stopPlayer()   // release the stream/codecs + clear the phone's now-playing, don't leak audio onto Home
                _screen.value = playerReturn ?: discoveryScreen()
                playerReturn = null
                return true
            }
            is UiScreen.Catalog -> { _screen.value = discoveryScreen(); return true }
            is UiScreen.EpgGuide -> { _screen.value = guidePlayer ?: discoveryScreen(); return true }
            is UiScreen.ApkInstall -> {
                apkJob?.cancel()
                _screen.value = render(cur.server, currentPath, browseFilter, browseSort)
                return true
            }
            is UiScreen.Browse -> {
                if (cur.path.isEmpty()) {
                    pollJob?.cancel()
                    linksJob?.cancel()
                    _screen.value = backToDiscovery()
                    return true
                }
                openFolder(cur.server, cur.path.substringBeforeLast('/', ""))
                return true
            }
            is UiScreen.Discovery -> {
                if (cur.connecting) {
                    _screen.value = backToDiscovery()
                    return true
                }
                // "All" / an open filter are in-place views, not pushed screens — Back undoes them,
                // and only the clean home view falls through to exit the app.
                if (cur.showAll || cur.filter.isNotEmpty()) {
                    if (cur.showAll) { showAll = false; prefs.edit().putBoolean("showall", false).apply() }
                    _screen.value = cur.copy(showAll = false, filter = "")
                    return true
                }
                return false
            }
        }
    }

    // Returning to the picker must show the servers we already know about, not an empty list
    // (mDNS won't necessarily re-announce immediately, and we don't auto-rescan on every back).
    private fun clearConnection() {
        connectionRequests.invalidate()
        folderRequests.invalidate()
        connectJob?.cancel()
        browseJob?.cancel()
        pollJob?.cancel()
        linksJob?.cancel()
        remoteJob?.cancel()
        reportJob?.cancel()
        epgJob?.cancel()
        zapJob?.cancel()
        playerReturn = null
        guidePlayer = null
        client = null
        connectedBase = null
        connectedCreds = null
        rawEntries = emptyList()
        currentPath = ""
        browseFilter = ""
        browseSort = SortMode.DEFAULT
        folderFocus.clear()
        streamLinks = emptyList()
        linkVersion = -1
        musicAlbums = emptyList()
        musicFilter = ""
        musicContext = null
    }

    private fun backToDiscovery(): UiScreen {
        clearConnection()
        return discoveryScreen()
    }

    override fun onCleared() {
        clearConnection()
        pollJob?.cancel()
        linksJob?.cancel()
        epgJob?.cancel()
        zapJob?.cancel()
        remoteJob?.cancel()
        reportJob?.cancel()
        apkJob?.cancel()
        browseJob?.cancel()
        scanJob?.cancel()
        lastApkFile?.delete()
        exoPlayer.release()
        saved.close()
        super.onCleared()
    }

    // ── Auto-update from GitHub releases ──────────────────────────────────────

    private fun parseVer(s: String): List<Int> =
        s.removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }

    private fun isNewer(remote: String, current: String): Boolean {
        val r = parseVer(remote); val c = parseVer(current)
        for (i in 0..2) { val ri = r.getOrElse(i) { 0 }; val ci = c.getOrElse(i) { 0 }; if (ri != ci) return ri > ci }
        return false
    }

    private fun checkForUpdate() {
        try {
            val conn = java.net.URL("https://api.github.com/repos/deekshith0509/DroidServe/releases/latest")
                .openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 8000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) { conn.disconnect(); return }
            val body = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            conn.disconnect()
            val json = JSONObject(body)
            val tag = json.getString("tag_name")
            val app = getApplication<Application>()
            val current = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: return
            if (!isNewer(tag, current)) return
            val assets = json.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.getString("name")
                if (name.contains("-tv-") && name.endsWith(".apk")) {
                    _updateInfo.value = UpdateInfo(tag, a.getString("browser_download_url"))
                    return
                }
            }
        } catch (_: Exception) {}
    }

    fun downloadAndInstallUpdate() {
        val info = _updateInfo.value ?: return
        if (_updateDownloading.value) return
        _updateDownloading.value = true; _updateProgress.value = 0
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                val dir = java.io.File(app.cacheDir, "update").also { it.mkdirs() }
                val dest = java.io.File(dir, "DroidServe-tv-update.apk")
                withContext(Dispatchers.IO) {
                    var current = info.url
                    var conn: java.net.HttpURLConnection? = null
                    try {
                        repeat(5) {
                            conn?.disconnect()
                            conn = (java.net.URL(current).openConnection() as java.net.HttpURLConnection).apply {
                                instanceFollowRedirects = false
                                connectTimeout = 10_000; readTimeout = 60_000
                                setRequestProperty("User-Agent", "DroidServe")
                            }
                            val code = conn!!.responseCode
                            if (code in 300..399) {
                                val loc = conn!!.getHeaderField("Location") ?: throw RuntimeException("Redirect without Location")
                                current = if (loc.startsWith("http")) loc else java.net.URL(java.net.URL(current), loc).toString()
                                return@repeat
                            }
                            if (code !in 200..299) throw RuntimeException("HTTP $code")
                            val total = conn!!.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                            var done = 0L; var lastPct = -1
                            conn!!.inputStream.use { input ->
                                dest.outputStream().use { out ->
                                    val buf = ByteArray(65536)
                                    while (true) {
                                        val n = input.read(buf); if (n < 0) break
                                        out.write(buf, 0, n); done += n
                                        if (total > 0) {
                                            val pct = ((done * 100) / total).toInt()
                                            if (pct != lastPct) { lastPct = pct; _updateProgress.value = pct }
                                        }
                                    }
                                }
                            }
                            _install.tryEmit(dest)
                            return@withContext
                        }
                        throw RuntimeException("Too many redirects")
                    } finally { conn?.disconnect() }
                }
            } catch (e: Exception) {
                _toast.tryEmit("Update failed: ${e.message}")
            } finally {
                _updateDownloading.value = false
            }
        }
    }
}

/** Reject completions from requests superseded by another navigation or a disconnect. */
internal class NavigationRequests {
    private var generation = 0L
    fun current(): Long = generation
    fun begin(): Long = ++generation
    fun invalidate() { ++generation }
    fun isCurrent(request: Long): Boolean = request == generation
}
