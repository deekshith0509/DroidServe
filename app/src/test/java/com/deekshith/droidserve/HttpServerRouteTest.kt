package com.deekshith.droidserve

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL

// Dummy auth value for the test fixtures below — not a real credential.
private const val TEST_PW = "secret"

/**
 * Integration regression net for HttpServer's routing layer.
 *
 * Boots a real NanoHTTPD instance on an ephemeral port against a fake SAF tree URI and fires real
 * HTTP calls at it — same as a browser or the TV app would. Written against the *current,
 * unsplit* HttpServer.kt before Phase 1 begins; both phases must leave this suite green and
 * unmodified.
 *
 * SAF-dependent routes (file serving, ZIP, M3U, directory listing) are excluded here — they
 * require a real ContentResolver / Android provider and are covered by the manual pass rule in
 * the spec (§3.3). They become candidates for automation after Phase 1 introduces a SAF
 * abstraction seam.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HttpServerRouteTest {

    private lateinit var server: HttpServer
    private var port = 0

    @Before fun setUp() {
        // A well-formed tree URI; DocumentsContract.getTreeDocumentId() parses it without a
        // ContentResolver call — safe to pass without a real storage provider.
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/testroot")
        // allowPrivateHosts=true so loopback fixture-server fetches in import/refresh tests work.
        // Production code defaults to false (SSRF guard).
        server = HttpServer(ctx, uri, 0, ServerOptions(allowPrivateHosts = true))
        server.start()
        port = server.listeningPort
        LinkStore.clear()
    }

    @After fun tearDown() {
        server.stop()
        LinkStore.clear()
    }

    // ── OPTIONS → CORS ────────────────────────────────────────────────────────

    @Test fun options_returnsCors() {
        val c = open("/api/links", method = "OPTIONS")
        assertEquals(200, c.responseCode)
        assertNotNull("ACAO header missing", c.getHeaderField("Access-Control-Allow-Origin"))
        assertNotNull("ACAM header missing", c.getHeaderField("Access-Control-Allow-Methods"))
        c.disconnect()
    }

    // ── Method guard (POST → 405) ─────────────────────────────────────────────

    @Test fun post_returns405() {
        val c = open("/api/links", method = "POST")
        assertEquals(405, c.responseCode)
        c.disconnect()
    }

    // ── Open server: api/links ────────────────────────────────────────────────

    @Test fun apiLinks_emptyList_returns200WithLinksArray() {
        val c = open("/api/links")
        assertEquals(200, c.responseCode)
        val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(body.contains("\"links\""))
        assertTrue(body.contains("\"version\""))
        c.disconnect()
    }

    @Test fun apiLinksAdd_invalidScheme_returns400() {
        // file:// not in LINK_SCHEME → rejected
        val c = open("/api/links/add?url=file%3A%2F%2F%2Fetc%2Fpasswd")
        assertEquals(400, c.responseCode)
        c.disconnect()
    }

    @Test fun apiLinksAdd_validRtspUrl_returns200AndIncludesLink() {
        // rtsp:// matches LINK_SCHEME; StreamResolver returns it immediately (non-http → no
        // outbound connection made), keeping the test fast and network-free.
        val c = open("/api/links/add?url=rtsp%3A%2F%2Ftest.local%2Fstream.mp4")
        assertEquals(200, c.responseCode)
        val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("Added URL should appear in response", body.contains("rtsp://test.local/stream.mp4"))
        c.disconnect()
    }

    @Test fun apiLinksClear_returns200WithEmptyList() {
        val c = open("/api/links/clear")
        assertEquals(200, c.responseCode)
        val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(body.contains("\"links\":[]"))
        c.disconnect()
    }

    @Test fun apiLinksRemove_unknownId_returns200WithUnchangedList() {
        // Removing a non-existent ID is a no-op; still 200, not 404.
        val c = open("/api/links/remove?id=nonexistent_id")
        assertEquals(200, c.responseCode)
        c.disconnect()
    }

    // ── Path traversal guard ──────────────────────────────────────────────────

    @Test fun dotDotSegment_returns403() {
        val c = open("/../etc/passwd")
        assertEquals(403, c.responseCode)
        c.disconnect()
    }

    // ── Password-protected server ─────────────────────────────────────────────

    @Test fun auth_noCredentials_returns401WithChallenge() {
        val auth = startAuthServer()
        try {
            val c = open("/api/links", port = auth.listeningPort)
            assertEquals(401, c.responseCode)
            val challenge = c.getHeaderField("WWW-Authenticate") ?: ""
            assertTrue("WWW-Authenticate must be Basic", challenge.startsWith("Basic"))
            c.disconnect()
        } finally { auth.stop() }
    }

    @Test fun auth_correctBasic_returns200AndSetsCookie() {
        val auth = startAuthServer()
        try {
            val c = open("/api/links", port = auth.listeningPort,
                headers = mapOf("Authorization" to basicHeader("anyuser", TEST_PW)))
            assertEquals(200, c.responseCode)
            val cookie = c.getHeaderField("Set-Cookie") ?: ""
            assertTrue("Set-Cookie must contain ds_session", cookie.contains("ds_session="))
            c.disconnect()
        } finally { auth.stop() }
    }

    @Test fun auth_wrongPassword_returns401() {
        val auth = startAuthServer()
        try {
            val c = open("/api/links", port = auth.listeningPort,
                headers = mapOf("Authorization" to basicHeader("anyuser", "wrong")))
            assertEquals(401, c.responseCode)
            c.disconnect()
        } finally { auth.stop() }
    }

    @Test fun auth_sessionCookieAccepted() {
        val auth = startAuthServer()
        try {
            val p = auth.listeningPort
            val first = open("/api/links", port = p,
                headers = mapOf("Authorization" to basicHeader("anyuser", TEST_PW)))
            assertEquals(200, first.responseCode)
            val setCookie = first.getHeaderField("Set-Cookie") ?: ""
            val cookie = setCookie.substringBefore(";")   // "ds_session=<token>"
            first.disconnect()

            val second = open("/api/links", port = p, headers = mapOf("Cookie" to cookie))
            assertEquals("Cookie from first auth must be accepted", 200, second.responseCode)
            second.disconnect()
        } finally { auth.stop() }
    }

    @Test fun auth_tokenQueryParamAccepted() {
        val auth = startAuthServer()
        try {
            val p = auth.listeningPort
            val first = open("/api/links", port = p,
                headers = mapOf("Authorization" to basicHeader("anyuser", TEST_PW)))
            assertEquals(200, first.responseCode)
            val setCookie = first.getHeaderField("Set-Cookie") ?: ""
            val token = setCookie.substringAfter("ds_session=").substringBefore(";")
            first.disconnect()

            val encoded = java.net.URLEncoder.encode(token, "UTF-8")
            val c = open("/api/links?tok=$encoded", port = p)
            assertEquals("?tok= must authenticate without cookie or header", 200, c.responseCode)
            c.disconnect()
        } finally { auth.stop() }
    }

    // ── api/links/import ─────────────────────────────────────────────────────

    @Test fun importPost_validM3u_returns200WithAddedCount() {
        val m3u = "#EXTM3U\n#EXTINF:-1,Chan A\nrtsp://test/a.ts\n#EXTINF:-1,Chan B\nrtsp://test/b.ts"
        val c = post("/api/links/import", m3u, "text/plain")
        assertEquals(200, c.responseCode)
        val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(body.contains("\"added\":2"))
        assertTrue(body.contains("\"skipped\":0"))
        c.disconnect()
    }

    @Test fun importPost_invalidSchemeFiltered_countedAsSkipped() {
        val m3u = "#EXTM3U\n#EXTINF:-1,Bad\nfile:///etc/passwd\n#EXTINF:-1,Good\nrtsp://test/good.ts"
        val c = post("/api/links/import", m3u, "text/plain")
        assertEquals(200, c.responseCode)
        val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("bad-scheme entry must be skipped", body.contains("\"added\":1"))
        assertTrue(body.contains("\"skipped\":1"))
        c.disconnect()
    }

    @Test fun importPost_overContentLength_returns413() {
        // Use a server with importMaxBytes=10 so a 25-byte body triggers 413 without writing 2 MB.
        val tiny = startServerWithOptions(ServerOptions(importMaxBytes = 10))
        try {
            val c = post("/api/links/import", "more than ten bytes here!!", "text/plain", tiny.listeningPort)
            assertEquals(413, c.responseCode)
            c.disconnect()
        } finally { tiny.stop() }
    }

    @Test fun importPost_emptyBody_returns200WithZeroAdded() {
        val c = post("/api/links/import", "", "text/plain")
        assertEquals(200, c.responseCode)
        val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(body.contains("\"added\":0"))
        c.disconnect()
    }

    @Test fun importPost_ssrfBlockedWhenPrivateHostsDisallowed() {
        // A server with allowPrivateHosts=false (the production default) must reject ?url= pointing
        // at loopback even though the same URL works when allowPrivateHosts=true (test setUp default).
        val strict = startServerWithOptions(ServerOptions(), allowPrivate = false)
        try {
            val loopback = java.net.URLEncoder.encode("http://127.0.0.1:1/playlist.m3u", "UTF-8")
            val c = open("/api/links/import?url=$loopback", strict.listeningPort)
            assertEquals(400, c.responseCode)
            c.disconnect()
        } finally { strict.stop() }
    }

    @Test fun importPost_overEntryCap_trimsToCap() {
        // A playlist with more channels than importMaxEntries imports exactly the cap — the guard
        // that stops a full index.m3u from being handed whole to (and OOMing) a low-RAM TV.
        val capped = startServerWithOptions(ServerOptions(importMaxEntries = 3))
        try {
            val sb = StringBuilder("#EXTM3U\n")
            repeat(10) { i -> sb.append("#EXTINF:-1,Chan $i\nrtsp://test/$i.ts\n") }
            val c = post("/api/links/import", sb.toString(), "text/plain", capped.listeningPort)
            assertEquals(200, c.responseCode)
            val body = c.inputStream.readBytes().toString(Charsets.UTF_8)
            assertTrue("import must cap at importMaxEntries=3, got: $body", body.contains("\"added\":3"))
            c.disconnect()
        } finally { capped.stop() }
    }

    @Test fun crossOriginCannotReadOpenServerApi() {
        val reply = rawRequest("GET", "/api/links", mapOf("Origin" to "https://evil.example"))
        assertEquals(200, reply.first)
        assertFalse(reply.second.contains("Access-Control-Allow-Origin: https://evil.example", true))
        assertFalse(reply.second.contains("Access-Control-Allow-Origin: *", true))
    }

    @Test fun crossSiteClearCannotDeleteSavedLinks() {
        LinkStore.add("rtsp://test/keep")
        val reply = rawRequest("GET", "/api/links/clear", mapOf("Referer" to "https://evil.example/page"))
        assertEquals(403, reply.first)
        assertEquals("rtsp://test/keep", LinkStore.snapshot().second.single().url)
    }

    @Test fun crossSiteWithoutRefererCannotDeleteSavedLinks() {
        LinkStore.add("rtsp://test/keep")
        val reply = rawRequest("GET", "/api/links/clear", mapOf("Sec-Fetch-Site" to "cross-site"))
        assertEquals(403, reply.first)
        assertEquals(1, LinkStore.snapshot().second.size)
    }

    @Test fun arbitraryAuthorizationDoesNotBypassUploadCsrfOnOpenServer() {
        val writable = startServerWithOptions(ServerOptions(allowUploads = true))
        try {
            val reply = rawRequest("POST", "/api/upload", mapOf(
                "Origin" to "https://evil.example",
                "Authorization" to "Bearer anything",
                "Content-Length" to "0"
            ), writable.listeningPort)
            assertEquals(403, reply.first)
        } finally { writable.stop() }
    }

    @Test fun invalidAuthorizationDoesNotBypassCsrfWithValidCookie() {
        val writable = startServerWithOptions(ServerOptions(password = TEST_PW, allowUploads = true))
        try {
            val first = open("/api/links", writable.listeningPort,
                headers = mapOf("Authorization" to basicHeader("user", TEST_PW)))
            assertEquals(200, first.responseCode)
            val cookie = first.getHeaderField("Set-Cookie").substringBefore(';')
            first.disconnect()
            val reply = rawRequest("POST", "/api/upload", mapOf(
                "Cookie" to cookie, "Authorization" to "Basic invalid", "Content-Length" to "0"
            ), writable.listeningPort)
            assertEquals(403, reply.first)
        } finally { writable.stop() }
    }

    @Test fun validBasicCredentialsStillAllowNativeWrites() {
        val writable = startServerWithOptions(ServerOptions(password = TEST_PW, allowUploads = true))
        try {
            val reply = rawRequest("POST", "/api/upload", mapOf(
                "Authorization" to basicHeader("user", TEST_PW), "Content-Length" to "0"
            ), writable.listeningPort)
            assertEquals("Missing upload metadata, not CSRF rejection", 400, reply.first)
        } finally { writable.stop() }
    }

    @Test fun cachedBasicCredentialsDoNotAuthorizeCrossSiteBrowserWrites() {
        val writable = startServerWithOptions(ServerOptions(password = TEST_PW, allowUploads = true))
        try {
            val reply = rawRequest("POST", "/api/upload", mapOf(
                "Origin" to "https://evil.example", "Authorization" to basicHeader("user", TEST_PW),
                "Content-Length" to "0"
            ), writable.listeningPort)
            assertEquals(403, reply.first)
        } finally { writable.stop() }
    }

    @Test fun failedRefreshPreservesSavedGroupAndVersion() {
        val upstream = playlistServer("<html>temporary provider error</html>", "text/html")
        try {
            val url = "http://127.0.0.1:${upstream.listeningPort}/channels.m3u"
            val group = LinkIngest.groupNameFor(url)
            LinkStore.addBatch(listOf(LinkStore.NewLink("rtsp://test/original", "Original")), group)
            val before = LinkStore.snapshot()
            val c = open("/api/links/refresh?url=" + java.net.URLEncoder.encode(url, "UTF-8"))
            assertEquals(400, c.responseCode)
            c.disconnect()
            assertEquals(before, LinkStore.snapshot())
        } finally { upstream.stop() }
    }

    @Test fun mislabeledHtmlRefreshPreservesSavedGroupAndVersion() {
        val upstream = playlistServer("<html>temporary provider error</html>", "text/plain")
        try {
            val url = "http://127.0.0.1:${upstream.listeningPort}/channels.m3u"
            LinkStore.addBatch(listOf(LinkStore.NewLink("rtsp://test/original")), LinkIngest.groupNameFor(url))
            val before = LinkStore.snapshot()
            val c = open("/api/links/refresh?url=" + java.net.URLEncoder.encode(url, "UTF-8"))
            assertEquals(400, c.responseCode)
            c.disconnect()
            assertEquals(before, LinkStore.snapshot())
        } finally { upstream.stop() }
    }

    @Test fun oversizedRefreshPreservesSavedGroupAndVersion() {
        val upstream = playlistServer("#EXTM3U\n#EXTINF:-1,Channel\nrtsp://test/new\n", "audio/x-mpegurl")
        val tiny = startServerWithOptions(ServerOptions(importMaxBytes = 10))
        try {
            val url = "http://127.0.0.1:${upstream.listeningPort}/channels.m3u"
            LinkStore.addBatch(listOf(LinkStore.NewLink("rtsp://test/original")), LinkIngest.groupNameFor(url))
            val before = LinkStore.snapshot()
            val c = open("/api/links/refresh?url=" + java.net.URLEncoder.encode(url, "UTF-8"), tiny.listeningPort)
            assertEquals(413, c.responseCode)
            c.disconnect()
            assertEquals(before, LinkStore.snapshot())
        } finally { tiny.stop(); upstream.stop() }
    }

    @Test fun redirectedImportResolvesRelativeChannelsAndMetadata() {
        val upstream = object : fi.iki.elonen.NanoHTTPD(0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/start") return newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "").also {
                    it.addHeader("Location", "/nested/channels.m3u")
                }
                return newFixedLengthResponse(Response.Status.OK, "audio/x-mpegurl",
                    "#EXTM3U url-tvg=\"guide.xml\"\n#EXTINF:-1 tvg-logo=\"logo.png\",Channel\nstream.m3u8\n")
            }
        }.also { it.start() }
        try {
            val base = "http://127.0.0.1:${upstream.listeningPort}"
            val c = post("/api/links/import?url=" + java.net.URLEncoder.encode("$base/start", "UTF-8"), "", "text/plain")
            assertEquals(200, c.responseCode)
            c.disconnect()
            val link = LinkStore.snapshot().second.single()
            assertEquals("$base/nested/stream.m3u8", link.url)
            assertEquals("$base/nested/logo.png", link.logo)
            assertEquals("$base/nested/guide.xml", link.tvgUrl)
        } finally { upstream.stop() }
    }

    private fun playlistServer(body: String, type: String) = object : fi.iki.elonen.NanoHTTPD(0) {
        override fun serve(session: IHTTPSession): Response = newFixedLengthResponse(Response.Status.OK, type, body)
    }.also { it.start() }

    private fun rawRequest(method: String, path: String, headers: Map<String, String>, port: Int = this.port): Pair<Int, String> =
        java.net.Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val request = buildString {
                append("$method $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n")
                headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("\r\n")
            }
            socket.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            reply.substringBefore("\r\n").split(' ')[1].toInt() to reply
        }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun open(
        path: String,
        port: Int = this.port,
        method: String = "GET",
        headers: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.instanceFollowRedirects = false
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    private fun post(path: String, body: String, contentType: String, port: Int = this.port): HttpURLConnection {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Content-Type", contentType)
        val bytes = body.toByteArray(Charsets.UTF_8)
        conn.setRequestProperty("Content-Length", bytes.size.toString())
        conn.outputStream.use { it.write(bytes) }
        return conn
    }

    private fun startServerWithOptions(opts: ServerOptions, allowPrivate: Boolean = true): HttpServer {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/testroot")
        return HttpServer(ctx, uri, 0, opts.copy(allowPrivateHosts = allowPrivate)).also { it.start() }
    }

    private fun basicHeader(user: String, pass: String): String =
        "Basic " + java.util.Base64.getEncoder()
            .encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))

    private fun startAuthServer(): HttpServer {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/testroot")
        return HttpServer(ctx, uri, 0, ServerOptions(password = TEST_PW)).also { it.start() }
    }
}
