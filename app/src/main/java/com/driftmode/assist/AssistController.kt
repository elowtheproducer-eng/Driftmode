package com.driftmode.assist

import com.driftmode.telemetry.ForzaTelemetry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sign

/**
 * Self-adapting, closed-loop Car Director for drifting.
 * Pure Kotlin, no Android imports, deterministic, zero allocation per tick.
 *
 * Frame: the car's local frame (X right, Z forward). Steering sign: positive = right.
 *   beta = atan2(vx, max(vz, eps))  (> 0: travelling right of where the nose points, i.e. left-hand drift)
 *
 * Car Director stick model (Angle Hold):
 *   - Stick deflects -> integrates latched [targetBeta] in the requested direction (mid-slide nudges
 *     widen, tighten, or walk back to 0°).
 *   - Stick centered -> [targetBeta] stays LATCHED hands-off; the controller works the wheels to hold it.
 *   - Opposite stick / rapid swing -> Cross-Boost rapidly sweeps [targetBeta] across 0° and eases hold
 *     so the car transitions cleanly to the other side.
 *
 * Full telemetry fusion & self-adaptation:
 *   - Fuses body slip (beta, betaDot), instant yaw rate (-angVelY), throttle (accel), handbrake,
 *     and front/rear tire slips (slipFL/FR/RL/RR).
 *   - Monitors how the car actually responds to recent steering outputs: boosts authority when
 *     sluggish (e.g. Normal steering) and increases yaw/slip damping while trimming gain when
 *     oscillating/fishtailing (e.g. Simulation steering).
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
        const val BETA_LP_HZ = 12f
        const val BETADOT_LP_HZ = 14f
        const val YAW_LP_HZ = 18f
        const val OUT_LP_HZ = 20f
        const val SLEW_PER_SEC = 12f
        const val OVERRIDE_A = 0.3f
        const val OVERRIDE_HOLD_S = 0.25f
        const val OVERRIDE_RECOVER_S = 0.30f
        const val DEFLECT_TRIGGER = 0.85f
        const val DEFLECT_REARM = 0.80f
        const val BETA_EPS_VZ = 0.1f

        // Car Director latched target integration
        const val TARGET_RATE_RAD_S = 1.65f       // ~95 deg/s at full stick
        const val CROSS_BOOST_MULT = 2.6f         // rapid swing when pushing opposite to latched angle
        const val TARGET_STICK_EXP = 1.35f        // fine control near center, fast at full lock

        // Power / traction feedforward & adaptive bounds
        const val POWER_FF_GAIN = 0.28f
        const val YAW_DAMP_BLEND = 0.35f
        const val ADAPT_GAIN_MIN = 0.55f
        const val ADAPT_GAIN_MAX = 1.75f
        const val ADAPT_DAMP_MIN = 0.80f
        const val ADAPT_DAMP_MAX = 2.15f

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
    /** Live self-adapted authority multiplier (0.55..1.75). */
    var adaptGain: Float = 1f
        private set
    /** Live self-adapted damping multiplier (0.80..2.15). */
    var adaptDamp: Float = 1f
        private set
    var oscScore: Float = 0f
        private set
    var lagScore: Float = 0f
        private set

    // ---- internal state ----
    private var lastSeq = -1L
    private var havePkt = false
    private var prevTsMs = 0
    private var prevRxNs = 0L
    private var heldRaceOn = 0
    private var heldSpeed = 0f
    private var heldVz = 0f
    private var heldAngVelY = 0f
    private var heldThrottle = 0f
    private var heldBrake = 0f
    private var heldHandBrake = 0f
    private var heldRearSlip = 0f
    private var heldFrontSlip = 0f

    private var betaInit = false
    private var dwell = 0f
    private var a = 0f
    private var ovr = 1f
    private var ovrHold = 0f
    private var deflectArmed = true
    private var uLp = 0f
    private var uInit = false
    private var lagging = false

    // Adaptive loop monitor state
    private var prevErr = 0f

    /** [startOutput]: where the previous steering was, so the first ticks ease to the stick. */
    fun reset(startOutput: Float = 0f) {
        output = if (startOutput.isFinite()) startOutput.coerceIn(-1f, 1f) else 0f
        beta = 0f; betaDot = 0f; targetBeta = 0f
        assistWeight = 0f; engagement = 0f
        latched = false; telemetryFresh = false; packetDtSec = 0f
        adaptGain = 1f; adaptDamp = 1f
        lastSeq = -1L; havePkt = false; prevTsMs = 0; prevRxNs = 0L
        heldRaceOn = 0; heldSpeed = 0f; heldVz = 0f
        heldAngVelY = 0f; heldThrottle = 0f; heldBrake = 0f; heldHandBrake = 0f
        heldRearSlip = 0f; heldFrontSlip = 0f
        betaInit = false; dwell = 0f; a = 0f
        ovr = 1f; ovrHold = 0f; deflectArmed = true
        uLp = 0f; uInit = false
        lagging = true
        prevErr = 0f; oscScore = 0f; lagScore = 0f
    }

    /** Immediately zeroes the latched target drift angle (e.g. when Snap button is pressed). */
    fun requestSnap() {
        targetBeta = 0f
    }

    /**
     * @param stickIn stick after deadzone, before shaping (-1..1), used for intent & override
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
                        onNewPacket(t, rx)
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
            targetBeta = 0f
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

        // ---- user override: a flick, or crossing 85% deflection, pulls the assist back for transitions ----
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

        // ---- Car Director: latched targetBeta integration & cross-boost transitions ----
        val betaMax = tuning.maxDriftAngleDeg.coerceIn(15f, 60f) * DEG_TO_RAD
        if (tuning.assistStyle == AssistStyle.ANGLE_HOLD && valid) {
            val intent = -stick // stick left (-1) -> +targetBeta (left drift)
            val absIntent = abs(intent)
            if (absIntent > 0f) {
                val shapedMag = absIntent.pow(TARGET_STICK_EXP)
                val opposite = (intent > 0f && targetBeta < -exit) || (intent < 0f && targetBeta > exit)
                val mult = if (opposite) CROSS_BOOST_MULT else 1f
                targetBeta = (targetBeta + sign(intent) * shapedMag * TARGET_RATE_RAD_S * mult * dt)
                    .coerceIn(-betaMax, betaMax)
            }
        } else {
            targetBeta = -s * betaMax
        }

        // ---- self-adapting closed-loop monitor (learns sluggish vs oscillating response) ----
        if (latched && aEff > 0.2f && tuning.assistStyle == AssistStyle.ANGLE_HOLD) {
            val err = beta - targetBeta
            // Oscillation detection: error crossing zero with notable slip velocity
            val flipped = (err > 0.03f && prevErr < -0.03f) || (err < -0.03f && prevErr > 0.03f)
            if (flipped && abs(betaDot) > 0.35f) {
                oscScore = (oscScore + 0.35f).coerceAtMost(1f)
            } else {
                oscScore = (oscScore - dt * 0.45f).coerceAtLeast(0f)
            }
            // Sluggish detection: large error persisting without fast correction
            if (abs(err) > 0.10f && abs(betaDot) < 0.25f && err * betaDot >= -0.01f) {
                lagScore = (lagScore + dt * 0.7f).coerceAtMost(1f)
            } else {
                lagScore = (lagScore - dt * 0.5f).coerceAtLeast(0f)
            }
            prevErr = err

            val targetGain = when {
                oscScore > 0.25f -> (1f - 0.45f * oscScore).coerceIn(ADAPT_GAIN_MIN, 1f)
                lagScore > 0.20f -> (1f + 0.75f * lagScore).coerceIn(1f, ADAPT_GAIN_MAX)
                else -> 1f
            }
            val targetDamp = (1f + 1.15f * oscScore).coerceIn(ADAPT_DAMP_MIN, ADAPT_DAMP_MAX)
            val adaptAlpha = alpha(dt, 1.5f)
            adaptGain += adaptAlpha * (targetGain - adaptGain)
            adaptDamp += adaptAlpha * (targetDamp - adaptDamp)
        } else {
            val relaxAlpha = alpha(dt, 0.5f)
            adaptGain += relaxAlpha * (1f - adaptGain)
            adaptDamp += relaxAlpha * (1f - adaptDamp)
            oscScore = (oscScore - dt).coerceAtLeast(0f)
            lagScore = (lagScore - dt).coerceAtLeast(0f)
        }

        // ---- control law with full telemetry fusion ----
        val uRaw: Float = if (!betaInit) {
            s
        } else when (tuning.assistStyle) {
            AssistStyle.ANGLE_HOLD -> {
                // Yaw rate in Forza is +clockwise (right), which opposes +betaDot
                val fusedRate = betaDot - YAW_DAMP_BLEND * heldAngVelY
                // Power-on rear slip feedforward: more throttle + rear slip pushes wider -> proactive counter-steer
                val excessRear = (heldRearSlip - 0.5f).coerceIn(0f, 1.5f)
                val powerFf = if (heldThrottle > 0.2f && absBeta > exit) {
                    sign(beta) * heldThrottle * excessRear * POWER_FF_GAIN
                } else 0f
                // Handbrake held -> ease angle hold so rear can swing freely
                val hbScale = if (heldHandBrake > 0.15f) 0.35f else 1f
                val baseCmd = (tuning.kff * beta +
                    (tuning.kp * adaptGain) * (beta - targetBeta) +
                    (tuning.kd * adaptDamp) * fusedRate +
                    powerFf) * hbScale
                // Front tire understeer guard: avoid piling on extra lock if front tires are already washing out
                if (heldFrontSlip > 1.6f && abs(baseCmd) > abs(output)) {
                    output + (baseCmd - output) * 0.35f
                } else {
                    baseCmd
                }
            }
            AssistStyle.COUNTERSTEER_ONLY ->
                s + (tuning.kff * adaptGain) * beta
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

    private fun onNewPacket(t: ForzaTelemetry, rxNs: Long) {
        heldRaceOn = t.raceOn
        heldSpeed = t.speed
        heldVz = t.vz
        val th = (t.accel / 255f).coerceIn(0f, 1f)
        val br = (t.brake / 255f).coerceIn(0f, 1f)
        val hb = (t.handBrake / 255f).coerceIn(0f, 1f)
        val rSlip = 0.5f * (abs(t.slipRL) + abs(t.slipRR))
        val fSlip = 0.5f * (abs(t.slipFL) + abs(t.slipFR))
        val yaw = if (t.angVelY.isFinite()) t.angVelY else 0f

        heldThrottle = th
        heldBrake = br
        heldHandBrake = hb
        heldRearSlip = if (rSlip.isFinite()) rSlip else 0f
        heldFrontSlip = if (fSlip.isFinite()) fSlip else 0f

        var dtPkt = 0.01f
        if (havePkt) {
            val tsDelta = t.timestampMs - prevTsMs
            dtPkt = if (tsDelta in 2..100) {
                tsDelta / 1000f
            } else {
                ((rxNs - prevRxNs) / 1_000_000_000f).coerceIn(0.002f, 0.1f)
            }
        }
        havePkt = true
        prevTsMs = t.timestampMs
        prevRxNs = rxNs
        packetDtSec = dtPkt

        heldAngVelY += alpha(dtPkt, YAW_LP_HZ) * (yaw - heldAngVelY)

        val betaRaw = atan2(t.vx, max(t.vz, BETA_EPS_VZ))
        val drivingSample = t.raceOn == 1 && t.speed > MIN_SPEED && t.vz > 0f && betaRaw.isFinite()
        if (!drivingSample) {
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
