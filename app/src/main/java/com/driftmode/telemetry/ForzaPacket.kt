package com.driftmode.telemetry

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Byte offsets inside the Forza Horizon 6 "Data Out" UDP packet (little-endian). One source of
 * truth: derived from the official field order, and checked against the table in
 * STAGE2_ASSIST_SPEC.md by a unit test. VERIFY LIVE with the debug screen (Speed vs hypot(vx, vz)).
 */
object ForzaOffsets {
    const val PACKET_LENGTH = 324
    const val PACKET_LENGTH_SHORT = 323 // documented fields add up to 323 bytes
    const val PACKET_LENGTH_MAX = 1500  // longer packets are assumed to keep the same leading layout

    const val IS_RACE_ON = 0            // S32
    const val TIMESTAMP_MS = 4          // U32
    const val VELOCITY_X = 32           // F32, local space, X right
    const val VELOCITY_Y = 36           // F32
    const val VELOCITY_Z = 40           // F32, local space, Z forward
    const val ANGULAR_VELOCITY_Y = 48   // F32, rad/s
    const val TIRE_SLIP_ANGLE_FL = 164  // F32
    const val TIRE_SLIP_ANGLE_FR = 168
    const val TIRE_SLIP_ANGLE_RL = 172
    const val TIRE_SLIP_ANGLE_RR = 176
    const val CAR_ORDINAL = 212         // S32
    const val SPEED = 256               // F32, m/s
    const val ACCEL = 315               // U8
    const val BRAKE = 316               // U8
    const val CLUTCH = 317              // U8
    const val HANDBRAKE = 318           // U8
    const val GEAR = 319                // U8
    const val STEER = 320               // S8, -127 left .. +127 right

    /** Highest offset the parser reads, plus one. */
    const val MIN_BYTES_READ = STEER + 1
}

/**
 * Preallocated, mutable parsed packet. Only the fields the assist and the log need.
 * [rxNs] and [seq] are filled by the receiver (System.nanoTime at receive, running counter).
 */
class ForzaTelemetry {
    @JvmField var raceOn: Int = 0
    @JvmField var timestampMs: Int = 0
    @JvmField var vx: Float = 0f
    @JvmField var vy: Float = 0f
    @JvmField var vz: Float = 0f
    @JvmField var angVelY: Float = 0f
    @JvmField var speed: Float = 0f
    @JvmField var slipFL: Float = 0f
    @JvmField var slipFR: Float = 0f
    @JvmField var slipRL: Float = 0f
    @JvmField var slipRR: Float = 0f
    @JvmField var carOrdinal: Int = 0
    @JvmField var accel: Int = 0
    @JvmField var brake: Int = 0
    @JvmField var clutch: Int = 0
    @JvmField var handBrake: Int = 0
    @JvmField var gear: Int = 0
    @JvmField var steer: Int = 0
    @JvmField var packetLength: Int = 0
    @JvmField var rxNs: Long = 0L
    @JvmField var seq: Long = 0L

    fun clear() {
        raceOn = 0; timestampMs = 0
        vx = 0f; vy = 0f; vz = 0f; angVelY = 0f; speed = 0f
        slipFL = 0f; slipFR = 0f; slipRL = 0f; slipRR = 0f
        carOrdinal = 0; accel = 0; brake = 0; clutch = 0; handBrake = 0; gear = 0; steer = 0
        packetLength = 0; rxNs = 0L; seq = 0L
    }
}

object ForzaPacket {
    const val OK = 0
    const val BAD_LENGTH = 1
    const val NOT_FINITE = 2

    fun reasonText(code: Int): String = when (code) {
        OK -> "ok"
        BAD_LENGTH -> "bad length"
        NOT_FINITE -> "NaN/Infinity"
        else -> "unknown"
    }

    /**
     * Parses [length] bytes of [buf] into [out]. Zero allocation, no locks. Accepts 323 up to 1500
     * bytes (Horizon sends 324; a longer packet is assumed to keep the same leading layout and the
     * debug screen's Speed check will show if it does not), rejects shorter or longer, and rejects packets whose consumed floats are NaN/Infinity.
     * On a non-OK result [out] must be treated as garbage (the receiver does not publish it).
     * [ForzaTelemetry.rxNs] and [ForzaTelemetry.seq] are left untouched.
     */
    fun parse(buf: ByteArray, length: Int, out: ForzaTelemetry): Int {
        if (length < ForzaOffsets.PACKET_LENGTH_SHORT || length > ForzaOffsets.PACKET_LENGTH_MAX) return BAD_LENGTH
        if (buf.size < length) return BAD_LENGTH

        out.packetLength = length
        out.raceOn = readS32(buf, ForzaOffsets.IS_RACE_ON)
        out.timestampMs = readS32(buf, ForzaOffsets.TIMESTAMP_MS)
        out.vx = readF32(buf, ForzaOffsets.VELOCITY_X)
        out.vy = readF32(buf, ForzaOffsets.VELOCITY_Y)
        out.vz = readF32(buf, ForzaOffsets.VELOCITY_Z)
        out.angVelY = readF32(buf, ForzaOffsets.ANGULAR_VELOCITY_Y)
        out.slipFL = readF32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_FL)
        out.slipFR = readF32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_FR)
        out.slipRL = readF32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_RL)
        out.slipRR = readF32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_RR)
        out.carOrdinal = readS32(buf, ForzaOffsets.CAR_ORDINAL)
        out.speed = readF32(buf, ForzaOffsets.SPEED)
        out.accel = readU8(buf, ForzaOffsets.ACCEL)
        out.brake = readU8(buf, ForzaOffsets.BRAKE)
        out.clutch = readU8(buf, ForzaOffsets.CLUTCH)
        out.handBrake = readU8(buf, ForzaOffsets.HANDBRAKE)
        out.gear = readU8(buf, ForzaOffsets.GEAR)
        out.steer = buf[ForzaOffsets.STEER].toInt() // S8: sign-extended by toInt()

        if (!(out.vx.isFinite() && out.vy.isFinite() && out.vz.isFinite() && out.angVelY.isFinite() &&
                out.speed.isFinite() && out.slipFL.isFinite() && out.slipFR.isFinite() &&
                out.slipRL.isFinite() && out.slipRR.isFinite())
        ) return NOT_FINITE
        return OK
    }

    /**
     * Offsets sanity check for the debug screen: the packet's Speed must match hypot(vx, vz)
     * within 5% (or 0.5 m/s at very low speed). If not, the offsets are wrong.
     */
    fun speedMatchesVelocity(speed: Float, vx: Float, vz: Float): Boolean {
        val h = hypot(vx, vz)
        val tol = max(0.5f, 0.05f * max(speed, h))
        return abs(speed - h) <= tol
    }

    private fun readU8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xFF

    private fun readS32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun readF32(b: ByteArray, o: Int): Float = Float.fromBits(readS32(b, o))
}
