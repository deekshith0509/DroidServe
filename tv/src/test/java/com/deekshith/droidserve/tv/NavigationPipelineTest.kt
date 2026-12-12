package com.deekshith.droidserve.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class NavigationPipelineTest {
    @Test fun newerConnectionRejectsOldSuccessAndFailure() {
        val requests = NavigationRequests()
        val phoneA = requests.begin()
        val phoneB = requests.begin()
        assertFalse(requests.isCurrent(phoneA))
        assertTrue(requests.isCurrent(phoneB))
    }

    @Test fun backInvalidatesPendingAuthAndFolderCompletions() {
        val connection = NavigationRequests()
        val folders = NavigationRequests()
        val auth = connection.begin()
        val rootListing = folders.begin()
        connection.invalidate()
        folders.invalidate()
        assertFalse(connection.isCurrent(auth))
        assertFalse(folders.isCurrent(rootListing))
    }

    @Test fun cancelledChildFolderCannotReplaceItsParent() {
        val folders = NavigationRequests()
        val child = folders.begin()
        val parent = folders.begin()
        assertFalse(folders.isCurrent(child))
        assertTrue(folders.isCurrent(parent))
    }

    @Test fun reconnectRejectsOldLinksAndMusicRefreshes() {
        val requests = NavigationRequests()
        requests.begin()
        val oldRefresh = requests.current()
        requests.invalidate()
        val newConnection = requests.begin()
        assertFalse(requests.isCurrent(oldRefresh))
        assertTrue(requests.isCurrent(newConnection))
    }

    @Test fun boundedImageReadPreservesSmallAndExactLimitBodies() {
        val body = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(body, ByteArrayInputStream(body).readBoundedBytes(8))
        assertArrayEquals(body, ByteArrayInputStream(body).readBoundedBytes(4))
    }

    @Test(expected = IOException::class) fun boundedImageReadRejectsOversizedBody() {
        ByteArrayInputStream(ByteArray(9)).readBoundedBytes(8)
    }

    @Test fun endlessImageBodyStopsAtLimitPlusOneByte() {
        var read = 0
        val stream = object : InputStream() {
            override fun read(): Int { read++; return 42 }
        }
        try {
            stream.readBoundedBytes(128)
            throw AssertionError("Expected oversized image rejection")
        } catch (_: IOException) {
            org.junit.Assert.assertEquals(129, read)
        }
    }
}
