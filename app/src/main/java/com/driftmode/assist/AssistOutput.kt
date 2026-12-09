package com.driftmode.assist

import com.driftmode.input.DriftEngine
import com.driftmode.settings.DriftTuning
import kotlin.math.abs
import kotlin.math.sign

/** Shared stick/output helpers so Assist mode matches the hold-wheel path's deadzone and trim. */
object AssistOutput {
    /** Same rescale-beyond-deadzone as DriftEngine. Returns -1..1; exactly 0 inside the deadzone. */
    fun applyDeadzone(rawStick: Float, deadzone: Float): Float {
        val stick = if (rawStick.isFinite()) rawStick.coerceIn(-1f, 1f) else 0f
        val dz = deadzone.coerceIn(0.0f, 0.95f)
        val a = abs(stick)
        if (a <= dz) return 0f
        val norm = ((a - dz) / (1f - dz)).coerceIn(0f, 1f)
        return norm * sign(stick)
    }

    /**
     * Wheel-equivalent value (-1..1) to the Xbox stick value: output curve, inner deadzone lift,
     * outputScale and invertOutput. Identical to what DriftEngine does to its wheel value.
     */
    fun trim(wheel: Float, tuning: DriftTuning): Float {
        val w = if (wheel.isFinite()) wheel.coerceIn(-1f, 1f) else 0f
        val curved = mapCurve(w, tuning.outputCurveGamma, tuning.outputInnerDeadzone)
        val scaled = (curved * tuning.outputScale.coerceIn(0.25f, 1.5f)).coerceIn(-1f, 1f)
        return when {
            scaled == 0f -> 0f
            tuning.invertOutput -> -scaled
            else -> scaled
        }
    }

    // DriftEngine.mapOutput is stateless; one shared instance keeps the input thread allocation-free.
    private val curveEngine = DriftEngine()

    private fun mapCurve(wheel: Float, gamma: Float, innerDeadzone: Float): Float =
        curveEngine.mapOutput(wheel, gamma, innerDeadzone)
}
