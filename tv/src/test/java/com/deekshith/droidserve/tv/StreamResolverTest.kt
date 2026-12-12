package com.deekshith.droidserve.tv

import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class StreamResolverTest {
    private class ResponseHeaders {
        val values = linkedMapOf<String, String>()
        fun add(name: String, value: String) { values[name] = value }
    }

    private class Exchange(private val socket: Socket, headers: Map<String, String>) {
        val responseHeaders = ResponseHeaders()
        val requestHeaders = Headers(headers)
        val responseBody get() = socket.getOutputStream()
        class Headers(private val values: Map<String, String>) {
            fun getFirst(name: String): String? = values[name.lowercase()]
        }
        fun sendResponseHeaders(code: Int, length: Long) {
            val header = buildString {
                append("HTTP/1.1 $code OK\r\n")
                responseHeaders.values.forEach { (k, v) -> append("$k: $v\r\n") }
                append("Content-Length: ${length.coerceAtLeast(0)}\r\nConnection: close\r\n\r\n")
            }
            socket.getOutputStream().write(header.toByteArray())
        }
        fun close() { socket.close() }
    }

    private class TestServer : AutoCloseable {
        private val socket = ServerSocket(0)
        private val routes = java.util.concurrent.ConcurrentHashMap<String, (Exchange) -> Unit>()
        val base = "http://127.0.0.1:${socket.localPort}"
        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) {
                        client.use { c ->
                            val reader = c.getInputStream().bufferedReader()
                            val path = reader.readLine()?.split(' ')?.getOrNull(1) ?: return@use
                            val headers = linkedMapOf<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                            }
                            val exchange = Exchange(c, headers)
                            routes[path]?.invoke(exchange) ?: exchange.sendResponseHeaders(404, -1)
                        }
                    }
                }
            }
        }
        fun createContext(path: String, handler: (Exchange) -> Unit) { routes[path] = handler }
        override fun close() { socket.close() }
    }

    private fun withServer(block: (TestServer, String) -> Unit) {
        TestServer().use { server -> block(server, server.base) }
    }

    @Test fun redirectedPlaylistResolvesRelativeChannelsAgainstFinalLocation() = withServer { server, base ->
        server.createContext("/start") { e ->
            e.responseHeaders.add("Location", "/catalog/list.m3u")
            e.sendResponseHeaders(302, -1); e.close()
        }
        server.createContext("/catalog/list.m3u") { e ->
            val body = "#EXTM3U\n#EXTINF:-1,One\none.m3u8\n#EXTINF:-1,Two\n../two.m3u8\n".toByteArray()
            e.responseHeaders.add("Content-Type", "application/x-mpegurl")
            e.sendResponseHeaders(200, body.size.toLong()); e.responseBody.use { it.write(body) }
        }
        val result = StreamResolver.classify("$base/start")
        assertTrue(result is StreamResolver.Outcome.Collection)
        assertEquals(listOf("$base/catalog/one.m3u8", "$base/two.m3u8"),
            (result as StreamResolver.Outcome.Collection).entries.map { it.url })
    }

    @Test fun extractedMediaProbeSetsMethodAndRefererBeforeConnecting() = withServer { server, base ->
        server.createContext("/watch") { e ->
            val body = "<video src=\"/stream.m3u8\"></video>".toByteArray()
            e.responseHeaders.add("Content-Type", "text/html")
            e.sendResponseHeaders(200, body.size.toLong()); e.responseBody.use { it.write(body) }
        }
        server.createContext("/stream.m3u8") { e ->
            val authorized = e.requestHeaders.getFirst("Referer") == "$base/watch"
            e.responseHeaders.add("Content-Type", "application/x-mpegurl")
            e.sendResponseHeaders(if (authorized) 200 else 403, -1); e.close()
        }
        val result = StreamResolver.classify("$base/watch") as StreamResolver.Outcome.Single
        assertEquals("$base/stream.m3u8", result.url)
        assertTrue(result.playable)
        kotlinx.coroutines.runBlocking {
            val resolved = StreamResolver.resolveForPlay(StreamLink("page", "$base/watch", "Watch", 1, false)) { null }
            assertEquals("$base/watch", resolved.referrer)
        }
    }

    @Test fun signedHtmlMediaUrlDecodesEntitiesWithoutChangingSignature() {
        assertEquals("https://cdn.test/live.m3u8?token=a+b%2Fc&expires=10",
            StreamResolver.extractMediaUrl("<video src=\"https://cdn.test/live.m3u8?token=a+b%2Fc&amp;expires=10\">", "https://page.test/watch"))
    }

    @Test fun jsonMediaUrlDecodesJavascriptEscapes() {
        assertEquals("https://cdn.test/live.m3u8?x=1&y=2",
            StreamResolver.extractMediaUrl("""{"file":"https:\/\/cdn.test\/live.m3u8?x=1\u0026y=2"}""", "https://page.test/watch"))
    }
    @Test fun cacheDoesNotReplaceAnotherChannelsIdentityOrHeaders() = withServer { server, base ->
        server.createContext("/direct") { e ->
            e.responseHeaders.add("Content-Type", "video/mp4")
            e.sendResponseHeaders(200, -1); e.close()
        }
        kotlinx.coroutines.runBlocking {
            val first = StreamLink("first", "$base/direct", "First", 1, userAgent = "Agent A", referrer = "https://a.test")
            val second = first.copy(id = "second", label = "Second", userAgent = "Agent B", referrer = "https://b.test")
            StreamResolver.resolveForPlay(first) { null }
            val resolved = StreamResolver.resolveForPlay(second) { null }
            assertEquals(second, resolved)
        }
    }

    @Test fun genericContentTypesStillExpandIptvCollectionsAndResolveGuide() = withServer { server, base ->
        for ((index, type) in listOf("text/plain", "application/octet-stream").withIndex()) {
            server.createContext("/catalog/list$index") { e ->
                val body = "#EXTM3U url-tvg=\"guide.xml\"\n#EXTINF:-1,One\none.m3u8\n#EXTINF:-1,Two\ntwo.m3u8\n".toByteArray()
                e.responseHeaders.add("Content-Type", type)
                e.sendResponseHeaders(200, body.size.toLong()); e.responseBody.use { it.write(body) }
            }
            val result = StreamResolver.classify("$base/catalog/list$index")
            assertTrue("$type must expand the collection", result is StreamResolver.Outcome.Collection)
            val entries = (result as StreamResolver.Outcome.Collection).entries
            assertEquals(listOf("$base/catalog/one.m3u8", "$base/catalog/two.m3u8"), entries.map { it.url })
            assertTrue(entries.all { it.tvgUrl == "$base/catalog/guide.xml" })
        }
    }

    @Test fun binaryOctetStreamStillPassesThroughWithoutReadingMovie() = withServer { server, base ->
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/movie") { e ->
            e.responseHeaders.add("Content-Type", "application/octet-stream")
            e.sendResponseHeaders(200, 64L * 1024 * 1024)
            e.responseBody.write(ByteArray(4096) { 1 })
            e.responseBody.flush()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<StreamResolver.Outcome> { StreamResolver.classify("$base/movie") }
            val result = pending.get(2, java.util.concurrent.TimeUnit.SECONDS) as StreamResolver.Outcome.Single
            assertEquals("$base/movie", result.url)
            assertTrue(result.playable)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

}
