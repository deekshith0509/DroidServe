package com.deekshith.droidserve

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log

/**
 * Advertises the running HTTP server on the local network via mDNS / DNS-SD (NSD).
 *
 * Native clients — notably the DroidServe Android TV app — browse for the service type
 * "_droidserve._tcp" and get the phone's IP + port with zero manual typing. This is the
 * whole point of the TV companion: no more entering "http://192.168.x.x:8080" on a remote.
 *
 * The service name embeds the user-chosen title so multiple phones on one network stay
 * distinguishable in the TV app's picker.
 */
class NsdAdvertiser(context: Context) {

    companion object {
        private const val TAG = "DroidServe"
        const val SERVICE_TYPE = "_droidserve._tcp"
    }

    private val nsdManager = context.applicationContext
        .getSystemService(Context.NSD_SERVICE) as? NsdManager

    private var listener: NsdManager.RegistrationListener? = null

    fun register(title: String, port: Int) {
        val mgr = nsdManager ?: return
        // Service names must be <= 63 bytes and unique-ish; NSD auto-resolves conflicts.
        val name = when {
            title.isBlank() -> "DroidServe"
            title.trim().startsWith("DroidServe", ignoreCase = true) -> title.trim()
            else -> "DroidServe ${title.trim()}"
        }.take(60)
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE
            setPort(port)
            // Attach at least one TXT attribute. A service advertised with an empty/absent TXT
            // record trips a platform bug (NsdService.setAttribute throws while a resolver builds
            // the NsdServiceInfo), which silently aborts discovery on the client. A valid TXT
            // record avoids that path. Also handy metadata for clients.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    setAttribute("api", "1")
                    setAttribute("app", "droidserve")
                } catch (_: Exception) {}
            }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(s: NsdServiceInfo) {
                Log.d(TAG, "NSD registered: ${s.serviceName}")
            }
            override fun onRegistrationFailed(s: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
            }
            override fun onServiceUnregistered(s: NsdServiceInfo) {}
            override fun onUnregistrationFailed(s: NsdServiceInfo, errorCode: Int) {}
        }
        listener = l
        try { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }
        catch (e: Exception) { Log.w(TAG, "NSD register error: ${e.message}") }
    }

    fun unregister() {
        val mgr = nsdManager ?: return
        val l = listener ?: return
        listener = null
        try { mgr.unregisterService(l) } catch (_: Exception) {}
    }
}
