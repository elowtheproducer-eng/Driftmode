package com.driftmode.assist

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Counter-steer only: turns thumb input into what you meant, without adding lag to deliberate moves.
 *
 * TAPS -> steady lock ([process]):
 *  - Rising / held stick is followed at [AssistTuning.csAttackRate] (fast; only spike edges are rounded).
 *  - Partial lift (stick still off centre) follows down at [AssistTuning.csReleaseRate]: no hold, no delay.
 *  - Stick dropping to centre *between taps* is not treated as letting go for [AssistTuning.csTapGapMs]:
 *    the wheel sits at a level between your tap peak and your tap duty (how long the stick is on vs off),
 *    set by [AssistTuning.csTapLevel]. Tap faster or longer -> more lock; tap softer -> less.
 *  - If no new tap comes within the gap, the intent drops to 0 and [CsIdleDecay] takes over (hold, then
 *    self-centre), using the wheel position from just before.
 *
 * OVER-INPUT GUARD ([guard]): no damping. Your counter-steer passes untouched until the car actually starts
 * snapping back (slip angle collapsing). Then counter-steer is capped at what the slide will need
 * [AssistTuning.csLookaheadMs] from now (csNeedGain x predicted slip angle). A strong full-stick hold longer than
 * [AssistTuning.csTransitionMs] releases the cap, so deliberate switchbacks still go through.
 *
 * Pure Kotlin, zero allocation.
 */
class CsIntent {
    companion object {
        const val CENTRE_MARGIN = 0.04f   // between-taps zone sits this far above the idle-decay threshold
        const val MIN_CENTRE = 0.08f
        const val TAP_SETTLE = 0.5f       // share of the lift response used to settle between taps
        const val DUTY_N = 64             // ~256 ms at 250 Hz
        const val PEAK_DECAY_PER_S = 1.2f
        const val SNAP_RATE = 0.40f       // rad/s of slip angle closing that counts as snapping back
        const val CAP_MARGIN = 0.10f
        const val CAP_DOWN_PER_S = 25f
        const val CAP_UP_PER_S = 4f
        const val TRANSITION_STICK = 0.88f
        const val GROW_START = 0.20f      // rad/s of slip angle opening where the catch starts coming in
        const val GROW_SPAN = 0.60f
        const val DEEP_START = 0.50f      // ~29 deg: deep slide, full catch from here + DEEP_SPAN
        const val DEEP_SPAN = 0.30f
        const val GATE_UP_PER_S = 30f
        const val GATE_DOWN_PER_S = 2.5f
    }

    var intent = 0f; private set
    var tapHolding = false; private set
    /** Current counter-steer ceiling from the guard (1 = no limit). */
    var cap = 1f; private set
    var guardActive = false; private set
    /** 0..1 multiplier on the assist's own counter-steer term (catch-only gate). */
    var catchGate = 1f; private set

    private var peak = 0f
    private var gapT = 0f
    private val duty = FloatArray(DUTY_N)
    private var dutyI = 0
    private var dutySum = 0f
    private var strongT = 0f

    fun reset() {
        intent = 0f; tapHolding = false; cap = 1f; guardActive = false; catchGate = 1f
        peak = 0f; gapT = 0f; duty.fill(0f); dutyI = 0; dutySum = 0f; strongT = 0f
    }

    /** @param stick deadzoned raw stick, -1..1. Returns the intended stick. */
    fun process(stick: Float, dtSec: Float, t: AssistTuning): Float {
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.004f
        val x = if (stick.isFinite()) stick.coerceIn(-1f, 1f) else 0f
        val a = abs(x)

        dutySum -= duty[dutyI]; duty[dutyI] = a; dutySum += a; dutyI = (dutyI + 1) % DUTY_N
        strongT = if (a > TRANSITION_STICK) strongT + dt else 0f

        if (!t.csTapSmart) {
            intent = x; tapHolding = false; peak = a; gapT = 0f
            return intent
        }
        val attack = t.csAttackRate.coerceIn(2f, 80f) * dt
        val release = t.csReleaseRate.coerceIn(0.5f, 30f) * dt
        peak = max(a, peak - PEAK_DECAY_PER_S * dt)

        // "between taps" uses the same centre as idle decay (+ margin), so a stick eased to a small
        // value is followed down instead of being held as a tap gap and then stranded.
        val centre = max(t.csCentreThreshold.coerceIn(0.02f, 0.4f) + CENTRE_MARGIN, MIN_CENTRE)
        val opposite = intent != 0f && x * intent < 0f && a > centre
        if (opposite || a >= abs(intent)) {
            // pushing (or reversing): follow quickly, only the very edge of a spike is rounded
            intent += (x - intent).coerceIn(-attack, attack)
            if (opposite) peak = a
            gapT = 0f; tapHolding = false
        } else if (a >= centre) {
            // partial lift: you meant less, follow down without hold
            intent += (x - intent).coerceIn(-release, release)
            gapT = 0f; tapHolding = false
        } else {
            // back at centre: between taps, or really letting go?
            gapT += dt
            if (gapT * 1000f < t.csTapGapMs.coerceIn(0, 600)) {
                tapHolding = true
                val dutyMean = dutySum / DUTY_N
                val lvl = t.csTapLevel.coerceIn(0f, 1f)
                val target = min(abs(intent), lvl * peak + (1f - lvl) * dutyMean)
                val side = if (intent >= 0f) 1f else -1f
                intent += (side * target - intent).coerceIn(-release * TAP_SETTLE, release * TAP_SETTLE)
            } else {
                // no more taps: hand over to idle decay (it remembers the last 100 ms)
                tapHolding = false
                intent = x
                peak = a
            }
        }
        return intent
    }

    /**
     * Catch-only gate for the assist's own counter-steer (kff x beta). A stable drift gets only
     * [AssistTuning.csCatchBase] of it; the full term comes in when the slide is growing
     * (slip angle opening) or already deep. Returns the 0..1 multiplier.
     */
    fun catchGate(beta: Float, betaDot: Float, engaged: Boolean, dtSec: Float, t: AssistTuning): Float {
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.004f
        val base = t.csCatchBase.coerceIn(0f, 1f)
        var danger = 0f
        if (engaged && beta.isFinite() && betaDot.isFinite()) {
            val sgn = if (beta >= 0f) 1f else -1f
            val sens = t.csCatchSens.coerceIn(0.5f, 3f)
            val growing = ((betaDot * sgn - GROW_START / sens) / GROW_SPAN).coerceIn(0f, 1f)
            val deep = ((abs(beta) - DEEP_START / sens) / DEEP_SPAN).coerceIn(0f, 1f)
            danger = max(growing, deep)
        }
        val target = base + (1f - base) * danger
        catchGate = if (target > catchGate) min(target, catchGate + GATE_UP_PER_S * dt)
        else max(target, catchGate - GATE_DOWN_PER_S * dt)
        return catchGate
    }

    /**
     * Caps counter-steer when it is more than the slide needs. [u] is the final wheel value,
     * beta / betaDot in rad and rad/s (beta > 0: counter-steer is +). Returns the limited value.
     */
    fun guard(u: Float, beta: Float, betaDot: Float, engaged: Boolean, dtSec: Float, t: AssistTuning): Float {
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.004f
        val g = t.csOverGuard.coerceIn(0f, 1f)
        val sgn = if (beta >= 0f) 1f else -1f
        var capTarget = 1f
        if (engaged && g > 0f && beta.isFinite() && betaDot.isFinite()) {
            val closing = -betaDot * sgn                  // > 0: slip angle shrinking
            val deliberate = strongT * 1000f >= t.csTransitionMs.coerceIn(30, 800)
            if (closing > SNAP_RATE && !deliberate) {
                val ahead = (beta + betaDot * t.csLookaheadMs.coerceIn(0, 600) / 1000f) * sgn
                val need = t.csNeedGain.coerceIn(0.3f, 3f) * max(0f, ahead) + CAP_MARGIN
                capTarget = need.coerceIn(0f, 1f)
            }
        }
        cap = if (capTarget < cap) max(capTarget, cap - CAP_DOWN_PER_S * dt) else min(capTarget, cap + CAP_UP_PER_S * dt)
        val capEff = 1f - g * (1f - cap)
        val counter = u * sgn
        guardActive = engaged && counter > capEff
        return if (guardActive) sgn * capEff else u
    }
}
