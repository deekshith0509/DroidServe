package com.deekshith.droidserve

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Real-time phone -> TV control channel.
 *
 * The phone drops a "cast" command (a fully-resolved, token-carrying media URL) into this
 * queue when the user taps "Play on TV" in the web UI. The TV companion app long-polls
 * `/api/tv/poll`, which blocks on [poll] until a command arrives (or the timeout elapses),
 * then fires an ACTION_VIEW intent so the TV's own default player (VLC / MX / native) opens
 * the stream. No built-in player: we delegate to the performant native app, by design.
 *
 * Kept as a process-wide singleton so it survives across HttpServer restarts within the
 * same service process, and framework-free so it is unit-testable on the JVM.
 */
object CastQueue {

    /** One instruction pushed from a controller (phone) to a player (TV). */
    data class Command(val action: String, val url: String, val mime: String, val subUrl: String? = null)

    // A command paired with the elapsedRealtime at which it was enqueued, so a cast that no TV
    // ever took can be expired instead of fired hours later when a TV finally connects.
    private data class Stamped(val cmd: Command, val atMs: Long)

    // A short queue: casts are rare, human-paced events. Bounded so a disconnected TV can't
    // let commands pile up unboundedly; oldest is dropped on overflow.
    private const val CAPACITY = 16

    // Commands older than this (un-taken) are discarded on the poll path.
    private const val MAX_AGE_MS = 60_000L

    private val queue = LinkedBlockingQueue<Stamped>(CAPACITY)

    /**
     * Monotonic clock in ms. On device this is [android.os.SystemClock.elapsedRealtime]; it falls
     * back to a JVM monotonic source when Android isn't present (plain-JVM unit tests, where the
     * android.jar stub throws). Overridable so expiry can be driven deterministically in tests.
     */
    @Volatile internal var clockMs: () -> Long = {
        try { android.os.SystemClock.elapsedRealtime() }
        catch (_: Throwable) { System.nanoTime() / 1_000_000L }
    }

    /** Enqueue a command from the controller. Non-blocking; drops the oldest on overflow. */
    fun cast(url: String, mime: String, action: String = "play", subUrl: String? = null) {
        val cmd = Stamped(Command(action, url, mime, subUrl), clockMs())
        if (!queue.offer(cmd)) {
            queue.poll()          // make room by discarding the stalest command
            queue.offer(cmd)
        }
    }

    /**
     * Block up to [timeoutMs] for the next command. Returns null on timeout so the HTTP
     * long-poll can return 204 and the client immediately re-polls (standard long-poll loop).
     * Commands older than [MAX_AGE_MS] are silently discarded (treated as "nothing queued").
     */
    fun poll(timeoutMs: Long): Command? {
        val deadline = clockMs() + timeoutMs
        while (true) {
            val remaining = (deadline - clockMs()).coerceAtLeast(0L)
            val s = try {
                queue.poll(remaining, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return null
            } ?: return null
            if (clockMs() - s.atMs <= MAX_AGE_MS) return s.cmd
            // stale — discard and keep waiting within the remaining budget
        }
    }

    /** Drop any pending commands (used when the server stops). */
    fun clear() = queue.clear()

    /** Current pending count — exposed for diagnostics/tests. */
    fun pending(): Int = queue.size
}
