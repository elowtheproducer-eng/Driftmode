package com.driftmode.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VibrationReportTest {
    private fun report(left: Int, right: Int, lt: Int, rt: Int, dur: Int, delay: Int, repeat: Int, pad: Int = 0): ByteArray {
        val b = ByteArray(13)
        b[0] = 128.toByte()
        b[2] = 0
        b[3] = pad.toByte()
        b[4] = left.toByte(); b[5] = right.toByte(); b[6] = lt.toByte(); b[7] = rt.toByte()
        b[8] = (dur and 0xFF).toByte(); b[9] = ((dur shr 8) and 0xFF).toByte()
        b[10] = (delay and 0xFF).toByte(); b[11] = ((delay shr 8) and 0xFF).toByte()
        b[12] = repeat.toByte()
        return b
    }

    @Test
    fun parsesAllFields() {
        val r = VibrationReport()
        assertTrue(VibrationParser.parse(report(80, 30, 10, 20, 300, 5, 2, pad = 1), 13, r))
        assertEquals(1, r.gamepadIndex)
        assertEquals(80, r.left); assertEquals(30, r.right)
        assertEquals(10, r.leftTrigger); assertEquals(20, r.rightTrigger)
        assertEquals(300, r.durationMs); assertEquals(5, r.delayMs); assertEquals(2, r.repeat)
    }

    @Test
    fun durationIsLittleEndian16Bit() {
        val r = VibrationReport()
        assertTrue(VibrationParser.parse(report(1, 1, 0, 0, 0x1234, 0x0102, 0), 13, r))
        assertEquals(0x1234, r.durationMs)
        assertEquals(0x0102, r.delayMs)
    }

    @Test
    fun otherMessagesAndShortBuffersAreIgnored() {
        val r = VibrationReport()
        val server = ByteArray(14).also { it[0] = 16 } // server metadata
        assertFalse(VibrationParser.parse(server, 14, r))
        assertFalse(VibrationParser.parse(report(1, 1, 0, 0, 1, 0, 0), 12, r))
        assertFalse(VibrationParser.parse(ByteArray(0), 0, r))
    }

    @Test
    fun percentOver100IsClamped() {
        val r = VibrationReport()
        assertTrue(VibrationParser.parse(report(200, 255, 0, 0, 100, 0, 0), 13, r))
        assertEquals(100, r.left); assertEquals(100, r.right)
    }

    @Test
    fun amplitudeMapping() {
        assertEquals(0, VibrationParser.amplitude(0, 1f))
        assertEquals(255, VibrationParser.amplitude(100, 1f))
        assertEquals(128, VibrationParser.amplitude(50, 1f))
        assertEquals(64, VibrationParser.amplitude(50, 0.5f))
        assertEquals(0, VibrationParser.amplitude(100, 0f))
        assertEquals(255, VibrationParser.amplitude(100, Float.NaN))
    }

    @Test
    fun effectLengthIsBounded() {
        assertEquals(100, VibrationParser.effectMs(0))
        assertEquals(20, VibrationParser.effectMs(5))
        assertEquals(300, VibrationParser.effectMs(300))
        assertEquals(2000, VibrationParser.effectMs(60000))
    }
}
