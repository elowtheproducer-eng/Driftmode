package com.driftmode.input

import com.driftmode.lab.MetricsHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Step 8 JVM Test 32:
 * Verifies Newest-Wins InputGate + 8-slot edge ring preserves >= 20 ms brief button taps
 * even under heavy SCTP buffer congestion (`bufferedAmount > 0`), and increments gateTriggeredCount.
 */
class InputGateTest {

    @Test
    fun test32_inputGateSuppressesBacklogAndPreservesBriefTap() {
        val gate = InputGate()
        MetricsHub.gateTriggeredCount = 0L
        MetricsHub.blockedSends.set(0L)

        // Submit stick tilt + brief A tap at t=0
        val st1 = GamepadState().apply {
            buttons = TouchSurface.BTN_A
            rx = 0.5f
        }
        gate.submit(st1, 0L)

        // Immediately release A at t=4ms with newer stick value (tap < 1 frame!)
        val st2 = GamepadState().apply {
            buttons = 0
            rx = 0.9f
        }
        gate.submit(st2, 4_000_000L)

        // SCTP backpressure at t=5ms blocks send and triggers gate
        val blocked = gate.pollForSend(bufferedAmount = 4096L, gateEnabled = true, nowNs = 5_000_000L)
        assertNull(blocked)
        assertEquals(1L, MetricsHub.gateTriggeredCount)

        // Unblocked at t=10ms -> newest stick rx=0.9f AND A tap held via edge ring (>= 20ms)
        val out = gate.pollForSend(bufferedAmount = 0L, gateEnabled = true, nowNs = 10_000_000L)
        assertNotNull(out)
        assertEquals(0.9f, out!!.rx, 1e-4f)
        assertTrue("Brief A tap must remain held for >=20ms", (out.buttons and TouchSurface.BTN_A) != 0)

        // Verify 38B packet wire serialization
        val buf = ByteBuffer.allocateDirect(GamepadState.PACKET_BYTES)
        out.writePacket38(buf, 42, 10.0, 0)
        assertEquals(38, buf.remaining())
    }
}
