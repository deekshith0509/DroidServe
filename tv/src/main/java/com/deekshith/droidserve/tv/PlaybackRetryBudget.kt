package com.deekshith.droidserve.tv

/** Retry budget survives brief READY states, but resets after sustained playback. */
internal class PlaybackRetryBudget(private val maximum: Int = 3, private val stableMs: Long = 15_000L) {
    private var attempts = 0
    private var readyAt: Long? = null

    fun ready(atMs: Long) { readyAt = atMs }

    /** Null means exhausted. Consumes the READY window so errors without READY cannot reset it. */
    fun error(atMs: Long): Int? {
        if (readyAt?.let { atMs - it >= stableMs } == true) attempts = 0
        readyAt = null
        attempts++
        return attempts.takeIf { it <= maximum }
    }

    fun reset() { attempts = 0; readyAt = null }
}
