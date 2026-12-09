package com.driftmode.assist

import com.driftmode.input.DriftEngine
import com.driftmode.settings.DriftTuning
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistTuningTest {

    @Test
    fun json_roundTrips() {
        val original = AssistTuning(
            mode = AssistMode.ASSIST,
            assistStyle = AssistStyle.COUNTERSTEER_ONLY,
            assistStrength = 0.55f,
            maxDriftAngleDeg = 33f,
            smoothness = 0.8f,
            telemetryPort = 31000,
            kff = 1.1f, kp = 0.4f, kd = 0.12f,
            engageAngleDeg = 8f
        )
        assertEquals(original, AssistTuning.fromJson(original.toJson()))
    }

    @Test
    fun json_emptyObjectLoadsDefaults() {
        assertEquals(AssistTuning(), AssistTuning.fromJson(JSONObject()))
        val d = AssistTuning()
        assertEquals(AssistMode.HOLD_WHEEL, d.mode)
        assertEquals(AssistStyle.ANGLE_HOLD, d.assistStyle)
        assertEquals(0.70f, d.assistStrength, 0f)
        assertEquals(40f, d.maxDriftAngleDeg, 0f)
        assertEquals(0.50f, d.smoothness, 0f)
        assertEquals(20440, d.telemetryPort)
        assertEquals(0.9f, d.kff, 0f)
        assertEquals(0.6f, d.kp, 0f)
        assertEquals(0.08f, d.kd, 0f)
        assertEquals(6f, d.engageAngleDeg, 0f)
    }

    @Test
    fun json_outOfRangeAndBadValuesAreClamped() {
        val o = JSONObject()
            .put("mode", "NOPE")
            .put("assistStyle", "NOPE")
            .put("assistStrength", 9.0)
            .put("maxDriftAngleDeg", 5.0)
            .put("smoothness", -3.0)
            .put("telemetryPort", 5250)
            .put("engageAngleDeg", 50.0)
        val t = AssistTuning.fromJson(o)
        assertEquals(AssistMode.HOLD_WHEEL, t.mode)
        assertEquals(AssistStyle.ANGLE_HOLD, t.assistStyle)
        assertEquals(1f, t.assistStrength, 0f)
        assertEquals(15f, t.maxDriftAngleDeg, 0f)
        assertEquals(0f, t.smoothness, 0f)
        assertEquals(20440, t.telemetryPort)
        assertEquals(12f, t.engageAngleDeg, 0f)
    }

    @Test
    fun portRules() {
        assertTrue(AssistTuning.isPortAllowed(20440))
        assertTrue(AssistTuning.isPortAllowed(1024))
        assertTrue(AssistTuning.isPortAllowed(65535))
        assertFalse(AssistTuning.isPortAllowed(1023))
        assertFalse(AssistTuning.isPortAllowed(65536))
        assertFalse(AssistTuning.isPortAllowed(5200))
        assertFalse(AssistTuning.isPortAllowed(5250))
        assertFalse(AssistTuning.isPortAllowed(5300))
        assertTrue(AssistTuning.isPortAllowed(5199))
        assertTrue(AssistTuning.isPortAllowed(5301))
    }

    @Test
    fun driftTuning_oldPresetWithoutAssistFieldsLoadsWithDefaults() {
        val old = DriftTuning().toJson().apply { remove("assist") }
        val restored = DriftTuning.fromJson(old)
        assertEquals(AssistTuning(), restored.assist)
        assertEquals(AssistMode.HOLD_WHEEL, restored.assist.mode)
    }

    @Test
    fun driftTuning_rumbleSettingsRoundTripAndDefault() {
        assertEquals(true, DriftTuning().rumbleEnabled)
        assertEquals(1f, DriftTuning().rumbleStrength, 0f)
        val t = DriftTuning(rumbleEnabled = false, rumbleStrength = 0.4f)
        assertEquals(t, DriftTuning.fromJson(t.toJson()))
        val old = DriftTuning().toJson().apply { remove("rumbleEnabled"); remove("rumbleStrength") }
        assertEquals(true, DriftTuning.fromJson(old).rumbleEnabled)
    }

    @Test
    fun driftTuning_roundTripKeepsAssistSettings() {
        val original = DriftTuning(
            outputScale = 0.8f,
            assist = AssistTuning(mode = AssistMode.ASSIST, maxDriftAngleDeg = 50f, telemetryPort = 22222)
        )
        assertEquals(original, DriftTuning.fromJson(original.toJson()))
    }

    @Test
    fun deadzone_matchesTheEngineRescale() {
        assertEquals(0f, AssistOutput.applyDeadzone(0.05f, 0.08f), 0f)
        assertEquals(0f, AssistOutput.applyDeadzone(-0.08f, 0.08f), 0f)
        assertEquals(1f, AssistOutput.applyDeadzone(1f, 0.08f), 1e-6f)
        assertEquals(-1f, AssistOutput.applyDeadzone(-1f, 0.08f), 1e-6f)
        assertEquals((0.54f - 0.08f) / 0.92f, AssistOutput.applyDeadzone(0.54f, 0.08f), 1e-6f)
        assertEquals(0f, AssistOutput.applyDeadzone(Float.NaN, 0.08f), 0f)
    }

    @Test
    fun trim_isIdenticalToTheEnginesOutputPath() {
        val tunings = listOf(
            DriftTuning(),
            DriftTuning(outputCurveGamma = 0.9f, outputInnerDeadzone = 0.04f, outputScale = 0.8f),
            DriftTuning(outputCurveGamma = 1.2f, invertOutput = true, outputScale = 1.25f, maxLock = 0.9f)
        )
        for (tun in tunings) {
            val engine = DriftEngine()
            for (i in 0 until 60) {
                engine.tick(0.7f, 0.008f, tun)
                assertEquals(engine.outputValue, AssistOutput.trim(engine.wheelValue, tun), 1e-6f)
            }
            for (i in 0 until 60) {
                engine.tick(-0.4f, 0.008f, tun)
                assertEquals(engine.outputValue, AssistOutput.trim(engine.wheelValue, tun), 1e-6f)
            }
        }
    }
}
