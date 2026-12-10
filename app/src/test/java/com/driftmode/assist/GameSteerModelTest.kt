package com.driftmode.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sin

class GameSteerModelTest {
    /** Fake game: deadzone [dz], gain [k], reports steer [delayMs] after we send it. */
    private fun run(dz: Float, k: Float, seconds: Float = 20f, feedback: Float = 0.5f): GameSteerModel {
        val m = GameSteerModel()
        val dtNs = 4_000_000L
        val hist = FloatArray(100000)
        var seq = 0L
        var pktNs = 0L
        var steerRaw = 0
        val ticks = (seconds / 0.004f).toInt()
        for (i in 0 until ticks) {
            val now = 1_000_000_000L + i * dtNs
            val wanted = 0.8f * sin(i * 0.004f * 2.1f) // sweeping in-game target
            val send = m.toSend(wanted, wanted, feedback)
            hist[i] = send
            if (i % 4 == 0 && i >= 4) { // ~60 Hz packets, 16 ms delay
                val x = hist[i - 4]
                val g = if (abs(x) <= dz) 0f else sign(x) * (k * (abs(x) - dz)).coerceAtMost(1f)
                steerRaw = (g * 127f).toInt()
                pktNs = now
                seq++
            }
            m.observe(now, 0.004f, send, wanted, steerRaw, pktNs, seq, pktNs != 0L, 16, feedback)
        }
        return m
    }

    @Test
    fun learnsDeadzoneAndGain() {
        val m = run(dz = 0.27f, k = 1.05f)
        assertEquals(0.27f, m.deadzone, 0.04f)
        assertEquals(1.05f, m.gain, 0.12f)
        assertTrue(m.confidence > 0.99f)
        assertTrue(m.steerTelemetryAlive)
    }

    @Test
    fun inverseLandsOnTarget() {
        val m = run(dz = 0.2f, k = 1.2f)
        val send = m.toSend(0.4f, 0.4f, 0f)
        val game = 1.2f * (send - 0.2f)
        assertEquals(0.4f, game, 0.05f)
        assertEquals(0f, m.toSend(0f, 0f, 1f), 1e-6f)
    }

    @Test
    fun deadSteerTelemetryFallsBack() {
        val m = GameSteerModel()
        for (i in 0 until 2000) {
            val now = 1_000_000_000L + i * 4_000_000L
            m.observe(now, 0.004f, 0.8f, 0.6f, 0, now, i.toLong(), true, 16, 1f)
        }
        assertEquals(0f, m.confidence, 1e-6f)
        assertEquals(0.5f, m.toSend(0.6f, 0.5f, 1f), 1e-4f) // pure fallback
    }
}
