package com.deekshith.droidserve.tv

import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class EpgTest {

    private val xml = """
        <tv>
          <programme start="20260101120000 +0000" stop="20260101130000 +0000" channel="a"><title>Noon Show</title></programme>
          <programme start="20260101130000 +0000" stop="20260101140000 +0000" channel="a"><title>One PM &amp; After</title></programme>
          <programme start="20260101120000 +0000" stop="20260101130000 +0000" channel="b"><title>Other</title></programme>
        </tv>
    """.trimIndent()

    @Test fun parse_filtersToWantedChannels() {
        assertEquals(2, Epg.parse(xml, setOf("a")).size)
        assertEquals(3, Epg.parse(xml).size)  // empty wanted = all
    }

    @Test fun parse_unescapesTitleEntities() {
        val p = Epg.parse(xml, setOf("a")).first { it.startMs < it.stopMs && it.title.contains("One PM") }
        assertEquals("One PM & After", p.title)
    }

    @Test fun nowNext_picksCurrentAndUpcoming() {
        val progs = Epg.parse(xml, setOf("a"))
        val noon = progs.first { it.title == "Noon Show" }
        val mid = (noon.startMs + noon.stopMs) / 2
        val nn = Epg.nowNext(progs, "a", mid)
        assertEquals("Noon Show", nn.now)
        assertEquals("One PM & After", nn.next)
        assertTrue(nn.hasData)
        assertEquals(0.5f, nn.progress(mid)!!, 0.01f)
    }

    @Test fun nowNext_beforeAnything_hasNoNowButHasNext() {
        val progs = Epg.parse(xml, setOf("a"))
        val nn = Epg.nowNext(progs, "a", progs.minOf { it.startMs } - 60_000)
        assertNull(nn.now)
        assertEquals("Noon Show", nn.next)
    }

    @Test fun nowNext_unknownChannel_isEmpty() {
        val nn = Epg.nowNext(Epg.parse(xml), "zzz", System.currentTimeMillis())
        assertNull(nn.now); assertNull(nn.next)
        assertTrue(!nn.hasData)
    }

    @Test fun parse_missingStop_defaultsToOneHour() {
        val x = """<tv><programme start="20260101120000 +0000" channel="a"><title>No Stop</title></programme></tv>"""
        val p = Epg.parse(x, setOf("a"))
        assertEquals(1, p.size)
        assertEquals(3_600_000, p[0].stopMs - p[0].startMs)
    }

    /**
     * Single-flight: a stampede of concurrent look-ups for ONE guide must trigger exactly ONE
     * download+parse, not one per caller. A real ServerSocket counts incoming requests; it holds the
     * (only) response on a gate until every caller has reached its await() on the shared download, so
     * the assertion is deterministic with no Thread.sleep. loadGrouped() is exercised directly because
     * it is clock-free — programmes()/nowNextFor() call android.os.SystemClock, a throwing stub here.
     */
    @Test fun loadGrouped_concurrentCallers_downloadGuideExactlyOnce() {
        val requests = AtomicInteger(0)
        val gate = CountDownLatch(1)                 // held until all callers are parked on the one fetch
        val body = xml.toByteArray(Charsets.UTF_8)
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (true) {
                val client = try { server.accept() } catch (_: Exception) { break }
                requests.incrementAndGet()
                thread(isDaemon = true) {
                    try {
                        client.use { c ->
                            val reader = BufferedReader(InputStreamReader(c.getInputStream()))
                            while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break }  // drain request
                            gate.await()
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\n" +
                                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            c.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        val callers = Executors.newSingleThreadExecutor()
        try {
            val url = "http://127.0.0.1:${server.localPort}/guide.xml"
            val wanted = setOf("a", "b")
            val dispatcher = callers.asCoroutineDispatcher()
            val results = runBlocking {
                val jobs = (1..20).map { async(dispatcher) { Epg.loadGrouped(url, url, wanted, 0L) } }
                // Barrier: a task queued on the SAME single caller thread AFTER all 20 coroutine starts
                // runs only once each caller has reached await() on the one shared Deferred (the fetch
                // is pinned open by `gate`). Only then release it — so no caller can ever miss the
                // in-flight entry and start a second download.
                val parked = CountDownLatch(1)
                callers.execute { parked.countDown() }
                parked.await()
                gate.countDown()
                jobs.awaitAll()
            }
            assertEquals(1, requests.get())
            assertEquals(20, results.size)
            assertTrue(results.all { it?.get("a")?.size == 2 })  // every caller got the same parsed guide
        } finally {
            callers.shutdownNow()
            try { server.close() } catch (_: Exception) {}
        }
    }
}
