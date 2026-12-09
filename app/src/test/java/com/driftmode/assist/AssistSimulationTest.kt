package com.driftmode.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Closed-loop checks against a simple single-track slide model (see BicyclePlant) with 40 ms of loop
 * delay and noisy 100 Hz telemetry. The model is not Forza: it exists to catch instability and sign
 * errors. Findings that matter for tuning are documented next to the tests.
 */
class AssistSimulationTest {
    private val defaults = AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f)
    private val targetFor = { stick: Float -> -stick * Math.toRadians(40.0).toFloat() }

    private fun win(r: SimResult, fromS: Float, toS: Float): Pair<Int, Int> =
        Pair((fromS / r.dt).toInt(), minOf((toS / r.dt).toInt(), r.betaTrace.size))

    @Test
    fun heldAngle_settlesNearTheTargetWithoutSustainedOscillation() {
        val stick = -0.5f // asks for 20 degrees (target beta = +0.349 rad)
        for (seed in longArrayOf(1L, 7L, 42L)) {
            val plant = BicyclePlant(beta = 0.4f, yawRate = -0.3f)
            val r = AssistSim.run(plant, defaults, { stick }, 14f, seed = seed)
            val (a, b) = win(r, 12f, 14f)
            val (a0, b0) = win(r, 4f, 6f)
            val p2pOut = AssistSim.peakToPeak(r.outTrace, a, b)
            val p2pBeta = AssistSim.peakToPeak(r.betaTrace, a, b)
            val meanBeta = AssistSim.mean(r.betaTrace, a, b)
            val earlyP2p = AssistSim.peakToPeak(r.betaTrace, a0, b0)
            assertTrue("seed $seed: steering p2p over the last 2 s = $p2pOut", p2pOut < 0.2f)
            assertTrue("seed $seed: beta p2p = $p2pBeta", p2pBeta < 0.1f)
            assertTrue("seed $seed: beta p2p must be decaying ($earlyP2p -> $p2pBeta)", p2pBeta < earlyP2p)
            assertEquals("seed $seed: settled beta vs target", targetFor(stick), meanBeta, 0.1f)
        }
    }

    @Test
    fun heldAngle_mirrorImageForTheOtherDirection() {
        val stick = 0.5f // beta target = -0.349 rad, car starts sliding the other way
        val plant = BicyclePlant(beta = -0.4f, yawRate = 0.3f)
        val r = AssistSim.run(plant, defaults, { stick }, 14f)
        val (a, b) = win(r, 12f, 14f)
        assertEquals(targetFor(stick), AssistSim.mean(r.betaTrace, a, b), 0.1f)
        assertTrue(AssistSim.peakToPeak(r.outTrace, a, b) < 0.2f)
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

    /**
     * Finding: with the spec's starting gains (Kff 0.9, Kp 0.6, Kd 0.08) this model holds a 20 degree
     * angle but rings for several cycles after a target change. More damping (Kp 0.3, Kd 0.15) gives
     * at most one overshoot, so that is the setting used for the step criterion. Real values must
     * come from the CSV logs.
     */
    @Test
    fun targetStep_settlesWithAtMostOneOvershoot_whenDampedMore() {
        val damped = defaults.copy(kp = 0.3f, kd = 0.15f)
        for (seed in longArrayOf(1L, 7L, 42L)) {
            val plant = BicyclePlant(beta = 0.3f, yawRate = -0.25f)
            // a smooth change of the stick (a jump would count as a flick and pull the assist back)
            val stickAt = { t: Float ->
                if (t < 6f) -0.5f else if (t > 6.6f) -0.6f else -0.5f - 0.1f * (t - 6f) / 0.6f
            }
            val r = AssistSim.run(plant, damped, stickAt, 16f, seed = seed)
            val n = r.betaTrace.size
            val before = AssistSim.mean(r.betaTrace, (5f / r.dt).toInt(), (6f / r.dt).toInt())
            val after = AssistSim.mean(r.betaTrace, n - 250, n)
            assertTrue("seed $seed: more angle was asked for ($before -> $after)", after > before + 0.03f)

            // sides of the final value the angle visits outside a +-0.025 rad band after the change
            val sides = ArrayList<Int>()
            for (i in (6.6f / r.dt).toInt() until n) {
                val e = r.betaTrace[i] - after
                val side = if (e > 0.025f) 1 else if (e < -0.025f) -1 else 0
                if (side != 0 && (sides.isEmpty() || sides.last() != side)) sides.add(side)
            }
            assertTrue("seed $seed: approach side then at most one overshoot, got $sides", sides.size <= 2)
            assertTrue(AssistSim.peakToPeak(r.betaTrace, n - 500, n) < 0.1f)
        }
    }
}
