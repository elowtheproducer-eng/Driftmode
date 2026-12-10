package com.driftmode.assist

import com.driftmode.telemetry.ForzaTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.tan

/** Drives AssistController with synthetic telemetry: 250 Hz loop ticks, a packet every 10 ms. */
private class Rig(var tuning: AssistTuning = AssistTuning(mode = AssistMode.ASSIST)) {
    val c = AssistController().also { it.reset(0f) }
    val t = ForzaTelemetry()
    var nowNs = 1_000_000_000L
    var seq = 0L
    var tsMs = 5000
    var sinceTick = 0
    val dt = 0.004f
    var vx = 0f
    var vz = 20f
    var raceOn = 1
    var speedOverride = -1f
    var out = 0f

    /** Slide at [betaDeg] degrees (travelling right of the nose when positive) at [speed] m/s. */
    fun slide(betaDeg: Float, speed: Float = 20f) {
        val b = Math.toRadians(betaDeg.toDouble())
        vz = (speed * Math.cos(b)).toFloat()
        vx = (speed * Math.sin(b)).toFloat()
        speedOverride = -1f
    }

    private fun emitPacket() {
        seq++
        tsMs += 10
        t.vx = vx; t.vz = vz
        t.speed = if (speedOverride >= 0f) speedOverride else hypot(vx, vz)
        t.raceOn = raceOn
        t.timestampMs = tsMs
        t.rxNs = nowNs
        t.seq = seq
    }

    /** Advance [ms] of loop time. [packets] false simulates telemetry stopping. */
    fun run(ms: Int, stick: Float = 0f, shaped: Float = stick, flick: Boolean = false, packets: Boolean = true): Float {
        val ticks = ms / 4
        for (i in 0 until ticks) {
            nowNs += 4_000_000L
            sinceTick += 4
            if (packets && sinceTick >= 10) {
                sinceTick = 0
                emitPacket()
            }
            out = c.tick(stick, shaped, flick && i == 0, nowNs, dt, if (seq == 0L) null else t, tuning, 1.0f)
        }
        return out
    }
}

class AssistControllerTest {

    private fun counterSteerOnly(strength: Float = 1f) =
        AssistTuning(mode = AssistMode.ASSIST, assistStyle = AssistStyle.COUNTERSTEER_ONLY, assistStrength = strength, csCatchBase = 1f)

    @Test
    fun staleTelemetry_fadesAssistToZeroAndOutputBecomesTheShapedStick() {
        val r = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f))
        r.slide(25f)
        r.run(1000, stick = 0.2f)
        assertTrue("assist should be engaged before the dropout", r.c.assistWeight > 0.9f)
        assertTrue(abs(r.out - 0.2f) > 0.05f)

        // Telemetry stops. Stale after 120 ms, then a fades in about 150 ms.
        r.run(100, stick = 0.2f, packets = false)
        assertTrue("still fresh at ~100 ms", r.c.telemetryFresh)
        r.run(40, stick = 0.2f, packets = false)
        assertFalse("stale after 120 ms", r.c.telemetryFresh)
        r.run(120, stick = 0.2f, packets = false) // ~260 ms since the last packet
        assertTrue("assist weight should be fading, was ${r.c.assistWeight}", r.c.assistWeight < 0.5f)
        r.run(200, stick = 0.2f, packets = false) // ~460 ms since the last packet
        assertEquals(0f, r.c.assistWeight, 0f)
        assertEquals(0f, r.c.engagement, 0f)
        assertEquals(0.2f, r.out, 1e-6f)
    }

    @Test
    fun noTelemetryAtAll_isExactPassThrough() {
        val c = AssistController()
        val tun = AssistTuning(mode = AssistMode.ASSIST)
        var nowNs = 1_000_000_000L
        for (i in 0 until 200) {
            nowNs += 4_000_000L
            val y = c.tick(0.37f, 0.37f, false, nowNs, 0.004f, null, tun, 1f)
            assertEquals(0.37f, y, 1e-6f)
        }
        assertEquals(0f, c.assistWeight, 0f)
    }

    @Test
    fun passThrough_whenStrengthZeroSlowRaceOffSmallAngleOrReversing() {
        // strength 0 ("assist off")
        run {
            val r = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 0f))
            r.slide(30f)
            r.run(600, stick = 0.3f)
            assertEquals(0.3f, r.out, 1e-6f)
        }
        // speed below 8 m/s
        run {
            val r = Rig()
            r.slide(30f, speed = 6f)
            r.run(600, stick = -0.4f)
            assertEquals(-0.4f, r.out, 1e-6f)
            assertEquals(0f, r.c.assistWeight, 0f)
        }
        // |beta| below the 6 degree enter threshold
        run {
            val r = Rig()
            r.slide(4f)
            r.run(600, stick = 0.25f)
            assertEquals(0.25f, r.out, 1e-6f)
            assertEquals(0f, r.c.assistWeight, 0f)
        }
        // IsRaceOn == 0
        run {
            val r = Rig()
            r.raceOn = 0
            r.slide(30f)
            r.run(600, stick = 0.1f)
            assertEquals(0.1f, r.out, 1e-6f)
        }
        // reversing: vz < 0 at speed
        run {
            val r = Rig()
            r.vx = 3f; r.vz = -15f
            r.run(600, stick = 0.1f)
            assertEquals(0.1f, r.out, 1e-6f)
            assertEquals(0f, r.c.assistWeight, 0f)
        }
        // spin: beyond 85 degrees
        run {
            val r = Rig()
            r.slide(95f)
            r.vz = 0.5f
            r.run(600, stick = 0.1f)
            assertEquals(0.1f, r.out, 1e-6f)
        }
    }

    @Test
    fun passThrough_followsAStickThatMovesWhileNotEngaged() {
        val r = Rig()
        r.slide(0f)
        r.run(100, stick = 0f)
        assertEquals(0.8f, r.run(4, stick = 0.8f), 1e-6f)
        assertEquals(-0.6f, r.run(4, stick = -0.6f), 1e-6f)
    }

    @Test
    fun counterSteerOnly_signFollowsTheSlideDirection() {
        // travelling left of the nose (beta < 0): counter-steer left (negative)
        run {
            val r = Rig(counterSteerOnly().copy(csDecayEnabled = false)) // hands-off fade is retuned to 10 %, test the sign only
            r.slide(-20f)
            r.run(800, stick = 0f)
            assertTrue("expected negative output, got ${r.out}", r.out < -0.1f)
        }
        // travelling right of the nose (beta > 0): counter-steer right (positive)
        run {
            val r = Rig(counterSteerOnly().copy(csDecayEnabled = false))
            r.slide(20f)
            r.run(800, stick = 0f)
            assertTrue("expected positive output, got ${r.out}", r.out > 0.1f)
        }
    }

    @Test
    fun counterSteerOnly_addsKffTimesBetaOnTopOfTheStick() {
        // stick 0.1 is below csCentreThreshold (hands-off), so idle decay must be off to test the pure additive term
        val r = Rig(counterSteerOnly(strength = 1f).copy(csDecayEnabled = false))
        r.slide(20f)
        r.run(2000, stick = 0.1f)
        val betaRad = Math.toRadians(20.0).toFloat()
        // output = stick + Kff * beta (assist fully engaged, strength 100%)
        assertEquals(0.1f + 0.9f * betaRad, r.out, 0.01f)
    }

    @Test
    fun angleHold_withNeutralStickCounterStearsTowardTheDirectionOfTravel() {
        val left = Rig(AssistTuning(mode = AssistMode.ASSIST))
        left.slide(-25f)
        left.run(800, stick = 0f)
        assertTrue(left.out < -0.1f)
        val right = Rig(AssistTuning(mode = AssistMode.ASSIST))
        right.slide(25f)
        right.run(800, stick = 0f)
        assertTrue(right.out > 0.1f)
    }

    @Test
    fun angleHold_stickAsksForMoreAngleByLettingGoOfTheCounterSteer() {
        // beta = +25 deg (left-hand drift, nose pointing left of travel). Stick left (negative) means
        // "rotate more to the left" = a bigger positive beta target, so less counter-steer than neutral.
        val neutral = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f))
        neutral.slide(25f)
        neutral.run(1500, stick = 0f)
        val wantMoreAngle = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f))
        wantMoreAngle.slide(25f)
        wantMoreAngle.run(1500, stick = -0.5f)
        assertTrue("neutral=${neutral.out} more=${wantMoreAngle.out}", wantMoreAngle.out < neutral.out)
    }

    @Test
    fun engagementDwellAndHysteresis() {
        val r = Rig()
        r.slide(10f)
        r.run(20, stick = 0f)
        assertFalse("must not latch before the dwell", r.c.latched)
        r.run(200, stick = 0f)
        assertTrue(r.c.latched)
        // between exit (3 deg) and enter (6 deg): stays latched
        r.slide(4.5f)
        r.run(300, stick = 0f)
        assertTrue("hysteresis should keep it latched at 4.5 deg", r.c.latched)
        // below exit: releases
        r.slide(1.5f)
        r.run(300, stick = 0f)
        assertFalse(r.c.latched)
        assertEquals(0f, r.c.engagement, 0f)
    }

    @Test
    fun engagementRamp_neverStepsFasterThanTheSlewLimit() {
        val r = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f))
        r.slide(0f)
        r.run(100, stick = 0.5f)
        val limit = AssistController.SLEW_PER_SEC * r.dt + 1e-5f
        var prev = r.out
        r.slide(-30f)
        var maxStep = 0f
        var maxA = 0f
        for (i in 0 until 400) { // 1.6 s through engagement
            val y = r.run(4, stick = 0.5f)
            maxStep = maxOf(maxStep, abs(y - prev))
            maxA = maxOf(maxA, r.c.engagement)
            prev = y
        }
        assertTrue("assist never engaged", maxA > 0.99f)
        assertTrue("max per-tick step $maxStep > limit $limit", maxStep <= limit)
        // and back out
        r.slide(0f)
        for (i in 0 until 400) {
            val y = r.run(4, stick = 0.5f)
            maxStep = maxOf(maxStep, abs(y - prev))
            prev = y
        }
        assertTrue("max per-tick step $maxStep > limit $limit (fade out)", maxStep <= limit)
        assertEquals(0.5f, r.out, 1e-6f)
    }

    @Test
    fun override_aFastFlickPullsAssistDownWithinOneTick() {
        val r = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f))
        r.slide(-25f)
        r.run(1000, stick = 0f)
        val before = r.c.assistWeight
        assertTrue(before > 0.95f)
        r.run(4, stick = 0.6f, shaped = 0.6f, flick = true)
        assertTrue("weight ${r.c.assistWeight} should be <= 0.31 right after a flick", r.c.assistWeight <= 0.31f)
        // holds for about 250 ms ...
        r.run(200, stick = 0.6f)
        assertTrue(r.c.assistWeight <= 0.31f)
        // ... then recovers
        r.run(800, stick = 0.6f)
        assertTrue("weight ${r.c.assistWeight} should have recovered", r.c.assistWeight > 0.95f)
    }

    @Test
    fun override_crossingEightyFivePercentDeflectionTriggersOnceAndRecovers() {
        val r = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 1f))
        r.slide(-25f)
        r.run(1000, stick = 0f)
        r.run(4, stick = 0.9f)
        assertTrue(r.c.assistWeight <= 0.31f)
        r.run(1200, stick = 0.9f) // stick stays pinned: it must not hold the override forever
        assertTrue("weight ${r.c.assistWeight}", r.c.assistWeight > 0.95f)
    }

    @Test
    fun strengthScalesTheAssistWeight() {
        val r = Rig(AssistTuning(mode = AssistMode.ASSIST, assistStrength = 0.4f))
        r.slide(-25f)
        r.run(1200, stick = 0f)
        assertEquals(0.4f, r.c.assistWeight, 1e-3f)
    }

    @Test
    fun maxLockLimitsTheAssistOutput() {
        val c = AssistController().also { it.reset(0f) }
        val t = ForzaTelemetry()
        val tun = AssistTuning(mode = AssistMode.ASSIST, assistStyle = AssistStyle.COUNTERSTEER_ONLY, assistStrength = 1f, kff = 3f, csCatchBase = 1f, csDecayEnabled = false)
        var now = 1_000_000_000L
        var out = 0f
        val b = Math.toRadians(50.0)
        for (i in 0 until 600) {
            now += 4_000_000L
            if (i % 2 == 0) {
                t.vx = (20 * Math.sin(b)).toFloat(); t.vz = (20 * Math.cos(b)).toFloat(); t.speed = 20f
                t.raceOn = 1; t.timestampMs += 8; t.rxNs = now; t.seq++
            }
            out = c.tick(0f, 0f, false, now, 0.004f, t, tun, 0.5f)
        }
        assertTrue("output $out should be limited to 0.5", out <= 0.5f + 1e-6f && out > 0.45f)
    }

    @Test
    fun nonFiniteInputsNeverProduceNaN() {
        val r = Rig()
        r.slide(25f)
        r.run(400, stick = 0f)
        val y = r.c.tick(Float.NaN, Float.NaN, false, r.nowNs + 4_000_000L, Float.NaN, r.t, r.tuning, Float.NaN)
        assertTrue(y.isFinite())
        r.t.vx = Float.NaN
        r.t.seq++
        r.t.rxNs = r.nowNs + 8_000_000L
        val y2 = r.c.tick(0f, 0f, false, r.nowNs + 12_000_000L, 0.004f, r.t, r.tuning, 1f)
        assertTrue(y2.isFinite())
    }

    @Test
    fun betaMatchesAtan2OfLocalVelocity() {
        val r = Rig()
        r.vx = 5f; r.vz = 20f
        r.run(600, stick = 0f)
        assertEquals(Math.atan2(5.0, 20.0).toFloat(), r.c.beta, 0.01f)
        assertEquals(Math.atan(0.25).toFloat(), r.c.beta, 0.01f)
        assertEquals(0f, r.c.betaDot, 0.05f)
    }
}
