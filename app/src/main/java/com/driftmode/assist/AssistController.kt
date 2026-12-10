package com.driftmode.assist

import com.driftmode.telemetry.ForzaTelemetry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * Context-aware, anti-fishtail Car Director for drifting.
 * Pure Kotlin, no Android imports, deterministic, zero allocation per tick.
 *
 * Frame: the car's local frame (X right, Z forward). Steering sign: positive = right.
 *   beta = atan2(vx, max(vz, eps))  (> 0: travelling right of nose = left-hand drift; countersteer is +right)
 *
 * Context-aware stick & smooth countersteer model (Angle Hold):
 *   - Stick inputs are smoothed ([stickSmooth]) to turn twitchy tap-tap-tap thumbstick countersteering
 *     into a clean, continuous countersteer signal.
 *   - Steering INTO the drift (stick opposite to beta): raw-deepens [targetBeta] proportionally.
 *   - Stick centered: holds the latched [targetBeta] on the current drift side without straightening out.
 *   - Countersteering (stick same sign as beta): trims [targetBeta] shallower (clamped on the current
 *     side) and complements the closed-loop controller—never flipping across 0° on short taps.
 *   - Sustained strong opposite hold (>0.72 for >0.16s) or near-zero beta: unlocks clean transition.
 *   - Anti-fishtail recovery damping + zero-crossing yaw arrest prevents whipping into the opposite wall.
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
        const val BETA_LP_HZ = 14f
        const val BETADOT_LP_HZ = 16f
        const val YAW_LP_HZ = 24f
        const val OUT_LP_HZ = 35f                 // high-bandwidth output to avoid phase-lag fishtailing
        const val SLEW_PER_SEC = 20f
        const val OVERRIDE_A = 0.3f
        const val OVERRIDE_HOLD_S = 0.25f
        const val OVERRIDE_RECOVER_S = 0.30f
        const val DEFLECT_TRIGGER = 0.85f
        const val DEFLECT_REARM = 0.80f
        const val BETA_EPS_VZ = 0.1f

        // Smooth countersteer & context-aware target
        const val TRANSITION_STICK_THRESH = 0.72f
        const val TRANSITION_HOLD_S = 0.16f
        const val TRANSITION_BETA_RAD = 0.175f    // ~10 deg: near straight, allow immediate cross-over
        const val CS_COMPLEMENT_GAIN = 0.42f      // how much smoothed countersteer complements closed-loop
        const val TRANSITION_COMMIT_S = 1.6f      // how long a deliberate switchback keeps its new side committed
        const val DEEPEN_RATE_PER_S = 1.2f        // fraction of the gap to max angle closed per second at full stick

        // Loop-delay compensation: the output reaches the game roughly this long after the packet it was
        // computed from, so steer against where the slide will be, not where it was.
        const val LEAD_S = 0.06f
        const val LEAD_MAX_RAD = 0.30f

        // Power / traction feedforward & adaptive bounds
        const val POWER_FF_GAIN = 0.25f
        const val YAW_DAMP_BLEND = 0.35f
        const val ADAPT_GAIN_MIN = 0.55f
        const val ADAPT_GAIN_MAX = 1.75f
        const val ADAPT_DAMP_MIN = 0.85f
        const val ADAPT_DAMP_MAX = 2.25f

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
    /** Live self-adapted damping multiplier (0.85..2.25). */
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
    private var stickSmooth = 0f
    private var transHold = 0f
    private var transCommit = 0f      // +1 / -1: side a deliberate switchback is heading to, 0 = none
    private var transCommitT = 0f

    // Adaptive loop monitor state
    private var prevErr = 0f

    /** Counter-steer only: hands-off hold-then-self-centre behaviour (readable for the log). */
    val csIdle = CsIdleDecay()
    /** Counter-steer only: tap -> steady lock, and the over-input guard (readable for the log). */
    val csIntent = CsIntent()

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
        stickSmooth = 0f; transHold = 0f
        transCommit = 0f; transCommitT = 0f
        prevErr = 0f; oscScore = 0f; lagScore = 0f
        csIdle.reset()
        csIntent.reset()
    }

    /** Immediately zeroes the latched target drift angle (e.g. when Snap button is pressed). */
    fun requestSnap() {
        targetBeta = 0f
        transHold = 0f
        transCommit = 0f; transCommitT = 0f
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

        // Smooth twitchy tap-tap-tap stick inputs into a continuous steering intent
        val smoothHz = 12f - 6f * tuning.smoothness.coerceIn(0f, 1f)
        stickSmooth += alpha(dt, smoothHz) * (stick - stickSmooth)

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
        val betaMax = tuning.maxDriftAngleDeg.coerceIn(15f, 60f) * DEG_TO_RAD
        val absBeta = abs(beta)
        val valid = fresh && betaInit && heldRaceOn == 1 && heldSpeed > MIN_SPEED &&
            heldVz > 0f && absBeta < MAX_VALID_BETA
        val wasLatched = latched
        if (transCommit != 0f) {
            // Switchback handed over once the car is really on the new side, or given up after a timeout.
            transCommitT -= dt
            if (!valid || beta * transCommit > enter || transCommitT <= 0f) {
                transCommit = 0f; transCommitT = 0f
            }
        }
        if (!valid) {
            latched = false
            dwell = 0f
            targetBeta = 0f
            transHold = 0f
        } else if (!latched) {
            if (absBeta > enter) {
                dwell += dt
                if (dwell >= ENTER_DWELL_S) latched = true
            } else {
                dwell = 0f
            }
        } else if (absBeta < exit && transCommit == 0f) {
            // (a committed switchback passes straight through 0 deg and must stay latched)
            latched = false
            dwell = 0f
            transHold = 0f
        }

        // On fresh latch, capture current drift angle instead of starting from 0
        if (!wasLatched && latched) {
            targetBeta = beta.coerceIn(-betaMax, betaMax)
            transHold = 0f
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
        // A small countersteer tap on a held drift is a trim, not a request to take the wheel: the closed
        // loop should keep working through it. Strong swings (>= TRANSITION_STICK_THRESH) still count.
        val sideNow = if (transCommit != 0f) transCommit else if (beta >= 0f) 1f else -1f
        val countersteerTap = latched && stick * sideNow > 0f && abs(stick) < TRANSITION_STICK_THRESH
        var trigger = flick && !countersteerTap
        if (abs(stick) > DEFLECT_TRIGGER) {
            if (deflectArmed) {
                trigger = true
                deflectArmed = false
            }
        } else if (abs(stick) < DEFLECT_REARM) {
            deflectArmed = true
        }
        // Counter-steer only is additive (your stick + the assist's catch), so full lock or a flick is not a
        // request to drop the assist: that cut it to 21 % exactly at full counter-lock in your log.
        if (tuning.assistStyle == AssistStyle.COUNTERSTEER_ONLY && !tuning.csFullStickOverride) trigger = false
        if (trigger) {
            ovr = OVERRIDE_A
            ovrHold = OVERRIDE_HOLD_S
        } else if (ovrHold > 0f) {
            ovrHold -= dt
        } else if (ovr < 1f) {
            ovr = (ovr + dt * (1f - OVERRIDE_A) / OVERRIDE_RECOVER_S).coerceAtMost(1f)
        }

        // Counter-steer only: stick part after the hands-off idle decay (see CsIdleDecay).
        val isCs = tuning.assistStyle == AssistStyle.COUNTERSTEER_ONLY
        val sBase = if (isCs) {
            // Smart taps replace the generic StickShaper here; the intent also decides "let go" for idle decay.
            val intent = if (tuning.csTapSmart) csIntent.process(stick, dt, tuning) else { csIntent.process(stick, dt, tuning); s } // keeps the full-stick timer live for the guard
            csIdle.process(intent, intent, latched && valid, dt, tuning).coerceIn(-lock, lock)
        } else s

        val strength = if (tuning.assistStrength.isFinite()) tuning.assistStrength.coerceIn(0f, 1f) else 0f
        val aEff = (a * ovr * strength).coerceIn(0f, 1f)
        assistWeight = aEff

        // ---- Context-aware raw targetBeta ----
        var csComplement = 0f
        var transitioning = false
        if (tuning.assistStyle == AssistStyle.ANGLE_HOLD && valid) {
            if (latched) {
                val driftSign = if (transCommit != 0f) transCommit else if (beta >= 0f) 1f else -1f
                // Ensure target stays on the active drift side unless transitioning
                if (targetBeta * driftSign < 0f && transHold <= TRANSITION_HOLD_S) {
                    targetBeta = beta.coerceIn(-betaMax, betaMax)
                }
                val stickSigned = stickSmooth * driftSign // >0 = countersteering, <0 = steering into corner
                if (stickSigned < -0.05f) {
                    // Steering INTO the corner: raw-deepen target angle from current angle toward betaMax
                    transHold = 0f
                    // Deepen at a bounded rate: the old per-tick ratchet reached max angle within ~0.3 s of any
                    // held stick and then asked the car for an angle it could not hold hands-off.
                    val curMag = abs(targetBeta).coerceIn(enter, betaMax)
                    val step = (DEEPEN_RATE_PER_S * abs(stickSmooth) * dt).coerceIn(0f, 1f)
                    targetBeta = driftSign * (curMag + (betaMax - curMag) * step).coerceIn(enter, betaMax)
                } else if (stickSigned > 0.05f) {
                    // Countersteering (tap-tap-tap or hold)
                    if (abs(stick) >= TRANSITION_STICK_THRESH || absBeta < TRANSITION_BETA_RAD) {
                        transHold += dt
                    } else {
                        transHold = (transHold - dt * 2f).coerceAtLeast(0f)
                    }
                    if (transHold > TRANSITION_HOLD_S) {
                        // Sustained strong opposite hold -> deliberate switchback transition across 0°
                        transitioning = true
                        // Commit to the new side now. Without this the side flips back as beta crosses 0,
                        // the car is "arrested" straight and the switchback never completes.
                        transCommit = -driftSign
                        transCommitT = TRANSITION_COMMIT_S
                        targetBeta = transCommit * abs(targetBeta).coerceIn(enter, betaMax)
                    } else {
                        // Normal / tap-tap-tap countersteer: gently trim targetBeta shallower without spiraling to 0°
                        val curMag = abs(targetBeta).coerceIn(enter, betaMax)
                        val trimmedMag = (curMag - (curMag - enter) * 0.45f * abs(stickSmooth) * dt).coerceIn(enter, betaMax)
                        targetBeta = driftSign * trimmedMag
                        csComplement = 0f // stick trims targetBeta; app has final say on wheel angle
                    }
                } else {
                    // Stick centered -> hold latched angle on current drift side
                    transHold = (transHold - dt * 2f).coerceAtLeast(0f)
                    targetBeta = driftSign * abs(targetBeta).coerceIn(enter, betaMax)
                }
            } else {
                // Pre-latch: raw stick sets target directly
                transHold = 0f
                targetBeta = -stickSmooth * betaMax
            }
        } else {
            transHold = 0f
            targetBeta = -s * betaMax
        }

        // ---- self-adapting closed-loop monitor (learns sluggish vs oscillating response) ----
        if (latched && aEff > 0.2f && tuning.assistStyle == AssistStyle.ANGLE_HOLD) {
            val err = beta - targetBeta
            val flipped = (err > 0.03f && prevErr < -0.03f) || (err < -0.03f && prevErr > 0.03f)
            if (flipped && abs(betaDot) > 0.35f) {
                oscScore = (oscScore + 0.35f).coerceAtMost(1f)
            } else {
                oscScore = (oscScore - dt * 0.45f).coerceAtLeast(0f)
            }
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
            val targetDamp = (1f + 1.25f * oscScore).coerceIn(ADAPT_DAMP_MIN, ADAPT_DAMP_MAX)
            val adaptAlpha = alpha(dt, 2.0f)
            adaptGain += adaptAlpha * (targetGain - adaptGain)
            adaptDamp += adaptAlpha * (targetDamp - adaptDamp)
        } else {
            val relaxAlpha = alpha(dt, 0.5f)
            adaptGain += relaxAlpha * (1f - adaptGain)
            adaptDamp += relaxAlpha * (1f - adaptDamp)
            oscScore = (oscScore - dt).coerceAtLeast(0f)
            lagScore = (lagScore - dt).coerceAtLeast(0f)
        }

        // ---- control law with full telemetry fusion & anti-fishtail ----
        val uRaw: Float = if (!betaInit) {
            sBase
        } else when (tuning.assistStyle) {
            AssistStyle.ANGLE_HOLD -> {
                val fusedRate = betaDot - YAW_DAMP_BLEND * heldAngVelY
                val excessRear = (heldRearSlip - 0.5f).coerceIn(0f, 1.5f)
                val powerFf = if (heldThrottle > 0.2f && absBeta > exit) {
                    sign(beta) * heldThrottle * excessRear * POWER_FF_GAIN
                } else 0f
                val hbScale = if (heldHandBrake > 0.15f) 0.35f else 1f

                // Anti-straightening boost: if car is snapping back toward 0° unexpectedly, damp harder
                val switching = transitioning || transCommit != 0f
                val straighteningFast = latched && !switching && (beta * fusedRate < -0.15f)
                val dampMult = if (straighteningFast) adaptDamp * 1.65f else adaptDamp

                val betaAhead = beta + (betaDot * LEAD_S).coerceIn(-LEAD_MAX_RAD, LEAD_MAX_RAD)
                var baseCmd = (tuning.kff * betaAhead +
                    (tuning.kp * adaptGain) * (betaAhead - targetBeta) +
                    (tuning.kd * dampMult) * fusedRate +
                    powerFf) * hbScale + csComplement

                // Zero-crossing yaw arrest: near 0° with high yaw/slip rate and no transition hold, settle straight
                if (absBeta < 0.14f && !switching && abs(stickSmooth) < 0.25f && abs(fusedRate) > 0.45f) {
                    val arrest = -sign(fusedRate) * min(0.40f, 0.30f * abs(fusedRate))
                    baseCmd += arrest
                }

                // Front tire understeer guard
                if (heldFrontSlip > 1.6f && abs(baseCmd) > abs(output)) {
                    output + (baseCmd - output) * 0.35f
                } else {
                    baseCmd
                }
            }
            AssistStyle.COUNTERSTEER_ONLY ->
                sBase + (tuning.kff * adaptGain) * beta * csIdle.assistScale *
                    csIntent.catchGate(beta, betaDot, latched && valid, dt, tuning)
        }

        val uClamped = (if (uRaw.isFinite()) uRaw else sBase).coerceIn(-lock, lock)
        if (!betaInit) {
            uInit = false
            uLp = sBase
        } else if (!uInit) {
            uLp = uClamped
            uInit = true
        } else {
            uLp += alpha(dt, OUT_LP_HZ) * (uClamped - uLp)
        }

        // ---- final-say authority: when latched & not overriding/transitioning, app governs wheel angle ----
        val steerWeight = if (
            tuning.assistStyle == AssistStyle.ANGLE_HOLD &&
            latched && !transitioning && ovr > 0.8f && strength > 0.01f
        ) {
            (a * ovr * (strength + (1f - strength) * 0.65f * a)).coerceIn(0f, 1f)
        } else {
            aEff
        }

        // ---- blend, then slew while assist is or was just active ----
        val blended = if (steerWeight <= 0f) sBase else ((1f - steerWeight) * sBase + steerWeight * uLp).coerceIn(-lock, lock)
        var y = if (isCs && betaInit) {
            csIntent.guard(blended, beta, betaDot, latched && valid, dt, tuning).coerceIn(-lock, lock)
        } else blended
        if (aEff > 1e-4f || lagging) {
            val maxStep = SLEW_PER_SEC * dt
            val goal = y
            y = output + (goal - output).coerceIn(-maxStep, maxStep)
            lagging = abs(y - goal) > 1e-6f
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
