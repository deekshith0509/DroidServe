package com.deekshith.droidserve

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences(ServerForegroundService.PREF_FILE, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("server_was_running", false)) return
        val start = Intent(context, ServerForegroundService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(start)
            } else {
                context.startService(start)
            }
        } catch (e: IllegalStateException) {
            // Android can deny background FGS starts (including restricted apps at boot).
            // Keep the saved configuration so the owner can restart from the foreground UI.
            Log.w("DroidServe", "Background server restart denied", e)
        } catch (e: SecurityException) {
            Log.w("DroidServe", "Background server restart not permitted", e)
        }
    }
}
