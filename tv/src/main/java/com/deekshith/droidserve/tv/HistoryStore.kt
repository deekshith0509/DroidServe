package com.deekshith.droidserve.tv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight recently-watched channel list. Keeps the last [MAX] distinct channels (by URL),
 * newest-first. Backed by SharedPreferences JSON — cheap for ≤30 items; no I/O on the UI thread
 * since reads return the in-memory list and writes are `apply()` (async).
 */
class HistoryStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val cached: ArrayList<StreamLink> = run {
        val str = prefs.getString(KEY, null)
        if (str.isNullOrEmpty()) ArrayList()
        else try {
            val arr = JSONArray(str)
            ArrayList((0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::fromJson) })
        } catch (_: Exception) { ArrayList() }
    }

    companion object {
        private const val PREFS = "droidserve_tv_history"
        private const val KEY = "channels"
        private const val MAX = 30
    }

    /** Snapshot of recent channels, newest first. */
    @Synchronized fun get(): List<StreamLink> = ArrayList(cached)

    /** Record [link] as the most-recently-watched channel. No-op for blank URLs. */
    @Synchronized fun record(link: StreamLink) {
        if (link.url.isBlank()) return
        cached.removeAll { it.url == link.url }
        cached.add(0, link)
        if (cached.size > MAX) cached.subList(MAX, cached.size).clear()
        persist()
    }

    @Synchronized fun clear() {
        cached.clear()
        prefs.edit().remove(KEY).apply()
    }

    private fun persist() {
        val json = JSONArray().apply { cached.forEach { put(toJson(it)) } }.toString()
        prefs.edit().putString(KEY, json).apply()
    }

    private fun toJson(l: StreamLink) = JSONObject().apply {
        put("id", l.id); put("url", l.url); put("label", l.label)
        put("addedAt", l.addedAt); put("playable", l.playable)
        l.group?.let { put("group", it) }
        l.logo?.let { put("logo", it) }
        l.tvgId?.let { put("tvgId", it) }
        l.userAgent?.let { put("userAgent", it) }
        l.referrer?.let { put("referrer", it) }
        l.tvgUrl?.let { put("tvgUrl", it) }
    }

    private fun fromJson(o: JSONObject): StreamLink {
        fun s(k: String) = o.optString(k, "").takeIf { it.isNotEmpty() }
        return StreamLink(
            o.optString("id"), o.optString("url"), o.optString("label"),
            o.optLong("addedAt"), o.optBoolean("playable", true),
            s("group"), s("logo"), s("tvgId"), s("userAgent"), s("referrer"), s("tvgUrl"),
        )
    }
}
