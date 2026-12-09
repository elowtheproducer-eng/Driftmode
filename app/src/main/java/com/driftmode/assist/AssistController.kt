package com.driftmode.assist

import com.driftmode.telemetry.ForzaTelemetry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max

/**
 * Telemetry drift assist. Pure Kotlin, no Android imports, deterministic, zero allocation per tick.
 *
 * Frame: the car's local frame (X right, Z forward). Steering sign: positive = right.
 *   beta = atan2(vx, max(vz, eps))  (> 0: travelling right of where the nose points)
 *
 * Angle-hold law:   u = Kff*beta + Kp*(beta - beta*) + Kd*betaDot,   beta* = -stick * betaMax
 * Counter-steer:    u = stick + Kff*beta
 * Output:           (1 - aEff) * stick + aEff * lowpass(clamp(u)),  then a slew limit while assist is
 *                   (or was just) active. With no assist influence the output is exactly the stick.
 *
 * Telemetry is sample-and-hold: beta and betaDot only update when a new packet arrives, using packet
 * timestamps for the spacing. Gains are conservative because the whole loop (input, game frame,
 * telemetry back) is roughly 30 to 50 ms.
 */
class AssistController {
    companion object {
        const val FRESH_NS = 120_000_000L
        const val MIN_SPEED = 8f                  // m/s
        const val MAX_VALID_BETA = 1.4835f        // 85 degrees: beyond this it is a spin, not a drift
        const val ENTER_DWELL_S = 0.05f
        const val RAMP_UP_S = 0.15f
        const val RAMP_DOWN_S = 0.20f
        const val STALE_FADE_S = 0.15f
        const val BETA_LP_HZ = 10f
        const val BETADOT_LP_HZ = 12f
        const val OUT_LP_HZ = 15f
        const val SLEW_PER_SEC = 12f
        const val OVERRIDE_A = 0.3f
        const val OVERRIDE_HOLD_S = 0.25f
        const val OVERRIDE_RECOVER_S = 0.30f
        const val DEFLECT_TRIGGER = 0.85f
        const val DEFLECT_REARM = 0.80f
        const val BETA_EPS_VZ = 0.1f

        private const val TWO_PI = (2.0 * PI).toFloat()
        private const val DEG_TO_RAD = (PI / 180.0).toFloat()

        private fun alpha(dt: Float, hz: Float): Float {
            val tau = 1f / (TWO_PI * hz)
            return dt / (dt + tau)
        }
    }

    // ---- outputs, readable by the loop / UI / logger ----
    var output: Float = 0f
        private set
    /** Filtered body slip angle, radians. */
    var beta: Float = 0f
        private set
    var betaDot: Float = 0f
        private set
    var targetBeta: Float = 0f
        private set
    /** Effective assist weight actually applied this tick (engagement x strength x override), 0..1. */
    var assistWeight: Float = 0f
        private set
    /** Engagement ramp alone, 0..1. */
    var engagement: Float = 0f
        private set
    var latched: Boolean = false
        private set
    var telemetryFresh: Boolean = false
        private set
    /** Seconds between the last two packets as used for the derivative (debug). */
    var packetDtSec: Float = 0f
        private set

    // ---- internal state ----
    private var lastSeq = -1L
    private var havePkt = false
    private var prevTsMs = 0
    private var prevRxNs = 0L
    private var heldRaceOn = 0
    private var heldSpeed = 0f
    private var heldVz = 0f
    private var betaInit = false
    private var dwell = 0f
    private var a = 0f
    private var ovr = 1f
    private var ovrHold = 0f
    private var deflectArmed = true
    private var uLp = 0f
    private var uInit = false
    private var lagging = false

    /** [startOutput]: where the previous steering was, so the first ticks ease to the stick. */
    fun reset(startOutput: Float = 0f) {
        output = if (startOutput.isFinite()) startOutput.coerceIn(-1f, 1f) else 0f
        beta = 0f; betaDot = 0f; targetBeta = 0f
        assistWeight = 0f; engagement = 0f
        latched = false; telemetryFresh = false; packetDtSec = 0f
        lastSeq = -1L; havePkt = false; prevTsMs = 0; prevRxNs = 0L
        heldRaceOn = 0; heldSpeed = 0f; heldVz = 0f
        betaInit = false; dwell = 0f; a = 0f
        ovr = 1f; ovrHold = 0f; deflectArmed = true
        uLp = 0f; uInit = false
        lagging = true
    }

    /**
     * @param stickIn stick after deadzone, before shaping (-1..1), used for the user override
     * @param shaped output of [StickShaper], -1..1
     * @param flick true on the tick [StickShaper] detected a deliberate flick
     * @param nowNs System.nanoTime() style clock, same clock as [ForzaTelemetry.rxNs]
     * @param t latest telemetry, or null
     * @param maxLock the user's max lock limit, 0.2..1
     * @return wheel-equivalent steering value in -maxLock..maxLock (before curve/scale/invert trim)
     */
    fun tick(
        stickIn: Float,
        shaped: Float,
        flick: Boolean,
        nowNs: Long,
        dtSec: Float,
        t: ForzaTelemetry?,
        tuning: AssistTuning,
        maxLock: Float
    ): Float {
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.0001f
        val lock = if (maxLock.isFinite()) maxLock.coerceIn(0.2f, 1.0f) else 1.0f
        val stick = if (stickIn.isFinite()) stickIn.coerceIn(-1f, 1f) else 0f
        val s = (if (shaped.isFinite()) shaped else 0f).coerceIn(-lock, lock)

        // ---- telemetry intake (sample and hold) ----
        var fresh = false
        if (t != null) {
            val rx = t.rxNs
            if (rx != 0L) {
                val age = max(0L, nowNs - rx)
                fresh = age <= FRESH_NS
                if (fresh) {
                    val seq = t.seq
                    if (seq != lastSeq) {
                        lastSeq = seq
                        onNewPacket(t.vx, t.vz, t.speed, t.raceOn, t.timestampMs, rx)
                    }
                }
            }
        }
        telemetryFresh = fresh

        // ---- engagement ----
        val enter = tuning.engageAngleDeg.coerceIn(3f, 12f) * DEG_TO_RAD
        val exit = enter * 0.5f
        val absBeta = abs(beta)
        val valid = fresh && betaInit && heldRaceOn == 1 && heldSpeed > MIN_SPEED &&
            heldVz > 0f && absBeta < MAX_VALID_BETA
        if (!valid) {
            latched = false
            dwell = 0f
        } else if (!latched) {
            if (absBeta > enter) {
                dwell += dt
                if (dwell >= ENTER_DWELL_S) latched = true
            } else {
                dwell = 0f
            }
        } else if (absBeta < exit) {
            latched = false
            dwell = 0f
        }

        val aTarget = if (latched) 1f else 0f
        if (aTarget > a) {
            a = (a + dt / RAMP_UP_S).coerceAtMost(aTarget)
        } else if (aTarget < a) {
            val fade = if (fresh) RAMP_DOWN_S else STALE_FADE_S
            a = (a - dt / fade).coerceAtLeast(aTarget)
        }
        engagement = a

        // ---- user override: a flick, or crossing 85% deflection, pulls the assist back at once ----
        var trigger = flick
        if (abs(stick) > DEFLECT_TRIGGER) {
            if (deflectArmed) {
                trigger = true
                deflectArmed = false
            }
        } else if (abs(stick) < DEFLECT_REARM) {
            deflectArmed = true
        }
        if (trigger) {
            ovr = OVERRIDE_A
            ovrHold = OVERRIDE_HOLD_S
        } else if (ovrHold > 0f) {
            ovrHold -= dt
        } else if (ovr < 1f) {
            ovr = (ovr + dt * (1f - OVERRIDE_A) / OVERRIDE_RECOVER_S).coerceAtMost(1f)
        }

        val strength = if (tuning.assistStrength.isFinite()) tuning.assistStrength.coerceIn(0f, 1f) else 0f
        val aEff = (a * ovr * strength).coerceIn(0f, 1f)
        assistWeight = aEff

        // ---- control law ----
        val betaMax = tuning.maxDriftAngleDeg.coerceIn(15f, 60f) * DEG_TO_RAD
        val tgt = -s * betaMax
        targetBeta = tgt
        val uRaw: Float = if (!betaInit) {
            s
        } else when (tuning.assistStyle) {
            AssistStyle.ANGLE_HOLD ->
                tuning.kff * beta + tuning.kp * (beta - tgt) + tuning.kd * betaDot
            AssistStyle.COUNTERSTEER_ONLY ->
                s + tuning.kff * beta
        }
        val uClamped = (if (uRaw.isFinite()) uRaw else s).coerceIn(-lock, lock)
        if (!betaInit) {
            uInit = false
            uLp = s
        } else if (!uInit) {
            uLp = uClamped
            uInit = true
        } else {
            uLp += alpha(dt, OUT_LP_HZ) * (uClamped - uLp)
        }

        // ---- blend, then slew while assist is or was just active ----
        val blended = if (aEff <= 0f) s else ((1f - aEff) * s + aEff * uLp).coerceIn(-lock, lock)
        var y = blended
        if (aEff > 1e-4f || lagging) {
            val maxStep = SLEW_PER_SEC * dt
            y = output + (blended - output).coerceIn(-maxStep, maxStep)
            lagging = abs(y - blended) > 1e-6f
        }
        output = y
        return y
    }

    private fun onNewPacket(vx: Float, vz: Float, speed: Float, raceOn: Int, tsMs: Int, rxNs: Long) {
        heldRaceOn = raceOn
        heldSpeed = speed
        heldVz = vz

        // Spacing between packets: the game's own millisecond timestamp when it looks sane,
        // otherwise receive times (which jitter more on Wi-Fi).
        var dtPkt = 0.01f
        if (havePkt) {
            val tsDelta = tsMs - prevTsMs // Int wrap-around is fine
            dtPkt = if (tsDelta in 2..100) {
                tsDelta / 1000f
            } else {
                ((rxNs - prevRxNs) / 1_000_000_000f).coerceIn(0.002f, 0.1f)
            }
        }
        havePkt = true
        prevTsMs = tsMs
        prevRxNs = rxNs
        packetDtSec = dtPkt

        val betaRaw = atan2(vx, max(vz, BETA_EPS_VZ))
        val drivingSample = raceOn == 1 && speed > MIN_SPEED && vz > 0f && betaRaw.isFinite()
        if (!drivingSample) {
            // Slip angle is meaningless here (stopped, reversing, menu). Start clean on re-entry.
            betaInit = false
            beta = if (betaRaw.isFinite()) betaRaw else 0f
            betaDot = 0f
            return
        }
        if (!betaInit) {
            beta = betaRaw
            betaDot = 0f
            betaInit = true
            return
        }
        val prevBeta = beta
        beta += alpha(dtPkt, BETA_LP_HZ) * (betaRaw - beta)
        val rawDot = (beta - prevBeta) / dtPkt
        betaDot += alpha(dtPkt, BETADOT_LP_HZ) * (rawDot - betaDot)
    }
}
