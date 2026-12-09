package com.driftmode.telemetry

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Byte offsets inside the Forza "Data Out" UDP packet (little-endian).
 *
 * The first 232 bytes ("sled": IsRaceOn, velocity, angular velocity, tire slip, ...) are the same in
 * every Forza title. The "dash" block after it differs: Forza Horizon inserts 12 extra bytes first
 * (324-byte packet), Forza Motorsport does not (311 / 331-byte packets). The constants below are the
 * Horizon layout; the *_MOTORSPORT ones are the same fields without the 12-byte gap.
 * VERIFY LIVE with the debug screen (Speed vs hypot(vx, vz)).
 */
object ForzaOffsets {
    const val PACKET_LENGTH = 324
    const val PACKET_LENGTH_SHORT = 323 // documented fields add up to 323 bytes
    const val PACKET_LENGTH_MAX = 1500  // kept for reference only: the parser no longer rejects long packets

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

    /** Extra bytes Horizon puts between the sled and the dash block. */
    const val HORIZON_GAP = 12
    const val SPEED_MOTORSPORT = SPEED - HORIZON_GAP
    const val ACCEL_MOTORSPORT = ACCEL - HORIZON_GAP
    const val BRAKE_MOTORSPORT = BRAKE - HORIZON_GAP
    const val CLUTCH_MOTORSPORT = CLUTCH - HORIZON_GAP
    const val HANDBRAKE_MOTORSPORT = HANDBRAKE - HORIZON_GAP
    const val GEAR_MOTORSPORT = GEAR - HORIZON_GAP
    const val STEER_MOTORSPORT = STEER - HORIZON_GAP

    /** Highest offset the Horizon layout reads, plus one. */
    const val MIN_BYTES_READ = STEER + 1

    /** Smallest packet that still carries IsRaceOn, velocity (x, y, z) and angular velocity. */
    const val MIN_CORE_BYTES = ANGULAR_VELOCITY_Y + 4
}

/**
 * Preallocated, mutable parsed packet. Only the fields the assist and the log need.
 * [rxNs] and [seq] are filled by the receiver (System.nanoTime at receive, running counter).
 * Fields that the packet was too short to contain stay 0.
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
    /** 12 when the dash block was read with the Horizon layout, 0 for the Motorsport layout. */
    @JvmField var layoutGap: Int = 0
    @JvmField var rxNs: Long = 0L
    @JvmField var seq: Long = 0L

    fun clear() {
        raceOn = 0; timestampMs = 0
        vx = 0f; vy = 0f; vz = 0f; angVelY = 0f; speed = 0f
        slipFL = 0f; slipFR = 0f; slipRL = 0f; slipRR = 0f
        carOrdinal = 0; accel = 0; brake = 0; clutch = 0; handBrake = 0; gear = 0; steer = 0
        packetLength = 0; layoutGap = 0; rxNs = 0L; seq = 0L
    }
}

object ForzaPacket {
    /** Full dash block was present and read. */
    const val OK = 0
    /** Too short to hold even the velocity fields: nothing usable. Not published. */
    const val BAD_LENGTH = 1
    /** Kept for compatibility; the parser no longer rejects NaN/Infinity, it zeroes them. */
    const val NOT_FINITE = 2
    /** Accepted, but the packet was shorter than a full dash packet: missing fields are 0. Published. */
    const val PARTIAL = 3

    /** True for every result the receiver should publish. */
    fun isUsable(code: Int): Boolean = code == OK || code == PARTIAL

    fun reasonText(code: Int): String = when (code) {
        OK -> "ok"
        BAD_LENGTH -> "too short to hold any telemetry"
        NOT_FINITE -> "NaN/Infinity"
        PARTIAL -> "short packet, some fields missing"
        else -> "unknown"
    }

    /**
     * Parses [length] bytes of [buf] into [out]. Zero allocation, no locks, never throws.
     *
     * Lenient on purpose: any length from [ForzaOffsets.MIN_CORE_BYTES] up is accepted. Fields that lie
     * past the end of the packet are 0, NaN/Infinity floats are replaced by 0, and the dash layout
     * (Horizon, 12-byte gap, or Motorsport, no gap) is chosen from the length and double-checked by
     * comparing the packet's Speed with hypot(vx, vz). If the speed field lies past the end of a short
     * packet, Speed falls back to hypot(vx, vz); a speed that is present but disagrees is kept as sent,
     * so the debug screen can flag it.
     *
     * On [BAD_LENGTH] [out] must be treated as garbage (the receiver does not publish it).
     * [ForzaTelemetry.rxNs] and [ForzaTelemetry.seq] are left untouched.
     */
    fun parse(buf: ByteArray, length: Int, out: ForzaTelemetry): Int {
        val len = if (length > buf.size) buf.size else length
        if (len < ForzaOffsets.MIN_CORE_BYTES) return BAD_LENGTH

        out.packetLength = len
        out.raceOn = s32(buf, ForzaOffsets.IS_RACE_ON, len)
        out.timestampMs = s32(buf, ForzaOffsets.TIMESTAMP_MS, len)
        out.vx = f32(buf, ForzaOffsets.VELOCITY_X, len)
        out.vy = f32(buf, ForzaOffsets.VELOCITY_Y, len)
        out.vz = f32(buf, ForzaOffsets.VELOCITY_Z, len)
        out.angVelY = f32(buf, ForzaOffsets.ANGULAR_VELOCITY_Y, len)
        out.slipFL = f32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_FL, len)
        out.slipFR = f32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_FR, len)
        out.slipRL = f32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_RL, len)
        out.slipRR = f32(buf, ForzaOffsets.TIRE_SLIP_ANGLE_RR, len)
        out.carOrdinal = s32(buf, ForzaOffsets.CAR_ORDINAL, len)

        val gap = chooseGap(buf, len, out.vx, out.vz)
        out.layoutGap = gap
        val speedOff = ForzaOffsets.SPEED_MOTORSPORT + gap
        val speedPresent = speedOff + 4 <= len
        out.speed = if (speedPresent) f32(buf, speedOff, len) else hypot(out.vx, out.vz)
        out.accel = u8(buf, ForzaOffsets.ACCEL_MOTORSPORT + gap, len)
        out.brake = u8(buf, ForzaOffsets.BRAKE_MOTORSPORT + gap, len)
        out.clutch = u8(buf, ForzaOffsets.CLUTCH_MOTORSPORT + gap, len)
        out.handBrake = u8(buf, ForzaOffsets.HANDBRAKE_MOTORSPORT + gap, len)
        out.gear = u8(buf, ForzaOffsets.GEAR_MOTORSPORT + gap, len)
        out.steer = s8(buf, ForzaOffsets.STEER_MOTORSPORT + gap, len)

        return if (ForzaOffsets.STEER_MOTORSPORT + gap + 1 <= len) OK else PARTIAL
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

    /**
     * 12 (Horizon) or 0 (Motorsport). Starts from the usual length for each game and lets the packet
     * overrule it when exactly one of the two candidate Speed fields agrees with hypot(vx, vz).
     */
    private fun chooseGap(buf: ByteArray, len: Int, vx: Float, vz: Float): Int {
        val byLength = if (len == 311 || len == 331) 0 else if (len > 311) ForzaOffsets.HORIZON_GAP else 0
        val horizonSpeedEnd = ForzaOffsets.SPEED + 4
        if (len < horizonSpeedEnd) return 0
        val okHorizon = speedMatchesVelocity(f32(buf, ForzaOffsets.SPEED, len), vx, vz)
        val okMotorsport = speedMatchesVelocity(f32(buf, ForzaOffsets.SPEED_MOTORSPORT, len), vx, vz)
        return when {
            okHorizon && !okMotorsport -> ForzaOffsets.HORIZON_GAP
            okMotorsport && !okHorizon -> 0
            else -> byLength
        }
    }

    private fun u8(b: ByteArray, o: Int, len: Int): Int = if (o < len) b[o].toInt() and 0xFF else 0

    private fun s8(b: ByteArray, o: Int, len: Int): Int = if (o < len) b[o].toInt() else 0 // sign-extended

    private fun s32(b: ByteArray, o: Int, len: Int): Int =
        if (o + 4 > len) 0 else
            (b[o].toInt() and 0xFF) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or
                ((b[o + 3].toInt() and 0xFF) shl 24)

    /** Float read that turns NaN / Infinity / missing bytes into 0. */
    private fun f32(b: ByteArray, o: Int, len: Int): Float {
        val v = Float.fromBits(s32(b, o, len))
        return if (v.isFinite()) v else 0f
    }
}
