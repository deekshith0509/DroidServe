package com.deekshith.droidserve

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import android.provider.DocumentsContract
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.*
import java.io.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream

// ============================================================================
// FileEntry — lightweight SAF record (avoids DocumentFile per-file IPC)
// ============================================================================
data class FileEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val uri: Uri,
    val docId: String          // cached — avoids repeated getDocumentId() calls
)

// ============================================================================
// DirectoryCache — adaptive TTL-based cache for SAF listings
// Eliminates redundant IPC queries for the same directory within a short window.
// TTL adapts: short (500 ms) when a directory is being actively written to,
// long (10 s) when read-only. Prevents re-querying SAF every 3 s on read-heavy
// TV browse sessions.
// ============================================================================
object DirectoryCache {
    private const val TTL_READ_MS = 10_000L   // read-only directories stay cached longer
    private const val TTL_WRITE_MS = 500L     // actively-written directories expire quickly
    private const val MAX_ENTRIES = 64

    private data class Entry(val entries: List<FileEntry>, val stamp: Long)

    // Tracks directories that have been mutated (upload/delete/mkdir) and should expire quickly.
    // Keyed by docId, value is deadline until which the TTL is short.
    private val dirtyUntil: MutableMap<String, Long> = HashMap()
    private const val DIRTY_WINDOW_MS = 30_000L  // a directory stays "dirty" for 30 s after a write

    // Bounded map with insertion-order eviction. accessOrder must NOT be enabled:
    // accessOrder=true makes get() mutate the internal linked list, which is unsafe under the
    // shared read lock and corrupts the map under concurrent reads.
    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Entry>) = size > MAX_ENTRIES
    }
    private val lock = java.util.concurrent.locks.ReentrantReadWriteLock()

    private fun ttlFor(docId: String): Long {
        val deadline = dirtyUntil[docId] ?: 0L
        return if (SystemClock.elapsedRealtime() < deadline) TTL_WRITE_MS else TTL_READ_MS
    }

    fun get(docId: String): List<FileEntry>? {
        val rl = lock.readLock()
        rl.lock()
        try {
            val e = cache[docId] ?: return null
            return if (SystemClock.elapsedRealtime() - e.stamp < ttlFor(docId)) e.entries else null
        } finally { rl.unlock() }
    }

    fun put(docId: String, entries: List<FileEntry>) {
        val wl = lock.writeLock()
        wl.lock()
        try { cache[docId] = Entry(entries, SystemClock.elapsedRealtime()) }
        finally { wl.unlock() }
    }

    fun invalidate(docId: String) {
        val wl = lock.writeLock()
        wl.lock()
        try { cache.remove(docId) }
        finally { wl.unlock() }
    }

    /// Mark a directory as recently mutated so its cache entry expires quickly.
    fun touchDirty(docId: String) {
        val wl = lock.writeLock()
        wl.lock()
        try {
            val now = SystemClock.elapsedRealtime()
            dirtyUntil[docId] = now + DIRTY_WINDOW_MS
            cache.remove(docId)
            // Prune expired entries to prevent unbounded growth on long-running servers.
            if (dirtyUntil.size > 128) dirtyUntil.entries.removeAll { it.value <= now }
        } finally { wl.unlock() }
    }

    fun clear() {
        val wl = lock.writeLock()
        wl.lock()
        try {
            cache.clear()
            dirtyUntil.clear()
        } finally { wl.unlock() }
    }
}

// ============================================================================
// ServerOptions — user-configurable server behaviour
// ============================================================================
data class ServerOptions(
    val password: String? = null,
    val username: String? = null,      // null/blank = any username accepted
    val showHidden: Boolean = false,   // list/serve dotfiles & __system entries
    val allowZip: Boolean = true,      // expose ?zip=1 folder downloads
    val allowDownload: Boolean = true, // expose forced (?dl=1) file downloads
    val title: String = "DroidServe", // shown in the web UI header / tab
    // Playlist import limits — cap body/URL fetch size and max entries per batch.
    val importMaxBytes: Int = 64 * 1024 * 1024, // 64 MB body guard (OOM/DoS only; any real playlist fits)
    val importMaxEntries: Int = MAX_IMPORT_ENTRIES,  // cap channels per import; protects the low-RAM TV it serves
    // Server-side URL fetches (import, refresh) must not reach private/loopback addresses by default
    // (SSRF). Set true only in unit tests that run a loopback fixture server.
    val allowPrivateHosts: Boolean = false,
    // ── Uploads (browser → phone). The server is read-only unless this is on. ──
    val allowUploads: Boolean = false,          // master gate; off = write routes 404 and UI hides the affordance
    val maxUploadBytes: Long = 0L,              // 0 = unbounded; else per-file cap (declared length rejected early)
    val overwritePolicy: OverwritePolicy = OverwritePolicy.SUFFIX,
    // Glob patterns for entries to hide in listings regardless of showHidden (e.g. ".DS_Store", "Thumbs.db").
    val hiddenPatterns: List<String> = emptyList(),
    // ── Thread pool tuning (production: size to concurrent clients + long-poll overhead) ──
    val requestPoolSize: Int = 128,          // fixed core=max pool; AbortPolicy on saturation
    val requestQueueCapacity: Int = 512,     // requests queued when all workers busy
    // ── Socket timeouts (ms). NanoHTTPD only sets read timeout; we add write + connect. ──
    val socketConnectTimeoutMs: Int = 5_000,  // TCP connect timeout
    val socketReadTimeoutMs: Int = 60_000,    // read idle timeout — raised from 30s; keep-alive clients
                                              // that go quiet for a bit (Doze, power-save) need more room
    val socketWriteTimeoutMs: Int = 300_000,  // write idle timeout — 5 min; 45s was too aggressive:
                                              // ExoPlayer (maxBuffer=30s) throttles reads when its
                                              // buffer is full, blocking the server write for up to
                                              // ~15s per cycle; on slow Wi-Fi this stacked past 45s and
                                              // killed the connection, forcing a range-request reconnect
                                              // and causing visible buffering every ~30-60s
    // ── Request size limits (DoS protection) ──
    val maxRequestHeaderBytes: Int = 64 * 1024,   // 64 KB header cap
    val maxRequestBodyBytes: Long = 10 * 1024 * 1024L, // 10 MB body cap
    // ── Compression ──
    val gzipEnabled: Boolean = true,        // gzip compress JSON responses
    val gzipMinBytes: Int = 1024,           // only compress bodies >= 1 KB
)

// ============================================================================
// HTTP Server
// ============================================================================
class HttpServer(
    private val context: Context,
    private val rootUri: Uri,
    port: Int,
    private val options: ServerOptions = ServerOptions()
) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "DroidServe"
        private const val PIPE_BUFFER    = 2_097_152  // 2 MB pipe for ZIP streaming
        private const val COOKIE_NAME    = "ds_session"
        private const val UPLOAD_IDLE_TTL_MS = 3_600_000L  // reap resumable sessions idle > 1h

        // Inline MIME prefixes — precomputed set for O(1) lookup
        private val INLINE_PREFIXES = arrayOf("image/", "video/", "audio/", "text/")
        private const val INLINE_PDF = "application/pdf"

        // SAF projection — declared once, reused everywhere
        private val SAF_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }

    // Configured credential bytes (null = no auth). Compared constant-time against what's presented.
    private val passwordBytes: ByteArray? = options.password?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
    private val usernameBytes: ByteArray? = options.username?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)

    // Cached root doc ID — computed once
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(rootUri)

    // Per-server random session token. Handed out via Set-Cookie once Basic auth succeeds so
    // that follow-up requests (crucially browser `download` anchors, which do NOT reliably
    // resend the cached Authorization header) authenticate via the cookie instead. Fixes
    // downloads failing on remote devices even though the listing loads.
    private val sessionToken: String = run {
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    // Per-server CSRF token. Unlike the session cookie (HttpOnly, so unreadable by JS) this is
    // embedded directly in the served page so the upload JS can echo it back in X-Droidserve-CSRF
    // on every mutating request. A cross-origin page cannot read our page body, so it cannot learn
    // the token — that + an Origin match is what stops a remote site from driving the user's
    // browser into writing to this LAN server. Only relevant for cookie-auth / open-mode writes;
    // Basic-auth / ?tok= requests carry a non-ambient credential and are intrinsically CSRF-immune.
    private val csrfToken: String = run {
        val bytes = ByteArray(18)
        java.security.SecureRandom().nextBytes(bytes)
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    // Resumable (tus-style) upload sessions, keyed by a random id. Maps an id to the target
    // folder + final name + the `.part` file receiving bytes. Offset is never stored — it is
    // always the current `.part` length (no bookkeeping to corrupt). Lost on process death; the
    // orphaned `.part` is then reaped by the sweeper, and the client simply re-creates.
    private class Upload(
        val parentDocId: String,
        val finalName: String,
        val partUri: Uri,
        val declaredLength: Long,
        val overwrite: OverwritePolicy,
        @Volatile var lastActivity: Long
    ) { val lock = Any() }   // single-writer per upload id

    private val uploads = ConcurrentHashMap<String, Upload>()
    private val uploadIdSeq = java.security.SecureRandom()

    private val threadIndex = AtomicInteger(0)

    // ── Thumbnail service (visual UI) ────────────────────────────────────────
    private val thumbCache = ThumbCache(File(context.cacheDir, "thumbs"))
    private val thumbGen: ThumbGen = AndroidThumbGen(context)
    private val thumbSem = Semaphore(3)                              // cap concurrent native decoders
    private val thumbLocks = ConcurrentHashMap<String, Any>()       // de-dup identical in-flight renders

    // Pre-compiled glob matchers for hiddenPatterns — computed once at server start.
    private val hiddenMatchers: List<Regex> = options.hiddenPatterns.mapNotNull { pat ->
        runCatching { globToRegex(pat) }.getOrNull()
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (c in glob) when (c) {
            '*'  -> sb.append(".*")
            '?'  -> sb.append('.')
            '.'  -> sb.append("\\.")
            else -> sb.append(Regex.escape(c.toString()))
        }
        sb.append("$")
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }
    // Bounded LRU (access-order) so hot files stay cached and eviction is graceful — no 512-entry
    // cliff where a single overflow wipes the whole cache.
    private val metaCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, MediaMeta>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaMeta>): Boolean = size > 256
        }
    )

    // Active ZIP producer threads run OUTSIDE the request pool, so stop() must track and
    // interrupt them explicitly — otherwise a large in-progress archive keeps reading SAF
    // and holding resources after the server is "stopped".
    private val zipThreads: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())

    // ── Executor observability metrics ──
    @Volatile private var poolRejectedCount = 0L
    @Volatile private var poolPeakActive = 0

    // ── Long-poll watchdog: track active long-poll start times and force-close any that
    //     exceed the watchdog timeout, preventing them from pinning workers until the
    //     kernel TCP give-up (~15 min).
    private val LONG_POLL_WATCHDOG_MS = 28_000L
    // Keyed by monotonic ID so two polls from the same IP/endpoint don't overwrite each other.
    private val pollCounter = java.util.concurrent.atomic.AtomicLong(0)
    private data class PollEntry(val start: Long, val thread: Thread, val label: String)
    private val activePolls: MutableMap<Long, PollEntry> = Collections.synchronizedMap(HashMap())
    @Volatile private var watchdogRunning = true
    private val watchdogThread: Thread = Thread({
        while (watchdogRunning) {
            try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
            try { watchdogPolls() } catch (_: Exception) {}
        }
    }, "ds-poll-watchdog").apply { isDaemon = true }

    private fun registerPoll(endpoint: String): () -> Unit {
        val id = pollCounter.incrementAndGet()
        val ip = sessionCurrent()?.remoteIpAddress ?: "?"
        activePolls[id] = PollEntry(SystemClock.elapsedRealtime(), Thread.currentThread(), "$ip:$endpoint")
        return { activePolls.remove(id) }
    }

    private fun watchdogPolls(): Int {
        val now = SystemClock.elapsedRealtime()
        val overdue = synchronized(activePolls) {
            activePolls.entries.filter { now - it.value.start > LONG_POLL_WATCHDOG_MS }
                .also { entries -> entries.forEach { activePolls.remove(it.key) } }
        }
        overdue.forEach { e ->
            Log.w(TAG, "Long-poll watchdog: interrupting overdue poll ${e.value.label}")
            runCatching { e.value.thread.interrupt() }
        }
        return overdue.size
    }

    private val executor = ThreadPoolExecutor(
        options.requestPoolSize, options.requestPoolSize,
        30L, TimeUnit.SECONDS,
        LinkedBlockingQueue(options.requestQueueCapacity),
        { r ->
            Thread(r, "ds-${threadIndex.incrementAndGet()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).also { it.allowCoreThreadTimeOut(true) }

    init {
        runCatching { thumbCache.prune() }   // reclaim stale thumbnails once per server start
        runCatching { LinkStore.attach(File(context.filesDir, "links.tsv")) }   // load persisted stream links
        // Persistent access log: rotate at 1 MB, keep 5 files.
        runCatching { ServerLog.attach(File(context.filesDir, "access.log")) }
        // Write timeout on every accepted socket: NanoHTTPD only sets a read timeout,
        // so a paused player / sleeping TV / dropped Wi-Fi can pin a worker until the
        // kernel gives up (~15 min). SO_SNDTIMEO kills the write after
        // socketWriteTimeoutMs so the player reconnects with a range request on resume.
        //
        // ParcelFileDescriptor.fromSocket() duplicates the socket's fd; closing the dup
        // (via .use) does NOT close the original socket. Socket options set on the dup
        // apply to the shared underlying socket, so SO_SNDTIMEO persists after .use exits.
        setServerSocketFactory(object : NanoHTTPD.ServerSocketFactory {
            override fun create(): ServerSocket {
                return object : ServerSocket() {
                    override fun accept(): Socket = super.accept().also { s ->
                        runCatching {
                            s.tcpNoDelay = true
                            s.keepAlive = true
                            s.soTimeout = options.socketReadTimeoutMs
                            // SO_SNDTIMEO via Os.setsockoptTimeval/StructTimeval needs API 29+; skip on older (best-effort).
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                ParcelFileDescriptor.fromSocket(s).use { pfd ->
                                    Os.setsockoptTimeval(
                                        pfd.fileDescriptor,
                                        OsConstants.SOL_SOCKET,
                                        OsConstants.SO_SNDTIMEO,
                                        StructTimeval.fromMillis(options.socketWriteTimeoutMs.toLong())
                                    )
                                }
                            }
                        }
                    }
                }
            }
        })
        setAsyncRunner(object : AsyncRunner {            private val running: MutableSet<ClientHandler> =
                Collections.synchronizedSet(mutableSetOf())

            override fun closeAll() {
                val snap = synchronized(running) { running.toList() }
                snap.forEach { try { it.close() } catch (_: Exception) {} }
            }

            override fun closed(clientHandler: ClientHandler) {
                running.remove(clientHandler)
            }

            override fun exec(clientHandler: ClientHandler) {
                try {
                    executor.execute {
                        running.add(clientHandler)
                        try {
                            clientHandler.run()
                            poolPeakActive = maxOf(poolPeakActive, executor.activeCount)
                        } finally {
                            running.remove(clientHandler)
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    poolRejectedCount++
                    Log.w(TAG, "Pool saturated — dropping (active=${executor.activeCount}, rejected=$poolRejectedCount, peak=$poolPeakActive)")
                    try { clientHandler.close() } catch (_: Exception) {}
                }
            }
        })
        // Start the long-poll watchdog thread.
        watchdogThread.start()
    }

    override fun stop() {
        super.stop()
        DirectoryCache.clear()
        CastQueue.clear()
        // Drop any in-flight resumable uploads and delete their orphaned .part scratch files.
        uploads.values.forEach { deleteDoc(it.partUri) }
        uploads.clear()
        // Interrupt any in-flight ZIP producers so they stop reading SAF and release the pipe.
        synchronized(zipThreads) { zipThreads.toList() }.forEach { it.interrupt() }
        // shutdownNow (not shutdown) interrupts workers parked in long-poll waits
        // (CastQueue/LinkStore/RemoteBus block up to 25s). Without the interrupt, stop() would
        // block the main thread the full awaitTermination window on every stop with a client
        // connected; the interrupt makes those workers return at once so this completes in ms.
        executor.shutdownNow()
        try { executor.awaitTermination(2, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        // Stop the long-poll watchdog thread.
        watchdogRunning = false
        watchdogThread.interrupt()
    }

    // -----------------------------------------------------------------------
    // Dispatch
    // -----------------------------------------------------------------------
    override fun serve(session: IHTTPSession): Response {
        val t0 = System.currentTimeMillis()

        // ── Request size limits (DoS protection) ──
        // Reject oversized headers before NanoHTTPD buffers them into memory.
        val headersSize = session.headers.entries.sumOf { (k, v) -> k.length + v.length }
        if (headersSize > options.maxRequestHeaderBytes)
            return errJson(Response.Status.PAYLOAD_TOO_LARGE, "Request headers too large")

        val resp = try {
            dispatch(session)
        } catch (e: Exception) {
            Log.e(TAG, "Unhandled error: ${session.uri}", e)
            errJson(Response.Status.INTERNAL_ERROR, "Internal error")
        } finally {
            currentSession.remove()
        }
        val ms = System.currentTimeMillis() - t0
        val code = resp.status.requestStatus
        // Surface every request to the user — nothing hidden
        ServerLog.record(session.remoteIpAddress ?: "?", session.method.name, session.uri, code, ms)
        Log.d(TAG, "${session.remoteIpAddress} ${session.method} ${session.uri} → $code (${ms}ms)")
        return resp
    }

    // ── Internal debug endpoint: localhost/auth-gated pool + connection observability ──
    // Exposed at /_debug/pool so operators can diagnose saturation from a browser without logcat.
    private fun debugPool(session: IHTTPSession): Response? {
        val remoteIp = session.remoteIpAddress ?: ""
        // Only allow localhost or authenticated access.
        if (remoteIp != "127.0.0.1" && remoteIp != "0.0.0.0" && !checkAuth(session)) return null
        val body = buildString {
            append("{")
            append("\"poolActive\":").append(executor.activeCount).append(",")
            append("\"poolQueueSize\":").append(executor.queue.size).append(",")
            append("\"poolRejected\":").append(poolRejectedCount).append(",")
            append("\"poolPeakActive\":").append(poolPeakActive)
            append("}")
        }
        return jsonResponse(body)
    }

    private fun dispatch(session: IHTTPSession): Response {
        val method = session.method
        currentSession.set(session)

        if (method == Method.OPTIONS)
            return newFixedLengthResponse(Response.Status.OK, "text/plain", "").also {
                cors(it); it.addHeader("Access-Control-Max-Age", "86400")
                if (options.allowUploads) tusDiscovery(it)
            }

        val earlyPath = session.uri.trimStart('/')

        // Legacy native clients mutate via GET. Reject browser cross-site requests before any
        // side effect, without changing the native-client or same-origin web API contract.
        val mutatingLinkRequest = earlyPath in setOf("api/links/add", "api/links/remove", "api/links/clear", "api/links/refresh", "api/links/import")
        val mutatingRemoteRequest = earlyPath in setOf("api/cast", "api/remote/set", "api/remote/cmd")
        if ((mutatingLinkRequest || mutatingRemoteRequest) && !browserMutationAllowed(session))
            return errJson(Response.Status.FORBIDDEN, "Cross-site write forbidden").also { it.setKeepAlive(false) }

        // Health probe — no auth, not counted as activity; lets TV scanner distinguish alive vs healthy
        if (earlyPath == "api/health")
            return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", """{"ok":true}""")
                .also { cors(it); it.addHeader("Cache-Control", "no-store") }

        // ── Internal debug endpoint: pool + connection observability ──
        if (earlyPath == "_debug/pool") {
            val debug = debugPool(session)
            if (debug == null) return unauthorized()
            return debug
        }

        // ── File management: delete / mkdir / rename ─────────────────────────
        // Gated behind allowUploads (server is read-only without it) + auth + CSRF.
        if (method == Method.DELETE && earlyPath.startsWith("api/files/")) {
            if (!options.allowUploads) return errJson(Response.Status.NOT_FOUND, "Not found")
            if (!checkAuth(session)) return unauthorized()
            if (!csrfOk(session)) return errJson(Response.Status.FORBIDDEN, "CSRF/Origin check failed")
            ServerStateHolder.incrementRequests()
            val rel = earlyPath.removePrefix("api/files/")
            if (rel.any { it < ' ' } || rel.split('/').any { it == ".." })
                return errJson(Response.Status.FORBIDDEN, "Forbidden")
            val entry = resolveFast(rel) ?: return errJson(Response.Status.NOT_FOUND, "Not found")
            val delParentRel = rel.substringBeforeLast('/', "")
            val delParentDocId = if (delParentRel.isEmpty()) rootDocId
                else resolveFast(delParentRel)?.docId ?: rootDocId
            return try {
                DocumentsContract.deleteDocument(context.contentResolver, entry.uri)
                DirectoryCache.touchDirty(delParentDocId)   // parent listing is stale, not the deleted child
                if (entry.isDirectory) DirectoryCache.invalidate(entry.docId)
                jsonResponse("""{"ok":true}""")
            } catch (e: Exception) {
                Log.e(TAG, "delete failed: ${e.message}")
                errJson(Response.Status.INTERNAL_ERROR, "Delete failed")
            }
        }

        if (method == Method.POST && earlyPath == "api/mkdir") {
            if (!options.allowUploads) return errJson(Response.Status.NOT_FOUND, "Not found")
            if (!checkAuth(session)) return unauthorized()
            if (!csrfOk(session)) return errJson(Response.Status.FORBIDDEN, "CSRF/Origin check failed")
            ServerStateHolder.incrementRequests()
            val parentRel = session.parameters["path"]?.firstOrNull().orEmpty().trimStart('/')
            val name = UploadLogic.sanitizeFilename(session.parameters["name"]?.firstOrNull().orEmpty())
                ?: return errJson(Response.Status.BAD_REQUEST, "Invalid folder name")
            val parentDocId = if (parentRel.isEmpty()) rootDocId
                else (resolveFast(parentRel)?.takeIf { it.isDirectory }?.docId
                    ?: return errJson(Response.Status.NOT_FOUND, "Parent not found"))
            if (listFast(parentDocId).any { it.name == name })
                return errJson(Response.Status.CONFLICT, "Already exists")
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, parentDocId)
            return try {
                val created = DocumentsContract.createDocument(
                    context.contentResolver, parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR, name
                )
                DirectoryCache.touchDirty(parentDocId)
                if (created != null) jsonResponse("""{"ok":true,"name":"${ApiJson.escape(name)}"}""")
                else errJson(Response.Status.INTERNAL_ERROR, "Could not create folder")
            } catch (e: Exception) {
                Log.e(TAG, "mkdir failed: ${e.message}")
                errJson(Response.Status.INTERNAL_ERROR, "Create folder failed")
            }
        }

        if (method == Method.PATCH && earlyPath == "api/rename") {
            if (!options.allowUploads) return errJson(Response.Status.NOT_FOUND, "Not found")
            if (!checkAuth(session)) return unauthorized()
            if (!csrfOk(session)) return errJson(Response.Status.FORBIDDEN, "CSRF/Origin check failed")
            ServerStateHolder.incrementRequests()
            val rel = session.parameters["path"]?.firstOrNull()?.trimStart('/').orEmpty()
            val newName = UploadLogic.sanitizeFilename(session.parameters["name"]?.firstOrNull().orEmpty())
                ?: return errJson(Response.Status.BAD_REQUEST, "Invalid name")
            val entry = resolveFast(rel) ?: return errJson(Response.Status.NOT_FOUND, "Not found")
            val renParentRel = rel.substringBeforeLast('/', "")
            val renParentDocId = if (renParentRel.isEmpty()) rootDocId
                else resolveFast(renParentRel)?.docId ?: rootDocId
            return try {
                val renamed = DocumentsContract.renameDocument(context.contentResolver, entry.uri, newName)
                DirectoryCache.touchDirty(renParentDocId)   // parent listing is stale, not the renamed entry
                if (renamed != null) jsonResponse("""{"ok":true,"name":"${ApiJson.escape(newName)}"}""")
                else errJson(Response.Status.INTERNAL_ERROR, "Provider does not support rename")
            } catch (e: Exception) {
                Log.e(TAG, "rename failed: ${e.message}")
                errJson(Response.Status.INTERNAL_ERROR, "Rename failed")
            }
        }

        // ── Uploads (browser → phone): the only mutating routes (PUT/POST/PATCH/HEAD/DELETE on
        // /api/upload*). Handled here, before the GET/HEAD guard below which would otherwise 405
        // them. Does its own allowUploads + auth + CSRF/Origin gating.
        if (session.uri.trimStart('/').startsWith("api/upload"))
            return handleUpload(session)

        // POST /api/links/import — bulk M3U import (raw body text or ?url= server-side fetch).
        // Handled here, before the GET/HEAD guard, because NanoHTTPD's dispatcher otherwise 405s it.
        if (method == Method.POST && session.uri.trimStart('/') == "api/links/import") {
            if (!checkAuth(session)) return unauthorized()
            val nc = authNeeded() && !hasValidCookie(session)
            fun ck(r: Response) = r.also {
                if (nc) it.addHeader("Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly")
            }
            ServerStateHolder.incrementRequests()
            val urlParam = session.parameters["url"]?.firstOrNull()?.trim()
            var playlistBase: String? = null
            val body = if (!urlParam.isNullOrEmpty()) {
                if (!isAllowedLink(urlParam)) return errJson(Response.Status.BAD_REQUEST, "Invalid URL")
                try {
                    val fetched = fetchPlaylist(urlParam)
                    playlistBase = fetched.second
                    fetched.first
                } catch (e: PlaylistFetchException) { return errJson(e.status, e.message.orEmpty())
                } catch (_: Exception) { return errJson(Response.Status.INTERNAL_ERROR, "Could not fetch playlist") }
            } else {
                val declared = session.headers["content-length"]?.toLongOrNull() ?: 0L
                if (declared > options.importMaxBytes) return errJson(Response.Status.PAYLOAD_TOO_LARGE, "Playlist too large")
                // Read exactly Content-Length bytes — not importMaxBytes — to avoid blocking on a
                // keep-alive socket that never sends EOF between requests.
                readCapped(session.inputStream, declared.toInt().coerceAtLeast(0))
            }
            val parsed = playlistEntries(body, playlistBase)
            val kept   = parsed.filter { isAllowedLink(it.url) }
            // Group the imported channels so the TV shows them as one drill-in list, not a flood.
            val grp = if (!urlParam.isNullOrEmpty()) LinkIngest.groupNameFor(urlParam) else "Imported playlist"
            val (v, list) = LinkStore.addBatch(kept.map { LinkStore.NewLink(it.url, it.title, it.logo, it.tvgId, it.userAgent, it.referrer, it.tvgUrl) }, grp)
            return ck(jsonResponse(ApiJson.importResult(v, list, kept.size, parsed.size - kept.size)))
        }

        if (method != Method.GET && method != Method.HEAD)
            return errJson(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")

        // Auth — constant-time compare on the configured password (or a valid session cookie)
        if (!checkAuth(session)) return unauthorized()
        // Mark that this request authenticated via Basic (not the cookie) so we can hand out
        // the session cookie in the response — browser download anchors reuse it automatically.
        val needsCookie = authNeeded() && !hasValidCookie(session)

        // NanoHTTPD already percent-decodes session.uri — decoding again double-decodes and
        // corrupts names containing '%' or '+'.
        val raw = session.uri
        // Reject '..' as a path *segment* (substring matching wrongly 403s names like "a..b")
        // and any control char. resolveFast also blocks traversal per-segment as defence in depth.
        if (raw.any { it < ' ' } || raw.split('/').any { it == ".." })
            return errJson(Response.Status.FORBIDDEN, "Forbidden")

        val path   = raw.trimStart('/')
        val params = session.parameters

        // ── Native-client JSON API ──────────────────────────────────────────
        // Lets the Android TV app (and any client) discover server facts and browse
        // folders as structured JSON instead of scraping HTML. Media is still fetched
        // from the same file URLs used by the web UI.
        if (path == "api/info" || path == "api/list" || path.startsWith("api/list/")) {
            ServerStateHolder.incrementRequests()
            val tokQ = if (authNeeded()) "?tok=${FileUtils.encodeSeg(sessionToken)}" else ""
            val resp = if (path == "api/info") {
                apiInfoResponse(tokQ)
            } else {
                val sub = if (path == "api/list") "" else path.removePrefix("api/list/")
                val docId = if (sub.isEmpty()) rootDocId
                            else (resolveFast(sub)?.takeIf { it.isDirectory }?.docId
                                ?: return errJson(Response.Status.NOT_FOUND, "Not found"))
                apiListResponse(listFast(docId), sub, tokQ)
            }
            if (needsCookie) resp.addHeader(
                "Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly"
            )
            return resp
        }

        // ── Thumbnails + media metadata (visual UI) ─────────────────────────
        // /thumb/<path>?w=160|320|480 → cached WebP preview · /meta/<path> → JSON facts.
        // Lazy + disk-cached; the directory-listing hot path never decodes media.
        if (path.startsWith("thumb/") || path.startsWith("meta/")) {
            ServerStateHolder.incrementRequests()
            val isMeta = path.startsWith("meta/")
            val sub = path.removePrefix(if (isMeta) "meta/" else "thumb/")
            val entry = resolveFast(sub)?.takeIf { !it.isDirectory }
                ?: return errJson(Response.Status.NOT_FOUND, "Not found")
            val r = if (isMeta) metaResponse(entry) else thumbResponse(entry, session)
            if (needsCookie) r.addHeader(
                "Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly"
            )
            return r
        }

        // ── Music library (recursive, folder-grouped albums) ────────────────
        if (path == "api/music") {
            ServerStateHolder.incrementRequests()
            val tokQ = if (authNeeded()) "?tok=${FileUtils.encodeSeg(sessionToken)}" else ""
            val resp = jsonResponse(buildMusicJson(tokQ))
            if (needsCookie) resp.addHeader(
                "Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly"
            )
            return resp
        }

        // ── Real-time phone -> TV cast channel ──────────────────────────────
        // /api/cast?path=<relative>   controller (web UI) pushes a media URL to the TV
        // /api/tv/poll                player (TV app) long-polls for the next command
        if (path == "api/cast") {
            ServerStateHolder.incrementRequests()
            val rel = params["path"]?.firstOrNull()?.trimStart('/')
                ?: return errJson(Response.Status.BAD_REQUEST, "Missing path")
            val entry = (if (rel.isEmpty()) null else resolveFast(rel))
                ?: return errJson(Response.Status.NOT_FOUND, "Not found")
            if (entry.isDirectory) return errJson(Response.Status.BAD_REQUEST, "Not a file")
            val tokQ = if (authNeeded()) "?tok=${FileUtils.encodeSeg(sessionToken)}" else ""
            val href = "/" + rel.split('/').filter { it.isNotEmpty() }
                .joinToString("/") { FileUtils.encodeSeg(it) }
            val absUrl = "http://${ServerStateHolder.ip.value}:${ServerStateHolder.port.value}$href$tokQ"
            val mime = FileUtils.getMimeType(entry.name)
            // If casting a video, find a sidecar subtitle so the TV's external player shows it too.
            val subUrl = if (mime.startsWith("video/")) siblingSubtitleUrl(rel, tokQ) else null
            CastQueue.cast(absUrl, mime, subUrl = subUrl)
            return jsonResponse("""{"ok":true}""").also {
                if (needsCookie) it.addHeader(
                    "Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly"
                )
            }
        }
        if (path == "api/tv/poll") {
            // Do NOT count long-polls as activity (would defeat the inactivity auto-stop).
            val cleanup = registerPoll("tv/poll")
            try {
                val cmd = CastQueue.poll(25_000L)
                return if (cmd == null) {
                    newFixedLengthResponse(Response.Status.NO_CONTENT, "application/json", "").also { cors(it) }
                } else {
                    jsonResponse(ApiJson.castCommand(cmd.action, cmd.url, cmd.mime, cmd.subUrl))
                }
            } finally {
                cleanup()
            }
        }

        // ── External streaming links: phone pastes URLs → TV collects them in a live list ──
        // /api/links         full list (version + links)      /api/links/add?url=…   push a URL
        // /api/links/remove?id=…   drop one   /api/links/clear   drop all
        // /api/links/poll?since=<v>   long-poll for the next change (realtime web UI + TV updates)
        if (path.startsWith("api/links")) {
            fun cookie(r: Response) = r.also {
                if (needsCookie) it.addHeader(
                    "Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly"
                )
            }
            when (path) {
                "api/links" -> {
                    ServerStateHolder.incrementRequests()
                    val (v, list) = LinkStore.snapshot()
                    return cookie(jsonResponse(ApiJson.links(v, list)))
                }
                "api/links/add" -> {
                    ServerStateHolder.incrementRequests()
                    val url = params["url"]?.firstOrNull()?.trim().orEmpty()
                    if (!isAllowedLink(url)) return errJson(Response.Status.BAD_REQUEST, "Invalid or unsupported URL")
                    // Fetch + classify once: a watch/embed page resolves to its direct stream, and a
                    // multi-channel .m3u auto-expands into a named channel group — the user never has
                    // to choose "single link vs. playlist import".
                    val res = LinkIngest.ingest(url, options.importMaxEntries)
                    return cookie(jsonResponse(ApiJson.links(res.version, res.links)))
                }
                "api/links/remove" -> {
                    ServerStateHolder.incrementRequests()
                    val (v, list) = LinkStore.remove(params["id"]?.firstOrNull().orEmpty())
                    return cookie(jsonResponse(ApiJson.links(v, list)))
                }
                "api/links/clear" -> {
                    ServerStateHolder.incrementRequests()
                    val (v, list) = LinkStore.clear()
                    return cookie(jsonResponse(ApiJson.links(v, list)))
                }
                "api/links/refresh" -> {
                    // Re-fetch a playlist URL and replace that group's channels, so dead/renamed
                    // entries drop out instead of piling up. Group is derived the same way as import.
                    ServerStateHolder.incrementRequests()
                    val urlParam = params["url"]?.firstOrNull()?.trim()
                        ?: return errJson(Response.Status.BAD_REQUEST, "Missing url param")
                    if (!isAllowedLink(urlParam)) return errJson(Response.Status.BAD_REQUEST, "Invalid URL")
                    val fetched = try {
                        fetchPlaylist(urlParam)
                    } catch (e: PlaylistFetchException) { return errJson(e.status, e.message.orEmpty())
                    } catch (_: Exception) { return errJson(Response.Status.INTERNAL_ERROR, "Could not fetch playlist") }
                    val grp = LinkIngest.groupNameFor(urlParam)
                    val kept = playlistEntries(fetched.first, fetched.second).filter { isAllowedLink(it.url) }
                    if (kept.isEmpty()) return errJson(Response.Status.BAD_REQUEST, "Playlist contains no supported channels")
                    val (v, list) = LinkStore.replaceGroup(kept.map { LinkStore.NewLink(it.url, it.title, it.logo, it.tvgId, it.userAgent, it.referrer, it.tvgUrl) }, grp)
                    return cookie(jsonResponse(ApiJson.links(v, list)))
                }
                "api/links/export.m3u" -> {
                    ServerStateHolder.incrementRequests()
                    val body = M3uExport.export(LinkStore.snapshot().second)
                    val resp = newFixedLengthResponse(Response.Status.OK, "audio/x-mpegurl", body)
                    resp.addHeader("Content-Disposition", contentDisposition("droidserve-channels.m3u", inline = false))
                    resp.addHeader("Cache-Control", "no-store")
                    cors(resp)
                    return cookie(resp)
                }
                "api/links/poll" -> {
                    // Like tv/poll: a long-poll that must NOT count as activity (would defeat auto-stop).
                    val cleanup = registerPoll("links/poll")
                    try {
                        val since = params["since"]?.firstOrNull()?.toIntOrNull() ?: -1
                        val (v, list) = LinkStore.awaitChange(since, 25_000L)
                        return if (v == since)
                            newFixedLengthResponse(Response.Status.NO_CONTENT, "application/json", "").also { cors(it) }
                        else cookie(jsonResponse(ApiJson.links(v, list)))
                    } finally {
                        cleanup()
                    }
                }
                // Preview: fetch an M3U URL, parse, return count + sample titles — no store write.
                "api/links/import/preview" -> {
                    ServerStateHolder.incrementRequests()
                    val urlParam = params["url"]?.firstOrNull()?.trim()
                        ?: return errJson(Response.Status.BAD_REQUEST, "Missing url param")
                    if (!isAllowedLink(urlParam)) return errJson(Response.Status.BAD_REQUEST, "Invalid URL")
                    val fetched = try {
                        fetchPlaylist(urlParam)
                    } catch (e: PlaylistFetchException) { return errJson(e.status, e.message.orEmpty())
                    } catch (_: Exception) {
                        return errJson(Response.Status.INTERNAL_ERROR, "Could not fetch playlist")
                    }
                    val entries = playlistEntries(fetched.first, fetched.second)
                        .filter { isAllowedLink(it.url) }
                    val sample = entries.take(3).map { it.title }
                    return cookie(jsonResponse(ApiJson.importPreview(entries.size, sample)))
                }
                else -> return errJson(Response.Status.BAD_REQUEST, "Unknown links endpoint")
            }
        }

        // ── Remote control: TV reports now-playing + long-polls for channel commands; web UI drives it ──
        if (path.startsWith("api/remote")) {
            fun cookie(r: Response) = r.also {
                if (needsCookie) it.addHeader("Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly")
            }
            when (path) {
                "api/remote/set" -> {
                    RemoteBus.setNowPlaying(
                        params["label"]?.firstOrNull().orEmpty(),
                        params["idx"]?.firstOrNull()?.toIntOrNull() ?: 0,
                        params["total"]?.firstOrNull()?.toIntOrNull() ?: 0,
                    )
                    return cookie(jsonResponse("{\"ok\":true}"))
                }
                "api/remote/now" -> {
                    ServerStateHolder.incrementRequests()
                    return cookie(jsonResponse(RemoteBus.nowPlayingJson()))
                }
                "api/remote/cmd" -> {
                    ServerStateHolder.incrementRequests()
                    RemoteBus.postCommand(params["c"]?.firstOrNull().orEmpty())
                    return cookie(jsonResponse("{\"ok\":true}"))
                }
                "api/remote/poll" -> {
                    // Long-poll like links/poll — must NOT count as activity (would defeat auto-stop).
                    val cleanup = registerPoll("remote/poll")
                    try {
                        val since = params["since"]?.firstOrNull()?.toIntOrNull() ?: -1
                        val (v, c) = RemoteBus.awaitCommand(since, 25_000L)
                        return if (v == since)
                            newFixedLengthResponse(Response.Status.NO_CONTENT, "application/json", "").also { cors(it) }
                        else cookie(jsonResponse("{\"version\":$v,\"cmd\":\"${ApiJson.escape(c)}\"}"))
                    } finally {
                        cleanup()
                    }
                }
            }
        }

        val isHash = params["hash"]?.firstOrNull()?.lowercase() == "sha256"
        val isZip  = options.allowZip && params["zip"]?.firstOrNull() == "1"
        // Forced-download (?dl=1) is honoured only when downloads are enabled. With the option
        // off the server is preview/stream-only: the ⬇ button is hidden in the UI and a manual
        // ?dl=1 is ignored (the file still streams inline), so "Allow file downloads = off"
        // actually means something instead of being a no-op.
        val isDl   = options.allowDownload && params["dl"]?.firstOrNull() == "1"
        // ?m3u=1 → hand back a one-line playlist pointing at the real (token-carrying) media URL.
        // Opening it launches the OS default media player (VLC / Kodi / mpv / MPC-HC) on ANY
        // desktop OS — the only cross-platform way to route a stream to an installed native
        // player from a sandboxed browser (JS cannot enumerate installed apps).
        val isM3u  = params["m3u"]?.firstOrNull() == "1"
        // ?vtt=1 → serve a subtitle file as WebVTT (converting SubRip on the fly) so the
        // in-browser <video> can render sidecar .srt/.vtt subtitles regardless of source format.
        val isVtt  = params["vtt"]?.firstOrNull() == "1"

        // Count only authenticated requests that resolve to a real, servable resource
        // (not OPTIONS / 401 / 403 / 404). Incrementing here also keeps the inactivity
        // auto-stop timer from being reset by probes for missing paths.
        val resp = if (path.isEmpty()) {
            // Root directory — no resolution needed
            // HEAD must never emit a body, so it takes priority over ?zip=1.
            ServerStateHolder.incrementRequests()
            val entries = listFast(rootDocId)
            when {
                method == Method.HEAD -> dirHeadResponse()
                isZip                 -> zipResponse(entries, "download")
                else                  -> htmlResponse(entries, path, "root")
            }
        } else {
            val resolved = resolveFast(path)
                ?: return errJson(Response.Status.NOT_FOUND, "Not found")

            ServerStateHolder.incrementRequests()
            when {
                resolved.isDirectory && method == Method.HEAD -> dirHeadResponse()
                resolved.isDirectory && isZip                 -> zipResponse(listFast(resolved.docId), resolved.name)
                resolved.isDirectory                          -> htmlResponse(listFast(resolved.docId), path, resolved.name)
                isHash && !resolved.isDirectory              -> hashResponse(resolved)
                isM3u                                         -> m3uResponse(resolved, path)
                isVtt                                         -> vttResponse(resolved)
                else                                          -> fileResponse(resolved, session, isDl)
            }
        }
        // Hand out the session cookie once so download anchors (which may drop the
        // Authorization header) stay authenticated for the life of this server.
        if (needsCookie) resp.addHeader(
            "Set-Cookie", "$COOKIE_NAME=$sessionToken; Path=/; Max-Age=86400; SameSite=Lax; HttpOnly"
        )
        return resp
    }

    // HEAD on a directory: report headers without building the listing body
    private fun dirHeadResponse(): Response =
        newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", "").also {
            cors(it); it.addHeader("Cache-Control", "no-store")
        }

    // -----------------------------------------------------------------------
    // SAF listing — cached, single-batch ContentResolver query
    // -----------------------------------------------------------------------
    private fun listFast(parentDocId: String, forMutation: Boolean = false): List<FileEntry> {
        if (!forMutation) DirectoryCache.get(parentDocId)?.let { return it }  // Browse cache only

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(rootUri, parentDocId)
        val results = ArrayList<FileEntry>(32)
        var cursor: Cursor? = null
        var querySucceeded = false
        try {
            cursor = context.contentResolver.query(
                childrenUri, SAF_PROJECTION, null, null, null
            )
            cursor?.let { c ->
                querySucceeded = true   // provider answered — result is authoritative
                // Resolve column indices once — avoids repeated string lookup in the loop
                val idIdx   = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx  = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                if (idIdx < 0 || nameIdx < 0 || (forMutation && mimeIdx < 0)) { querySucceeded = false; return@let }  // Malformed cursor

                while (c.moveToNext()) {
                    val name = c.getString(nameIdx) ?: continue
                    if (!forMutation && !options.showHidden && FileUtils.isHiddenOrSystem(name)) continue
                    // In-progress / orphaned upload scratch files are hidden (shown with hidden files).
                    if (!forMutation && !options.showHidden && name.endsWith(UploadLogic.PART_SUFFIX)) continue
                    if (!forMutation && hiddenMatchers.isNotEmpty() && hiddenMatchers.any { it.matches(name) }) continue
                    val docId    = c.getString(idIdx) ?: if (forMutation) throw IOException("Missing document ID") else continue
                    if (forMutation && c.isNull(mimeIdx)) throw IOException("Missing document type")
                    // Guard mimeIdx like the other optional columns — getString(-1) would throw
                    // and abort the whole listing if a provider omits the MIME column.
                    val mime     = (if (mimeIdx >= 0) c.getString(mimeIdx) else null) ?: "application/octet-stream"
                    val isDir    = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size     = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                    val modified = if (modIdx  >= 0 && !c.isNull(modIdx))  c.getLong(modIdx)  else 0L
                    val docUri   = DocumentsContract.buildDocumentUriUsingTree(rootUri, docId)
                    results.add(FileEntry(name, isDir, size, modified, docUri, docId))
                }
            }
        } catch (e: Exception) {
            querySucceeded = false
            Log.e(TAG, "listFast($parentDocId): ${e.message}")
        } finally {
            cursor?.close()
        }

        // A null cursor / thrown query means the SAF provider connection went stale (common
        // after the OEM freezer suspends and resumes us). Do NOT cache that transient failure
        // as an empty folder — caching it is what made the server return 404 for everything
        // while still "running", forcing a manual restart. Return empty WITHOUT caching so the
        // very next request retries the provider and self-heals.
        if (!querySucceeded) {
            if (forMutation) throw IOException("Cannot inspect target directory")
            return emptyList()
        }

        // Dirs first, then alpha — in-place sort avoids extra allocation
        results.sortWith(compareBy({ if (it.isDirectory) 0 else 1 }, { it.name.lowercase() }))
        if (!forMutation) DirectoryCache.put(parentDocId, results)
        return results
    }

    // Path resolution — uses listFast (cached) at each level, avoids redundant IPC
    private fun resolveFast(relativePath: String): FileEntry? {
        var currentDocId = rootDocId
        var currentEntry: FileEntry? = null

        for (part in relativePath.splitToSequence('/').filter { it.isNotEmpty() && it != "." }) {
            if (part == ".." || (!options.showHidden && FileUtils.isHiddenOrSystem(part))) return null
            currentEntry = listFast(currentDocId).firstOrNull { it.name == part } ?: return null
            currentDocId = currentEntry.docId
        }
        return currentEntry
    }

    // Find a sidecar subtitle (.srt/.vtt) sharing the video's stem in the same folder and return
    // its absolute, WebVTT (?vtt=1) URL — or null. Used for the phone->TV cast path.
    private fun siblingSubtitleUrl(videoRel: String, tokQ: String): String? {
        val segs = videoRel.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return null
        val fileName = segs.last()
        val stem = (if (fileName.contains('.')) fileName.substring(0, fileName.lastIndexOf('.')) else fileName).lowercase()
        val parentRel = segs.dropLast(1)
        val parentDocId = if (parentRel.isEmpty()) rootDocId
                          else (resolveFast(parentRel.joinToString("/"))?.takeIf { it.isDirectory }?.docId ?: return null)
        val sub = listFast(parentDocId).firstOrNull { e ->
            if (e.isDirectory) return@firstOrNull false
            val l = e.name.lowercase()
            if (!l.endsWith(".srt") && !l.endsWith(".vtt")) return@firstOrNull false
            val noExt = e.name.substring(0, e.name.lastIndexOf('.'))
            val subStem = (if (noExt.contains('.')) noExt.substringBeforeLast('.') else noExt).lowercase()
            subStem == stem
        } ?: return null
        val subHref = "/" + (parentRel + sub.name).joinToString("/") { FileUtils.encodeSeg(it) }
        val q = "?vtt=1" + if (tokQ.isEmpty()) "" else "&${tokQ.removePrefix("?")}"
        return "http://${ServerStateHolder.ip.value}:${ServerStateHolder.port.value}$subHref$q"
    }

    // -----------------------------------------------------------------------
    // Response builders
    // -----------------------------------------------------------------------
    private fun htmlResponse(entries: List<FileEntry>, urlPath: String, dirName: String): Response =
        newFixedLengthResponse(
            Response.Status.OK, "text/html; charset=utf-8",
            FileUtils.buildHtml(
                entries, urlPath, dirName,
                options.title, options.allowZip, options.allowDownload, serverFacts(),
                // Only embed the token in links when auth is enforced; external players
                // (VLC/MX) carry it in the URL since they send no cookie/Basic header.
                authToken = if (authNeeded()) sessionToken else null,
                allowUploads = options.allowUploads,
                csrfToken = if (options.allowUploads) csrfToken else null,
                maxUploadBytes = options.maxUploadBytes,
                overwritePolicy = options.overwritePolicy.name.lowercase()
            )
        ).also { cors(it); it.addHeader("Cache-Control", "no-store") }

    // Live server/network facts surfaced in the web listing footer
    private fun serverFacts(): List<Pair<String, String>> {
        val facts = ArrayList<Pair<String, String>>(6)
        facts.add("Served by" to "${options.title} @ ${ServerStateHolder.ip.value}:${ServerStateHolder.port.value}")
        facts.add("Requests served" to ServerStateHolder.requestCount.value.toString())
        facts.add("Uptime" to Diagnostics.formatUptime(SystemClock.elapsedRealtime() - ServerStateHolder.startedAtElapsed))
        facts.add("Device" to "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val ips = cachedInterfaces()
        if (ips.isNotEmpty()) facts.add("Interfaces" to ips)
        return facts
    }

    // Enumerating every NIC on each folder render is wasteful; the interface set changes rarely,
    // so memoize it for a few seconds.
    @Volatile private var ifaceCache: String = ""
    @Volatile private var ifaceCacheAt = 0L
    private fun cachedInterfaces(): String {
        val now = SystemClock.elapsedRealtime()
        if (ifaceCacheAt != 0L && now - ifaceCacheAt < 5_000L) return ifaceCache
        ifaceCache = NetworkUtils.allIpv4().joinToString(", ") { "${it.first}=${it.second}" }
        ifaceCacheAt = now
        return ifaceCache
    }

    // -----------------------------------------------------------------------
    // JSON API — machine-readable listing for native clients (Android TV app)
    // Hand-rolled JSON keeps zero extra dependencies, matching the project's style.
    // -----------------------------------------------------------------------
    private fun apiInfoResponse(tokQ: String): Response =
        jsonResponse(ApiJson.info(
            name = options.title,
            ip = ServerStateHolder.ip.value,
            port = ServerStateHolder.port.value,
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            auth = authNeeded(),
            tokenQuery = tokQ
        ))

    private fun apiListResponse(entries: List<FileEntry>, urlPath: String, tokQ: String): Response {
        // Index sidecar subtitles by media stem (same convention as the web UI) so native
        // clients (the TV app) can hand a subtitle track to the external player.
        val base = if (urlPath.isEmpty()) "" else "/" + urlPath.split('/')
            .filter { it.isNotEmpty() }.joinToString("/") { FileUtils.encodeSeg(it) }
        val subByStem = HashMap<String, String>()
        for (e in entries) {
            if (e.isDirectory) continue
            val lower = e.name.lowercase()
            if (!lower.endsWith(".srt") && !lower.endsWith(".vtt")) continue
            val noExt = e.name.substring(0, e.name.lastIndexOf('.'))
            val stem  = (if (noExt.contains('.')) noExt.substringBeforeLast('.') else noExt).lowercase()
            // First subtitle wins; keep it stable.
            if (!subByStem.containsKey(stem)) {
                subByStem[stem] = "$base/${FileUtils.encodeSeg(e.name)}?vtt=1" + if (tokQ.isEmpty()) "" else "&${tokQ.removePrefix("?")}"
            }
        }
        val tokAmp = if (tokQ.isEmpty()) "" else "&" + tokQ.removePrefix("?")
        val rows = entries.map {
            val mime = if (it.isDirectory) "inode/directory" else FileUtils.getMimeType(it.name)
            val sub = if (!it.isDirectory && mime.startsWith("video/")) {
                val stem = (if (it.name.contains('.')) it.name.substring(0, it.name.lastIndexOf('.')) else it.name).lowercase()
                subByStem[stem]
            } else null
            val thumb = if (!it.isDirectory && FileUtils.isThumbnailable(it.name)) {
                val rel = if (urlPath.isEmpty()) it.name else "${urlPath.trimEnd('/')}/${it.name}"
                FileUtils.thumbUrlFor(rel, 320, tokAmp)
            } else null
            ApiJson.Row(
                name = it.name,
                isDir = it.isDirectory,
                size = it.size,
                modified = it.lastModified,
                mime = mime,
                thumbUrl = thumb,
                subUrl = sub
            )
        }
        return jsonResponse(ApiJson.list(urlPath, rows, tokQ))
    }

    private fun jsonResponse(body: String): Response =
        gzipIfAccepted(sessionCurrent(), "application/json; charset=utf-8", body)

    // ── Gzip compression for JSON API responses ──
    // Compresses bodies >= gzipMinBytes when the client advertises Accept-Encoding: gzip.
    // Reduces /api/music and /api/list payloads 5–10× on slow TV Wi-Fi.
    private fun gzipIfAccepted(session: IHTTPSession?, mime: String, body: String): Response {
        if (!options.gzipEnabled || body.length < options.gzipMinBytes)
            return newFixedLengthResponse(Response.Status.OK, mime, body)
                .also { cors(it); it.addHeader("Cache-Control", "no-store") }

        val acceptsGzip = session?.headers?.get("accept-encoding")?.contains("gzip", ignoreCase = true) == true
        if (!acceptsGzip)
            return newFixedLengthResponse(Response.Status.OK, mime, body)
                .also { cors(it); it.addHeader("Cache-Control", "no-store") }

        val gzipped = ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { gz ->
                gz.write(body.toByteArray(Charsets.UTF_8))
            }
            out.toByteArray()
        }
        return newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(gzipped), gzipped.size.toLong())
            .also {
                cors(it)
                it.addHeader("Content-Encoding", "gzip")
                it.addHeader("Cache-Control", "no-store")
                it.addHeader("Vary", "Accept-Encoding")
            }
    }

    // gzipIfAccepted compresses JSON bodies itself (honouring gzipMinBytes + the Accept-Encoding
    // check). NanoHTTPD's own execute() ALSO gzips any text/*|/json response whose client accepts
    // it — and it overwrites per-response setGzipEncoding() right before send(), so the only way to
    // stop it is this hook. Declining /json here prevents the double-gzip (two Content-Encoding:gzip
    // layers) that made native clients fail to parse; HTML/other keep NanoHTTPD's default gzip.
    override fun useGzipWhenAccepted(r: Response): Boolean {
        if (r.mimeType?.contains("/json", ignoreCase = true) == true) return false
        return super.useGzipWhenAccepted(r)
    }

    // Holds the session currently being dispatched per-thread, so jsonResponse can inspect headers for gzip.
    private val currentSession = ThreadLocal<IHTTPSession?>()

    private fun sessionCurrent(): IHTTPSession? = currentSession.get()

    // Accept only URLs a media player / torrent client / browser can actually open. Keeps the
    // relay from being turned into a store for arbitrary junk, without trying to validate reach.
    private fun isAllowedLink(url: String): Boolean = isSupportedLink(url)

    private class PlaylistFetchException(val status: Response.Status, message: String) : IOException(message)

    private fun isSsrfSafe(url: String): Boolean {
        if (options.allowPrivateHosts) return true
        return try {
            val host = java.net.URL(url).host.trimEnd('.')
            java.net.InetAddress.getAllByName(host).all { addr ->
                !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                !addr.isAnyLocalAddress && !addr.isMulticastAddress
            }
        } catch (_: Exception) { false }
    }

    private fun fetchPlaylist(url: String): Pair<String, String> {
        if (!isSsrfSafe(url))
            throw PlaylistFetchException(Response.Status.BAD_REQUEST, "URL targets a private or loopback address")
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 DroidServe")
        try {
            if (connection.responseCode !in 200..299)
                throw PlaylistFetchException(Response.Status.INTERNAL_ERROR, "URL returned HTTP ${connection.responseCode}")
            if (connection.contentType?.contains("html", ignoreCase = true) == true)
                throw PlaylistFetchException(Response.Status.BAD_REQUEST, "URL returned a web page, not a playlist")
            if (connection.contentLengthLong > options.importMaxBytes)
                throw PlaylistFetchException(Response.Status.PAYLOAD_TOO_LARGE, "Playlist too large")
            val text = connection.inputStream.use { input ->
                val body = readCapped(input, options.importMaxBytes)
                if (input.read() != -1)
                    throw PlaylistFetchException(Response.Status.PAYLOAD_TOO_LARGE, "Playlist too large")
                body
            }
            if (text.trimStart().removePrefix("\uFEFF").trimStart().startsWith('<'))
                throw PlaylistFetchException(Response.Status.BAD_REQUEST, "URL returned a web page, not a playlist")
            return text to connection.url.toString()
        } finally { connection.disconnect() }
    }

    private fun playlistEntries(text: String, base: String?): List<PlaylistImport.Entry> {
        fun absolute(raw: String): String = if (base == null) raw else
            try { java.net.URL(java.net.URL(base), raw).toString() } catch (_: Exception) { raw }
        return PlaylistImport.parse(text, options.importMaxEntries).map {
            it.copy(url = absolute(it.url), logo = it.logo?.let(::absolute),
                referrer = it.referrer?.let(::absolute), tvgUrl = it.tvgUrl?.let(::absolute))
        }
    }

    // Allowed thumbnail widths — bounds the number of cached variants per file.
    private fun clampThumbW(raw: String?): Int = when (raw?.toIntOrNull()) {
        160 -> 160; 480 -> 480; else -> 320
    }

    // Serve a cached WebP thumbnail, rendering (and caching) it on first request. Unsupported types
    // or decode failures answer 204 so the client quietly falls back to a type icon — never 500.
    private fun thumbResponse(entry: FileEntry, session: IHTTPSession): Response {
        // No type gate here — ThumbGen returns null for anything it can't render (→ 204 + icon).
        // This lets the music library fetch audio cover art while listings still only advertise
        // thumbUrl for image/video (so random files are never mass-requested).
        val mime = FileUtils.getMimeType(entry.name)
        val w = clampThumbW(session.parameters["w"]?.firstOrNull())
        val key = ThumbCache.key(entry.docId, entry.lastModified, entry.size, w)
        val etag = ThumbCache.etag(key)
        if (session.headers["if-none-match"] == etag)
            return newFixedLengthResponse(Response.Status.NOT_MODIFIED, "image/webp", "")
                .also { it.addHeader("ETag", etag); cors(it) }

        var f = thumbCache.get(key)
        if (f == null) {
            // One render per key even under a burst of identical grid requests.
            val lock = thumbLocks.computeIfAbsent(key) { Any() }
            try {
                synchronized(lock) {
                    f = thumbCache.get(key) ?: run {
                        thumbSem.acquire()
                        try {
                            thumbGen.generate(entry.uri, mime, w)
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { thumbCache.put(key, it) }
                        } finally { thumbSem.release() }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                thumbLocks.remove(key)
            }
        }
        val file = f ?: return noThumb()
        return try {
            newFixedLengthResponse(Response.Status.OK, "image/webp", FileInputStream(file), file.length()).also {
                it.addHeader("ETag", etag)
                it.addHeader("Cache-Control", "public, max-age=604800, immutable")
                cors(it)
            }
        } catch (_: Exception) { noThumb() }
    }

    private fun noThumb(): Response =
        newFixedLengthResponse(Response.Status.NO_CONTENT, "image/webp", "").also { cors(it) }

    private val HTTP_DATE_FMT = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
    private fun httpDate(ms: Long): String = synchronized(HTTP_DATE_FMT) { HTTP_DATE_FMT.format(java.util.Date(ms)) }

    // Revalidation headers so a browser caches file bytes and gets a cheap 304 on re-fetch instead
    // of re-downloading. `must-revalidate` keeps it honest — the ETag is always re-checked.
    private fun cacheValidators(r: Response, etag: String, lastModified: Long): Response = r.also {
        it.addHeader("ETag", etag)
        if (lastModified > 0) it.addHeader("Last-Modified", httpDate(lastModified))
        it.addHeader("Cache-Control", "private, max-age=0, must-revalidate")
    }

    private fun notModified(etag: String, lastModified: Long): Response =
        newFixedLengthResponse(Response.Status.NOT_MODIFIED, "text/plain", "")
            .also { cacheValidators(it, etag, lastModified); cors(it) }

    // Media facts for badges / lightbox. Cached per (file, mtime, size) so a video is probed once.
    private fun metaResponse(entry: FileEntry): Response {
        val cacheKey = "${entry.docId}:${entry.lastModified}:${entry.size}"
        val m = metaCache[cacheKey] ?: run {
            val computed = thumbGen.meta(entry.uri, FileUtils.getMimeType(entry.name)) ?: MediaMeta()
            metaCache[cacheKey] = computed
            computed
        }
        val sb = StringBuilder(128)
        sb.append("{\"width\":").append(m.width)
            .append(",\"height\":").append(m.height)
            .append(",\"durationMs\":").append(m.durationMs)
        if (m.title.isNotEmpty()) sb.append(",\"title\":\"").append(ApiJson.escape(m.title)).append('"')
        if (m.album.isNotEmpty()) sb.append(",\"album\":\"").append(ApiJson.escape(m.album)).append('"')
        if (m.artist.isNotEmpty()) sb.append(",\"artist\":\"").append(ApiJson.escape(m.artist)).append('"')
        if (m.exif.isNotEmpty()) {
            sb.append(",\"exif\":{")
            var first = true
            for ((k, v) in m.exif) {
                if (!first) sb.append(','); first = false
                sb.append('"').append(ApiJson.escape(k)).append("\":\"").append(ApiJson.escape(v)).append('"')
            }
            sb.append('}')
        }
        sb.append('}')
        return jsonResponse(sb.toString())
    }

    // Recursively gather audio files grouped by containing folder (folder = album) — no tag reads,
    // so it is instant even for a 600-track library. Cover art + titles load lazily client-side via
    // the cached /thumb and /meta services. Bounded against pathological trees (depth/size caps).
    private fun buildMusicJson(tokQ: String): String {
        val tokAmp = if (tokQ.isEmpty()) "" else "&" + tokQ.removePrefix("?")
        val coverNames = setOf("cover", "folder", "front", "albumart", "album")
        class Album(val path: String, val name: String) {
            val songs = ArrayList<FileEntry>()
            var coverRel: String? = null
        }
        val albums = LinkedHashMap<String, Album>()
        var count = 0
        fun enc(rel: String) = rel.split('/').filter { it.isNotEmpty() }.joinToString("/") { FileUtils.encodeSeg(it) }
        fun walk(docId: String, prefix: String, depth: Int) {
            if (depth > 12 || count > 5000) return
            val entries = listFast(docId)
            val coverFile = entries.firstOrNull {
                !it.isDirectory &&
                    it.name.substringBeforeLast('.', "").lowercase() in coverNames &&
                    FileUtils.getMimeType(it.name).startsWith("image/")
            }
            for (e in entries) {
                val rel = if (prefix.isEmpty()) e.name else "$prefix/${e.name}"
                if (e.isDirectory) walk(e.docId, rel, depth + 1)
                else if (FileUtils.getMimeType(e.name).startsWith("audio/")) {
                    val alb = albums.getOrPut(prefix) {
                        Album(prefix, if (prefix.isEmpty()) "Home" else prefix.substringAfterLast('/'))
                    }
                    alb.songs.add(e)
                    count++
                    if (alb.coverRel == null && coverFile != null)
                        alb.coverRel = if (prefix.isEmpty()) coverFile.name else "$prefix/${coverFile.name}"
                }
            }
        }
        walk(rootDocId, "", 0)
        val sb = StringBuilder(2048)
        sb.append("{\"albums\":[")
        var firstA = true
        for (alb in albums.values) {
            if (alb.songs.isEmpty()) continue
            if (!firstA) sb.append(','); firstA = false
            val songsSorted = alb.songs.sortedBy { it.name.lowercase() }
            val coverRel = alb.coverRel
                ?: (if (alb.path.isEmpty()) songsSorted[0].name else "${alb.path}/${songsSorted[0].name}")
            sb.append("{\"path\":\"").append(ApiJson.escape(alb.path)).append('"')
            sb.append(",\"name\":\"").append(ApiJson.escape(alb.name)).append('"')
            sb.append(",\"cover\":\"/thumb/").append(enc(coverRel)).append("?w=300").append(tokAmp).append('"')
            sb.append(",\"songs\":[")
            var firstS = true
            for (s in songsSorted) {
                if (!firstS) sb.append(','); firstS = false
                val srel = if (alb.path.isEmpty()) s.name else "${alb.path}/${s.name}"
                sb.append("{\"name\":\"").append(ApiJson.escape(s.name)).append('"')
                sb.append(",\"url\":\"/").append(enc(srel)).append(tokQ).append('"')
                sb.append(",\"thumbUrl\":\"/thumb/").append(enc(srel)).append("?w=300").append(tokAmp).append('"')
                sb.append('}')
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun fileResponse(entry: FileEntry, session: IHTTPSession, forceDownload: Boolean): Response {
        val mime = FileUtils.getMimeType(entry.name)
        val disp = disposition(entry.name, mime, forceDownload)
        fun protect(response: Response): Response = response.also {
            // Shared HTML/SVG is untrusted content, not the server UI. Keep its scripts from
            // executing with the server origin and stealing tokens or changing shared files.
            if (mime == "text/html" || mime == "image/svg+xml")
                it.addHeader("Content-Security-Policy", "sandbox")
            it.addHeader("Referrer-Policy", "no-referrer")
        }

        // Browser caching: a stable validator (mtime+size) lets a re-fetch of the same bytes
        // (lightbox re-open, revisiting a folder) short-circuit to 304 instead of re-downloading.
        val etag = "\"${entry.lastModified.toString(16)}-${entry.size.toString(16)}\""
        if (session.headers["if-none-match"] == etag) return protect(notModified(etag, entry.lastModified))
        val ifRange = session.headers["if-range"]
        val rangeCurrent = ifRange == null || ifRange == etag || runCatching {
            val date = synchronized(HTTP_DATE_FMT) { HTTP_DATE_FMT.parse(ifRange)?.time }
            date != null && entry.lastModified / 1000 <= date / 1000
        }.getOrDefault(false)
        val range = session.headers["range"]?.takeIf { rangeCurrent && !it.contains(',') }

        // Open a FRESH descriptor per request. Each response below takes ownership of this pfd and
        // closes it when its body stream finishes. A descriptor must NOT be shared/cached across
        // requests: the response stream closes it, and a single fd has one file offset — concurrent
        // range reads (which every video player issues) would read a closed fd (EBADF → "Cannot
        // seek file" 500) or clobber each other's seek position. statSize is authoritative; the
        // cached SAF size may be 0 (some providers don't report it) or stale.
        val pfd = try {
            context.contentResolver.openFileDescriptor(entry.uri, "r")
        } catch (_: Exception) { null }
        val descriptorSize = pfd?.statSize ?: -1L
        val size = descriptorSize.takeIf { it >= 0 } ?: entry.size
        val sizeKnown = descriptorSize >= 0 || entry.size > 0

        if (session.method == Method.HEAD) {
            try { pfd?.close() } catch (_: Exception) {}
            // NanoHTTPD zeroes Content-Length whenever the body InputStream is null (verified
            // against 2.3.1). A HEAD must still advertise the real size so clients that probe
            // before downloading (download managers, video players, curl -C) know the length and
            // that ranges are supported. Passing a non-null EMPTY stream makes NanoHTTPD emit the
            // declared size, and because the request method is HEAD it still writes no body.
            val response = if (sizeKnown) newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(ByteArray(0)), size)
                else newChunkedResponse(Response.Status.OK, mime, ByteArrayInputStream(ByteArray(0)))
            return protect(response.also {
                if (sizeKnown) it.addHeader("Accept-Ranges", "bytes")
                it.addHeader("Content-Disposition", disp)
                cacheValidators(it, etag, entry.lastModified)
                cors(it)
            })
        }

        if (pfd == null) {
            // Fallback — stream via ContentResolver (no descriptor / page-cache path).
            // Honor a single byte-range by skipping to the start and capping the length,
            // so seeking still works when a provider gives us no descriptor.
            val stream = context.contentResolver.openInputStream(entry.uri)
                ?: return errJson(Response.Status.INTERNAL_ERROR, "Cannot open file")
            val parsed = if (range != null && size > 0) parseByteRange(range, size) else null
            if (parsed != null) {
                val (start, end) = parsed
                val length = end - start + 1
                var skipped = 0L
                try {
                    while (skipped < start) {
                        val s = stream.skip(start - skipped)
                        if (s <= 0) break
                        skipped += s
                    }
                } catch (_: Exception) {}
                if (skipped < start) {
                    try { stream.close() } catch (_: Exception) {}
                    return errJson(Response.Status.INTERNAL_ERROR, "Cannot seek file")
                }
                return protect(newFixedLengthResponse(
                    Response.Status.PARTIAL_CONTENT, mime, CappedStream(stream, length), length
                ).also {
                    it.addHeader("Content-Range", "bytes $start-$end/$size")
                    it.addHeader("Content-Disposition", disp)
                    it.addHeader("Accept-Ranges", "bytes")
                    cacheValidators(it, etag, entry.lastModified)
                    cors(it)
                })
            }
            val response = if (sizeKnown) newFixedLengthResponse(Response.Status.OK, mime, stream, size)
                else newChunkedResponse(Response.Status.OK, mime, stream)
            return protect(response.also {
                it.addHeader("Content-Disposition", disp)
                if (sizeKnown) it.addHeader("Accept-Ranges", "bytes")
                cacheValidators(it, etag, entry.lastModified)
                cors(it)
            })
        }

        // Single range only — ignore multi-range ("bytes=a-b,c-d") and serve the whole file (200)
        val resp = if (!sizeKnown) newChunkedResponse(Response.Status.OK, mime,
                        AutoCloseStream(FileInputStream(pfd.fileDescriptor), pfd)).also {
                            it.addHeader("Content-Disposition", disp); cors(it)
                        }
                   else if (range != null) rangedResponse(pfd, mime, size, range, disp)
                   else               fullResponse(pfd, mime, size, disp)
        return protect(cacheValidators(resp, etag, entry.lastModified))
    }

    // openFileDescriptor + FileInputStream hits the OS page cache directly,
    // avoiding the ContentResolver wrapper overhead vs openInputStream. Takes ownership of pfd.
    private fun fullResponse(pfd: ParcelFileDescriptor, mime: String, size: Long, disp: String): Response {
        val fis = FileInputStream(pfd.fileDescriptor)
        val bufSize = minOf(size, 262_144L).coerceAtLeast(16_384L).toInt()
        val autoClose = AutoCloseStream(fis, pfd)
        val stream = java.io.BufferedInputStream(autoClose, bufSize)
        return newFixedLengthResponse(Response.Status.OK, mime, stream, size).also {
            it.addHeader("Content-Disposition", disp)
            it.addHeader("Accept-Ranges", "bytes")
            cors(it)
        }
    }

    // Takes ownership of pfd; closes it on every early-return path.
    private fun rangedResponse(
        pfd: ParcelFileDescriptor, mime: String, size: Long, rangeHeader: String, disp: String
    ): Response {
        val range = parseByteRange(rangeHeader, size)
        if (range == null) {
            try { pfd.close() } catch (_: Exception) {}
            return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "").also {
                it.addHeader("Content-Range", "bytes */$size"); cors(it)
            }
        }

        val (start, end) = range
        val length = end - start + 1

        val fis = FileInputStream(pfd.fileDescriptor)
        try {
            fis.channel.position(start)   // may throw for non-seekable sources
        } catch (_: Exception) {
            try { fis.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
            return errJson(Response.Status.INTERNAL_ERROR, "Cannot seek file")
        }
        // Adaptive buffer: cap at 256 KB for large ranges, floor at 16 KB for small probes (1–4 KB
        // seeks from ExoPlayer). Over-buffering a 1 KB probe triggers an unnecessary 512 KB FUSE read.
        val bufSize = minOf(length, 262_144L).coerceAtLeast(16_384L).toInt()
        val buffered = java.io.BufferedInputStream(fis, bufSize)

        return newFixedLengthResponse(
            Response.Status.PARTIAL_CONTENT, mime,
            LimitedStream(buffered, length, pfd), length
        ).also {
            it.addHeader("Content-Range", "bytes $start-$end/$size")
            it.addHeader("Accept-Ranges", "bytes")
            it.addHeader("Content-Disposition", disp)
            cors(it)
        }
    }

    // Build an extended-M3U playlist with a single entry pointing at this file's absolute,
    // token-carrying URL. Browsers download it and the OS opens it with the default media
    // player (VLC / Kodi / mpv / MPC-HC), which then streams the URL natively — giving broad
    // codec support (mkv/avi/mov/flac) on desktops where the browser itself cannot decode.
    private fun m3uResponse(entry: FileEntry, relPath: String): Response {
        val tokQ = if (authNeeded()) "?tok=${FileUtils.encodeSeg(sessionToken)}" else ""
        val href = "/" + relPath.split('/').filter { it.isNotEmpty() }
            .joinToString("/") { FileUtils.encodeSeg(it) }
        val absUrl = "http://${ServerStateHolder.ip.value}:${ServerStateHolder.port.value}$href$tokQ"
        val title  = entry.name.replace('\n', ' ').replace('\r', ' ')
        val body = "#EXTM3U\r\n#EXTINF:-1,$title\r\n$absUrl\r\n"
        // audio/x-mpegurl is the most widely-recognised M3U MIME across OSes/players.
        return newFixedLengthResponse(Response.Status.OK, "audio/x-mpegurl", body).also {
            it.addHeader("Content-Disposition", contentDisposition("${playlistBaseName(entry.name)}.m3u", inline = true))
            it.addHeader("Cache-Control", "no-store")
            cors(it)
        }
    }

    private fun playlistBaseName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    // Serve a sidecar subtitle file as WebVTT. SubRip (.srt) is converted on the fly; .vtt is
    // passed through (still normalised to guarantee a header). Bounded read (2 MB) — real
    // subtitle files are a few hundred KB at most, and this avoids buffering a huge mis-typed file.
    private fun hashResponse(entry: FileEntry): Response {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            context.contentResolver.openInputStream(entry.uri)?.use { input ->
                val buf = ByteArray(256 * 1024)
                var n: Int
                while (input.read(buf).also { n = it } != -1) md.update(buf, 0, n)
            } ?: return errJson(Response.Status.NOT_FOUND, "Cannot open file")
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            jsonResponse("""{"sha256":"$hex"}""")
        } catch (e: Exception) {
            Log.e(TAG, "hash failed: ${e.message}")
            errJson(Response.Status.INTERNAL_ERROR, "Hash failed")
        }
    }

    private fun vttResponse(entry: FileEntry): Response {
        val maxBytes = 2 * 1024 * 1024
        val raw = try {
            context.contentResolver.openInputStream(entry.uri)?.use { input ->
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(chunk); if (n < 0) break
                    total += n
                    if (total > maxBytes) break
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray()
            }
        } catch (_: Exception) { null } ?: return errJson(Response.Status.NOT_FOUND, "Not found")

        // Subtitle files are almost always UTF-8; decode leniently so a stray byte can't abort.
        val text = String(raw, Charsets.UTF_8)
        val vtt  = if (entry.name.endsWith(".vtt", ignoreCase = true) && text.trimStart().startsWith("WEBVTT"))
                       text else FileUtils.srtToVtt(text)
        return newFixedLengthResponse(Response.Status.OK, "text/vtt; charset=utf-8", vtt).also {
            it.addHeader("Cache-Control", "no-store")
            cors(it)
        }
    }

    private fun zipResponse(entries: List<FileEntry>, dirName: String): Response {
        val pipedIn  = PipedInputStream(PIPE_BUFFER)
        val pipedOut = PipedOutputStream(pipedIn)
        // Dedicated thread — NOT the request pool. With CallerRunsPolicy a saturated pool would
        // run the producer on the consumer thread and deadlock on the pipe buffer.
        // Registered in zipThreads so stop() can interrupt it mid-stream.
        val t = Thread({
            try { FileUtils.zipEntries(context, entries, dirName, pipedOut) { listFast(it.docId) } }
            catch (_: Exception) {}
            finally {
                try { pipedOut.close() } catch (_: Exception) {}
                zipThreads.remove(Thread.currentThread())
            }
        }, "ds-zip").apply { isDaemon = true }
        zipThreads.add(t)
        t.start()
        return newChunkedResponse(Response.Status.OK, "application/zip", pipedIn).also {
            it.addHeader("Content-Disposition", contentDisposition("$dirName.zip", inline = false))
            it.addHeader("Cache-Control", "no-store")
            cors(it)
        }
    }

    // =======================================================================
    // Uploads (browser → phone) — the server's only mutating surface.
    //
    // Transports:
    //   PUT   /api/upload/<dir>/<name>   one shot, raw streaming body        (small/many files)
    //   POST  /api/upload                tus-style resumable create → id     (large files)
    //   HEAD  /api/upload/tus/<id>       resume offset = current .part length
    //   PATCH /api/upload/tus/<id>       append a chunk at Upload-Offset
    //   DELETE/api/upload/tus/<id>       cancel + reap the .part
    //   POST  /api/upload  (multipart)   no-JS <form> fallback
    //
    // Every byte streams straight into a `<rand>.part` SAF file with O(1) memory, bounded by the
    // declared length; the file only becomes visible under its real name via an atomic rename
    // after the full length (and optional CRC32) verifies. A crash leaves only a reapable .part.
    // =======================================================================
    private fun handleUpload(session: IHTTPSession): Response {
        if (!options.allowUploads) return errJson(Response.Status.NOT_FOUND, "Not found")  // hide the endpoint
        if (session.uri.any { it < ' ' }) return errJson(Response.Status.FORBIDDEN, "Forbidden")
        if (!checkAuth(session)) return unauthorized()
        if (!csrfOk(session)) return errJson(Response.Status.FORBIDDEN, "CSRF/Origin check failed")

        ServerStateHolder.incrementRequests()
        reapStaleUploads()

        val method = session.method
        val sub = session.uri.trimStart('/').removePrefix("api/upload").trimStart('/')
        val resp = try {
            when {
                sub.startsWith("tus/") -> {
                    val id = sub.removePrefix("tus/")
                    when (method) {
                        Method.HEAD   -> tusHead(id)
                        Method.PATCH  -> tusPatch(session, id)
                        Method.DELETE -> tusDelete(id)
                        else          -> errJson(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
                    }
                }
                sub.isEmpty() && method == Method.POST -> {
                    val ctype = (session.headers["content-type"] ?: "").lowercase()
                    if (ctype.startsWith("multipart/form-data")) multipartUpload(session)
                    else tusCreate(session)
                }
                method == Method.PUT && sub.isNotEmpty() -> putUpload(session, sub)
                else -> errJson(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
            }
        } catch (e: Exception) {
            Log.e(TAG, "upload error: ${session.uri}", e)
            errJson(Response.Status.INTERNAL_ERROR, "Upload failed")
        }
        // Several reject paths (413 pre-flight, 409 offset mismatch, bad filename/folder) return
        // without draining the request body. Leaving undrained bytes on a keep-alive socket would
        // desync the next request on it, so force the connection closed on any non-2xx upload reply.
        if (resp.status.requestStatus !in 200..299) resp.setKeepAlive(false)
        return resp
    }

    // Credential-bearing (non-ambient) requests — Basic header or ?tok= — cannot be forged by a
    // cross-origin page, so they are intrinsically CSRF-safe. Cookie-auth and open-mode writes are
    // ambient, so they must prove same-origin (Origin/Referer == Host) AND echo the page's CSRF token.
    private fun csrfOk(session: IHTTPSession): Boolean {
        if (!browserMutationAllowed(session)) return false
        if (hasValidBasicAuth(session)) return true
        if (hasValidTokenParam(session)) return true
        val origin = session.headers["origin"] ?: session.headers["referer"]
        if (!UploadLogic.originHostMatches(origin, session.headers["host"])) return false
        val tok = session.headers["x-droidserve-csrf"] ?: return false
        return constantTimeEquals(tok.toByteArray(Charsets.UTF_8), csrfToken.toByteArray(Charsets.UTF_8))
    }

    private fun browserMutationAllowed(session: IHTTPSession): Boolean {
        if (session.headers["sec-fetch-site"]?.equals("cross-site", ignoreCase = true) == true) return false
        val origin = session.headers["origin"] ?: session.headers["referer"] ?: return true
        return UploadLogic.originHostMatches(origin, session.headers["host"])
    }

    // ── Tier A: one-shot raw streaming PUT ────────────────────────────────────
    private fun putUpload(session: IHTTPSession, relPath: String): Response {
        val segs = relPath.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return errJson(Response.Status.BAD_REQUEST, "Missing target path")
        val name = UploadLogic.sanitizeFilename(segs.last())
            ?: return errJson(Response.Status.BAD_REQUEST, "Invalid filename")
        val declared = session.headers["content-length"]?.toLongOrNull()
            ?: return errJson(Response.Status.LENGTH_REQUIRED, "Content-Length required")
        if (declared < 0) return errJson(Response.Status.BAD_REQUEST, "Bad length")
        if (options.maxUploadBytes > 0 && declared > options.maxUploadBytes)
            return errJson(Response.Status.PAYLOAD_TOO_LARGE, "Exceeds upload size limit")
        val overwrite = overwriteFor(session)
        val parentDocId = resolveOrCreateDir(segs.dropLast(1).joinToString("/"))
            ?: return errJson(Response.Status.NOT_FOUND, "Target folder not found")

        val partUri = createDoc(parentDocId, newUploadId() + UploadLogic.PART_SUFFIX)
            ?: return errJson(Response.Status.INTERNAL_ERROR, "Cannot create file")
        val copy = try { streamIntoPart(partUri, 0L, session.inputStream, declared) }
                   catch (e: IOException) { deleteDoc(partUri); return errJson(Response.Status.INTERNAL_ERROR, "Write failed (storage full?)") }
        if (copy.truncated || copy.bytes != declared) {
            deleteDoc(partUri); return errJson(Response.Status.BAD_REQUEST, "Truncated upload")
        }
        session.headers["x-upload-checksum"]?.let {
            if (!checksumMatches(it, copy.crc)) { deleteDoc(partUri); return errJson(Response.Status.BAD_REQUEST, "Checksum mismatch") }
        }
        return completeInto(Upload(parentDocId, name, partUri, declared, overwrite, SystemClock.elapsedRealtime()), copy.bytes, copy.crc)
    }

    // ── Tier B: tus-style resumable create ────────────────────────────────────
    private fun tusCreate(session: IHTTPSession): Response {
        val name = headerDecoded(session, "x-upload-name")?.let { UploadLogic.sanitizeFilename(it) }
            ?: return errJson(Response.Status.BAD_REQUEST, "Missing/invalid X-Upload-Name")
        val declared = (session.headers["upload-length"] ?: session.headers["content-length"])?.toLongOrNull()
            ?: return errJson(Response.Status.BAD_REQUEST, "Missing Upload-Length")
        if (declared < 0) return errJson(Response.Status.BAD_REQUEST, "Bad Upload-Length")
        if (options.maxUploadBytes > 0 && declared > options.maxUploadBytes)
            return errJson(Response.Status.PAYLOAD_TOO_LARGE, "Exceeds upload size limit")
        val dirRel = headerDecoded(session, "x-upload-dir") ?: ""
        val parentDocId = resolveOrCreateDir(dirRel)
            ?: return errJson(Response.Status.NOT_FOUND, "Target folder not found")
        val id = newUploadId()
        val partUri = createDoc(parentDocId, id + UploadLogic.PART_SUFFIX)
            ?: return errJson(Response.Status.INTERNAL_ERROR, "Cannot create file")
        uploads[id] = Upload(parentDocId, name, partUri, declared, overwriteFor(session), SystemClock.elapsedRealtime())
        return newFixedLengthResponse(Response.Status.CREATED, "text/plain", "").also {
            it.addHeader("Location", "/api/upload/tus/$id")
            it.addHeader("Upload-Offset", "0")
            it.addHeader("Tus-Resumable", "1.0.0")
            it.addHeader("Cache-Control", "no-store")
            cors(it)
        }
    }

    private fun tusHead(id: String): Response {
        val up = uploads[id] ?: return errJson(Response.Status.NOT_FOUND, "Unknown upload")
        val offset = partLength(up.partUri)
        return newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "").also {
            it.addHeader("Upload-Offset", offset.toString())
            it.addHeader("Upload-Length", up.declaredLength.toString())
            it.addHeader("Tus-Resumable", "1.0.0")
            it.addHeader("Cache-Control", "no-store")
            cors(it)
        }
    }

    private fun tusPatch(session: IHTTPSession, id: String): Response {
        val up = uploads[id] ?: return errJson(Response.Status.NOT_FOUND, "Unknown upload")
        val clientOffset = session.headers["upload-offset"]?.toLongOrNull()
            ?: return errJson(Response.Status.BAD_REQUEST, "Missing Upload-Offset")
        val chunkLen = session.headers["content-length"]?.toLongOrNull()
            ?: return errJson(Response.Status.LENGTH_REQUIRED, "Content-Length required")
        synchronized(up.lock) {
            val current = partLength(up.partUri)
            // Offset must line up with what we actually have — else the client re-HEADs and realigns.
            if (clientOffset != current) {
                return newFixedLengthResponse(Response.Status.CONFLICT, "text/plain", "offset mismatch").also {
                    it.addHeader("Upload-Offset", current.toString()); it.addHeader("Tus-Resumable", "1.0.0"); cors(it)
                }
            }
            if (current + chunkLen > up.declaredLength)
                return errJson(Response.Status.BAD_REQUEST, "Chunk exceeds declared length")
            up.lastActivity = SystemClock.elapsedRealtime()
            val copy = try { streamIntoPart(up.partUri, current, session.inputStream, chunkLen) }
                       catch (e: IOException) { return errJson(Response.Status.INTERNAL_ERROR, "Write failed (storage full?)") }
            if (copy.truncated) return errJson(Response.Status.BAD_REQUEST, "Truncated chunk")
            val newOffset = current + copy.bytes
            if (newOffset < up.declaredLength) {
                // More chunks to come.
                return newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "").also {
                    it.addHeader("Upload-Offset", newOffset.toString()); it.addHeader("Tus-Resumable", "1.0.0")
                    it.addHeader("Cache-Control", "no-store"); cors(it)
                }
            }
            // Final chunk landed — verify + atomically publish.
            val full = partLength(up.partUri)
            if (full != up.declaredLength) { uploads.remove(id); deleteDoc(up.partUri); return errJson(Response.Status.BAD_REQUEST, "Length mismatch") }
            uploads.remove(id)
            return completeInto(up, full, null).also { it.addHeader("Upload-Offset", full.toString()); it.addHeader("Tus-Resumable", "1.0.0") }
        }
    }

    private fun tusDelete(id: String): Response {
        uploads.remove(id)?.let { deleteDoc(it.partUri) }
        return newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "").also {
            it.addHeader("Tus-Resumable", "1.0.0"); cors(it)
        }
    }

    // ── No-JS fallback: multipart/form-data. This is the ONE path allowed to stage via a temp
    // file (NanoHTTPD.parseBody) — it is the degraded, JS-off experience, not the fast path. ──
    private fun multipartUpload(session: IHTTPSession): Response {
        val dirRel = headerDecoded(session, "x-upload-dir") ?: session.parameters["dir"]?.firstOrNull() ?: ""
        val parentDocId = resolveOrCreateDir(dirRel)
            ?: return errJson(Response.Status.NOT_FOUND, "Target folder not found")
        val files = HashMap<String, String>()
        try { session.parseBody(files) } catch (e: Exception) { return errJson(Response.Status.BAD_REQUEST, "Bad multipart body") }
        // parseBody maps each file field → a temp file path; the submitted filename is in parameters.
        val saved = ArrayList<String>()
        for ((field, tmpPath) in files) {
            val submitted = session.parameters[field]?.firstOrNull() ?: continue
            val name = UploadLogic.sanitizeFilename(submitted) ?: continue
            val tmp = File(tmpPath)
            if (!tmp.exists()) continue
            if (options.maxUploadBytes > 0 && tmp.length() > options.maxUploadBytes) continue
            val partUri = createDoc(parentDocId, newUploadId() + UploadLogic.PART_SUFFIX) ?: continue
            val copy = try { FileInputStream(tmp).use { streamIntoPart(partUri, 0L, it, tmp.length()) } }
                       catch (e: IOException) { deleteDoc(partUri); continue }
            if (copy.truncated || copy.bytes != tmp.length()) { deleteDoc(partUri); continue }
            when (val f = finalizePart(Upload(parentDocId, name, partUri, copy.bytes, options.overwritePolicy, 0L))) {
                is Finalize.Done -> saved.add(f.name)
                else -> deleteDoc(partUri)
            }
        }
        if (saved.isEmpty()) return errJson(Response.Status.BAD_REQUEST, "No files saved")
        // JS-off clients just navigated a form; send them back to the folder listing.
        val back = "/" + dirRel.split('/').filter { it.isNotEmpty() }.joinToString("/") { FileUtils.encodeSeg(it) }
        return newFixedLengthResponse(Response.Status.REDIRECT_SEE_OTHER, "text/plain", "Uploaded ${saved.size} file(s)").also {
            it.addHeader("Location", back.ifEmpty { "/" }); cors(it)
        }
    }

    // ── Shared completion: verify-free publish of an already-verified .part ──
    private fun completeInto(up: Upload, bytes: Long, crc: Long?): Response = when (val f = finalizePart(up)) {
        is Finalize.Done  -> uploadedJson(f.name, bytes, crc)
        Finalize.Conflict -> { deleteDoc(up.partUri); errJson(Response.Status.CONFLICT, "File already exists") }
        Finalize.Error    -> { deleteDoc(up.partUri); errJson(Response.Status.INTERNAL_ERROR, "Could not finalize upload") }
    }

    private sealed class Finalize {
        data class Done(val name: String) : Finalize()
        object Conflict : Finalize()
        object Error : Finalize()
    }

    // Serialize name selection and publication across all upload transports.
    private val storageMutationLock = Any()

    private fun finalizePart(up: Upload): Finalize = synchronized(storageMutationLock) {
        var backup: Uri? = null
        var published = false
        try {
            val entries = listFast(up.parentDocId, forMutation = true)
            val existing = entries.map { it.name }.toSet()
            val victim = entries.firstOrNull { it.name == up.finalName }
            val target = when (up.overwrite) {
                OverwritePolicy.SUFFIX -> UploadLogic.resolveCollision(up.finalName, existing)
                OverwritePolicy.REJECT -> if (victim != null) return@synchronized Finalize.Conflict else up.finalName
                OverwritePolicy.OVERWRITE -> {
                    // Uploading a file must never recursively remove a directory.
                    if (victim?.isDirectory == true) return@synchronized Finalize.Conflict
                    if (victim != null) {
                        // Preserve the old bytes until the new document is successfully published.
                        backup = DocumentsContract.renameDocument(context.contentResolver, victim.uri,
                            newUploadId() + UploadLogic.PART_SUFFIX)
                            ?: return@synchronized Finalize.Error
                    }
                    up.finalName
                }
            }
            val renamed = DocumentsContract.renameDocument(context.contentResolver, up.partUri, target)
            published = renamed != null || listFast(up.parentDocId, forMutation = true).any {
                it.name == target && it.docId == DocumentsContract.getDocumentId(up.partUri)
            }
            if (published) {
                backup?.let { deleteDoc(it) }
                Finalize.Done(target)
            } else Finalize.Error
        } catch (e: Exception) {
            Log.e(TAG, "rename .part failed: ${e.message}")
            Finalize.Error
        } finally {
            if (!published) backup?.let {
                try { DocumentsContract.renameDocument(context.contentResolver, it, up.finalName) }
                catch (e: Exception) { Log.e(TAG, "restore original failed; preserved at $it", e) }
            }
            DirectoryCache.touchDirty(up.parentDocId)
        }
    }

    // Single-pass streaming copy: reads EXACTLY [count] bytes from [input] and writes them into
    // [partUri] starting at [offset], O(1) memory, folding a CRC32 in as the bytes pass through.
    // Bounds the read by [count] — never reads to EOF (NanoHTTPD's body stream is shared across
    // keep-alive requests). fsyncs before returning so a crash can't lose acknowledged bytes.
    private data class CopyResult(val bytes: Long, val crc: Long, val truncated: Boolean)
    private fun streamIntoPart(partUri: Uri, offset: Long, input: InputStream, count: Long): CopyResult {
        val pfd = context.contentResolver.openFileDescriptor(partUri, "rw")
            ?: throw IOException("cannot open part for write")
        val fos = FileOutputStream(pfd.fileDescriptor)
        val buf = ByteArray(256 * 1024)
        val crc = CRC32()
        var remaining = count
        var written = 0L
        try {
            if (offset > 0) fos.channel.position(offset)   // resume point for tus PATCH
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) break                           // body ended early → truncated
                if (n > 0) { fos.write(buf, 0, n); crc.update(buf, 0, n); remaining -= n; written += n }
            }
            fos.flush()
            try { pfd.fileDescriptor.sync() } catch (_: Exception) {}
        } finally {
            try { fos.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
        return CopyResult(written, crc.value, truncated = remaining > 0)
    }

    // Walk (and create missing) directory segments under the root, returning the leaf's docId.
    // Each segment is sanitised/guarded exactly like a filename — no traversal, no hidden dirs.
    private fun resolveOrCreateDir(relPath: String): String? {
        var docId = rootDocId
        for (rawSeg in relPath.split('/').filter { it.isNotEmpty() }) {
            if (rawSeg == ".." || rawSeg == "." || (!options.showHidden && FileUtils.isHiddenOrSystem(rawSeg))) return null
            val seg = UploadLogic.sanitizeFilename(rawSeg) ?: return null
            val existing = listFast(docId).firstOrNull { it.name == seg }
            docId = when {
                existing != null && existing.isDirectory -> existing.docId
                existing != null                         -> return null   // a file blocks the path
                else -> {
                    val uri = try {
                        DocumentsContract.createDocument(
                            context.contentResolver,
                            DocumentsContract.buildDocumentUriUsingTree(rootUri, docId),
                            DocumentsContract.Document.MIME_TYPE_DIR, seg
                        )
                    } catch (_: Exception) { null } ?: return null
                    DirectoryCache.invalidate(docId)
                    DocumentsContract.getDocumentId(uri)
                }
            }
        }
        return docId
    }

    private fun createDoc(parentDocId: String, displayName: String): Uri? = try {
        DocumentsContract.createDocument(
            context.contentResolver,
            DocumentsContract.buildDocumentUriUsingTree(rootUri, parentDocId),
            "application/octet-stream", displayName
        ).also { DirectoryCache.invalidate(parentDocId) }
    } catch (e: Exception) { Log.e(TAG, "createDoc failed: ${e.message}"); null }

    private fun deleteDoc(uri: Uri) {
        try { DocumentsContract.deleteDocument(context.contentResolver, uri) } catch (_: Exception) {}
    }

    private fun partLength(uri: Uri): Long =
        try { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize.coerceAtLeast(0) } ?: 0L }
        catch (_: Exception) { 0L }

    private fun newUploadId(): String {
        val b = ByteArray(12); uploadIdSeq.nextBytes(b)
        return Base64.encodeToString(b, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private fun overwriteFor(session: IHTTPSession): OverwritePolicy =
        session.headers["x-upload-overwrite"]?.let { OverwritePolicy.from(it) } ?: options.overwritePolicy

    private fun headerDecoded(session: IHTTPSession, key: String): String? =
        session.headers[key]?.let { try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }

    // Client may send "crc32:<hex>" (or a bare hex) to have the server reject transport corruption.
    private fun checksumMatches(header: String, crc: Long): Boolean {
        val hex = header.substringAfter(':', header).trim().lowercase()
        val want = hex.toLongOrNull(16) ?: return true   // unparseable → don't reject on our account
        return want == crc
    }

    private fun uploadedJson(name: String, bytes: Long, crc: Long?): Response {
        val sb = StringBuilder(96)
        sb.append("{\"ok\":true,\"name\":\"").append(ApiJson.escape(name)).append("\",\"size\":").append(bytes)
        if (crc != null) sb.append(",\"crc32\":\"").append(crc.toString(16)).append('"')
        sb.append('}')
        return newFixedLengthResponse(Response.Status.CREATED, "application/json; charset=utf-8", sb.toString())
            .also { it.addHeader("Cache-Control", "no-store"); cors(it) }
    }

    // Reap resumable sessions abandoned for > TTL, deleting their .part so they don't accumulate.
    @Volatile private var lastReap = 0L
    private fun reapStaleUploads() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastReap < 60_000L) return    // at most once a minute
        lastReap = now
        val dead = uploads.entries.filter { now - it.value.lastActivity > UPLOAD_IDLE_TTL_MS }
        for (e in dead) { uploads.remove(e.key); deleteDoc(e.value.partUri) }
    }

    private fun findOrCreateDoc(parentDocId: String, fileName: String, mime: String): Uri? {
        val existing = listFast(parentDocId).firstOrNull { !it.isDirectory && it.name == fileName }
        if (existing != null) return existing.uri
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, parentDocId)
        return runCatching { DocumentsContract.createDocument(context.contentResolver, parentUri, mime, fileName) }.getOrNull()
    }

    // -----------------------------------------------------------------------
    // Auth — parse "user:password" properly, constant-time compare (any username allowed)
    // -----------------------------------------------------------------------
    private fun checkAuth(session: IHTTPSession): Boolean {
        // Auth engages if EITHER a username or a password is configured. Previously a
        // username-only config left the server fully open while the UI reported it as
        // protected — a misleading security hole.
        if (!authNeeded()) return true                       // No credentials → open
        if (hasValidCookie(session)) return true             // Prior successful login
        if (hasValidTokenParam(session)) return true         // ?tok= for external players (VLC/MX)
        return hasValidBasicAuth(session)
    }

    private fun hasValidBasicAuth(session: IHTTPSession): Boolean {
        // An arbitrary Authorization header is not proof of a non-ambient credential, especially
        // on open servers or when a valid cookie authenticated an invalid Basic header.
        if (!authNeeded()) return false
        val h = session.headers["authorization"] ?: return false
        if (!h.regionMatches(0, "Basic ", 0, 6, ignoreCase = true)) return false   // scheme is case-insensitive
        return try {
            val decoded = Base64.decode(h.substring(6).trim(), Base64.DEFAULT)
            val colon = decoded.indexOf(':'.code.toByte())
            if (colon < 0) return false
            val user = decoded.copyOfRange(0, colon)
            // Everything after the first ':' is the password (passwords may contain ':')
            val pass = decoded.copyOfRange(colon + 1, decoded.size)
            val userOk = usernameBytes?.let { constantTimeEquals(user, it) } ?: true  // null = any username
            val passOk = passwordBytes?.let { constantTimeEquals(pass, it) } ?: true  // null = any password
            userOk and passOk   // non-short-circuit keeps timing uniform
        } catch (_: Exception) { false }
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        val len = maxOf(a.size, b.size)
        var diff = a.size xor b.size  // non-zero if lengths differ, without early-exit
        for (i in 0 until len) {
            val ai = if (i < a.size) a[i].toInt() else 0
            val bi = if (i < b.size) b[i].toInt() else 0
            diff = diff or (ai xor bi)
        }
        return diff == 0
    }

    // True when credentials are configured, so auth must be enforced.
    private fun authNeeded(): Boolean = passwordBytes != null || usernameBytes != null

    // Validate the DroidServe session cookie against this server's random token.
    private fun hasValidCookie(session: IHTTPSession): Boolean {
        val header = session.headers["cookie"] ?: return false
        val expected = "$COOKIE_NAME=$sessionToken"
        return header.split(';').any { it.trim() == expected }
    }

    // Validate a ?tok=<sessionToken> query param. External players (VLC, MX Player) that open
    // a media URL send neither the browser cookie nor the Authorization header, so the token
    // in the URL is the only credential that travels with the link.
    private fun hasValidTokenParam(session: IHTTPSession): Boolean {
        val tok = session.parameters["tok"]?.firstOrNull() ?: return false
        return constantTimeEquals(tok.toByteArray(Charsets.UTF_8), sessionToken.toByteArray(Charsets.UTF_8))
    }

    private fun unauthorized(): Response =
        newFixedLengthResponse(Response.Status.UNAUTHORIZED, "text/plain", "Unauthorized").also {
            it.addHeader("WWW-Authenticate", "Basic realm=\"DroidServe\"")
            cors(it)
        }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------
    private fun disposition(name: String, mime: String, force: Boolean): String {
        val inline = !force && (INLINE_PREFIXES.any { mime.startsWith(it) } || mime == INLINE_PDF)
        return contentDisposition(name, inline)
    }

    // Build a safe Content-Disposition: strip CR/LF/control chars (header-injection guard),
    // emit an ASCII fallback filename and an RFC 5987 filename* for non-ASCII names.
    private fun contentDisposition(name: String, inline: Boolean): String {
        val type  = if (inline) "inline" else "attachment"
        val clean = name.filter { it >= ' ' && it != '"' && it != '\\' }
        val ascii = buildString { for (c in clean) append(if (c.code in 0x20..0x7E) c else '_') }
        val star  = FileUtils.encodeSeg(name)   // RFC 3986 %-encoding is a valid RFC 5987 value
        return "$type; filename=\"$ascii\"; filename*=UTF-8''$star"
    }

    private fun cors(r: Response) {
        // The web UI and its CSRF token must never be readable by an arbitrary remote site,
        // including when the LAN server has no password. Native clients do not use CORS.
        val session = currentSession.get()
        val origin = session?.headers?.get("origin")
        if (origin == null) r.addHeader("Access-Control-Allow-Origin", "*")
        else if (UploadLogic.originHostMatches(origin, session.headers["host"]))
            r.addHeader("Access-Control-Allow-Origin", origin)
        r.addHeader("Vary", "Origin")
        r.addHeader("Access-Control-Allow-Methods",
            if (options.allowUploads) "GET, HEAD, OPTIONS, PUT, POST, PATCH, DELETE" else "GET, HEAD, OPTIONS")
        r.addHeader("Access-Control-Allow-Headers",
            "Content-Type, Range, Authorization, Tus-Resumable, Upload-Length, Upload-Offset, " +
                "X-Droidserve-CSRF, X-Upload-Name, X-Upload-Dir, X-Upload-Overwrite, X-Upload-Checksum")
        if (options.allowUploads) r.addHeader("Access-Control-Expose-Headers",
            "Location, Upload-Offset, Upload-Length, Tus-Resumable, X-Upload-Checksum")
    }

    // Advertise tus 1.0.0 resumable-upload capabilities on OPTIONS (creation extension).
    private fun tusDiscovery(r: Response) {
        r.addHeader("Tus-Resumable", "1.0.0")
        r.addHeader("Tus-Version", "1.0.0")
        r.addHeader("Tus-Extension", "creation,termination")
        if (options.maxUploadBytes > 0) r.addHeader("Tus-Max-Size", options.maxUploadBytes.toString())
    }

    private fun errJson(status: Response.Status, msg: String): Response =
        newFixedLengthResponse(status, "application/json", """{"error":"${ApiJson.escape(msg)}"}""").also { cors(it) }

    // -----------------------------------------------------------------------
    // Stream wrappers
    // -----------------------------------------------------------------------

    /** Wraps FileInputStream + PFD so both are closed when NanoHTTPD is done. */
    private class AutoCloseStream(
        private val fis: FileInputStream,
        private val pfd: ParcelFileDescriptor
    ) : InputStream() {
        override fun read(): Int = fis.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = fis.read(b, off, len)
        override fun available(): Int = fis.available()
        override fun close() {
            try { fis.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
    }

    /** Byte-limited stream for range responses. */
    private class LimitedStream(
        private val src: InputStream,
        private var remaining: Long,
        private val pfd: ParcelFileDescriptor
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = src.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            try { src.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
    }

    /** Byte-limited wrapper around an arbitrary InputStream (range on the no-descriptor path). */
    private class CappedStream(
        private val src: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = src.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() { try { src.close() } catch (_: Exception) {} }
    }
}

// ============================================================================
// Byte-range parsing — pure, top-level so it is unit-testable without a Context
// ============================================================================
private val RANGE_RE = Regex("""bytes=(\d*)-(\d*)""")

/**
 * Parse a single HTTP byte-range against [size]. Returns an inclusive (start, end) pair,
 * or null when the range is unsatisfiable/malformed (caller responds 416).
 *  - Suffix ranges ("bytes=-N") are clamped to the whole representation when N > size.
 *  - Non-numeric/overflowing values are treated as unsatisfiable rather than throwing.
 */
internal fun parseByteRange(header: String, size: Long): Pair<Long, Long>? {
    val m = RANGE_RE.find(header) ?: return null
    val s = m.groupValues[1]; val e = m.groupValues[2]
    return try {
        val start = when {
            s.isEmpty() && e.isNotEmpty() -> maxOf(0L, size - e.toLong())   // suffix; clamp to file start
            s.isNotEmpty()                -> s.toLong()
            else                          -> return null
        }
        val end = if (e.isEmpty() || s.isEmpty()) size - 1 else minOf(e.toLong(), size - 1)
        if (start < 0 || start > end || end >= size) null else start to end
    } catch (_: NumberFormatException) { null }
}

// ============================================================================
// Foreground Service
// ============================================================================
class ServerForegroundService : Service() {

    companion object {
        private const val TAG             = "DroidServe"
        private const val CHANNEL_ID      = "droidserve_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START           = "ACTION_START"
        const val ACTION_STOP            = "ACTION_STOP"
        const val ACTION_SYNC            = "ACTION_SYNC"   // reconcile UI state after process recreation
        const val ACTION_KEEPALIVE_PING  = "ACTION_KEEPALIVE_PING"  // alarm fires even in Doze
        const val EXTRA_URI           = "extra_uri"
        const val EXTRA_PORT          = "extra_port"
        const val EXTRA_PASSWORD      = "extra_password"
        const val EXTRA_USERNAME      = "extra_username"
        const val EXTRA_SHOW_HIDDEN   = "extra_show_hidden"
        const val EXTRA_ALLOW_ZIP     = "extra_allow_zip"
        const val EXTRA_ALLOW_DL      = "extra_allow_dl"
        const val EXTRA_TITLE         = "extra_title"
        const val EXTRA_KEEP_AWAKE    = "extra_keep_awake"
        const val EXTRA_AUTO_STOP_MIN = "extra_auto_stop_min"
        const val EXTRA_ALLOW_UPLOADS = "extra_allow_uploads"
        const val EXTRA_MAX_UPLOAD_MB = "extra_max_upload_mb"
        const val EXTRA_OVERWRITE     = "extra_overwrite"

        const val PREF_FILE           = "droidserve_prefs"
        private const val KEY_URI     = "server_uri"
        private const val KEY_WAS_RUNNING = "server_was_running"
        const val KEY_PORT         = "server_port"
        const val KEY_PASSWORD     = "server_password"
        const val KEY_USERNAME     = "server_username"
        const val KEY_SHOW_HIDDEN  = "server_show_hidden"
        const val KEY_ALLOW_ZIP    = "server_allow_zip"
        const val KEY_ALLOW_DL     = "server_allow_dl"
        const val KEY_TITLE        = "server_title"
        const val KEY_KEEP_AWAKE   = "server_keep_awake"
        const val KEY_AUTO_STOP    = "server_auto_stop"
        const val KEY_ALLOW_UPLOADS = "server_allow_uploads"
        const val KEY_MAX_UPLOAD_MB = "server_max_upload_mb"
        const val KEY_OVERWRITE     = "server_overwrite"
    }

    // All access to httpServer is guarded by `lock`; `stopped` guards against a start that
    // finishes after a concurrent stop (which would otherwise leak an untracked running server).
    private val lock = Any()
    @Volatile private var stopped = false
    // onStartCommand runs on the main thread. Ignore repeated starts while binding or running.
    private var startRequested = false
    private var httpServer: HttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiLockHighPerf: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var keepAlive: SilentAudioKeepAlive? = null
    private var nsd: NsdAdvertiser? = null
    private var autoStopJob: Job? = null
    private var heartbeatJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var idleReceiver: BroadcastReceiver? = null
    // Single-flight refresh: a new connectivity event cancels the previous pending refresh so
    // rapid toggles can never run overlapping mDNS re-registers (which would leak a listener).
    private var networkChangeJob: Job? = null
    // Title/port of the currently advertised server, so a network change can re-publish the
    // notification and re-register mDNS with the new IP without re-reading the whole config.
    @Volatile private var currentTitle: String = "DroidServe"
    @Volatile private var currentPort: Int = 8080
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() { super.onCreate(); createNotificationChannel() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // Stop arrives via startService / notification PendingIntent — no startForegroundService
            // contract to satisfy, so do NOT promote to foreground here (avoids a notification flash).
            ACTION_STOP  -> { stopAll(); return START_NOT_STICKY }
            ACTION_KEEPALIVE_PING -> {
                // Fired by AlarmManager even during Doze. Re-verify locks and NSD, then reschedule.
                if (!stopped && synchronized(lock) { httpServer } != null) {
                    acquireLocks()
                    scheduleKeepalivePing()
                }
                return START_STICKY
            }
            ACTION_SYNC  -> {
                // The UI reopened and found this service alive but its in-memory state lost
                // (process was recreated). If we hold a live server, re-publish its state so
                // the UI flips to "Running". If we don't, the service is a zombie — stop it so
                // the notification and UI agree on "stopped".
                val srv = synchronized(lock) { httpServer }
                if (srv != null && !stopped) {
                    val ip = NetworkUtils.getLocalIpAddress()
                    ServerStateHolder.resync(ip, srv.listeningPort)
                    startForegroundCompat(buildNotif("Running — $ip:${srv.listeningPort}", "http://$ip:${srv.listeningPort}"))
                } else {
                    stopAll()
                }
                return START_STICKY
            }
            ACTION_START -> {
                if (startRequested) return START_STICKY
                startRequested = true
                stopped = false
                startForegroundCompat(buildNotif("Starting…", ""))
                val uriStr = intent.getStringExtra(EXTRA_URI)
                if (uriStr == null) { stopSelf(); return START_NOT_STICKY }
                val cfg = Config(
                    uri             = uriStr,
                    port            = intent.getIntExtra(EXTRA_PORT, 8080),
                    keepAwake       = intent.getBooleanExtra(EXTRA_KEEP_AWAKE, true),
                    autoStopMinutes = intent.getIntExtra(EXTRA_AUTO_STOP_MIN, 0),
                    options = ServerOptions(
                        password      = intent.getStringExtra(EXTRA_PASSWORD)?.ifBlank { null },
                        username      = intent.getStringExtra(EXTRA_USERNAME)?.ifBlank { null },
                        showHidden    = intent.getBooleanExtra(EXTRA_SHOW_HIDDEN, false),
                        allowZip      = intent.getBooleanExtra(EXTRA_ALLOW_ZIP, true),
                        allowDownload = intent.getBooleanExtra(EXTRA_ALLOW_DL, true),
                        title         = intent.getStringExtra(EXTRA_TITLE)?.ifBlank { null } ?: "DroidServe",
                        allowUploads  = intent.getBooleanExtra(EXTRA_ALLOW_UPLOADS, false),
                        maxUploadBytes = intent.getIntExtra(EXTRA_MAX_UPLOAD_MB, 0).toLong() * 1024L * 1024L,
                        overwritePolicy = OverwritePolicy.from(intent.getStringExtra(EXTRA_OVERWRITE))
                    )
                )
                saveConfig(cfg)
                launchServer(cfg)
            }
            null -> {
                if (startRequested) return START_STICKY
                startRequested = true
                stopped = false
                startForegroundCompat(buildNotif("Starting…", ""))
                val cfg = loadConfig()
                if (cfg.uri == null) { stopSelf(); return START_NOT_STICKY }
                launchServer(cfg)
            }
        }
        return START_STICKY
    }

    private fun launchServer(cfg: Config) {
        val uri = Uri.parse(cfg.uri)
        serviceScope.launch {
            try {
                val old = synchronized(lock) { val o = httpServer; httpServer = null; o }
                try { old?.stop() } catch (_: Exception) {}
                DirectoryCache.clear()

                val srv = HttpServer(this@ServerForegroundService, uri, cfg.port, cfg.options)
                srv.start(30_000, false)

                // Only keep the server if we weren't stopped while it was starting up
                val kept = synchronized(lock) {
                    if (stopped) false else { httpServer = srv; true }
                }
                if (!kept) { try { srv.stop() } catch (_: Exception) {}; return@launch }

                if (cfg.keepAwake) acquireLocks()
                startInactivityWatchdog(cfg.autoStopMinutes)
                currentTitle = cfg.options.title
                currentPort  = cfg.port
                val ip  = NetworkUtils.getLocalIpAddress()
                val url = "http://$ip:${cfg.port}"
                ServerStateHolder.onStarted(ip, cfg.port)

                // Advertise on the LAN via mDNS/NSD so native clients (the Android TV app)
                // discover this server automatically — no manual IP typing on the remote.
                try {
                    nsd?.unregister()
                    nsd = NsdAdvertiser(this@ServerForegroundService).also {
                        it.register(cfg.options.title, cfg.port)
                    }
                } catch (_: Exception) {}

                // Watch for connectivity changes (Wi-Fi <-> mobile data, AP toggles).
                registerNetworkCallback()
                // Doze-aware keep-alive: alarm fires even in deep Doze; re-registers NSD on exit.
                registerIdleReceiver()
                scheduleKeepalivePing()
                // Persist running state so BootReceiver can restart after reboot.
                getSharedPreferences(PREF_FILE, MODE_PRIVATE).edit()
                    .putBoolean(KEY_WAS_RUNNING, true).apply()

                withContext(Dispatchers.Main) {
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                        .notify(NOTIFICATION_ID, buildNotif("Running — $ip:${cfg.port}", url))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Start failed", e)
                ServerStateHolder.onStopped()
                stopSelf()
            }
        }
    }

    // Follow connectivity changes so the reachable IP the UI/notification/mDNS show never goes
    // stale after the user switches Wi-Fi <-> mobile data, or the AP subnet changes. The server
    // socket itself binds to all interfaces, so it keeps serving; only the advertised address
    // needs refreshing.
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkChanged()
            override fun onLost(network: Network) = onNetworkChanged()
            override fun onCapabilitiesChanged(
                network: Network, caps: android.net.NetworkCapabilities
            ) = onNetworkChanged()
        }
        networkCallback = cb
        try { cm.registerDefaultNetworkCallback(cb) }
        catch (e: Exception) { Log.w(TAG, "network callback register failed: ${e.message}"); networkCallback = null }
    }

    private fun unregisterNetworkCallback() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
        val cb = networkCallback ?: return
        networkCallback = null
        try { cm?.unregisterNetworkCallback(cb) } catch (_: Exception) {}
    }

    // Re-resolve the local IP and re-publish it everywhere the old one was cached: shared state
    // (UI + web footer), the ongoing notification, and the mDNS advert (so the TV app rediscovers
    // us at the new address). Debounced implicitly by updateIp's no-op-on-same-value guard.
    private fun onNetworkChanged() {
        // Only meaningful while a server is actually running.
        if (stopped || synchronized(lock) { httpServer } == null) return
        // Coalesce bursts of callbacks (a transport switch fires several): cancel any pending
        // refresh so only the latest runs — no overlapping mDNS re-registers.
        networkChangeJob?.cancel()
        networkChangeJob = serviceScope.launch {
            // Interfaces can take a moment to settle after a transport switch.
            delay(600)
            if (stopped || synchronized(lock) { httpServer } == null) return@launch
            val ip = NetworkUtils.getLocalIpAddress()
            if (ip == ServerStateHolder.ip.value || ip.isEmpty()) return@launch
            ServerStateHolder.updateIp(ip)
            val url = "http://$ip:$currentPort"
            // Re-register mDNS so discovery reflects the new address (best-effort).
            try {
                nsd?.unregister()
                nsd = NsdAdvertiser(this@ServerForegroundService).also { it.register(currentTitle, currentPort) }
            } catch (_: Exception) {}
            withContext(Dispatchers.Main) {
                try {
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                        .notify(NOTIFICATION_ID, buildNotif("Running — $ip:$currentPort", url))
                } catch (_: Exception) {}
            }
            Log.d(TAG, "Network changed — server now reachable at $url")
        }
    }

    // Stop the server automatically after [minutes] with no served requests (0 = never).
    private fun startInactivityWatchdog(minutes: Int) {
        autoStopJob?.cancel()
        if (minutes <= 0) return
        val idleMs = minutes * 60_000L
        autoStopJob = serviceScope.launch {
            while (isActive) {
                delay(60_000)
                if (SystemClock.elapsedRealtime() - ServerStateHolder.lastActivityElapsed >= idleMs) {
                    Log.d(TAG, "Auto-stop: idle for $minutes min")
                    withContext(Dispatchers.Main) { stopAll() }
                    break
                }
            }
        }
    }

    private fun stopAll() {
        stopped = true
        serviceScope.coroutineContext.cancelChildren()
        unregisterNetworkCallback()
        unregisterIdleReceiver()
        cancelKeepalivePing()
        val srv = synchronized(lock) { val s = httpServer; httpServer = null; s }
        try { srv?.stop() } catch (_: Exception) {}
        releaseLocks()
        DirectoryCache.clear()
        ServerLog.detach()
        ServerStateHolder.onStopped()
        getSharedPreferences(PREF_FILE, MODE_PRIVATE).edit().putBoolean(KEY_WAS_RUNNING, false).apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopped = true
        unregisterNetworkCallback()
        unregisterIdleReceiver()
        cancelKeepalivePing()
        val srv = synchronized(lock) { val s = httpServer; httpServer = null; s }
        try { srv?.stop() } catch (_: Exception) {}
        releaseLocks()
        DirectoryCache.clear()
        ServerStateHolder.onStopped()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // If the user swipes the app away from Recents while the server is stopped/idle, make sure
    // we don't leave a lingering foreground service (and its keep-alive audio) behind. When the
    // server is actively running we keep going — that's the whole point of the foreground service.
    override fun onTaskRemoved(rootIntent: Intent?) {
        val running = synchronized(lock) { httpServer != null } && !stopped
        if (!running) stopAll()
        super.onTaskRemoved(rootIntent)
    }

    // Keep CPU and Wi-Fi awake during transfers so downloads don't stall when the screen sleeps.
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidServe::server")
                .also { it.setReferenceCounted(false); it.acquire() }
        }
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        // HIGH_PERF keeps the Wi-Fi radio awake regardless of screen state (the persistent lock).
        // LOW_LATENCY adds extra latency benefits when the screen is on (screen-on-only on API 29+).
        // We hold both: HIGH_PERF survives screen-off; LOW_LATENCY activates as a bonus when screen is on.
        if (wifiLockHighPerf == null) {
            wifiLockHighPerf = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DroidServe::wifi-hp")
                .also { it.setReferenceCounted(false); it.acquire() }
        }
        if (wifiLock == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "DroidServe::wifi-ll")
                .also { it.setReferenceCounted(false); it.acquire() }
        }
        // Without a multicast lock the Wi-Fi driver filters incoming broadcast/multicast frames to
        // save power — including the ARP requests LAN peers broadcast to find us, which left the
        // server unreachable until the phone transmitted first. Holding it lets us answer ARP while
        // idle, so other devices can reach us without the phone initiating contact.
        if (multicastLock == null) {
            multicastLock = wifi.createMulticastLock("DroidServe::mcast")
                .also { it.setReferenceCounted(false); try { it.acquire() } catch (_: Exception) {} }
        }
        // Aggressive OEM ROMs (Transsion XOS/PowerGenie, MIUI, etc.) freeze a backgrounded
        // process's threads even with a foreground service + wakelock, stalling downloads
        // until the app is reopened. An always-playing silent audio track keeps the process
        // in a "perceptible/playing" state the freezer will not suspend.
        if (keepAlive == null) {
            keepAlive = SilentAudioKeepAlive().also { try { it.start(this) } catch (_: Exception) {} }
        }
        startHeartbeat()
    }

    // Belt-and-suspenders against Wi-Fi power save: a tiny periodic broadcast keeps the radio
    // transmitting, so it stays in a responsive state and answers peers' ARP promptly instead of
    // parking in deep sleep. Best-effort — send failures are ignored.
    private fun startHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = serviceScope.launch {
            val payload = "DroidServe".toByteArray()
            val bcast = InetAddress.getByName("255.255.255.255")
            while (isActive) {
                try {
                    DatagramSocket().use { s ->
                        s.broadcast = true
                        s.send(DatagramPacket(payload, payload.size, bcast, 9)) // UDP discard port (RFC 863)
                    }
                } catch (_: Exception) {}
                delay(12_000)
            }
        }
    }

    private fun releaseLocks() {
        heartbeatJob?.cancel(); heartbeatJob = null
        try { nsd?.unregister() } catch (_: Exception) {}
        nsd = null
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLockHighPerf?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { keepAlive?.stop() } catch (_: Exception) {}
        wakeLock = null; wifiLock = null; wifiLockHighPerf = null; multicastLock = null; keepAlive = null
    }

    // Register a receiver for Doze exit events so we can re-register NSD the moment the device
    // comes out of idle — otherwise the TV stays undiscoverable until the user unlocks the phone.
    private fun registerIdleReceiver() {
        if (idleReceiver != null) return
        idleReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) return
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (!pm.isDeviceIdleMode) onDozeExit()
            }
        }
        try {
            registerReceiver(idleReceiver, IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED))
        } catch (_: Exception) { idleReceiver = null }
    }

    private fun unregisterIdleReceiver() {
        idleReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        idleReceiver = null
    }

    // Device exited Doze — Wi-Fi is back, so re-acquire locks and re-register mDNS.
    private fun onDozeExit() {
        if (stopped || synchronized(lock) { httpServer } == null) return
        serviceScope.launch {
            delay(600) // let network interface settle
            if (stopped || synchronized(lock) { httpServer } == null) return@launch
            acquireLocks()
            try {
                nsd?.unregister()
                nsd = NsdAdvertiser(this@ServerForegroundService).also { it.register(currentTitle, currentPort) }
            } catch (_: Exception) {}
            Log.d(TAG, "Doze exit: re-acquired locks and re-registered NSD at $currentTitle:$currentPort")
        }
    }

    // Schedule a setAndAllowWhileIdle alarm every ~15 min. Fires even in deep Doze, which
    // gives us a window to verify the server is alive and reschedule. Using inexact (not setExact)
    // to avoid SCHEDULE_EXACT_ALARM permission requirement on API 31+.
    private fun scheduleKeepalivePing() {
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getService(
            this, 42,
            Intent(this, ServerForegroundService::class.java).apply { action = ACTION_KEEPALIVE_PING },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 5 * 60 * 1000L,  // 5 min — 15 min left a too-long Doze window
            pi
        )
    }

    private fun cancelKeepalivePing() {
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getService(
            this, 42,
            Intent(this, ServerForegroundService::class.java).apply { action = ACTION_KEEPALIVE_PING },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        am.cancel(pi)
    }

    private fun startForegroundCompat(n: Notification) {
        when {
            // mediaPlayback marks the silent keep-alive AudioTrack as legitimate foreground media so
            // aggressive OEM audio-hardening (Transsion XOS) won't mute it and freeze the process.
            // specialUse has no daily runtime cap (dataSync is limited to 6h/day on Android 14+).
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun buildNotif(status: String, url: String): Notification {
        val openPi = if (url.isNotEmpty()) PendingIntent.getActivity(
            this, 0, Intent(Intent.ACTION_VIEW, Uri.parse(url)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ) else null

        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, ServerForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DroidServe")
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_stat_droidserve)
            .setLargeIcon(DroidServeIconDrawable.toCircularBitmap(128))
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPi)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "DroidServe Server", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private data class Config(
        val uri: String?,
        val port: Int,
        val options: ServerOptions,
        val keepAwake: Boolean,
        val autoStopMinutes: Int
    )

    private fun saveConfig(cfg: Config) {
        getSharedPreferences(PREF_FILE, MODE_PRIVATE).edit()
            .putString(KEY_URI, cfg.uri)
            .putInt(KEY_PORT, cfg.port)
            .putString(KEY_PASSWORD, cfg.options.password ?: "")
            .putString(KEY_USERNAME, cfg.options.username ?: "")
            .putBoolean(KEY_SHOW_HIDDEN, cfg.options.showHidden)
            .putBoolean(KEY_ALLOW_ZIP, cfg.options.allowZip)
            .putBoolean(KEY_ALLOW_DL, cfg.options.allowDownload)
            .putString(KEY_TITLE, cfg.options.title)
            .putBoolean(KEY_KEEP_AWAKE, cfg.keepAwake)
            .putInt(KEY_AUTO_STOP, cfg.autoStopMinutes)
            .putBoolean(KEY_ALLOW_UPLOADS, cfg.options.allowUploads)
            .putInt(KEY_MAX_UPLOAD_MB, (cfg.options.maxUploadBytes / (1024L * 1024L)).toInt())
            .putString(KEY_OVERWRITE, cfg.options.overwritePolicy.name.lowercase())
            .apply()
    }

    private fun loadConfig(): Config {
        val p = getSharedPreferences(PREF_FILE, MODE_PRIVATE)
        return Config(
            uri             = p.getString(KEY_URI, null),
            port            = p.getInt(KEY_PORT, 8080),
            keepAwake       = p.getBoolean(KEY_KEEP_AWAKE, true),
            autoStopMinutes = p.getInt(KEY_AUTO_STOP, 0),
            options = ServerOptions(
                password      = p.getString(KEY_PASSWORD, "")?.ifBlank { null },
                username      = p.getString(KEY_USERNAME, "")?.ifBlank { null },
                showHidden    = p.getBoolean(KEY_SHOW_HIDDEN, false),
                allowZip      = p.getBoolean(KEY_ALLOW_ZIP, true),
                allowDownload = p.getBoolean(KEY_ALLOW_DL, true),
                title         = p.getString(KEY_TITLE, "DroidServe")?.ifBlank { "DroidServe" } ?: "DroidServe",
                allowUploads  = p.getBoolean(KEY_ALLOW_UPLOADS, false),
                maxUploadBytes = p.getInt(KEY_MAX_UPLOAD_MB, 0).toLong() * 1024L * 1024L,
                overwritePolicy = OverwritePolicy.from(p.getString(KEY_OVERWRITE, null))
            )
        )
    }
}

// ============================================================================
// SilentAudioKeepAlive — plays an inaudible looping tone via AudioTrack.
// On aggressive OEM ROMs (Transsion XOS / PowerGenie, MIUI, etc.) a foreground
// service and wakelock are NOT enough: the freezer still suspends the process's
// threads once it is backgrounded, stalling in-flight HTTP transfers until the
// app is reopened. An actively-playing audio track marks the process as
// "playing/perceptible", which the freezer leaves running.
// ============================================================================
private class SilentAudioKeepAlive {
    @Volatile private var track: android.media.AudioTrack? = null
    private var session: android.media.session.MediaSession? = null

    @Synchronized fun start(context: Context) {
        if (track != null) return
        val sampleRate = 8_000
        val minBuf = android.media.AudioTrack.getMinBufferSize(
            sampleRate,
            android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1_024)

        val attrs = android.media.AudioAttributes.Builder()
            // USAGE_MEDIA is the signal Transsion XOS/PowerGenie whitelists from its cgroup
            // freezer. SONIFICATION/NOTIFICATION are NOT whitelisted, so the process gets
            // frozen mid-transfer despite the foreground service. Zero volume + no MediaSession
            // = fully silent; it won't show a media notification or duck other audio.
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = android.media.AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val t = android.media.AudioTrack(
            attrs, format, minBuf,
            android.media.AudioTrack.MODE_STREAM,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        // Fully silent: zero volume + zero-filled PCM. The track still counts as active.
        try { t.setVolume(0f) } catch (_: Exception) {}
        t.play()
        track = t

        // An active MediaSession in PLAYING state is what Transsion XOS AudioHardening keys on to
        // exempt the audio from muting — USAGE_MEDIA alone is not enough on XOS. No MediaStyle /
        // media-button receiver is attached, so no user-visible media notification is created.
        try {
            session = android.media.session.MediaSession(context, "DroidServe").apply {
                setPlaybackState(
                    android.media.session.PlaybackState.Builder()
                        .setState(android.media.session.PlaybackState.STATE_PLAYING, 0L, 1f)
                        .build()
                )
                isActive = true
            }
        } catch (_: Exception) {}

        Thread({
            val silence = ShortArray(minBuf / 2)   // all zeros = silence
            val cur = track
            while (cur != null && cur.playState == android.media.AudioTrack.PLAYSTATE_PLAYING) {
                val n = cur.write(silence, 0, silence.size)
                if (n < 0) break   // error — bail out
            }
        }, "ds-keepalive").apply { isDaemon = true }.start()
    }

    fun stop() {
        val t = track
        track = null
        try { t?.stop() } catch (_: Exception) {}
        try { t?.release() } catch (_: Exception) {}
        try { session?.isActive = false } catch (_: Exception) {}
        try { session?.release() } catch (_: Exception) {}
        session = null
    }
}
