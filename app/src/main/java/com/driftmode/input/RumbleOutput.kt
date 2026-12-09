package com.driftmode.input

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.CombinedVibration
import android.os.SystemClock
import android.os.VibrationEffect
import android.view.InputDevice
import com.driftmode.settings.DriftSettings
import com.driftmode.util.Diag
import kotlin.math.max

/**
 * Plays the game's rumble on the physical controller. Reports arrive on a WebRTC thread; all
 * Android vibrator calls happen on one private handler thread, newest report wins.
 * Android only exposes the two main motors, so the trigger motors are not played.
 */
class RumbleOutput(@Suppress("unused") private val context: Context) {
    private val thread = HandlerThread("drift-rumble").apply { start() }
    private val handler = Handler(thread.looper)
    private val lock = Any()
    private val pending = VibrationReport()
    private var cachedDeviceId = -1
    private var lastL = -1
    private var lastR = -1
    private var lastApplyMs = 0L
    @Volatile private var released = false

    /** Called from any thread. */
    fun onReport(r: VibrationReport) {
        if (released) return
        synchronized(lock) { pending.copyFrom(r) }
        handler.removeCallbacksAndMessages(null)
        val delay = r.delayMs.coerceIn(0, 2000).toLong()
        handler.postDelayed({ applyPending() }, delay)
    }

    fun stop() {
        released = true
        handler.removeCallbacksAndMessages(null)
        handler.post {
            runCatching { findDevice()?.vibratorManager?.cancel() }
            thread.quitSafely()
        }
    }

    private fun applyPending() {
        if (released) return
        val tuning = DriftSettings.tuning
        val r = VibrationReport()
        synchronized(lock) { r.copyFrom(pending) }
        val dev = findDevice() ?: return
        val mgr = dev.vibratorManager
        val ids = mgr.vibratorIds
        if (ids.isEmpty()) return

        val strength = if (tuning.rumbleEnabled) tuning.rumbleStrength else 0f
        val l = VibrationParser.amplitude(r.left, strength)
        val rt = VibrationParser.amplitude(r.right, strength)
        if (l == 0 && rt == 0) {
            if (lastL != 0 || lastR != 0) mgr.cancel()
            lastL = 0; lastR = 0
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (l == lastL && rt == lastR && now - lastApplyMs < 40L) return // identical update, skip the IPC
        lastL = l; lastR = rt; lastApplyMs = now

        val ms = VibrationParser.effectMs(r.durationMs).toLong()
        try {
            val b = CombinedVibration.startParallel()
            if (ids.size >= 2) {
                if (l > 0) b.addVibrator(ids[0], VibrationEffect.createOneShot(ms, l))
                if (rt > 0) b.addVibrator(ids[1], VibrationEffect.createOneShot(ms, rt))
            } else {
                b.addVibrator(ids[0], VibrationEffect.createOneShot(ms, max(l, rt)))
            }
            mgr.vibrate(b.combine())
        } catch (e: Exception) {
            Diag.log("Rumble failed: ${e.message}")
        }
    }

    private fun findDevice(): InputDevice? {
        if (cachedDeviceId != -1) {
            val d = InputDevice.getDevice(cachedDeviceId)
            if (d != null && d.vibratorManager.vibratorIds.isNotEmpty()) return d
            cachedDeviceId = -1
        }
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            val src = d.sources
            val pad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (pad && d.vibratorManager.vibratorIds.isNotEmpty()) {
                cachedDeviceId = id
                return d
            }
        }
        return null
    }
}
