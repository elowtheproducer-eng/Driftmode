package com.driftmode.assist

/** Lock-free, zero-allocation snapshot of the assist state for the Compose UI (one coherent tick). */
class AssistSnapshot {
    @JvmField var assistMode: Boolean = false
    @JvmField var rawStick: Float = 0f      // after deadzone, before shaping
    @JvmField var shaped: Float = 0f
    @JvmField var wheelOut: Float = 0f      // assist output, wheel-equivalent (before curve/scale/invert)
    @JvmField var xboxOut: Float = 0f       // what the Xbox receives
    @JvmField var weight: Float = 0f        // effective assist weight (engagement x strength x override)
    @JvmField var engagement: Float = 0f
    @JvmField var betaRad: Float = 0f
    @JvmField var betaDotRad: Float = 0f
    @JvmField var targetBetaRad: Float = 0f
    @JvmField var fresh: Boolean = false
    @JvmField var latched: Boolean = false
    @JvmField var packetDtSec: Float = 0f
    @JvmField var steerRatio: Float = 0f    // running estimate of (game Steer/127) / our output
}

/** Same pattern as DriftTelemetry: ring of preallocated buffers, one volatile swap per tick. */
class AssistTelemetry {
    private val buffers = arrayOf(AssistSnapshot(), AssistSnapshot(), AssistSnapshot())
    private var next = 1

    @Volatile
    var snapshot: AssistSnapshot = buffers[0]
        private set

    fun publish(
        assistMode: Boolean,
        rawStick: Float,
        shaped: Float,
        wheelOut: Float,
        xboxOut: Float,
        weight: Float,
        engagement: Float,
        betaRad: Float,
        betaDotRad: Float,
        targetBetaRad: Float,
        fresh: Boolean,
        latched: Boolean,
        packetDtSec: Float,
        steerRatio: Float
    ) {
        val s = buffers[next]
        next = (next + 1) % buffers.size
        s.assistMode = assistMode
        s.rawStick = rawStick
        s.shaped = shaped
        s.wheelOut = wheelOut
        s.xboxOut = xboxOut
        s.weight = weight
        s.engagement = engagement
        s.betaRad = betaRad
        s.betaDotRad = betaDotRad
        s.targetBetaRad = targetBetaRad
        s.fresh = fresh
        s.latched = latched
        s.packetDtSec = packetDtSec
        s.steerRatio = steerRatio
        snapshot = s
    }
}

/**
 * Debug-screen only (not used by the control law in v1): running estimate of the game's applied
 * steering (Steer/127) against our output. The real relationship is speed-dependent and nonlinear.
 */
class SteerEstimator {
    var ratio: Float = 0f
        private set

    fun reset() { ratio = 0f }

    fun update(ourOutput: Float, gameSteerRaw: Int, dtSec: Float) {
        if (!ourOutput.isFinite() || abs(ourOutput) < 0.25f) return
        val sample = (gameSteerRaw.coerceIn(-127, 127) / 127f) / ourOutput
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.004f
        val alpha = dt / (dt + 1f / (2f * Math.PI.toFloat() * 0.5f)) // 0.5 Hz low-pass
        ratio += alpha * (sample - ratio)
    }

    private fun abs(v: Float): Float = if (v < 0f) -v else v
}
