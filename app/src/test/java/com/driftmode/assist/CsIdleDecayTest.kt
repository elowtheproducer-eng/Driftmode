package com.driftmode.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CsIdleDecayTest {
    private val t = AssistTuning(
        assistStyle = AssistStyle.COUNTERSTEER_ONLY,
        csDecayDelayMs = 200, csDecayRate = 1.0f, csDecayCurve = 0f, csAssistFloor = 0.3f
    )
    private val dt = 0.004f

    @Test
    fun letGoHoldsThenSelfCentres() {
        val d = CsIdleDecay()
        repeat(100) { d.process(0.6f, 0.6f, true, dt, t) }
        // thumb flicks off: stick and shaped drop to 0 in one tick
        d.process(0f, 0f, true, dt, t)
        assertEquals(1, d.state)
        assertEquals(0.6f, d.stickTerm, 1e-4f)        // wheel stays where it was
        repeat(45) { d.process(0f, 0f, true, dt, t) } // 180 ms: still holding
        assertEquals(0.6f, d.stickTerm, 1e-4f)
        repeat(10) { d.process(0f, 0f, true, dt, t) } // past 200 ms: decaying
        assertEquals(2, d.state)
        assertTrue(d.stickTerm < 0.6f)
        repeat(300) { d.process(0f, 0f, true, dt, t) } // 1.2 s at 1.0/s -> centred
        assertEquals(0f, d.stickTerm, 1e-6f)
        assertEquals(0.3f, d.assistScale, 1e-3f)
    }

    @Test
    fun regrabHasNoJump() {
        val d = CsIdleDecay()
        repeat(100) { d.process(0.5f, 0.5f, true, dt, t) }
        repeat(20) { d.process(0f, 0f, true, dt, t) }
        val before = d.stickTerm
        val after = d.process(0.2f, 0.2f, true, dt, t) // grab again, smaller, same side
        assertEquals(3, d.state)
        assertEquals(before, after, 0.1f) // one 4 ms re-grab step (default 60 ms fade = 0.067), not a jump to 0.2 (0.3)
        repeat(100) { d.process(0.2f, 0.2f, true, dt, t) }
        assertEquals(0, d.state)
        assertEquals(0.2f, d.stickTerm, 1e-4f)
    }

    @Test
    fun disabledOrNotDriftingIsPassThrough() {
        val d = CsIdleDecay()
        assertEquals(0.4f, d.process(0.4f, 0.4f, true, dt, t.copy(csDecayEnabled = false)), 1e-6f)
        val e = CsIdleDecay()
        repeat(50) { e.process(0.5f, 0.5f, false, dt, t) }
        assertEquals(0f, e.process(0f, 0f, false, dt, t), 1e-6f)
    }

    @Test
    fun assistTermFadesFromTheMomentOfRelease() {
        val d = CsIdleDecay()
        val tt = AssistTuning(assistStyle = AssistStyle.COUNTERSTEER_ONLY) // new defaults
        repeat(100) { d.process(0.6f, 0.6f, true, dt, tt) }
        repeat(75) { d.process(0f, 0f, true, dt, tt) } // 300 ms hands-off
        assertTrue(d.assistScale < 0.2f)               // old defaults were still ~0.9 here
        repeat(150) { d.process(0f, 0f, true, dt, tt) } // 0.9 s hands-off: wheel is centred
        assertEquals(0f, d.stickTerm, 1e-6f)
    }

    @Test
    fun oldSavedPresetGetsRetunedRecentreValues() {
        val old = org.json.JSONObject().put("csDecayDelayMs", 250).put("csDecayRate", 1.5).put("csAssistFloor", 0.35)
        val a = AssistTuning.fromJson(old)
        assertEquals(60, a.csDecayDelayMs)
        assertEquals(4.0f, a.csDecayRate, 1e-6f)
        assertEquals(0.10f, a.csAssistFloor, 1e-6f)
        val kept = AssistTuning.fromJson(a.copy(csDecayRate = 7f).toJson())
        assertEquals(7f, kept.csDecayRate, 1e-6f)
    }
}
