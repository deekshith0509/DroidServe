package com.deekshith.droidserve.tv

/**
 * Pure stall decision for the buffering watchdog. A stream is "stalled" only when NEITHER the
 * buffered end position NOR the play position advanced meaningfully over the observation window.
 * Both inputs are MILLISECONDS of media (ExoPlayer.bufferedPosition / currentPosition).
 */
object BufferingStallEvaluator {
    fun hasStalled(
        startBufferedMs: Long, endBufferedMs: Long,
        startPlayPosMs: Long, endPlayPosMs: Long,
        minAdvanceMs: Long = 1_500L,
    ): Boolean =
        (endBufferedMs - startBufferedMs) < minAdvanceMs &&
        (endPlayPosMs - startPlayPosMs) < minAdvanceMs
}
