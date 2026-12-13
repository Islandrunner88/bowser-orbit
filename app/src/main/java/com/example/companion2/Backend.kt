package com.example.companion2

import android.content.SharedPreferences

// Bowser fork: where the phone's brain lives. Every request that went to Google's Gemini API goes to
// Bowser Live on the home PC instead (Settings → "Bowser address", e.g. http://100.x.y.z:8773). Same
// paths and messages, so the rest of the app is unchanged. Blank or not http(s) = not configured: the
// app refuses to connect and says so. There is no fallback to Google.
object Backend {
    @Volatile internal var prefs: SharedPreferences? = null   // set by Settings

    const val LIVE_PATH = "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val NOT_SET = "No Bowser address yet  ·  —  settings"

    val base: String
        get() = prefs?.getString("backendBase", "").orEmpty().trim().trimEnd('/')

    fun configured(): Boolean = base.startsWith("http://") || base.startsWith("https://")

    // https://host:port/path. Throws if no address is set, so nothing can be sent anywhere else.
    fun http(path: String): String {
        check(configured()) { "No Bowser address set" }
        return base + path
    }

    // The same address as a WebSocket: http → ws, https → wss
    fun ws(path: String): String = "ws" + http(path).removePrefix("http")
}
