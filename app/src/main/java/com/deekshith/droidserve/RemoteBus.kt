package com.deekshith.droidserve

/**
 * Tiny phone↔TV remote bus for the in-app channel player. The TV reports what it's playing and
 * long-polls for channel commands; the phone web UI shows "now playing" and sends up/down/jump.
 * In-memory, process-wide (like [CastQueue]) — transient control state, never persisted.
 */
object RemoteBus {
    private val lock = java.lang.Object()
    private var label = ""
    private var idx = 0
    private var total = 0
    private var nowPlayingAt = 0L   // elapsedRealtime of the last setNowPlaying; expires stale state

    // Commands are kept in a small bounded ring (not a single slot) so rapid taps — e.g. "down"
    // then "down" before the TV polls — are each delivered in order instead of overwriting.
    private const val RING_CAPACITY = 32
    private val ring = ArrayDeque<Pair<Int, String>>()   // (version, command), oldest first
    private var latestVersion = 0

    // A now-playing report goes stale after this long with no refresh, so the web UI stops
    // showing "On TV: <channel>" once the TV has stopped/disconnected.
    private const val NOW_PLAYING_TTL_MS = 90_000L

    /**
     * Monotonic clock in ms. On device this is [android.os.SystemClock.elapsedRealtime]; it falls
     * back to a JVM monotonic source when Android isn't present (plain-JVM unit tests, where the
     * android.jar stub throws). Overridable so the TTL can be driven deterministically in tests.
     */
    @Volatile internal var clockMs: () -> Long = {
        try { android.os.SystemClock.elapsedRealtime() }
        catch (_: Throwable) { System.nanoTime() / 1_000_000L }
    }

    /** TV → bus: what the player is showing now. */
    fun setNowPlaying(label: String, idx: Int, total: Int) = synchronized(lock) {
        this.label = label; this.idx = idx; this.total = total; this.nowPlayingAt = clockMs()
    }

    fun nowPlayingJson(): String = synchronized(lock) {
        val stale = clockMs() - nowPlayingAt > NOW_PLAYING_TTL_MS
        if (total == 0 || stale) "{\"label\":\"\",\"idx\":0,\"total\":0}"
        else "{\"label\":\"${ApiJson.escape(label)}\",\"idx\":$idx,\"total\":$total}"
    }

    /** Web UI → bus: a remote command ("up", "down", or a 1-based channel number). */
    fun postCommand(c: String) = synchronized(lock) {
        if (c.isNotEmpty()) {
            latestVersion++
            ring.addLast(latestVersion to c)
            if (ring.size > RING_CAPACITY) ring.removeFirst()
            lock.notifyAll()
        }
    }

    /** TV long-poll: block until a command newer than [since] arrives (or [timeoutMs] elapses). */
    fun awaitCommand(since: Int, timeoutMs: Long): Pair<Int, String> = synchronized(lock) {
        if (since >= latestVersion) try { lock.wait(timeoutMs) } catch (_: InterruptedException) {}
        deliver(since)
    }

    // Pick the command to hand back for a caller that last saw [since]:
    //  • caught up (nothing newer) → return the latest version unchanged (caller sees no change)
    //  • within the ring window    → the next command in order (since+1): the double-tap fix
    //  • fell off the back of ring  → fast-forward to latest (same as the old single-slot behavior)
    private fun deliver(since: Int): Pair<Int, String> {
        if (latestVersion == 0) return 0 to ""
        val oldest = ring.first().first
        val v = when {
            since + 1 > latestVersion -> latestVersion
            since + 1 < oldest        -> latestVersion
            else                      -> since + 1
        }
        return v to (ring.firstOrNull { it.first == v }?.second ?: "")
    }

    fun commandVersion(): Int = synchronized(lock) { latestVersion }
}
