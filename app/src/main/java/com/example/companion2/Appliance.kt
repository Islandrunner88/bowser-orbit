package com.example.companion2

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.UserManager
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import java.security.MessageDigest
import java.security.SecureRandom

// Bowser fork: true appliance mode (Orbit's docs/TRUE_APPLIANCE.md, built). Bowser is the phone's
// device owner, set once from a computer while the phone has no accounts:
//   adb shell dpm set-device-owner com.bowser.orbit/com.example.companion2.BowserAdmin
// Never from the app. As owner it pins itself silently, is the home screen, skips the lock screen,
// grants itself camera/mic/location, and blocks USB file transfer, safe boot and factory reset.
// USB debugging keeps working (deploy_phone.sh needs it). Leaving needs the PIN.
class BowserAdmin : DeviceAdminReceiver()

// Keeps adb reachable after a restart: Android turns wireless debugging off when the phone boots,
// and with no working USB that would lock deploy_phone.sh out. Runs at boot, before the phone is
// unlocked too (direct boot). Needs WRITE_SECURE_SETTINGS, which only adb can give, once:
//   adb shell pm grant com.bowser.orbit android.permission.WRITE_SECURE_SETTINGS
class AdbKeeper : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AdbRecovery.ACTION_END) {  // backstop alarm of the adb recovery window
            AdbRecovery.closeIfExpired(context)
            return
        }
        Appliance.keepAdb(context)
        AdbRecovery.onBoot(context)  // 90 s with Tailscale paused so the PowerEdge can run adb tcpip 5555
    }
}

object Appliance {
    private val RESTRICTIONS = listOf(
        UserManager.DISALLOW_USB_FILE_TRANSFER,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_FACTORY_RESET
    )
    private val PERMISSIONS = listOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    fun admin(context: Context) = ComponentName(context, BowserAdmin::class.java)
    private fun dpm(context: Context) = context.getSystemService(DevicePolicyManager::class.java)
    fun isOwner(context: Context) = dpm(context)?.isDeviceOwnerApp(context.packageName) == true

    // Called when the app comes to the front. Does nothing unless Bowser is device owner and
    // appliance mode is on; then (re)applies everything and pins without Android's "App pinned" message.
    fun apply(activity: Activity, settings: Settings) {
        AdbRecovery.closeIfExpired(activity)
        if (!isOwner(activity) || !settings.applianceOn) return
        val dpm = dpm(activity) ?: return
        val admin = admin(activity)
        try {
            // Tailscale may open on top (its login and status screens; Back returns to Bowser)
            dpm.setLockTaskPackages(admin, arrayOf(activity.packageName, TAILSCALE))
            // No home, recents, notifications or status info; the power menu stays (restart / power off)
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS)
            dpm.setKeyguardDisabled(admin, true)
            RESTRICTIONS.forEach { dpm.addUserRestriction(admin, it) }
            PERMISSIONS.forEach {
                dpm.setPermissionGrantState(admin, activity.packageName, it,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }
            val home = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, home, ComponentName(activity, MainActivity::class.java))
            if (!AdbRecovery.isOpen(activity)) tailscale(activity, dpm, admin)  // not while adb recovery has it paused
            keepAdb(activity)
            val state = activity.getSystemService(ActivityManager::class.java)?.lockTaskModeState
            if (state == ActivityManager.LOCK_TASK_MODE_NONE) activity.startLockTask()
        } catch (e: Exception) {
            Log.w("Orbit", "Appliance mode: couldn't apply", e)
        }
    }

    // Tailscale, the phone's only way home: its VPN always on (this also answers Android's VPN
    // question), kept switched on, named bowser-phone. Nothing secret here: logging in is done once
    // by hand with a one-time auth key.
    const val TAILSCALE = "com.tailscale.ipn"

    private fun tailscale(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        try {
            context.packageManager.getPackageInfo(TAILSCALE, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return
        }
        try {  // on its own, so a problem here never stops the pinning
            tailscaleRestrictions(context, dpm, admin, forceOn = true)
            // lockdown off: Tailscale only carries tailnet traffic, so blocking everything else
            // would also block the internet when there's no exit node
            if (dpm.getAlwaysOnVpnPackage(admin) != TAILSCALE) dpm.setAlwaysOnVpnPackage(admin, TAILSCALE, false)
        } catch (e: Exception) {
            Log.w("Orbit", "Appliance mode: Tailscale settings failed", e)
        }
    }

    // Tailscale's managed settings. forceOn = false only while the adb recovery window has the VPN paused.
    fun tailscaleRestrictions(context: Context, dpm: DevicePolicyManager, admin: ComponentName, forceOn: Boolean) {
        try {
            dpm.setApplicationRestrictions(admin, TAILSCALE, Bundle().apply {
                putString("Hostname", "bowser-phone")
                putBoolean("ForceEnabled", forceOn)
            })
        } catch (e: Exception) {
            Log.w("Orbit", "Appliance mode: Tailscale settings failed", e)
        }
    }

    // Only while Bowser is device owner and appliance mode is on (settings read in direct boot
    // aren't available, so this checks ownership only). Does nothing without the permission.
    fun keepAdb(context: Context) {
        if (!isOwner(context)) return
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val cr = context.contentResolver
            android.provider.Settings.Global.putInt(cr, android.provider.Settings.Global.ADB_ENABLED, 1)
            android.provider.Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        } catch (e: Exception) {
            Log.w("Orbit", "Couldn't keep wireless debugging on", e)
        }
    }

    // "Leave appliance mode": unpin and undo the above. Bowser stays device owner, so it can be
    // turned on again (and the server's wipe still works). giveUp = also stop being device owner
    // (getting it back then needs every account removed from the phone).
    fun leave(activity: Activity, settings: Settings, giveUp: Boolean) {
        settings.applianceOn = false
        val dpm = dpm(activity) ?: return
        val admin = admin(activity)
        try {
            activity.stopLockTask()
        } catch (e: Exception) {
            Log.w("Orbit", "Appliance mode: couldn't unpin", e)
        }
        if (!isOwner(activity)) return
        try {
            dpm.clearPackagePersistentPreferredActivities(admin, activity.packageName)
            RESTRICTIONS.forEach { dpm.clearUserRestriction(admin, it) }
            dpm.setKeyguardDisabled(admin, false)
            dpm.setLockTaskPackages(admin, arrayOf())
            if (giveUp) dpm.clearDeviceOwnerApp(activity.packageName)
        } catch (e: Exception) {
            Log.w("Orbit", "Appliance mode: couldn't leave", e)
        }
    }

    // The PIN is kept as salt:sha256(salt + pin), never as itself
    fun setPin(settings: Settings, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        settings.appliancePin = "$salt:${hash(salt, pin)}"
    }

    // Wrong guesses: after 5 in a row, a wait that doubles each time (30 s, 1 min, 2 min, ... up to
    // an hour). Kept in memory; a restart doesn't help much since the phone reopens Bowser at once.
    @Volatile private var wrong = 0
    @Volatile private var blockedUntil = 0L

    fun secondsBlocked(): Long = ((blockedUntil - System.currentTimeMillis()) / 1000).coerceAtLeast(0)

    // checkPin with the wrong-guess limit. Returns null if right, otherwise what to show.
    fun tryPin(settings: Settings, pin: String): String? {
        val wait = secondsBlocked()
        if (wait > 0) return "Too many wrong PINs. Try again in $wait s."
        if (checkPin(settings, pin)) {
            wrong = 0
            return null
        }
        wrong++
        if (wrong >= 5) {
            val seconds = (30L shl (wrong - 5).coerceAtMost(7)).coerceAtMost(3600)
            blockedUntil = System.currentTimeMillis() + seconds * 1000
            return "Wrong PIN. Wait $seconds s."
        }
        return "Wrong PIN."
    }

    fun checkPin(settings: Settings, pin: String): Boolean {
        val parts = settings.appliancePin.split(":")
        if (parts.size != 2) return false
        return MessageDigest.isEqual(hash(parts[0], pin).toByteArray(), parts[1].toByteArray())
    }

    // Remote wipe (the HUD's wipe_phone): only for the code whose hash is set here (Settings -> Device), and only
    // while Bowser is device owner. The code is bowser_phone.json's wipe_token on the PC (32+ characters).
    fun setWipeCode(settings: Settings, code: String) {
        settings.wipeCode = hash("", code.trim())
    }

    fun wipe(context: Context, settings: Settings, code: String): String {
        if (!isOwner(context)) return "Not wiped: Bowser isn't this phone's device owner."
        if (settings.wipeCode.isBlank()) return "Not wiped: no wipe code is set on the phone."
        if (code.trim().length < 32 ||
            !MessageDigest.isEqual(hash("", code.trim()).toByteArray(), settings.wipeCode.toByteArray())
        ) {
            Log.w("Orbit", "Wipe refused: wrong code")
            return "Not wiped: the code didn't match."
        }
        Log.w("Orbit", "Wiping the phone (remote wipe)")
        val dpm = dpm(context) ?: return "Not wiped: no device policy service."
        Thread {
            Thread.sleep(1500)  // let the answer go out first
            try {
                if (android.os.Build.VERSION.SDK_INT >= 34) dpm.wipeDevice(0) else @Suppress("DEPRECATION") dpm.wipeData(0)
            } catch (e: Exception) {
                Log.e("Orbit", "Wipe failed", e)
            }
        }.start()
        return "Wiping the phone now."
    }

    private fun hash(salt: String, pin: String) = MessageDigest.getInstance("SHA-256")
        .digest((salt + pin).toByteArray()).joinToString("") { "%02x".format(it) }
}

// Settings → Device: appliance mode (only shown when Bowser is device owner)
@Composable
fun TrueApplianceSettings(settings: Settings) {
    val context = LocalContext.current
    val activity = context as? Activity ?: return
    if (!Appliance.isOwner(context)) return
    var pin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var wipe by remember { mutableStateOf("") }
    val hasPin = settings.appliancePin.isNotBlank()
    val digits = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)

    Text(
        "Appliance mode: " + if (settings.applianceOn) "on (Bowser is this phone's device owner)" else "off",
        fontSize = 16.sp
    )
    if (!hasPin) {
        Text("Set a PIN first: it's needed to leave appliance mode.", color = Accent, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newPin, onValueChange = { newPin = it.filter(Char::isDigit).take(12) },
                singleLine = true, label = { Text("New PIN (4+ digits)") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = digits
            )
            Button(onClick = {
                Appliance.setPin(settings, newPin); newPin = ""; message = "PIN set."
            }, enabled = newPin.length >= 4) { Text("Set PIN") }
        }
    } else if (settings.applianceOn) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(12); message = "" },
                singleLine = true, label = { Text("PIN") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = digits
            )
            OutlinedButton(onClick = {
                val bad = Appliance.tryPin(settings, pin)
                if (bad == null) Appliance.leave(activity, settings, giveUp = false) else message = bad
                pin = ""
            }) { Text("Leave appliance mode") }
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                settings.applianceOn = true; Appliance.apply(activity, settings); message = ""
            }) { Text("Turn appliance mode back on") }
            OutlinedTextField(
                value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(12); message = "" },
                singleLine = true, label = { Text("PIN") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = digits
            )
            OutlinedButton(onClick = {
                val bad = Appliance.tryPin(settings, pin)
                if (bad == null) {
                    Appliance.leave(activity, settings, giveUp = true); message = "Bowser is no longer device owner."
                } else message = bad
                pin = ""
            }) { Text("Stop being device owner") }
        }
    }
    if (message.isNotEmpty()) Text(message, color = if (message.startsWith("PIN set")) Color.Gray else Accent, fontSize = 14.sp)
    AdbRecoverySettings(settings)  // "Open adb for recovery" (AdbRecovery.kt)
    // Bowser fork: remote wipe code (the PC's wipe_token). Settings are behind the PIN, so only Ryan sets it.
    Text(
        "Remote wipe: " + if (settings.wipeCode.isBlank()) "off (no code)" else "on (the HUD can wipe this phone after Ryan's Yes)",
        fontSize = 16.sp
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = wipe, onValueChange = { wipe = it.trim().take(200) },
            singleLine = true, label = { Text("Wipe code (wipe_token)") },
            visualTransformation = PasswordVisualTransformation()
        )
        Button(onClick = { Appliance.setWipeCode(settings, wipe); wipe = ""; message = "Wipe code set." },
            enabled = wipe.length >= 32) { Text("Set") }
    }
}

// Bowser fork: the settings screen (and the setup screens) ask for the PIN once one is set, so nobody
// who picks the phone up can change Bowser's address or token. No PIN yet = open, to set one.
@Composable
fun PinGate(settings: Settings, onUnlock: () -> Unit, onCancel: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    androidx.compose.foundation.layout.Box(
        androidx.compose.ui.Modifier.fillMaxSize().background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Settings are locked", fontSize = 22.sp, color = Color.White)
            OutlinedTextField(
                value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(12); message = "" },
                singleLine = true, label = { Text("Bowser PIN") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onCancel) { Text("Back") }
                Button(onClick = {
                    val bad = Appliance.tryPin(settings, pin)
                    pin = ""
                    if (bad == null) onUnlock() else message = bad
                }, enabled = pin.length >= 4) { Text("Unlock") }
            }
            if (message.isNotEmpty()) Text(message, color = Accent, fontSize = 14.sp)
        }
    }
}
