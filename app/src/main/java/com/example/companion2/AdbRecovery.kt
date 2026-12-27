package com.example.companion2

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

// Bowser fork: getting adb back without USB and without Developer options.
// A short "recovery window": Tailscale's VPN paused (always-on taken off, Tailscale told to disconnect)
// and wireless debugging on, so the PowerEdge's watcher (~/bin/bowser-adb-watch.sh, a systemd timer) finds
// the phone on the LAN and runs `adb tcpip 5555`. Port 5555 then stays up, VPN or not, until the next
// restart. The window opens for 90 s at every boot, and for 5 min from Settings → Device → "Open adb for
// recovery" (PIN). It ends early once 5555 is listening, and always puts the VPN back as it was.
// Needs device owner (always-on VPN) and WRITE_SECURE_SETTINGS (wireless debugging), like AdbKeeper.
object AdbRecovery {
    const val BOOT_SECONDS = 90
    const val BUTTON_SECONDS = 300
    const val ACTION_END = "com.bowser.orbit.ADB_WINDOW_END"
    private const val TAG = "Orbit"

    // Device-protected storage: readable at boot before the phone is unlocked
    private fun prefs(c: Context) = c.createDeviceProtectedStorageContext()
        .getSharedPreferences("adb_recovery", Context.MODE_PRIVATE)

    fun until(c: Context) = prefs(c).getLong("until", 0L)
    fun isOpen(c: Context) = until(c) > System.currentTimeMillis()
    // The VPN was taken off and not put back yet (also true if the app died mid-window)
    private fun paused(c: Context) = prefs(c).contains("vpnPkg")

    private fun dpm(c: Context) = c.getSystemService(DevicePolicyManager::class.java)
    private fun canWrite(c: Context) =
        c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    // LOCKED_BOOT_COMPLETED and BOOT_COMPLETED both land here: one window per boot
    fun onBoot(c: Context) {
        if (!Appliance.isOwner(c) || !canWrite(c)) return
        val boot = android.provider.Settings.Global.getInt(
            c.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
        if (prefs(c).getInt("boot", -2) == boot) {
            if (isOpen(c)) startWatcher(c)  // second broadcast of this boot: make sure the watcher runs
            return
        }
        prefs(c).edit().putInt("boot", boot).commit()
        open(c, BOOT_SECONDS, "boot")
    }

    // Null when the window is open, otherwise why not
    fun open(c: Context, seconds: Int, why: String): String? {
        if (!Appliance.isOwner(c)) return "Bowser isn't this phone's device owner."
        if (!canWrite(c)) return "Bowser needs WRITE_SECURE_SETTINGS (granted once over adb)."
        val dpm = dpm(c) ?: return "No device policy service."
        val admin = Appliance.admin(c)
        val p = prefs(c)
        if (!paused(c)) {
            p.edit().putString("vpnPkg", dpm.getAlwaysOnVpnPackage(admin) ?: "")
                .putBoolean("lockdown", dpm.isAlwaysOnVpnLockdownEnabled(admin)).commit()
        }
        val end = maxOf(System.currentTimeMillis() + seconds * 1000L, until(c))
        p.edit().putLong("until", end).putString("why", why).commit()
        pauseVpn(c)
        Appliance.keepAdb(c)
        alarm(c, end + 15_000)  // backstop: puts the VPN back even if the watcher dies
        Log.i(TAG, "adb recovery window open ($why, ${seconds}s)")
        startWatcher(c)
        return null
    }

    fun pauseVpn(c: Context) {
        val dpm = dpm(c) ?: return
        val admin = Appliance.admin(c)
        try {
            dpm.setAlwaysOnVpnPackage(admin, null, false)
        } catch (e: Exception) {
            Log.w(TAG, "adb recovery: couldn't take always-on VPN off", e)
        }
        Appliance.tailscaleRestrictions(c, dpm, admin, forceOn = false)
        tailscale(c, "DISCONNECT_VPN")
    }

    // Ends the window and puts the VPN back the way it was
    fun close(c: Context) {
        val p = prefs(c)
        if (paused(c) && Appliance.isOwner(c)) {
            val dpm = dpm(c)
            val admin = Appliance.admin(c)
            val pkg = p.getString("vpnPkg", "") ?: ""
            if (dpm != null && pkg.isNotEmpty()) {
                if (pkg == Appliance.TAILSCALE) Appliance.tailscaleRestrictions(c, dpm, admin, forceOn = true)
                try {
                    dpm.setAlwaysOnVpnPackage(admin, pkg, p.getBoolean("lockdown", false))
                } catch (e: Exception) {
                    Log.w(TAG, "adb recovery: couldn't put always-on VPN back", e)
                }
                if (pkg == Appliance.TAILSCALE) tailscale(c, "CONNECT_VPN")
            }
        }
        val boot = p.getInt("boot", -2)
        p.edit().clear().putInt("boot", boot).commit()
        Log.i(TAG, "adb recovery window closed, VPN back")
    }

    fun closeIfExpired(c: Context) {
        if (paused(c) && !isOpen(c)) close(c)
    }

    // Has someone run `adb tcpip 5555`? (adbd then listens on every interface, loopback too)
    fun tcpUp(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5555), 400); true }
    } catch (_: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    fun vpnUp(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }

    @Suppress("DEPRECATION")
    fun wifiIp(c: Context): String? {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return null
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val ip = cm.getLinkProperties(n)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }
            if (ip != null) return ip.hostAddress
        }
        return null
    }

    fun tlsPort(c: Context) = prefs(c).getInt("tlsPort", 0)
    fun setTlsPort(c: Context, port: Int) = prefs(c).edit().putInt("tlsPort", port).apply()

    fun status(c: Context): String {
        val ip = wifiIp(c) ?: "(no Wi-Fi)"
        val tcp = tcpUp()
        if (isOpen(c)) {
            val left = (until(c) - System.currentTimeMillis()) / 1000
            val tls = tlsPort(c).let { if (it > 0) "$ip:$it" else "$ip (port: adb mdns services on the PowerEdge)" }
            return "Recovery window open, ${left}s left. Tailscale paused.\n" +
                "Wireless debugging: $tls\n" +
                "Port 5555: " + if (tcp) "up at $ip:5555" else "waiting for the PowerEdge to run adb tcpip 5555"
        }
        return if (tcp) "adb is reachable at $ip:5555 until the next restart." else ""
    }

    private fun tailscale(c: Context, action: String) {
        try {
            c.sendBroadcast(Intent("com.tailscale.ipn.$action")
                .setComponent(ComponentName(Appliance.TAILSCALE, "com.tailscale.ipn.IPNReceiver")))
        } catch (e: Exception) {
            Log.w(TAG, "adb recovery: Tailscale $action failed", e)
        }
    }

    private fun alarm(c: Context, at: Long) {
        try {
            val pi = PendingIntent.getBroadcast(c, 0,
                Intent(c, AdbKeeper::class.java).setAction(ACTION_END),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            c.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: Exception) {
            Log.w(TAG, "adb recovery: couldn't set the backstop alarm", e)
        }
    }

    private fun startWatcher(c: Context) {
        try {
            c.startForegroundService(Intent(c, AdbWindowService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "adb recovery: couldn't start the watcher (the alarm still ends the window)", e)
        }
    }
}

// Runs while the window is open: keeps Tailscale paused (it may try to come back by itself), finds the
// wireless-debugging port for the screen, and ends the window once 5555 is up or time runs out.
class AdbWindowService : Service() {
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel("adb_recovery", "adb recovery", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "adb_recovery")
            .setSmallIcon(applicationInfo.icon)
            .setContentTitle("adb recovery window open")
            .setContentText("Tailscale paused, wireless debugging on")
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(7, n)
        if (!running) {
            running = true
            Thread({ watch() }, "adb-recovery").start()
        }
        return START_NOT_STICKY
    }

    private fun watch() {
        val c = applicationContext
        var discovery: NsdManager.DiscoveryListener? = null
        val nsd = c.getSystemService(NsdManager::class.java)
        try {
            if (!AdbRecovery.tcpUp()) {
                // Off and on again so wireless debugging advertises itself afresh (an `adb tcpip` restart
                // of adbd leaves it on but silent)
                val cr = c.contentResolver
                android.provider.Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
                Thread.sleep(1500)
                android.provider.Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
                discovery = findTlsPort(c, nsd)
            }
            var lastKick = System.currentTimeMillis()
            while (AdbRecovery.isOpen(c)) {
                if (AdbRecovery.tcpUp()) {
                    Log.i("Orbit", "adb recovery: port 5555 is up")
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastKick > 10_000 && AdbRecovery.vpnUp(c)) {
                    AdbRecovery.pauseVpn(c)  // Tailscale came back on its own
                    lastKick = now
                }
                Thread.sleep(2000)
            }
        } catch (e: Exception) {
            Log.w("Orbit", "adb recovery watcher", e)
        } finally {
            try { if (discovery != null) nsd?.stopServiceDiscovery(discovery) } catch (_: Exception) {}
            AdbRecovery.close(c)
            running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // Our own wireless-debugging service, as the PowerEdge sees it over mDNS: just for the screen
    @Suppress("DEPRECATION")
    private fun findTlsPort(c: Context, nsd: NsdManager?): NsdManager.DiscoveryListener? {
        nsd ?: return null
        val me = AdbRecovery.wifiIp(c) ?: return null
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                try {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(s: NsdServiceInfo) {
                            if (s.host?.hostAddress == me) AdbRecovery.setTlsPort(c, s.port)
                        }
                        override fun onResolveFailed(s: NsdServiceInfo, error: Int) {}
                    })
                } catch (_: Exception) {}
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) {}
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
        }
        return try {
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            listener
        } catch (_: Exception) {
            null
        }
    }
}

// Settings → Device, under appliance mode (device owner + PIN set only)
@Composable
fun AdbRecoverySettings(settings: Settings) {
    val context = LocalContext.current
    if (!Appliance.isOwner(context) || settings.appliancePin.isBlank()) return
    var pin by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            status = withContext(Dispatchers.IO) { AdbRecovery.status(context) }
            delay(2000)
        }
    }
    Text(
        "adb recovery: pauses Tailscale and turns wireless debugging on for 5 minutes, so the PowerEdge " +
            "can reconnect (it runs adb tcpip 5555). Tailscale comes back by itself.",
        fontSize = 14.sp, color = Color.Gray
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(12); message = "" },
            singleLine = true, label = { Text("PIN") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
        )
        Button(onClick = {
            val bad = Appliance.tryPin(settings, pin)
            pin = ""
            message = bad ?: (AdbRecovery.open(context, AdbRecovery.BUTTON_SECONDS, "button") ?: "")
        }, enabled = pin.length >= 4) { Text("Open adb for recovery") }
    }
    if (status.isNotEmpty()) Text(status, fontSize = 16.sp)
    if (message.isNotEmpty()) Text(message, color = Accent, fontSize = 14.sp)
}
