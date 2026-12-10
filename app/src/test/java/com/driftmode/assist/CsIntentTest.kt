package com.driftmode.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CsIntentTest {
    private val t = AssistTuning(assistStyle = AssistStyle.COUNTERSTEER_ONLY)
    private val dt = 0.004f

    @Test
    fun tapTrainBecomesSteadyLock() {
        val c = CsIntent()
        var minDuringTaps = 1f
        // 6 taps: 60 ms at 0.7, 60 ms at centre
        for (tap in 0 until 6) {
            repeat(15) { c.process(0.7f, dt, t) }
            repeat(15) { c.process(0f, dt, t); if (tap > 1) minDuringTaps = minOf(minDuringTaps, c.intent) }
        }
        assertTrue("wheel dropped to $minDuringTaps between taps", minDuringTaps > 0.35f)
    }

    @Test
    fun deliberateMovesAreNotDelayed() {
        val c = CsIntent()
        repeat(20) { c.process(0.8f, dt, t) }          // 80 ms push at 18/s: reaches 0.8
        assertEquals(0.8f, c.intent, 0.01f)
        repeat(25) { c.process(0.4f, dt, t) }          // partial lift: follows within 100 ms
        assertEquals(0.4f, c.intent, 0.01f)
        repeat(10) { c.process(-0.6f, dt, t) }         // reverse: goes straight through
        assertTrue(c.intent < 0f)
    }

    @Test
    fun letGoAfterGapHandsOverToIdleDecay() {
        val c = CsIntent()
        repeat(50) { c.process(0.6f, dt, t) }
        repeat(60) { c.process(0f, dt, t) }            // 240 ms > 180 ms gap
        assertEquals(0f, c.intent, 1e-6f)
    }

    @Test
    fun guardCapsOnlyWhenSnappingBack() {
        val c = CsIntent()
        // steady drift: beta 0.5 rad, not closing -> untouched
        assertEquals(0.9f, c.guard(0.9f, 0.5f, 0f, true, dt, t), 1e-6f)
        // snapping back at 2 rad/s: needs ~1.4 * (0.5 - 0.4) + 0.1 = 0.24
        var u = 0f
        repeat(20) { u = c.guard(0.9f, 0.5f, -2f, true, dt, t) }
        assertTrue("capped to $u", u < 0.5f)
        assertTrue(c.guardActive)
        // not engaged: untouched
        val d = CsIntent()
        assertEquals(0.9f, d.guard(0.9f, 0.5f, -2f, false, dt, t), 1e-6f)
    }

    @Test
    fun fullStickHoldReleasesGuardForSwitchback() {
        val c = CsIntent()
        repeat(60) { c.process(1f, dt, t) }            // 240 ms full stick > 180 ms
        var u = 0f
        repeat(20) { u = c.guard(0.9f, 0.5f, -2f, true, dt, t) }
        assertEquals(0.9f, u, 1e-6f)
    }

    @Test
    fun catchGateStaysLowInASteadyDriftAndOpensWhenTheSlideGrows() {
        val c = CsIntent()
        repeat(500) { c.catchGate(0.30f, 0f, true, 0.004f, t) }   // steady ~17 deg
        assertEquals(t.csCatchBase, c.catchGate, 1e-3f)
        repeat(20) { c.catchGate(0.35f, 0.9f, true, 0.004f, t) }  // slip angle opening fast
        org.junit.Assert.assertTrue(c.catchGate > 0.9f)
        repeat(1000) { c.catchGate(0.30f, 0f, true, 0.004f, t) }  // settles back
        assertEquals(t.csCatchBase, c.catchGate, 1e-2f)
    }

    @Test
    fun stickEasedToSmallValueIsFollowedDownNotHeld() {
        val c = CsIntent()
        repeat(50) { c.process(0.8f, dt, t) }
        repeat(60) { c.process(0.12f, dt, t) }   // eased to a small deliberate input, above the centre zone
        assertEquals(0.12f, c.intent, 0.01f)
        assertTrue(!c.tapHolding)
    }
}
