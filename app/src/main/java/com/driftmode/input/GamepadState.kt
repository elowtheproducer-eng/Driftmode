package com.driftmode.input

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot

object GamepadButtons {
    const val BTN_MENU = 1 shl 2
    const val BTN_VIEW = 1 shl 3
    const val BTN_A = 1 shl 4
    const val BTN_B = 1 shl 5
    const val BTN_X = 1 shl 6
    const val BTN_Y = 1 shl 7
    const val BTN_DPAD_UP = 1 shl 8
    const val BTN_DPAD_DOWN = 1 shl 9
    const val BTN_DPAD_LEFT = 1 shl 10
    const val BTN_DPAD_RIGHT = 1 shl 11
    const val BTN_LB = 1 shl 12
    const val BTN_RB = 1 shl 13
    const val BTN_L3 = 1 shl 14
    const val BTN_R3 = 1 shl 15
    const val BTN_XBOX = 1 shl 1
}

/**
 * Mutable zero-allocation Xbox gamepad state (38-byte Xbox wire protocol).
 * Vertical stick axes follow `+1.0 = UP`, `-1.0 = DOWN`.
 */
class GamepadState {
    var buttons: Int = 0
    var lx: Float = 0f
    var ly: Float = 0f
    var rx: Float = 0f
    var ry: Float = 0f
    var lt: Float = 0f
    var rt: Float = 0f

    fun clear() {
        buttons = 0
        lx = 0f; ly = 0f
        rx = 0f; ry = 0f
        lt = 0f; rt = 0f
    }

    fun copyFrom(other: GamepadState) {
        buttons = other.buttons
        lx = other.lx; ly = other.ly
        rx = other.rx; ry = other.ry
        lt = other.lt; rt = other.rt
    }

    fun writePacket38(buf: ByteBuffer, seq: Int, timestampMs: Double, gamepadIndex: Int = 0) {
        buf.order(ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        buf.putShort(0, 2.toShort()) // ReportTypes.Gamepad
        buf.putInt(2, seq)
        buf.putDouble(6, timestampMs)
        buf.put(14, 1.toByte())
        buf.put(15, gamepadIndex.toByte())
        buf.putShort(16, (buttons and 0xFFFF).toShort())
        buf.putShort(18, normAxis(lx))
        buf.putShort(20, normAxis(-ly))
        buf.putShort(22, normAxis(rx))
        buf.putShort(24, normAxis(-ry))
        buf.putShort(26, normTrigger(lt))
        buf.putShort(28, normTrigger(rt))
        buf.putInt(30, 1) // PhysicalPhysicality (LE)
        buf.put(34, 0.toByte()); buf.put(35, 0.toByte()); buf.put(36, 0.toByte()); buf.put(37, 1.toByte())
        buf.position(0)
        buf.limit(38)
    }

    companion object {
        const val PACKET_BYTES = 38

        fun normAxis(v: Float): Short {
            val s = (v.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32767, 32767)
            return s.toShort()
        }

        fun normTrigger(v: Float): Short {
            val s = (v.coerceIn(0f, 1f) * 65535f).toInt().coerceIn(0, 65535)
            return s.toShort()
        }

        fun radialClampPair(x: Float, y: Float, out2: FloatArray) {
            val m = hypot(x.toDouble(), y.toDouble()).toFloat()
            if (m > 1f) {
                out2[0] = x / m
                out2[1] = y / m
            } else {
                out2[0] = x
                out2[1] = y
            }
        }
    }
}
