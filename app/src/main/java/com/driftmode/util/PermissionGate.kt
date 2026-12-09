package com.driftmode.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Runtime permissions the app asks for when it starts.
 *
 * Plain UDP/TCP sockets (the Forza "Data Out" receiver, the Xbox stream) only need INTERNET, which Android
 * grants at install time, so nothing here is what makes packets arrive. These are the runtime permissions
 * that do exist for this kind of app and that Android may gate local-network / Wi-Fi access behind:
 *
 *  - NEARBY_WIFI_DEVICES (Android 13+): Wi-Fi / hotspot related access without needing location.
 *    On Android 16 it is also the permission that decides local-network access for apps that opt in to the
 *    local-network restrictions.
 *
 * Deliberately NOT requested:
 *  - ACCESS_LOCAL_NETWORK: Android 17 only enforces it for apps whose targetSdk is 37+, and Android's own docs
 *    say not to request it before the app targets 37. When targetSdk is raised to 37, add it to [requiredFor]
 *    (with an SDK_INT >= 37 check) and declare it in the manifest.
 *  - Location, camera, microphone, Bluetooth, notifications: nothing in the app uses them.
 *
 * Kept free of Android calls in [requiredFor] / [missing] (sdk, isGranted) so it can be unit tested.
 */
object PermissionGate {
    const val NEARBY_WIFI_DEVICES = "android.permission.NEARBY_WIFI_DEVICES"

    /** Runtime permissions worth asking for on a device running API level [sdk]. */
    fun requiredFor(sdk: Int): List<String> {
        val out = ArrayList<String>()
        if (sdk >= 33) out.add(NEARBY_WIFI_DEVICES)
        return out
    }

    /** The subset of [requiredFor] that [isGranted] says is not granted yet. */
    fun missing(sdk: Int, isGranted: (String) -> Boolean): List<String> =
        requiredFor(sdk).filter { !isGranted(it) }

    /** Permissions to ask for right now on this device; empty when everything is already granted. */
    fun missing(context: Context): Array<String> =
        missing(Build.VERSION.SDK_INT) { perm ->
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
}
