package com.driftmode.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Closed-loop checks against a simple single-track slide model (see BicyclePlant) with 40 ms of loop
 * delay and noisy 100 Hz telemetry. Tests the Car Director latched-target model and self-damping.
 */
class AssistSimulationTest {
    private val defaults = AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f)

    private fun win(r: SimResult, fromS: Float, toS: Float): Pair<Int, Int> =
        Pair((fromS / r.dt).toInt(), minOf((toS / r.dt).toInt(), r.betaTrace.size))

    @Test
    fun heldAngle_latchesTargetAndHoldsHandsOffWithoutSustainedOscillation() {
        // Deflect stick left (-0.6) for 0.6s to dial in angle, then release to center (0.0)
        val stickAt = { t: Float -> if (t < 0.6f) -0.6f else 0f }
        for (seed in longArrayOf(1L, 7L, 42L)) {
            val plant = BicyclePlant(beta = 0.4f, yawRate = -0.3f)
            val r = AssistSim.run(plant, defaults, stickAt, 14f, seed = seed)
            val (a, b) = win(r, 12f, 14f)
            val (a0, b0) = win(r, 4f, 6f)
            val p2pOut = AssistSim.peakToPeak(r.outTrace, a, b)
            val p2pBeta = AssistSim.peakToPeak(r.betaTrace, a, b)
            val meanBeta = AssistSim.mean(r.betaTrace, a, b)
            val earlyP2p = AssistSim.peakToPeak(r.betaTrace, a0, b0)
            assertTrue("seed $seed: steering p2p over the last 2 s = $p2pOut", p2pOut < 0.25f)
            assertTrue("seed $seed: beta p2p = $p2pBeta", p2pBeta < 0.12f)
            assertTrue("seed $seed: beta p2p must decay ($earlyP2p -> $p2pBeta)", p2pBeta <= earlyP2p + 0.02f)
            assertTrue("seed $seed: car should still be holding positive drift angle hands-off, got $meanBeta", meanBeta > 0.25f)
        }
    }

    @Test
    fun heldAngle_mirrorImageForTheOtherDirection() {
        val stickAt = { t: Float -> if (t < 0.6f) 0.6f else 0f }
        val plant = BicyclePlant(beta = -0.4f, yawRate = 0.3f)
        val r = AssistSim.run(plant, defaults, stickAt, 14f)
        val (a, b) = win(r, 12f, 14f)
        assertTrue("expected negative held drift angle, got ${AssistSim.mean(r.betaTrace, a, b)}", AssistSim.mean(r.betaTrace, a, b) < -0.25f)
        assertTrue(AssistSim.peakToPeak(r.outTrace, a, b) < 0.25f)
    }

    @Test
    fun withoutAssistTheSameSituationSpinsOut() {
        val plant = BicyclePlant(beta = 0.4f, yawRate = -0.3f)
        val off = defaults.copy(assistStrength = 0f)
        val r = AssistSim.run(plant, off, { -0.5f }, 6f)
        var maxAbs = 0f
        for (x in r.betaTrace) maxAbs = maxOf(maxAbs, abs(x))
        assertTrue("expected a spin without assist, max |beta| = $maxAbs", maxAbs > 1.2f)
    }

    @Test
    fun signErrorsAreDetected_invertedGainsDiverge() {
        val plant = BicyclePlant(beta = 0.3f, yawRate = -0.25f)
        val wrong = defaults.copy(kff = -0.9f, kp = -0.6f, kd = -0.08f)
        val r = AssistSim.run(plant, wrong, { -0.5f }, 6f)
        var maxAbs = 0f
        for (x in r.betaTrace) maxAbs = maxOf(maxAbs, abs(x))
        assertTrue("sim should flag the sign error, max |beta| = $maxAbs", maxAbs > 1.2f)
    }

    @Test
    fun oppositeStick_transitionsLatchedDriftToOtherSide() {
        val damped = defaults.copy(kp = 0.45f, kd = 0.14f)
        val stickAt = { t: Float ->
            when {
                t < 0.5f -> -0.6f  // dial in left drift (+beta)
                t < 6.0f -> 0f     // hold hands-off
                t < 6.8f -> 0.85f  // opposite swing to transition
                else -> 0f         // hold new right drift (-beta)
            }
        }
        val plant = BicyclePlant(beta = 0.35f, yawRate = -0.25f)
        val r = AssistSim.run(plant, damped, stickAt, 14f, seed = 7L)
        val before = AssistSim.mean(r.betaTrace, (4.5f / r.dt).toInt(), (5.5f / r.dt).toInt())
        val after = AssistSim.mean(r.betaTrace, (12f / r.dt).toInt(), (14f / r.dt).toInt())
        assertTrue("expected positive beta before transition, got $before", before > 0.2f)
        assertTrue("expected negative beta after transition, got $after", after < -0.2f)
    }

    @Test
    fun tapTapCountersteer_smoothsAndDoesNotFlipAcrossZero() {
        val stickAt = { t: Float ->
            when {
                t < 0.5f -> -0.6f
                t in 3.0f..4.2f -> if (((t * 1000).toInt() / 80) % 2 == 0) 0.45f else 0f
                else -> 0f
            }
        }
        val plant = BicyclePlant(beta = 0.4f, yawRate = -0.3f)
        val r = AssistSim.run(plant, defaults, stickAt, 8f, seed = 7L)
        val (a, b) = win(r, 3.0f, 4.5f)
        val meanBeta = AssistSim.mean(r.betaTrace, a, b)
        val p2pOut = AssistSim.peakToPeak(r.outTrace, a, b)
        assertTrue("short countersteer taps must not flip across 0, got meanBeta=$meanBeta", meanBeta > 0.15f)
        assertTrue("output should stay smooth during tap-tap countersteer, p2p=$p2pOut", p2pOut < 0.45f)
    }
}
