package com.driftmode.assist

import kotlin.math.abs
import kotlin.math.min

/**
 * Counter-steer only: what happens when you let go of the stick mid-drift.
 *
 * Like letting go of a real wheel: the steering does not snap to the assist's value, it stays where you
 * left it for [AssistTuning.csDecayDelayMs], then self-centres at [AssistTuning.csDecayRate]. The assist's
 * own counter-steer (kff x beta) is faded at the same time down to [AssistTuning.csAssistFloor] of
 * its normal size, so a released stick really does let the wheel come back toward centre.
 *
 * States: 0 = stick active, 1 = released & holding, 2 = decaying, 3 = re-grab (residual fading out
 * after you take the stick again, so there is no jump).
 *
 * The caller uses [stickTerm] in place of the shaped stick and multiplies the assist term by [assistScale].
 * Pure Kotlin, zero allocation.
 */
class CsIdleDecay {
    companion object {
        const val HYST = 0.04f            // release at < threshold, re-grab at > threshold + HYST
        const val REGAIN_PER_S = 6f       // assist share coming back once you take the stick again
        const val HIST = 24               // ~100 ms at 250 Hz: where the wheel was before a fast let-go
    }

    var state = 0; private set
    /** Held / decaying stick contribution while released (wheel units). */
    var residual = 0f; private set
    /** 0..1 multiplier on the assist's counter-steer term. */
    var assistScale = 1f; private set
    var stickTerm = 0f; private set

    private var timer = 0f
    private var lastTerm = 0f
    private val hist = FloatArray(HIST)
    private var histI = 0

    /** Wheel position just before the let-go: a thumb flicking off the stick reaches centre in a
     *  few ms, so the newest value is already near 0. Take the largest same-side value of the last 100 ms. */
    private fun releaseValue(): Float {
        var best = lastTerm
        for (v in hist) if (v * lastTerm >= 0f && abs(v) > abs(best)) best = v
        if (lastTerm == 0f) {
            best = 0f
            for (v in hist) if (abs(v) > abs(best)) best = v
        }
        return best
    }

    fun reset() {
        state = 0; residual = 0f; assistScale = 1f; stickTerm = 0f; timer = 0f; lastTerm = 0f
        hist.fill(0f); histI = 0
    }

    /**
     * @param stick deadzoned raw stick (-1..1), used to detect "hands off"
     * @param shaped shaped stick the controller would otherwise use
     * @param engaged true while the assist is latched on a drift (decay only matters mid-drift)
     */
    fun process(stick: Float, shaped: Float, engaged: Boolean, dtSec: Float, t: AssistTuning): Float {
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.004f
        val s = if (shaped.isFinite()) shaped else 0f
        if (!t.csDecayEnabled) {
            reset(); stickTerm = s; lastTerm = s
            return s
        }
        val thr = t.csCentreThreshold.coerceIn(0.02f, 0.4f)
        val a = abs(if (stick.isFinite()) stick else 0f)
        val centred = a < thr
        val grabbed = a > thr + HYST

        when (state) {
            0 -> if (centred && engaged) {
                // let go: hold where the wheel (stick part) was
                state = 1; timer = 0f; residual = releaseValue()
            }
            1, 2 -> if (grabbed || !engaged) {
                state = 3
            }
            3 -> if (centred && engaged) {
                state = 1; timer = 0f; residual = releaseValue()
            }
        }

        when (state) {
            0 -> {
                assistScale = toward(assistScale, 1f, REGAIN_PER_S * dt)
                stickTerm = s
            }
            1 -> {
                timer += dt
                if (timer * 1000f >= t.csDecayDelayMs.coerceIn(0, 3000)) state = 2
                // the assist's own counter-steer starts fading the moment you let go, not after the hold
                assistScale = toward(assistScale, t.csAssistFloor.coerceIn(0f, 1f), t.csAssistDecayRate.coerceIn(0.05f, 12f) * dt)
                stickTerm = residual
            }
            2 -> {
                residual = decayToward0(residual, t.csDecayRate, t.csDecayCurve, dt)
                val floor = t.csAssistFloor.coerceIn(0f, 1f)
                assistScale = toward(assistScale, floor, t.csAssistDecayRate.coerceIn(0.05f, 12f) * dt)
                stickTerm = residual
            }
            else -> { // 3: re-grab, the fresh stick takes over, old residual fades out quickly
                val regrabS = t.csRegrabMs.coerceIn(0, 500) / 1000f
                residual = if (regrabS <= 0f) 0f else toward(residual, 0f, dt / regrabS)
                assistScale = toward(assistScale, 1f, REGAIN_PER_S * dt)
                stickTerm = if (residual * s > 0f) {
                    // same side: whichever is bigger, no double counting
                    if (abs(s) >= abs(residual)) s else residual
                } else {
                    (s + residual).coerceIn(-1f, 1f)
                }
                if (residual == 0f) state = 0
            }
        }
        lastTerm = stickTerm
        hist[histI] = stickTerm
        histI = (histI + 1) % HIST
        return stickTerm
    }

    private fun toward(v: Float, target: Float, step: Float): Float =
        if (v < target) min(target, v + step) else maxOf(target, v - step)

    /** curve 0 = constant speed back to centre, 1 = fast at first and soft into centre. */
    private fun decayToward0(v: Float, rate: Float, curve: Float, dt: Float): Float {
        val r = rate.coerceIn(0.05f, 10f)
        val c = curve.coerceIn(0f, 1f)
        val m = abs(v)
        val step = r * dt * ((1f - c) + c * min(1f, m / 0.3f + 0.05f))
        return if (m <= step) 0f else v - step * (if (v > 0f) 1f else -1f)
    }
}
