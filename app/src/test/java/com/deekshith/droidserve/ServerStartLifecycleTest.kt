package com.deekshith.droidserve

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ServerStartLifecycleTest {
    @Test fun repeatedStartWhileBindingDoesNotLaunchAnotherServer() {
        val controller = Robolectric.buildService(ServerForegroundService::class.java).create()
        val service = controller.get()
        val requested = ServerForegroundService::class.java.getDeclaredField("startRequested").apply {
            isAccessible = true
            setBoolean(service, true)
        }
        // A duplicate request deliberately has no URI. Without the guard this stops the service.
        service.onStartCommand(Intent().setAction(ServerForegroundService.ACTION_START), 0, 2)
        assertFalse(org.robolectric.Shadows.shadowOf(service).isStoppedBySelf)
        assertTrue(requested.getBoolean(service))
        controller.destroy()
    }

    @Test fun repeatedStickyDeliveryDoesNotLaunchAnotherServer() {
        val controller = Robolectric.buildService(ServerForegroundService::class.java).create()
        val service = controller.get()
        ServerForegroundService::class.java.getDeclaredField("startRequested").apply {
            isAccessible = true
            setBoolean(service, true)
        }
        service.onStartCommand(null, 0, 2)
        assertFalse(org.robolectric.Shadows.shadowOf(service).isStoppedBySelf)
        controller.destroy()
    }
}
