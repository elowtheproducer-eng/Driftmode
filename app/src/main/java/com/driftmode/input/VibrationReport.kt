package com.driftmode.input

import kotlin.math.roundToInt

/**
 * Rumble request sent by the console over the stream's "input" data channel (report type 128).
 * Layout (bytes): [0] type = 128, [2] rumble type (0 = four motor), [3] gamepad index,
 * [4] left motor %, [5] right motor %, [6] left trigger motor %, [7] right trigger motor %,
 * [8..9] duration ms (LE), [10..11] start delay ms (LE), [12] repeat.
 */
class VibrationReport {
    @JvmField var gamepadIndex: Int = 0
    @JvmField var left: Int = 0           // 0..100
    @JvmField var right: Int = 0          // 0..100
    @JvmField var leftTrigger: Int = 0    // 0..100 (Android has no API for trigger motors)
    @JvmField var rightTrigger: Int = 0   // 0..100
    @JvmField var durationMs: Int = 0
    @JvmField var delayMs: Int = 0
    @JvmField var repeat: Int = 0

    fun copyFrom(o: VibrationReport) {
        gamepadIndex = o.gamepadIndex; left = o.left; right = o.right
        leftTrigger = o.leftTrigger; rightTrigger = o.rightTrigger
        durationMs = o.durationMs; delayMs = o.delayMs; repeat = o.repeat
    }
}

object VibrationParser {
    const val REPORT_TYPE_VIBRATION = 128
    const val MIN_LENGTH = 13

    /** Returns true and fills [out] when [buf] holds a vibration report; false for any other message. */
    fun parse(buf: ByteArray, length: Int, out: VibrationReport): Boolean {
        if (length < MIN_LENGTH || buf.size < length) return false
        if ((buf[0].toInt() and 0xFF) != REPORT_TYPE_VIBRATION) return false
        out.gamepadIndex = u8(buf, 3)
        out.left = u8(buf, 4).coerceIn(0, 100)
        out.right = u8(buf, 5).coerceIn(0, 100)
        out.leftTrigger = u8(buf, 6).coerceIn(0, 100)
        out.rightTrigger = u8(buf, 7).coerceIn(0, 100)
        out.durationMs = u8(buf, 8) or (u8(buf, 9) shl 8)
        out.delayMs = u8(buf, 10) or (u8(buf, 11) shl 8)
        out.repeat = u8(buf, 12)
        return true
    }

    /** Motor percent (0..100) and user strength (0..1) to Android amplitude 0..255. 0 means "motor off". */
    fun amplitude(percent: Int, strength: Float): Int {
        val s = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 1f
        return (percent.coerceIn(0, 100) / 100f * s * 255f).roundToInt().coerceIn(0, 255)
    }

    /** Effect length: the game's duration, bounded so a lost "stop" report can never leave it buzzing. */
    fun effectMs(durationMs: Int): Int = if (durationMs <= 0) 100 else durationMs.coerceIn(20, 2000)

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF
}
