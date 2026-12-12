package com.deekshith.droidserve

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BootReceiverTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ServerForegroundService.PREF_FILE, Context.MODE_PRIVATE)
            .edit().clear().putBoolean("server_was_running", true).commit()
    }

    private fun denyingContext(error: RuntimeException): Context = object : ContextWrapper(context) {
        override fun startForegroundService(service: Intent): ComponentName? = throw error
    }

    @Test fun deniedBackgroundStartDoesNotCrashOrDiscardRestartPreference() {
        BootReceiver().onReceive(denyingContext(IllegalStateException("background denied")),
            Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(true, context.getSharedPreferences(ServerForegroundService.PREF_FILE,
            Context.MODE_PRIVATE).getBoolean("server_was_running", false))
    }

    @Test fun securityDenialDoesNotCrash() {
        BootReceiver().onReceive(denyingContext(SecurityException("restricted")),
            Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
    }

    @Test fun unrelatedBroadcastNeverStartsService() {
        val strict = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? =
                throw AssertionError("unexpected start")
        }
        BootReceiver().onReceive(strict, Intent("unrelated"))
    }
}
