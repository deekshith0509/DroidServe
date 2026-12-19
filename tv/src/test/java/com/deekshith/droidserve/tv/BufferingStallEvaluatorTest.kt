package com.deekshith.droidserve.tv

import org.junit.Assert.*
import org.junit.Test

class BufferingStallEvaluatorTest {
    @Test fun healthyBufferFillIsNotStalled() {
        assertFalse(
            BufferingStallEvaluator.hasStalled(
                startBufferedMs = 3_000L, endBufferedMs = 18_000L,
                startPlayPosMs = 0L, endPlayPosMs = 0L,
            )
        )
    }

    @Test fun zeroAdvancementIsStalled() {
        assertTrue(
            BufferingStallEvaluator.hasStalled(
                startBufferedMs = 20_000L, endBufferedMs = 20_000L,
                startPlayPosMs = 5_000L, endPlayPosMs = 5_000L,
            )
        )
    }

    @Test fun bufferFlatButPlayAdvancingIsNotStalled() {
        assertFalse(
            BufferingStallEvaluator.hasStalled(
                startBufferedMs = 20_000L, endBufferedMs = 20_000L,
                startPlayPosMs = 5_000L, endPlayPosMs = 12_000L,
            )
        )
    }

    @Test fun bufferAdvancingWhilePlayFlatIsNotStalled() {
        assertFalse(
            BufferingStallEvaluator.hasStalled(
                startBufferedMs = 5_000L, endBufferedMs = 25_000L,
                startPlayPosMs = 5_000L, endPlayPosMs = 5_000L,
            )
        )
    }
}
