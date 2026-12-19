package com.deekshith.droidserve

import fi.iki.elonen.NanoHTTPD
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LinkPipelineRegressionTest {
    @org.junit.Before fun allowLoopback() { StreamResolver.allowPrivateHostsForTests = true }
    @After fun cleanup() { StreamResolver.allowPrivateHostsForTests = false; LinkStore.clear() }

    private class FixtureServer : NanoHTTPD("127.0.0.1", 0) {
        private val routes = java.util.concurrent.ConcurrentHashMap<String, () -> Response>()
        fun route(path: String, response: () -> Response) { routes[path] = response }
        override fun serve(session: IHTTPSession): Response = routes[session.uri]?.invoke()
            ?: newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
    }

    private fun withServer(block: (FixtureServer, String) -> Unit) {
        val server = FixtureServer()
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        try { block(server, "http://127.0.0.1:${server.listeningPort}") }
        finally { server.stop() }
    }

    private fun serve(server: FixtureServer, path: String, type: String, body: String) {
        server.route(path) { NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, type, body) }
    }

    private fun redirect(server: FixtureServer, path: String, target: String) {
        server.route(path) {
            NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.REDIRECT, "text/plain", "")
                .apply { addHeader("Location", target) }
        }
    }

    @Test fun textPlainAndOctetStreamPlaylistsExpand() = withServer { server, base ->
        val body = "#EXTM3U\n#EXTINF:-1,A\n$base/a.ts\n#EXTINF:-1,B\n$base/b.ts\n"
        for ((index, type) in listOf("text/plain", "application/octet-stream").withIndex()) {
            serve(server, "/list$index", type, body)
            val outcome = StreamResolver.classify("$base/list$index")
            assertTrue("$type playlist must expand", outcome is StreamResolver.Outcome.Collection)
            assertEquals(2, (outcome as StreamResolver.Outcome.Collection).entries.size)
        }
    }

    @Test fun relativeAndBomPlaylistChannelsExpandAndPreserveHeaders() = withServer { server, base ->
        serve(server, "/lists/channels", "text/html", "\uFEFF#EXTM3U\n#EXTINF:-1,A\n#EXTVLCOPT:http-user-agent=RequiredAgent\na.ts\n#EXTINF:-1,B\n../b.ts\n")
        val result = LinkIngest.ingest("$base/lists/channels")
        assertEquals(2, result.added)
        assertEquals(listOf("$base/lists/a.ts", "$base/b.ts"), result.links.map { it.url })
        assertEquals("RequiredAgent", result.links[0].userAgent)
    }

    @Test fun binaryOctetStreamStillPassesThrough() = withServer { server, base ->
        serve(server, "/video", "application/octet-stream", "binary".repeat(2000))
        val outcome = StreamResolver.classify("$base/video") as StreamResolver.Outcome.Single
        assertEquals("$base/video", outcome.url)
        assertTrue(outcome.playable)
    }

    @Test fun bomAndRelativePlaylistAreRecognizedWithoutNetwork() {
        assertTrue(LinkClassifier.looksLikeM3u("\uFEFF#EXTM3U\nhttp://h/a\nhttp://h/b"))
        assertEquals(LinkClassifier.Kind.COLLECTION, LinkClassifier.classify("#EXTM3U\n#EXTINF:-1,A\na.ts\n#EXTINF:-1,B\nb.ts"))
    }

    @Test fun redirectUsesFinalPlaylistAndWatchPageBase() = withServer { server, base ->
        redirect(server, "/original", "$base/moved/list")
        serve(server, "/moved/list", "application/x-mpegurl", "#EXTM3U\n#EXTINF:-1,A\n$base/a.ts\n#EXTINF:-1 tvg-logo=\"b.png\",B\n$base/b.ts\n")
        val outcome = StreamResolver.classify("$base/original") as StreamResolver.Outcome.Collection
        assertEquals("$base/moved/b.png", outcome.entries[1].logo)
        redirect(server, "/watch", "$base/moved/page")
        serve(server, "/moved/page", "text/html", "<video src=\"movie.mp4\"></video>")
        serve(server, "/moved/movie.mp4", "video/mp4", "movie")
        assertEquals("$base/moved/movie.mp4", (StreamResolver.classify("$base/watch") as StreamResolver.Outcome.Single).url)
    }

    @Test fun escapedSignedMediaUrlsAreDecodedWithoutChangingSignature() {
        assertEquals("https://cdn.test/v.m3u8?token=a%2Bb+c&expires=1",
            StreamResolver.extractMediaUrl("""<source src="https://cdn.test/v.m3u8?token=a%2Bb+c&amp;expires=1">""", "https://page.test/watch"))
        assertEquals("https://cdn.test/v.m3u8?token=a%2Bb+c&expires=1",
            StreamResolver.extractMediaUrl("""{"file":"https:\/\/cdn.test\/v.m3u8?token=a%2Bb+c\u0026expires=1"}""", "https://page.test/watch"))
    }

    @Test fun readdingImportedChannelPreservesRequiredPlaybackMetadata() {
        LinkStore.clear()
        LinkStore.addBatch(listOf(LinkStore.NewLink("https://cdn.test/live", "Channel", "logo", "channel.id", "RequiredAgent", "https://portal.test/", "https://guide.test/epg.xml")), "Playlist")
        val link = LinkStore.add("https://cdn.test/live").second.single()
        assertEquals("RequiredAgent", link.userAgent)
        assertEquals("https://portal.test/", link.referrer)
        assertEquals("channel.id", link.tvgId)
        assertEquals("Playlist", link.group)
        assertEquals("Channel", link.label)
        assertEquals("https://guide.test/epg.xml", link.tvgUrl)
    }

    @Test fun replaceGroupIsOneVersionChangeAndPreservesOtherGroups() {
        LinkStore.clear()
        LinkStore.addBatch(listOf(LinkStore.NewLink("http://h/old")), "Refresh")
        LinkStore.addBatch(listOf(LinkStore.NewLink("http://h/other")), "Other")
        val before = LinkStore.snapshot().first
        val (version, links) = LinkStore.replaceGroup(listOf(LinkStore.NewLink("http://h/new", userAgent = "UA")), "Refresh")
        assertEquals(before + 1, version)
        assertEquals(listOf("http://h/new", "http://h/other"), links.map { it.url })
        assertEquals("UA", links[0].userAgent)
        val (clearedVersion, remaining) = LinkStore.replaceGroup(emptyList(), "Refresh")
        assertEquals(version + 1, clearedVersion)
        assertEquals("Other", remaining.single().group)
    }
}
