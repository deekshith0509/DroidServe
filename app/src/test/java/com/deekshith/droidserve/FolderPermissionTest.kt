package com.deekshith.droidserve

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [FolderPermissionTest.GrantShadow::class])
class FolderPermissionTest {
    @Implements(ContentResolver::class)
    class GrantShadow {
        companion object {
            val attempts = mutableListOf<Int>()
            var accepted = 0
        }
        @Implementation
        fun takePersistableUriPermission(uri: Uri, flags: Int) {
            attempts.add(flags)
            if (flags != accepted) throw SecurityException("grant not offered")
        }
    }

    private val uri = Uri.parse("content://test/tree/folder")
    @Before fun setUp() {
        GrantShadow.attempts.clear()
        GrantShadow.accepted = 0
    }

    @Test fun readOnlyProviderFallsBackWithoutCrashing() {
        GrantShadow.accepted = Intent.FLAG_GRANT_READ_URI_PERMISSION
        assertTrue(persistFolderPermission(ApplicationProvider.getApplicationContext<Context>(), uri))
        assertEquals(listOf(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            Intent.FLAG_GRANT_READ_URI_PERMISSION), GrantShadow.attempts)
    }

    @Test fun revokedOrNonPersistentGrantIsRejectedWithoutCrashing() {
        assertFalse(persistFolderPermission(ApplicationProvider.getApplicationContext<Context>(), uri))
        assertEquals(2, GrantShadow.attempts.size)
    }

    @Test fun writableProviderNeedsOnlyOneAttempt() {
        GrantShadow.accepted = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        assertTrue(persistFolderPermission(ApplicationProvider.getApplicationContext<Context>(), uri))
        assertEquals(1, GrantShadow.attempts.size)
    }
}
