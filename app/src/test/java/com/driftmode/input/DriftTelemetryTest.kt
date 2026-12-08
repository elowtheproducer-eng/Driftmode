package com.driftmode.input

import com.driftmode.settings.DriftTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DriftTelemetryTest {

    @Test
    fun publish_exposesAllFieldsFromTheSameTick() {
        val t = DriftTelemetry()
        t.publish(
            wheelValue = 0.4f,
            outputValue = 0.3f,
            rawStickX = -0.2f,
            state = DriftState.CROSS_BOOST,
            rateDegPerSec = 120f,
            decayCountdownProgress = 0.5f,
            maxLock = 0.9f,
            controllerConnected = true,
            controllerName = "Pad"
        )
        val s = t.snapshot
        assertEquals(0.4f, s.wheelValue, 0f)
        assertEquals(0.3f, s.outputValue, 0f)
        assertEquals(-0.2f, s.rawStickX, 0f)
        assertEquals(DriftState.CROSS_BOOST, s.state)
        assertEquals(120f, s.rateDegPerSec, 0f)
        assertEquals(0.5f, s.decayCountdownProgress, 0f)
        assertEquals(0.9f, s.maxLock, 0f)
        assertTrue(s.controllerConnected)
        assertEquals("Pad", s.controllerName)
    }

    @Test
    fun publish_neverRewritesTheSnapshotAReaderJustReceived() {
        val t = DriftTelemetry()
        fun pub(v: Float) = t.publish(v, v, v, DriftState.HOLD, 0f, 0f, 1f, false, "x")

        pub(0.1f)
        val first = t.snapshot
        pub(0.2f)
        assertNotSame(first, t.snapshot)
        assertEquals(0.1f, first.wheelValue, 0f)
    }

    @Test
    fun tuningJson_roundTripsOutputScaleAndInvert() {
        val original = DriftTuning(outputScale = 0.7f, invertOutput = true, maxLock = 0.8f)
        val restored = DriftTuning.fromJson(original.toJson())
        assertEquals(original, restored)
    }

    @Test
    fun tuningJson_oldPresetsWithoutNewFieldsStillLoad() {
        val old = DriftTuning().toJson().apply {
            remove("outputScale")
            remove("invertOutput")
        }
        val restored = DriftTuning.fromJson(old)
        assertEquals(1.0f, restored.outputScale, 0f)
        assertEquals(false, restored.invertOutput)
    }
}
