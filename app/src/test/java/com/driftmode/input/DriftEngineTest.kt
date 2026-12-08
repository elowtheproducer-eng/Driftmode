package com.driftmode.input

import com.driftmode.settings.DriftTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DriftEngineTest {

    @Test
    fun pushRightAndRelease_holdsAngleWithZeroDrift() {
        val engine = DriftEngine()
        val tuning = DriftTuning(
            maxRatePerSec = 2.0f,
            rateCurveShape = 2.0f,
            stickDeadzone = 0.08f,
            decayEnabled = false
        )

        repeat(25) {
            engine.tick(rawStickX = 0.8f, dtSec = 0.008f, tuning = tuning)
        }
        val heldAngle = engine.wheelValue
        assertTrue("Expected positive wheel angle, got $heldAngle", heldAngle > 0.1f)

        // Release stick (inside deadzone) for 2 seconds -> angle must stay latched
        repeat(250) {
            engine.tick(rawStickX = 0.03f, dtSec = 0.008f, tuning = tuning)
        }
        assertEquals(heldAngle, engine.wheelValue, 0.0001f)
        assertEquals(DriftState.HOLD, engine.state)
    }

    @Test
    fun nonlinearRateCurve_smallPushCreeps_fullPushSweepsFast() {
        val smallEngine = DriftEngine()
        val fullEngine = DriftEngine()
        val tuning = DriftTuning(maxRatePerSec = 2.4f, rateCurveShape = 2.0f, stickDeadzone = 0.08f)

        repeat(10) {
            smallEngine.tick(0.25f, 0.008f, tuning)
            fullEngine.tick(1.0f, 0.008f, tuning)
        }
        assertTrue(smallEngine.wheelValue > 0f)
        assertTrue(fullEngine.wheelValue > smallEngine.wheelValue * 10f)
    }

    @Test
    fun crossThroughBoost_acceleratesOpposingSweepUntilCenter() {
        val boosted = DriftEngine()
        val unboosted = DriftEngine()
        val tBoost = DriftTuning(maxRatePerSec = 2.0f, rateCurveShape = 1.0f, crossBoostMultiplier = 2.5f)
        val tNormal = DriftTuning(maxRatePerSec = 2.0f, rateCurveShape = 1.0f, crossBoostMultiplier = 1.0f)

        // Start both at +0.6 right lock
        repeat(30) {
            boosted.tick(1.0f, 0.01f, tBoost)
            unboosted.tick(1.0f, 0.01f, tNormal)
        }
        assertEquals(0.6f, boosted.wheelValue, 0.01f)

        // Push left against held right angle
        boosted.tick(-1.0f, 0.05f, tBoost)
        unboosted.tick(-1.0f, 0.05f, tNormal)
        assertEquals(DriftState.CROSS_BOOST, boosted.state)
        assertTrue(boosted.wheelValue < unboosted.wheelValue)
    }

    @Test
    fun centerSnap_respectsStickGate_andRampsToZero() {
        val engine = DriftEngine()
        val tuning = DriftTuning(
            maxRatePerSec = 2.0f,
            snapRampMs = 100,
            snapStickGateRadius = 0.20f
        )

        // Move wheel to +0.5
        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }
        val latched = engine.wheelValue
        assertTrue(latched > 0.4f)

        // Attempt snap while stick is deflected beyond gate (0.50 > 0.20) -> must be ignored
        engine.requestSnap()
        engine.tick(rawStickX = 0.50f, dtSec = 0.008f, tuning = tuning)
        assertTrue(engine.wheelValue >= latched)

        // Attempt snap with stick near centre (0.05 <= 0.20) -> ramps to 0 over 100ms
        engine.requestSnap()
        repeat(10) {
            engine.tick(rawStickX = 0.05f, dtSec = 0.010f, tuning = tuning)
        }
        assertEquals(0f, engine.wheelValue, 0.001f)
        assertEquals(DriftState.CENTERED, engine.state)
    }

    @Test
    fun slowDecay_waitsForDelay_returnsToCenter_andStickInputCancelsIt() {
        val engine = DriftEngine()
        val tuning = DriftTuning(
            maxRatePerSec = 2.0f,
            decayEnabled = true,
            decayDelayMs = 500,
            decaySpeedPerSec = 0.5f,
            stickDeadzone = 0.08f
        )

        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }
        val latched = engine.wheelValue

        // Idle for 400ms (< 500ms delay) -> still holding
        repeat(40) { engine.tick(0f, 0.01f, tuning) }
        assertEquals(latched, engine.wheelValue, 0.001f)
        assertEquals(DriftState.HOLD, engine.state)

        // Idle another 300ms -> decay runs and reduces wheel angle
        repeat(30) { engine.tick(0f, 0.01f, tuning) }
        assertEquals(DriftState.DECAY, engine.state)
        assertTrue(engine.wheelValue < latched)

        // Stick input immediately cancels decay
        val beforeStick = engine.wheelValue
        engine.tick(0.6f, 0.01f, tuning)
        assertEquals(DriftState.MOVING, engine.state)
        assertTrue(engine.wheelValue > beforeStick)
    }

    @Test
    fun maxLockLimit_capsWheelAndSetsLimitState() {
        val engine = DriftEngine()
        val tuning = DriftTuning(maxRatePerSec = 3.0f, maxLock = 0.65f)

        repeat(50) { engine.tick(1.0f, 0.01f, tuning) }
        assertEquals(0.65f, engine.wheelValue, 0.0001f)
        assertEquals(DriftState.LIMIT, engine.state)
    }

    @Test
    fun outputCurve_andCenterCrossingClickSignal() {
        val engine = DriftEngine()
        val tuning = DriftTuning(
            maxRatePerSec = 2.0f,
            rateCurveShape = 1.0f,
            outputCurveGamma = 2.0f,
            outputInnerDeadzone = 0.10f
        )

        // Move right to +0.5 -> output = 0.10 + 0.90 * (0.5^2) = 0.325
        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }
        assertEquals(0.5f, engine.wheelValue, 0.005f)
        assertEquals(0.325f, engine.outputValue, 0.01f)

        // Sweep left across centre -> crossedCenterThisTick must fire once
        var crossedCount = 0
        repeat(60) {
            engine.tick(-1.0f, 0.01f, tuning)
            if (engine.crossedCenterThisTick) crossedCount++
        }
        assertEquals(1, crossedCount)
        assertTrue(abs(engine.wheelValue) > 0.1f)
    }

    @Test
    fun snapRamp_continuesWhileStickInsideGate_evenBeyondDeadzone() {
        val engine = DriftEngine()
        val tuning = DriftTuning(
            maxRatePerSec = 2.0f,
            stickDeadzone = 0.08f,
            snapRampMs = 100,
            snapStickGateRadius = 0.25f
        )
        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }
        assertEquals(0.5f, engine.wheelValue, 0.01f)

        // Stick at 0.15: beyond the deadzone but inside the gate -> snap must start and keep ramping
        engine.requestSnap()
        repeat(5) { engine.tick(0.15f, 0.01f, tuning) }
        assertEquals(0.25f, engine.wheelValue, 0.01f)

        repeat(7) { engine.tick(0.15f, 0.01f, tuning) }
        assertTrue("wheel should be back at centre, was ${engine.wheelValue}", abs(engine.wheelValue) < 0.01f)
    }

    @Test
    fun snapRamp_isCancelledWhenStickLeavesTheGate() {
        val engine = DriftEngine()
        val tuning = DriftTuning(
            maxRatePerSec = 2.0f,
            stickDeadzone = 0.08f,
            snapRampMs = 100,
            snapStickGateRadius = 0.25f
        )
        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }

        engine.requestSnap()
        engine.tick(0.05f, 0.01f, tuning)
        val afterFirstRampTick = engine.wheelValue
        assertTrue(afterFirstRampTick < 0.5f)

        engine.tick(0.6f, 0.01f, tuning)
        assertEquals(DriftState.MOVING, engine.state)
        assertTrue(engine.wheelValue > afterFirstRampTick)
    }

    @Test
    fun nonFiniteInputs_neverPoisonTheWheel() {
        val engine = DriftEngine()
        val tuning = DriftTuning(maxRatePerSec = 2.0f)

        engine.tick(Float.NaN, 0.01f, tuning)
        assertEquals(0f, engine.wheelValue, 0f)

        engine.tick(1.0f, Float.NaN, tuning)
        assertTrue(engine.wheelValue.isFinite())

        engine.tick(Float.POSITIVE_INFINITY, 0.01f, tuning)
        assertTrue(engine.wheelValue.isFinite())
        assertTrue(engine.outputValue.isFinite())
    }

    @Test
    fun stalledThread_cannotMakeTheWheelJump() {
        val engine = DriftEngine()
        val tuning = DriftTuning(maxRatePerSec = 2.0f)

        // A 5 second stall is capped to a single 50 ms step: 2.0/s * 0.05 s = 0.1
        engine.tick(1.0f, 5.0f, tuning)
        assertEquals(0.1f, engine.wheelValue, 0.001f)
    }

    @Test
    fun outputScaleAndInvert_affectOutputOnly_notTheWheel() {
        val engine = DriftEngine()
        val tuning = DriftTuning(maxRatePerSec = 2.0f, outputScale = 0.8f, invertOutput = true)

        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }
        assertEquals(0.5f, engine.wheelValue, 0.005f)
        assertEquals(-0.4f, engine.outputValue, 0.005f)
    }

    @Test
    fun decayOff_wheelNeverMovesByItself() {
        val engine = DriftEngine()
        val tuning = DriftTuning(maxRatePerSec = 2.0f, decayEnabled = false)

        repeat(25) { engine.tick(1.0f, 0.01f, tuning) }
        val latched = engine.wheelValue
        repeat(1000) { engine.tick(0f, 0.01f, tuning) }
        assertEquals(latched, engine.wheelValue, 0f)
    }
}
