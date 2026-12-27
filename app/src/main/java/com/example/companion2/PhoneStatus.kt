package com.example.companion2

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Bowser fork: the phone_status tool and the check-in. Every 5 minutes the phone POSTs a few numbers to
// Bowser Live (/phone/ping, with the Bowser token): battery, charging, temperature, network, Tailscale, screen,
// position, driving. The PC uses it for the "Body:" line and for where_am_i / phone_status when no conversation
// is open. The reply can carry a wipe code (the HUD's wipe_phone, after Ryan's Yes): Appliance.wipe checks it.
object PhoneStatus {
    const val EVERY_MS = 5 * 60_000L
    private const val FRESH_LOCATION_MS = 10 * 60_000L
    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()

    fun read(context: Context): JSONObject {
        val o = JSONObject()
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery != null) {
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) o.put("battery", level * 100 / scale)
            o.put("charging", battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
            val tenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (tenths != Int.MIN_VALUE) o.put("temp_c", tenths / 10.0)
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        var network = "none"
        var vpn = false
        try {
            cm?.allNetworks?.forEach { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@forEach
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> vpn = true
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> network = "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && network != "wifi" -> network = "cellular"
                }
            }
        } catch (_: Exception) {}
        o.put("network", network)
        o.put("tailscale", vpn)
        o.put("screen_on", context.getSystemService(PowerManager::class.java)?.isInteractive == true)
        o.put("driving", Driving.on)
        location(context)?.let { loc ->
            o.put("lat", loc.latitude)
            o.put("lon", loc.longitude)
            if (loc.hasAccuracy()) o.put("acc_m", loc.accuracy.toInt())
            if (loc.hasSpeed()) o.put("speed_mph", Math.round(loc.speed * 2.23694))
            o.put("fix_age_s", (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000_000L)
        }
        return o
    }

    // The newest fix under 10 minutes old: driving mode's GPS, or what Android last had
    private fun location(context: Context): Location? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        fun fresh(l: Location?) = l?.takeIf {
            (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 < FRESH_LOCATION_MS
        }
        fresh(Driving.last)?.let { return it }
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        return try {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER)
                .mapNotNull { p -> fresh(runCatching { lm.getLastKnownLocation(p) }.getOrNull()) }
                .maxByOrNull { it.elapsedRealtimeNanos }
        } catch (e: SecurityException) {
            null
        }
    }

    // phone_status, in words for the model
    fun describe(context: Context): String {
        val o = read(context)
        val parts = mutableListOf<String>()
        if (o.has("battery")) parts += "battery ${o.getInt("battery")} %" + if (o.optBoolean("charging")) ", charging" else ", not charging"
        if (o.has("temp_c")) parts += "battery temperature ${o.getDouble("temp_c")} °C"
        parts += when (o.getString("network")) {
            "wifi" -> "on Wi-Fi"
            "cellular" -> "on mobile data"
            else -> "no internet"
        }
        parts += if (o.getBoolean("tailscale")) "Tailscale up" else "Tailscale down"
        parts += if (o.getBoolean("screen_on")) "screen on" else "screen off"
        if (o.has("lat")) {
            parts += "lat %.5f, lon %.5f".format(o.getDouble("lat"), o.getDouble("lon")) +
                (if (o.has("speed_mph")) ", ${o.getInt("speed_mph")} mph" else "")
        } else {
            parts += "no recent location fix"
        }
        if (o.getBoolean("driving")) parts += "driving mode is on"
        return "Phone right now: " + parts.joinToString("; ") + "."
    }

    // One check-in. Blocking: call it off the main thread. Returns the wipe code if the PC sent one.
    fun ping(context: Context, key: String): String? {
        if (!Backend.configured() || key.isBlank()) return null
        return try {
            val body = read(context).toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(Backend.http("/phone/ping"))
                .header("x-goog-api-key", key).post(body).build()
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return null
                JSONObject(r.body?.string().orEmpty()).optString("wipe").ifBlank { null }
            }
        } catch (e: Exception) {
            Log.i("Orbit", "Check-in didn't reach Bowser: ${e.message}")
            null
        }
    }
}
