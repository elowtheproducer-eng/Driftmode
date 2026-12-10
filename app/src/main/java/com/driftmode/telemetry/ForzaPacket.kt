package com.driftmode.telemetry

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Byte offsets inside the Forza "Data Out" UDP packet (little-endian).
 *
 * The first 232 bytes ("sled": IsRaceOn, velocity, angular velocity, tire slip, ...) are the same in
 * every Forza title. The "dash" block after it differs: Forza Horizon inserts 12 extra bytes first
 * (324-byte packet), Forza Motorsport does not (311 / 331-byte packets). The constants below are the
 * Horizon layout; the *_MOTORSPORT ones are the same fields without the 12-byte gap.
 */
object ForzaOffsets {
    const val PACKET_LENGTH = 324
    const val PACKET_LENGTH_SHORT = 323 // documented fields add up to 323 bytes
    const val PACKET_LENGTH_MAX = 1500  // kept for reference only: the parser no longer rejects long packets

    const val IS_RACE_ON = 0            // S32
    const val TIMESTAMP_MS = 4          // U32
    const val ACCELERATION_X = 20       // F32, local space m/s^2, X right (lateral g * 9.81)
    const val ACCELERATION_Y = 24       // F32, up
    const val ACCELERATION_Z = 28       // F32, forward (longitudinal)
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
    /** Car-local acceleration, m/s^2 (Forza sled only; 0 for other games). Divide by 9.81 for g. */
    @JvmField var accX: Float = 0f
    @JvmField var accY: Float = 0f
    @JvmField var accZ: Float = 0f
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
        accX = 0f; accY = 0f; accZ = 0f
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

    private const val F1_PACKET_MOTION = 0
    private const val F1_PACKET_CAR_TELEMETRY = 6
    private const val F1_MAX_CARS = 22
    private const val F1_MOTION_CAR_BYTES = 60
    private const val DIRT_PACKET_LENGTH = 264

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
     * Auto-detects Xbox Series X racing game UDP formats:
     * - Codemasters / EA F1 (F1 2019–2025+)
     * - Codemasters DiRT Rally 2.0 / EA Sports WRC / GRID Legends (264-byte UDP)
     * - Forza Horizon (4/5/6) & Forza Motorsport (7/2023) (sled + dash)
     *
     * Any length from [ForzaOffsets.MIN_CORE_BYTES] up is accepted. Fields past the end of the
     * packet are 0 and NaN/Infinity floats are replaced by 0.
     *
     * On [BAD_LENGTH] [out] must be treated as garbage (the receiver does not publish it).
     * [ForzaTelemetry.rxNs] and [ForzaTelemetry.seq] are left untouched.
     */
    fun parse(buf: ByteArray, length: Int, out: ForzaTelemetry): Int {
        val len = if (length > buf.size) buf.size else length
        if (len < ForzaOffsets.MIN_CORE_BYTES) return BAD_LENGTH
        out.accX = 0f; out.accY = 0f; out.accZ = 0f // only the Forza layout fills these

        // 1. Codemasters / EA F1 (2019..2030): first two bytes are m_packetFormat (uint16 LE)
        val maybeF1Format = u16(buf, 0, len)
        if (maybeF1Format in 2019..2030) {
            return parseF1(buf, len, maybeF1Format, out)
        }

        // 2. Codemasters DiRT Rally 2.0 / EA WRC / GRID (264 bytes, 66 floats, TotalTime >= 0 at offset 0)
        if (len == DIRT_PACKET_LENGTH && isDirtPacket(buf, len)) {
            return parseDirt(buf, len, out)
        }

        // 3. Forza Horizon / Forza Motorsport (and generic sled-compatible UDP)
        out.packetLength = len
        out.raceOn = s32(buf, ForzaOffsets.IS_RACE_ON, len)
        out.timestampMs = s32(buf, ForzaOffsets.TIMESTAMP_MS, len)
        out.accX = f32(buf, ForzaOffsets.ACCELERATION_X, len)
        out.accY = f32(buf, ForzaOffsets.ACCELERATION_Y, len)
        out.accZ = f32(buf, ForzaOffsets.ACCELERATION_Z, len)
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

    private fun parseF1(buf: ByteArray, len: Int, format: Int, out: ForzaTelemetry): Int {
        out.clear()
        out.packetLength = len
        out.raceOn = 1

        val headerBytes = when {
            format >= 2023 -> 29
            format >= 2020 -> 24
            else -> 23
        }
        val packetId = u8(buf, if (format >= 2023) 6 else 5, len)
        val sessionTime = f32(buf, if (format >= 2023) 15 else 14, len)
        out.timestampMs = (sessionTime * 1000f).toInt()
        val playerIdx = u8(buf, if (format >= 2023) 27 else 22, len).coerceIn(0, F1_MAX_CARS - 1)

        if (packetId == F1_PACKET_MOTION) {
            val base = headerBytes + playerIdx * F1_MOTION_CAR_BYTES
            if (base + F1_MOTION_CAR_BYTES <= len) {
                val wvx = f32(buf, base + 12, len)
                val wvy = f32(buf, base + 16, len)
                val wvz = f32(buf, base + 20, len)
                val fx = s16(buf, base + 24, len) / 32767f
                val fy = s16(buf, base + 26, len) / 32767f
                val fz = s16(buf, base + 28, len) / 32767f
                val rx = s16(buf, base + 30, len) / 32767f
                val ry = s16(buf, base + 32, len) / 32767f
                val rz = s16(buf, base + 34, len) / 32767f
                out.vx = wvx * rx + wvy * ry + wvz * rz
                out.vy = wvy
                out.vz = wvx * fx + wvy * fy + wvz * fz
                out.speed = hypot(out.vx, out.vz)
                return OK
            }
            return PARTIAL
        }

        if (packetId == F1_PACKET_CAR_TELEMETRY) {
            val stride = if (format >= 2021) 60 else 58
            val base = headerBytes + playerIdx * stride
            if (base + 16 <= len) {
                val kmh = u16(buf, base, len)
                val mps = kmh / 3.6f
                out.speed = mps
                out.vz = mps
                out.accel = (f32(buf, base + 2, len).coerceIn(0f, 1f) * 255f).roundToInt()
                out.steer = (f32(buf, base + 6, len).coerceIn(-1f, 1f) * 127f).roundToInt()
                out.brake = (f32(buf, base + 10, len).coerceIn(0f, 1f) * 255f).roundToInt()
                out.clutch = ((u8(buf, base + 14, len).coerceIn(0, 100) * 255) / 100)
                out.gear = s8(buf, base + 15, len)
                return OK
            }
            return PARTIAL
        }

        return PARTIAL
    }

    private fun isDirtPacket(buf: ByteArray, len: Int): Boolean {
        val rawFirst = s32(buf, 0, len)
        if (rawFirst == 0 || rawFirst == 1) return false // Forza IsRaceOn
        val totalTime = f32(buf, 0, len)
        val speed = f32(buf, 28, len)
        return totalTime > 0f && totalTime < 1_000_000f && speed in 0f..200f
    }

    private fun parseDirt(buf: ByteArray, len: Int, out: ForzaTelemetry): Int {
        out.clear()
        out.packetLength = len
        out.raceOn = 1
        out.timestampMs = (f32(buf, 0, len) * 1000f).toInt()
        out.speed = f32(buf, 28, len)
        val wvx = f32(buf, 32, len)
        val wvy = f32(buf, 36, len)
        val wvz = f32(buf, 40, len)
        val rx = f32(buf, 44, len)
        val ry = f32(buf, 48, len)
        val rz = f32(buf, 52, len)
        val fx = f32(buf, 56, len)
        val fy = f32(buf, 60, len)
        val fz = f32(buf, 64, len)
        out.vx = wvx * rx + wvy * ry + wvz * rz
        out.vy = wvy
        out.vz = wvx * fx + wvy * fy + wvz * fz
        out.accel = (f32(buf, 116, len).coerceIn(0f, 1f) * 255f).roundToInt()
        out.steer = (f32(buf, 120, len).coerceIn(-1f, 1f) * 127f).roundToInt()
        out.brake = (f32(buf, 124, len).coerceIn(0f, 1f) * 255f).roundToInt()
        out.clutch = (f32(buf, 128, len).coerceIn(0f, 1f) * 255f).roundToInt()
        out.gear = f32(buf, 132, len).roundToInt()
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

    private fun u16(b: ByteArray, o: Int, len: Int): Int =
        if (o + 2 > len) 0 else (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun s16(b: ByteArray, o: Int, len: Int): Int {
        val v = u16(b, o, len)
        return if ((v and 0x8000) != 0) v or -0x10000 else v
    }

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
