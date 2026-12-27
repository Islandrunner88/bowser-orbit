package com.example.companion2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log

// Bowser fork: driving mode, as the brief defines it: over 15 mph for 30 s in a row. It ends after 3 minutes
// under 5 mph, so a red light or a queue doesn't flip it back. For now only `look` uses it (the rear camera
// is the default while driving). GPS while Bowser is open, and only with the location permission (device
// owner grants it in appliance mode).
object Driving {
    private const val ON_MPS = 6.7f        // 15 mph
    private const val OFF_MPS = 2.2f       // 5 mph
    private const val ON_AFTER_MS = 30_000L
    private const val OFF_AFTER_MS = 180_000L

    @Volatile var on = false
        private set
    // The newest GPS fix (where_am_i uses it when it's under a minute old)
    @Volatile var last: Location? = null
        private set
    private var fastSince = 0L
    private var slowSince = 0L
    private var manager: LocationManager? = null
    private val listener = LocationListener { update(it) }

    fun start(context: Context) {
        if (manager != null) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = context.getSystemService(LocationManager::class.java) ?: return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 0f, listener, Looper.getMainLooper())
            manager = lm
        } catch (e: Exception) {
            Log.w("Orbit", "Driving mode: no GPS updates", e)
        }
    }

    fun stop() {
        try {
            manager?.removeUpdates(listener)
        } catch (_: Exception) {}
        manager = null
        on = false
        fastSince = 0L
        slowSince = 0L
    }

    private fun update(loc: Location) {
        last = loc
        val now = SystemClock.elapsedRealtime()
        val speed = if (loc.hasSpeed()) loc.speed else 0f
        if (speed >= ON_MPS) {
            slowSince = 0L
            if (fastSince == 0L) fastSince = now
            if (!on && now - fastSince >= ON_AFTER_MS) {
                on = true
                Log.i("Orbit", "Driving mode on")
            }
        } else {
            fastSince = 0L
            if (speed < OFF_MPS) {
                if (slowSince == 0L) slowSince = now
                if (on && now - slowSince >= OFF_AFTER_MS) {
                    on = false
                    Log.i("Orbit", "Driving mode off")
                }
            } else {
                slowSince = 0L
            }
        }
    }
}
