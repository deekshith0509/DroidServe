package com.deekshith.droidserve.tv

import org.junit.Assert.*
import org.junit.Test

class PlaybackRetryBudgetTest {
    @Test fun brieflyReadyFlappingStreamExhaustsThreeRetries() {
        val budget = PlaybackRetryBudget()
        repeat(3) { n ->
            budget.ready(n * 1000L)
            assertEquals(n + 1, budget.error(n * 1000L + 500))
        }
        budget.ready(3000)
        assertNull(budget.error(3500))
    }

    @Test fun stablePlaybackReearnsBudgetOnlyOnce() {
        val budget = PlaybackRetryBudget()
        assertEquals(1, budget.error(0))
        assertEquals(2, budget.error(100))
        budget.ready(200)
        assertEquals(1, budget.error(15200))
        assertEquals(2, budget.error(16000))
        assertEquals(3, budget.error(17000))
        assertNull(budget.error(18000))
    }

    @Test fun manualRetryOrChannelChangeResetsBudget() {
        val budget = PlaybackRetryBudget()
        repeat(4) { budget.error(it.toLong()) }
        budget.reset()
        assertEquals(1, budget.error(10))
    }
}
