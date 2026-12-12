package com.deekshith.droidserve

import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors

// Dummy auth value for the test fixture below — not a real credential.
private const val TEST_PW = "secret"

/** Real NanoHTTPD HTTP requests and actual DocumentsContract IPC to an in-memory SAF provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [HttpServerStorageTest.UnknownSizeDescriptorShadow::class])
class HttpServerStorageTest {
    private lateinit var server: HttpServer
    private lateinit var provider: StorageProvider

    @Before fun setUp() {
        DirectoryCache.clear()
        UnknownSizeDescriptorShadow.unknownSize = false
        val context = ApplicationProvider.getApplicationContext<Context>()
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.MANAGE_DOCUMENTS")
        org.robolectric.shadows.ShadowLog.stream = System.err
        provider = StorageProvider(File(context.cacheDir, "storage-regression").apply { mkdirs() })
        provider.attachInfo(context, ProviderInfo().apply {
            authority = AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        // Robolectric dispatches the legacy five-argument query directly. Android 33's
        // DocumentsProvider deliberately throws for that overload, so bridge to Bundle query.
        val bridge = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
                provider.query(uri, projection, android.os.Bundle(), null)
            override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? =
                provider.call(method, arg, extras)
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                provider.openDocument(DocumentsContract.getDocumentId(uri), mode, null)
            override fun getType(uri: Uri): String = "application/octet-stream"
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
            override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        bridge.attachInfo(context, ProviderInfo().apply { authority = AUTHORITY; exported = true })
        ShadowContentResolver.registerProviderInternal(AUTHORITY, bridge)
        val tree = Uri.parse("content://$AUTHORITY/tree/root")
        val probe = provider.add("root", "fixture-probe.txt", "probe")
        context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root"),
            null, null, null, null).use { cursor ->
            assertNotNull("Fake SAF provider child query must reach provider", cursor)
            assertEquals(1, cursor!!.count)
        }
        assertNotNull("Fake SAF provider create IPC must succeed", DocumentsContract.createDocument(
            context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, "root"),
            "text/plain", "create-probe.txt"))
        provider.deleteDocument(probe)
        provider.clean()
        server = HttpServer(context, Uri.parse("content://$AUTHORITY/tree/root"), 0,
            ServerOptions(password = TEST_PW, allowUploads = true))
        server.start()
    }

    @After fun tearDown() { server.stop(); DirectoryCache.clear(); provider.clean() }

    private fun request(path: String, method: String = "GET", body: String? = null,
                        overwrite: String = "reject"): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:${server.listeningPort}$path")
            .openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.setRequestProperty("Authorization", "Basic dXNlcjpzZWNyZXQ=")
        connection.setRequestProperty("X-Upload-Overwrite", overwrite)
        if (body != null) {
            val bytes = body.toByteArray()
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        }
        val code = connection.responseCode
        val text = (if (code >= 400) connection.errorStream else connection.inputStream)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        connection.disconnect()
        return code to text
    }

    @Test fun staleIfRangeReturnsFullOriginalRatherThanPartialBytes() {
        provider.add("root", "resume.txt", "abcdefghij")
        val connection = URL("http://127.0.0.1:${server.listeningPort}/resume.txt")
            .openConnection() as HttpURLConnection
        try {
            connection.setRequestProperty("Authorization", "Basic dXNlcjpzZWNyZXQ=")
            connection.setRequestProperty("Range", "bytes=3-")
            connection.setRequestProperty("If-Range", "\"stale-version\"")
            assertEquals(200, connection.responseCode)
            assertNull(connection.getHeaderField("Content-Range"))
            assertEquals("abcdefghij", connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        } finally { connection.disconnect() }
    }

    @Test fun sharedHtmlAndSvgAreSandboxedAgainstSameOriginScriptExecution() {
        val names = listOf("shared.html", "shared.svg")
        names.forEach { provider.add("root", it, "<script>fetch('/api/info')</script>") }
        for (name in names) {
            val connection = URL("http://127.0.0.1:${server.listeningPort}/$name")
                .openConnection() as HttpURLConnection
            try {
                connection.setRequestProperty("Authorization", "Basic dXNlcjpzZWNyZXQ=")
                assertEquals(200, connection.responseCode)
                val csp = connection.getHeaderField("Content-Security-Policy").orEmpty()
                assertTrue("Shared active content must be sandboxed: $name", csp.split(';').any {
                    it.trim().split(Regex("\\s+")).firstOrNull() == "sandbox"
                })
                assertFalse("Sandbox must not grant same-origin scripts", csp.contains("allow-same-origin"))
                assertFalse("Sandbox must not grant scripts", csp.contains("allow-scripts"))
            } finally { connection.disconnect() }
        }
    }

    @Test fun unknownLengthCloudDocumentStreamsAllBytes() {
        provider.add("root", "cloud.txt", "cloud provider bytes")
        provider.unknownLength = true
        UnknownSizeDescriptorShadow.unknownSize = true
        // Only the unavailable stat metadata is synthetic. Bytes still flow through a real
        // descriptor, DocumentsContract, HttpServer and the HTTP socket.
        assertEquals(200 to "cloud provider bytes", request("/cloud.txt"))
    }

    @Test fun overwriteCannotRecursivelyDeleteDirectory() {
        val directory = provider.add("root", "album", directory = true)
        val child = provider.add(directory, "precious.jpg", "original")
        assertEquals(409, request("/api/upload/album", "PUT", "replacement", "overwrite").first)
        assertEquals("original", provider.bytes(child))
        assertTrue(provider.has(directory))
    }

    @Test fun failedPublishPreservesOriginalBytesAndName() {
        val original = provider.add("root", "movie.mp4", "original")
        provider.failRenameTo = "movie.mp4"
        assertEquals(500, request("/api/upload/movie.mp4", "PUT", "replacement", "overwrite").first)
        assertEquals("original", provider.bytes(original))
        // The provider fails the publish once, so the rollback can restore the old name.
        assertEquals("movie.mp4", provider.name(original))
    }

    @Test fun hiddenAndScratchFilesStillReserveCollisionNames() {
        val hidden = provider.add("root", ".private", "original")
        val scratchName = "saved" + UploadLogic.PART_SUFFIX
        val scratch = provider.add("root", scratchName, "original scratch")
        request("/") // Warm the filtered browse cache before mutation.
        assertEquals(409, request("/api/upload/.private", "PUT", "replacement").first)
        assertEquals(409, request("/api/upload/$scratchName", "PUT", "replacement").first)
        assertEquals("original", provider.bytes(hidden))
        assertEquals("original scratch", provider.bytes(scratch))
    }

    @Test fun concurrentRejectUploadsHaveExactlyOneWinner() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = pool.invokeAll(listOf(
                Callable { request("/api/upload/same.txt", "PUT", "one").first },
                Callable { request("/api/upload/same.txt", "PUT", "two").first }
            )).map { it.get() }
            assertEquals(1, results.count { it in 200..299 })
            assertEquals(1, results.count { it == 409 })
            assertEquals(1, provider.countNamed("same.txt"))
        } finally { pool.shutdownNow() }
    }

    @Test fun failedDirectoryQueryDoesNotAuthorizeOverwrite() {
        val original = provider.add("root", "movie.mp4", "original")
        provider.failChildren = true
        assertEquals(500, request("/api/upload/movie.mp4", "PUT", "replacement", "overwrite").first)
        assertEquals("original", provider.bytes(original))
        assertEquals("movie.mp4", provider.name(original))
    }

    class StorageProvider(private val directory: File) : DocumentsProvider() {
        data class Node(val id: String, val parent: String, var name: String, val directory: Boolean, val file: File)
        private val nodes = linkedMapOf<String, Node>()
        private var serial = 0
        @Volatile var failRenameTo: String? = null
        @Volatile var failChildren = false
        @Volatile var unknownLength = false

        @Synchronized fun add(parent: String, name: String, bytes: String = "", directory: Boolean = false): String {
            val id = "doc${++serial}"
            val file = File(this.directory, id).apply { writeText(bytes) }
            nodes[id] = Node(id, parent, name, directory, file)
            return id
        }
        @Synchronized fun bytes(id: String) = nodes.getValue(id).file.readText()
        @Synchronized fun name(id: String) = nodes.getValue(id).name
        @Synchronized fun has(id: String) = nodes.containsKey(id)
        @Synchronized fun countNamed(name: String) = nodes.values.count { it.name == name }
        @Synchronized fun clean() { nodes.values.forEach { it.file.delete() }; nodes.clear() }
        override fun onCreate() = true
        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: arrayOf("root_id"))
        private fun columns(projection: Array<out String>?) = projection ?: arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_FLAGS)
        private fun row(cursor: MatrixCursor, node: Node) {
            cursor.addRow(cursor.columnNames.map {
                when (it) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> node.id
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> node.name
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> if (node.directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                    DocumentsContract.Document.COLUMN_SIZE -> if (unknownLength) 0L else node.file.length()
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 0L
                    DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_SUPPORTS_WRITE or DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                    else -> null
                }
            }.toTypedArray())
        }
        @Synchronized override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            return MatrixCursor(columns(projection)).also { cursor ->
                nodes[documentId]?.let { row(cursor, it) }
            }
        }
        @Synchronized override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
            if (failChildren) throw java.io.FileNotFoundException("provider offline")
            return MatrixCursor(columns(projection)).also { cursor ->
                nodes.values.filter { it.parent == parentDocumentId }.forEach { row(cursor, it) }
            }
        }
        @Synchronized override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
            var current = documentId
            while (current != "root") {
                val parent = nodes[current]?.parent ?: return false
                if (parent == parentDocumentId) return true
                current = parent
            }
            return false
        }
        @Synchronized override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
            add(parentDocumentId, displayName, directory = mimeType == DocumentsContract.Document.MIME_TYPE_DIR)
        @Synchronized override fun renameDocument(documentId: String, displayName: String): String {
            if (failRenameTo == displayName && nodes.getValue(documentId).name.endsWith(UploadLogic.PART_SUFFIX)) {
                failRenameTo = null
                throw java.io.FileNotFoundException("injected publish failure")
            }
            // Deliberately permit duplicate names, as SAF does not guarantee uniqueness.
            nodes.getValue(documentId).name = displayName
            return documentId
        }
        @Synchronized override fun deleteDocument(documentId: String) {
            nodes.values.filter { it.parent == documentId }.map { it.id }.forEach { deleteDocument(it) }
            nodes.remove(documentId)?.file?.delete()
        }
        @Synchronized override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            return ParcelFileDescriptor.open(nodes.getValue(documentId).file, ParcelFileDescriptor.parseMode(mode))
        }
    }

    @org.robolectric.annotation.Implements(ParcelFileDescriptor::class)
    class UnknownSizeDescriptorShadow : org.robolectric.shadows.ShadowParcelFileDescriptor() {
        @org.robolectric.annotation.Implementation
        override fun getStatSize(): Long = if (unknownSize) -1L else super.getStatSize()
        companion object { @Volatile var unknownSize = false }
    }

    companion object { private const val AUTHORITY = "com.deekshith.droidserve.storage.test" }
}
