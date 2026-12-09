package com.driftmode.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StickShaperTest {
    private val dt = 0.004f // 250 Hz

    @Test
    fun tapSpike_isAttenuatedByAtLeastHalf() {
        val shaper = StickShaper()
        shaper.reset(0f)
        var peak = 0f
        // 4 samples (16 ms) at 0.2, then back to 0
        repeat(4) { peak = maxOf(peak, abs(shaper.process(0.2f, dt, 0.5f))) }
        repeat(250) { peak = maxOf(peak, abs(shaper.process(0f, dt, 0.5f))) }
        assertTrue("tap spike peak was $peak, expected <= 0.10 (at least 2x attenuation)", peak <= 0.10f)
    }

    @Test
    fun repeatedTaps_produceMuchLessOutputMovementThanInput() {
        val shaper = StickShaper()
        shaper.reset(0.3f)
        var inTravel = 0f
        var outTravel = 0f
        var prevIn = 0.3f
        var prevOut = 0.3f
        // "tap tap tap" around a held 0.3: 4 samples at +0.15, 4 samples back, repeated for 2 s
        for (i in 0 until 500) {
            val x = if ((i / 4) % 2 == 0) 0.45f else 0.3f
            val y = shaper.process(x, dt, 0.5f)
            inTravel += abs(x - prevIn); prevIn = x
            outTravel += abs(y - prevOut); prevOut = y
        }
        assertTrue("in=$inTravel out=$outTravel", outTravel < inTravel * 0.35f)
    }

    @Test
    fun slowRamp_passesWithBoundedLag() {
        val shaper = StickShaper()
        shaper.reset(0f)
        val slope = 0.5f // units/s, a slow deliberate push
        var y = 0f
        var x = 0f
        for (i in 0 until 500) { // 2 s
            x = slope * (i + 1) * dt
            y = shaper.process(x, dt, 0.5f)
        }
        val lagUnits = x - y
        val lagMs = lagUnits / slope * 1000f
        assertTrue("lag was $lagMs ms", lagMs in 0f..80f)
    }

    @Test
    fun flickAboveThreshold_passesWithinTwoTicks() {
        val shaper = StickShaper()
        shaper.reset(0f)
        shaper.process(0f, dt, 1.0f)
        val y1 = shaper.process(0.9f, dt, 1.0f) // max smoothness, still must pass instantly
        assertEquals(0.9f, y1, 1e-6f)
        assertTrue(shaper.flickThisTick)
        val y2 = shaper.process(0.9f, dt, 1.0f)
        assertEquals(0.9f, y2, 1e-6f)
    }

    @Test
    fun afterAFlick_filterContinuesFromTheStickWithoutSnapBack() {
        val shaper = StickShaper()
        shaper.reset(0f)
        shaper.process(0.9f, dt, 0.5f) // flick
        var minY = 1f
        repeat(250) { minY = minOf(minY, shaper.process(0.9f, dt, 0.5f)) }
        assertTrue("output dipped to $minY after the flick", minY > 0.85f)
    }

    @Test
    fun releasedStick_returnsToExactlyZero() {
        val shaper = StickShaper()
        shaper.reset(0f)
        repeat(100) { shaper.process(0.3f, dt, 0.5f) }
        var y = 1f
        repeat(2000) { y = shaper.process(0f, dt, 0.5f) }
        assertEquals(0f, y, 0f)
    }

    @Test
    fun smoothnessSlider_mapsOntoMinCutoff() {
        assertEquals(8f, StickShaper.minCutoffHz(0f), 1e-3f)
        assertEquals(1.5f, StickShaper.minCutoffHz(0.5f), 1e-3f)
        assertEquals(0.6f, StickShaper.minCutoffHz(1f), 1e-3f)
        assertTrue(StickShaper.minCutoffHz(0.3f) > StickShaper.minCutoffHz(0.7f))
    }

    @Test
    fun nonFiniteInputAndStalledTick_areHandled() {
        val shaper = StickShaper()
        shaper.reset(0f)
        val y = shaper.process(Float.NaN, dt, 0.5f)
        assertTrue(y.isFinite())
        val y2 = shaper.process(0.1f, Float.NaN, 0.5f)
        assertTrue(y2.isFinite())
        val y3 = shaper.process(0.1f, 5f, Float.NaN)
        assertTrue(y3.isFinite())
    }
}
