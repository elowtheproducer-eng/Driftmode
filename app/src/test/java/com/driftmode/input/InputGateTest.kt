package com.driftmode.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Verifies the newest-wins InputGate + 8-slot edge ring keeps a brief button tap held for
 * >= 20 ms even when the data channel is congested (bufferedAmount > 0), while the stick
 * value always reflects the newest sample.
 */
class InputGateTest {

    @Test
    fun inputGateSuppressesBacklogAndPreservesBriefTap() {
        val gate = InputGate()

        // Stick tilt + brief A tap at t=0
        val st1 = GamepadState().apply {
            buttons = GamepadButtons.BTN_A
            rx = 0.5f
        }
        gate.submit(st1, 0L)

        // A released 4 ms later with a newer stick value (tap shorter than one frame)
        val st2 = GamepadState().apply {
            buttons = 0
            rx = 0.9f
        }
        gate.submit(st2, 4_000_000L)

        // Congested channel at t=5ms: nothing may be sent
        val blocked = gate.pollForSend(bufferedAmount = 4096L, gateEnabled = true, nowNs = 5_000_000L)
        assertNull(blocked)

        // Channel clear at t=10ms: newest stick value AND the A tap (held via the edge ring)
        val out = gate.pollForSend(bufferedAmount = 0L, gateEnabled = true, nowNs = 10_000_000L)
        assertNotNull(out)
        assertEquals(0.9f, out!!.rx, 1e-4f)
        assertTrue("Brief A tap must remain held for >= 20 ms", (out.buttons and GamepadButtons.BTN_A) != 0)

        // 38-byte wire packet
        val buf = ByteBuffer.allocateDirect(GamepadState.PACKET_BYTES)
        out.writePacket38(buf, 42, 10.0, 0)
        assertEquals(38, buf.remaining())
    }

    @Test
    fun tapReleasesAfterHoldWindow() {
        val gate = InputGate()
        gate.submit(GamepadState().apply { buttons = GamepadButtons.BTN_A }, 0L)
        gate.submit(GamepadState().apply { buttons = 0 }, 1_000_000L)

        val held = gate.pollForSend(0L, true, 2_000_000L)
        assertNotNull(held)
        assertTrue((held!!.buttons and GamepadButtons.BTN_A) != 0)

        // After the 20 ms hold window a fresh sample goes out without the tap
        gate.submit(GamepadState().apply { buttons = 0; rx = 0.1f }, 30_000_000L)
        val after = gate.pollForSend(0L, true, 30_000_000L)
        assertNotNull(after)
        assertTrue((after!!.buttons and GamepadButtons.BTN_A) == 0)
    }
}
