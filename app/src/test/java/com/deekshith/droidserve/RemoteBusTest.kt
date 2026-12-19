package com.deekshith.droidserve

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteBusTest {

    @Test fun nowPlaying_roundTripsJson() {
        RemoteBus.setNowPlaying("Star Maa", 3, 10)
        val o = JSONObject(RemoteBus.nowPlayingJson())
        assertEquals("Star Maa", o.getString("label"))
        assertEquals(3, o.getInt("idx"))
        assertEquals(10, o.getInt("total"))
    }

    @Test fun awaitCommand_wakesOnPost() {
        val v0 = RemoteBus.commandVersion()
        Thread { Thread.sleep(80); RemoteBus.postCommand("down") }.start()
        val (v, c) = RemoteBus.awaitCommand(v0, 3000)
        assertTrue(v > v0)
        assertEquals("down", c)
    }

    @Test fun awaitCommand_returnsImmediatelyWhenBehind() {
        RemoteBus.postCommand("up")
        val (_, c) = RemoteBus.awaitCommand(-999, 2000)
        assertEquals("up", c)
    }

    // Rapid double-tap: two commands posted before the TV polls must both be delivered, in order,
    // not collapsed into the latest (the single-slot bug).
    @Test fun awaitCommand_deliversRapidCommandsInOrder() {
        val base = RemoteBus.commandVersion()
        RemoteBus.postCommand("down")
        RemoteBus.postCommand("up")
        val (v1, c1) = RemoteBus.awaitCommand(base, 1000)
        assertEquals(base + 1, v1)
        assertEquals("down", c1)
        val (v2, c2) = RemoteBus.awaitCommand(v1, 1000)
        assertEquals(base + 2, v2)
        assertEquals("up", c2)
    }

    // A now-playing report that stops being refreshed goes stale, so the web UI stops showing a
    // phantom "On TV: <channel>" once the TV disconnects.
    @Test fun nowPlaying_clearsWhenStale() {
        val savedClock = RemoteBus.clockMs
        try {
            var fakeNow = 1_000L
            RemoteBus.clockMs = { fakeNow }
            RemoteBus.setNowPlaying("Zee Telugu", 2, 8)      // updatedAt = 1_000
            val fresh = JSONObject(RemoteBus.nowPlayingJson())
            assertEquals("Zee Telugu", fresh.getString("label"))
            assertEquals(8, fresh.getInt("total"))

            fakeNow += 90_001L                                // past the 90s TTL with no refresh
            val stale = JSONObject(RemoteBus.nowPlayingJson())
            assertEquals("", stale.getString("label"))
            assertEquals(0, stale.getInt("total"))
        } finally {
            RemoteBus.clockMs = savedClock
        }
    }
}
