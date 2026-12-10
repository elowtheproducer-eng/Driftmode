package com.driftmode.assist

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow

/**
 * Turns thumbstick taps into glides without making deliberate flicks slow. Always on in Assist mode.
 *
 * One Euro filter, a small hysteresis band, a generous slew limit, and a flick bypass.
 * The derivative fed to the One Euro cutoff is expressed in percent of full deflection per second,
 * so beta of 0.03 raises the cutoff by roughly 3 Hz at 100 %/s (small slow moves stay near
 * 10 to 40 ms of added latency, taps stay heavily smoothed).
 *
 * Bypass: a move that is both fast (above [FLICK_VEL] units/s) and large (more than
 * [FLICK_MIN_DELTA] away from the current output) is passed through unfiltered for [BYPASS_S].
 * The size gate is what separates a deliberate flick from a small, fast tap spike.
 *
 * Pure Kotlin, zero allocation per call.
 */
class StickShaper {
    companion object {
        const val BETA = 0.03f
        const val D_CUTOFF_HZ = 1.0f
        const val HYSTERESIS = 0.015f
        const val SLEW_PER_SEC = 12f
        const val FLICK_VEL = 6f
        const val FLICK_MIN_DELTA = 0.25f
        const val BYPASS_S = 0.08f

        private const val TWO_PI = (2.0 * PI).toFloat()

        /** Smoothness 0..1 -> One Euro min cutoff in Hz: 0% = 8 Hz, 50% = 1.5 Hz, 100% = 0.6 Hz. */
        fun minCutoffHz(smoothness: Float): Float {
            val s = if (smoothness.isFinite()) smoothness.coerceIn(0f, 1f) else 0.5f
            return if (s <= 0.5f) {
                1.5f * (8f / 1.5f).pow((0.5f - s) / 0.5f)
            } else {
                1.5f * (0.6f / 1.5f).pow((s - 0.5f) / 0.5f)
            }
        }

        private fun alpha(dt: Float, cutoffHz: Float): Float {
            val tau = 1f / (TWO_PI * cutoffHz)
            return dt / (dt + tau)
        }
    }

    /** True only on the tick a flick was detected (used by AssistController's user override). */
    var flickThisTick: Boolean = false
        private set
    var output: Float = 0f
        private set

    private var initialized = false
    private var prevX = 0f
    private var xHat = 0f
    private var dxHat = 0f
    private var held = 0f      // after hysteresis
    private var bypassLeft = 0f

    fun reset(startValue: Float = 0f) {
        val v = if (startValue.isFinite()) startValue.coerceIn(-1f, 1f) else 0f
        initialized = true
        prevX = v
        xHat = v
        dxHat = 0f
        held = v
        output = v
        bypassLeft = 0f
        flickThisTick = false
    }

    /** [x] is the stick after deadzone, -1..1. Returns the shaped stick. */
    fun process(x: Float, dtSec: Float, smoothness: Float): Float {
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0005f, 0.05f) else 0.004f
        val xin = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        if (!initialized) reset(xin)

        val vel = (xin - prevX) / dt
        prevX = xin

        val flick = abs(vel) > FLICK_VEL && abs(xin - output) > FLICK_MIN_DELTA
        // Letting go of the stick (springing back toward centre on the same side) is not a deliberate
        // flick: it still bypasses the filter so release is quick, but it must not trigger the assist's
        // user override, which would drop assist authority right when a hands-off drift needs holding.
        val releasing = abs(xin) < abs(output) && xin * output >= 0f
        flickThisTick = flick && !releasing
        if (flick) bypassLeft = BYPASS_S

        if (bypassLeft > 0f) {
            bypassLeft -= dt
            // Follow the raw stick exactly and keep the filter in step so there is no snap-back after.
            xHat = xin
            dxHat = 0f
            held = xin
            output = xin
            return output
        }

        // One Euro filter
        val dx = vel * 100f // percent of full deflection per second
        dxHat += alpha(dt, D_CUTOFF_HZ) * (dx - dxHat)
        val cutoff = minCutoffHz(smoothness) + BETA * abs(dxHat)
        xHat += alpha(dt, cutoff) * (xin - xHat)

        // Hysteresis band around the held value; a small dead patch at exact centre
        if (abs(xHat) < HYSTERESIS) {
            held = 0f
        } else if (abs(xHat - held) >= HYSTERESIS) {
            held = xHat
        }

        // Generous slew limit: flicks stay quick, tap spikes become short glides
        val maxStep = SLEW_PER_SEC * dt
        val d = held - output
        output += d.coerceIn(-maxStep, maxStep)
        return output
    }
}
