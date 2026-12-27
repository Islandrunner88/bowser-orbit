package com.example.companion2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Bowser fork: the where_am_i tool. The phone's own position (GPS, or the network fix if GPS has none),
// a street address for it, the speed and driving mode. Runs on a tool thread, never the main thread.
// The "lat X, lon Y" wording is read by bowser_live.py to name saved places (home, the shop).
object Where {
    private const val FRESH_MS = 60_000L
    private const val WAIT_S = 12L

    fun describe(context: Context): String {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "You can't tell where you are: the phone hasn't given you the location permission."
        }
        val lm = context.getSystemService(LocationManager::class.java)
            ?: return "You can't tell where you are: this phone has no location service."
        if (!lm.isLocationEnabled) return "You can't tell where you are: location is turned off on the phone."

        var loc = Driving.last?.takeIf { ageMs(it) < FRESH_MS }
        if (loc == null) loc = current(lm, LocationManager.GPS_PROVIDER)
        if (loc == null) loc = current(lm, LocationManager.NETWORK_PROVIDER)
        if (loc == null) {
            loc = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: SecurityException) { null } }
                .maxByOrNull { it.elapsedRealtimeNanos }
        }
        if (loc == null) return "You can't tell where you are right now: the phone has no position fix (maybe indoors). Say so."

        val parts = mutableListOf<String>()
        parts += "Your phone's position: lat %.5f, lon %.5f (within about %d m)".format(
            Locale.US, loc.latitude, loc.longitude, loc.accuracy.toInt())
        val age = ageMs(loc) / 1000
        if (age > 90) parts += "from ${if (age < 3600) "${age / 60} min" else "${age / 3600} h"} ago, the newest fix there is"
        address(context, loc)?.let { parts += "near $it" }
        if (loc.hasSpeed()) {
            val mph = (loc.speed * 2.23694f).toInt()
            parts += if (mph >= 3) "moving at about $mph mph" else "not moving"
        }
        if (Driving.on) parts += "driving mode is on (you're riding in the car)"
        return parts.joinToString("; ") + ". Tell them in plain words (street or area and town), not the numbers, " +
            "unless they ask for coordinates."
    }

    private fun ageMs(loc: Location) = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000

    private fun current(lm: LocationManager, provider: String): Location? {
        if (!lm.isProviderEnabled(provider)) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val done = CountDownLatch(1)
        var got: Location? = null
        val cancel = CancellationSignal()
        val pool = Executors.newSingleThreadExecutor()
        try {
            lm.getCurrentLocation(provider, cancel, pool) { got = it; done.countDown() }
            if (!done.await(WAIT_S, TimeUnit.SECONDS)) cancel.cancel()
        } catch (_: Exception) {
        } finally {
            pool.shutdown()
        }
        return got
    }

    @Suppress("DEPRECATION")
    private fun address(context: Context, loc: Location): String? {
        if (!Geocoder.isPresent()) return null
        return try {
            val a = Geocoder(context, Locale.US).getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull() ?: return null
            val street = listOfNotNull(a.subThoroughfare, a.thoroughfare).joinToString(" ").ifBlank { null }
            listOfNotNull(street, a.locality ?: a.subAdminArea, a.adminArea).distinct().joinToString(", ").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }
}
