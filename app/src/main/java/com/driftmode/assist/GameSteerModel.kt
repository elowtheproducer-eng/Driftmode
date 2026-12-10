package com.driftmode.assist

import kotlin.math.abs
import kotlin.math.sign

/**
 * Learns what the game actually does with the stick value we send, from the game's own steering
 * position (Forza `Steer`, -127..127), and turns "where I want the in-game wheel" into "what to send".
 *
 * Model (per side, symmetric):  game = gain * (|sent| - deadzone), 0 inside the deadzone, sign of sent.
 * Your first log fitted deadzone ~0.20 and gain ~1.2 (sent 0.5 -> game 0.31, sent 0.9 -> game 0.85).
 *
 * Learning: 2-parameter recursive least squares on game = a*|sent| + b using only points outside the
 * deadzone and below saturation, plus a zero-region rule (game == 0 while we sent more than the
 * estimated deadzone pushes the deadzone estimate up). The sent value is looked up at the packet's
 * receive time minus [delayNs] from a time-stamped ring, because the game reports its steering ~16 ms
 * after we sent it.
 *
 * Closed loop: [trim] integrates (wanted game steer - actual game steer) at the same delay, so any
 * remaining mismatch (curve not quite linear, car-specific steering speed) is corrected from what the
 * game actually did instead of guessed.
 *
 * Pure Kotlin, zero allocation per call, one instance per input loop.
 */
class GameSteerModel {
    companion object {
        const val RING = 128                 // ~0.5 s at 250 Hz
        const val INIT_DEADZONE = 0.20f      // fitted from your log (game = 1.2 * (|sent| - 0.20)); relearned live
        const val INIT_GAIN = 1.20f
        const val MIN_DZ = 0f
        const val MAX_DZ = 0.45f
        const val MIN_GAIN = 0.6f
        const val MAX_GAIN = 2.0f
        const val LAMBDA = 0.9995f           // RLS forgetting per sample (~2000 samples memory)
        const val CONF_SAMPLES = 250f        // good samples to full confidence
        const val TRIM_MAX = 0.20f
        const val TRIM_KI_PER_S = 6f         // integral rate at feedback strength 1.0
        const val TRIM_LEAK_PER_S = 1.5f
        const val GAME_SAT = 0.85f           // above this the game is near full lock: don't learn / trim
        const val DEAD_TELEMETRY_S = 2.0f    // sending > 0.6 this long with steer == 0 -> no steer data
    }

    // ---- learned state (readable for UI / log) ----
    var deadzone = INIT_DEADZONE; private set
    var gain = INIT_GAIN; private set
    /** 0..1: how much the learned model is trusted (samples seen, steer telemetry alive). */
    var confidence = 0f; private set
    var trim = 0f; private set
    /** Latest game steering position, -1..1 (0 if none). */
    var gameSteer = 0f; private set
    /** Game steering we wanted, at the same delayed instant the game reported. */
    var wantedAtPacket = 0f; private set
    var steerTelemetryAlive = false; private set

    // RLS for y = a*x + b
    private var ra = INIT_GAIN
    private var rb = -INIT_GAIN * INIT_DEADZONE
    private var p00 = 1f; private var p01 = 0f; private var p11 = 1f
    private var goodSamples = 0f
    private var deadSteerT = 0f

    // time-stamped ring of (sent, wanted)
    private val ringNs = LongArray(RING)
    private val ringSent = FloatArray(RING)
    private val ringWanted = FloatArray(RING)
    private var ringHead = 0
    private var ringCount = 0
    private var lastSeq = -1L
    private var lastPktNs = 0L

    fun reset() {
        deadzone = INIT_DEADZONE; gain = INIT_GAIN; confidence = 0f; trim = 0f
        gameSteer = 0f; wantedAtPacket = 0f; steerTelemetryAlive = false
        ra = INIT_GAIN; rb = -INIT_GAIN * INIT_DEADZONE
        p00 = 1f; p01 = 0f; p11 = 1f
        goodSamples = 0f; deadSteerT = 0f
        ringHead = 0; ringCount = 0; lastSeq = -1L; lastPktNs = 0L
    }

    /** Releases the integrator only (e.g. telemetry went stale). Keeps the learned curve. */
    fun clearTrim() { trim = 0f }

    /**
     * Inverse map: in-game steering wanted (-1..1) -> stick value to send (-1..1), using the learned
     * curve blended in by [confidence] with [fallback] (the old trim/curve output), plus the closed-loop
     * trim scaled by [feedback] (0..1).
     */
    fun toSend(wanted: Float, fallback: Float, feedback: Float): Float {
        val w = if (wanted.isFinite()) wanted.coerceIn(-1f, 1f) else 0f
        val m = abs(w)
        val model = if (m < 0.004f) 0f else sign(w) * (deadzone + m / gain).coerceAtMost(1f)
        val c = confidence
        var out = (1f - c) * fallback + c * model
        // Trim only acts outside the deadzone (inside it, any send < deadzone is equally "0").
        if (m >= 0.004f) out += trim * feedback.coerceIn(0f, 1f) * c
        return out.coerceIn(-1f, 1f)
    }

    /**
     * Call once per input tick AFTER deciding what to send.
     * @param sentEff value sent to the Xbox, sign-corrected for invertOutput (so game follows its sign)
     * @param wanted in-game steering we wanted this tick
     */
    fun observe(
        nowNs: Long,
        dtSec: Float,
        sentEff: Float,
        wanted: Float,
        gameSteerRaw: Int,
        pktRxNs: Long,
        pktSeq: Long,
        fresh: Boolean,
        delayMs: Int,
        feedback: Float
    ) {
        // record this tick
        ringNs[ringHead] = nowNs
        ringSent[ringHead] = if (sentEff.isFinite()) sentEff else 0f
        ringWanted[ringHead] = if (wanted.isFinite()) wanted else 0f
        ringHead = (ringHead + 1) % RING
        if (ringCount < RING) ringCount++

        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.004f
        if (!fresh || pktRxNs == 0L) {
            trim -= trim * (TRIM_LEAK_PER_S * 2f * dt).coerceAtMost(1f)
            return
        }
        if (pktSeq == lastSeq) {
            trim -= trim * (TRIM_LEAK_PER_S * 0.25f * dt).coerceAtMost(1f)
            return
        }
        lastSeq = pktSeq
        val dtPkt = if (lastPktNs == 0L) 0.016f else ((pktRxNs - lastPktNs) / 1e9f).coerceIn(0.002f, 0.1f)
        lastPktNs = pktRxNs

        val g = gameSteerRaw.coerceIn(-127, 127) / 127f
        gameSteer = g
        val target = pktRxNs - delayMs.coerceIn(0, 200) * 1_000_000L
        val idx = lookup(target)
        if (idx < 0) return
        val sent = ringSent[idx]
        val want = ringWanted[idx]
        wantedAtPacket = want
        val xs = abs(sent)
        val gs = abs(g)

        // telemetry alive check: big sends with steer stuck at 0 means this game/packet has no steer
        if (xs > 0.6f && g == 0f) deadSteerT += dtPkt else if (g != 0f) deadSteerT = 0f
        steerTelemetryAlive = g != 0f || (steerTelemetryAlive && deadSteerT < DEAD_TELEMETRY_S)
        if (deadSteerT >= DEAD_TELEMETRY_S) steerTelemetryAlive = false

        // ---- learning ----
        val sameSide = g == 0f || sign(g) == sign(sent)
        if (steerTelemetryAlive && sameSide) {
            if (gs > 0.03f && gs < GAME_SAT && xs < 0.97f) {
                rlsUpdate(xs, gs)
                goodSamples = (goodSamples + 1f).coerceAtMost(CONF_SAMPLES)
            } else if (g == 0f && xs > deadzone + 0.02f && xs < deadzone + 0.25f) {
                // still dead while we sent more than the deadzone: deadzone is bigger than we think
                deadzone = (deadzone + 0.05f * (xs - deadzone)).coerceIn(MIN_DZ, MAX_DZ)
            }
        }
        confidence = if (steerTelemetryAlive) goodSamples / CONF_SAMPLES else 0f

        // ---- closed-loop trim on what the game actually did ----
        val wm = abs(want)
        if (steerTelemetryAlive && wm > 0.02f && gs < GAME_SAT && xs < 0.99f && sameSideWant(want, g)) {
            val err = want - g
            trim = (trim + TRIM_KI_PER_S * feedback.coerceIn(0f, 1f) * err * dtPkt).coerceIn(-TRIM_MAX, TRIM_MAX)
        } else {
            trim -= trim * (TRIM_LEAK_PER_S * dtPkt).coerceAtMost(1f)
        }
    }

    private fun sameSideWant(want: Float, g: Float) = g == 0f || sign(g) == sign(want)

    private fun rlsUpdate(x: Float, y: Float) {
        // phi = [x, 1]
        val pp0 = p00 * x + p01
        val pp1 = p01 * x + p11
        val denom = LAMBDA + x * pp0 + pp1
        if (!(denom > 1e-6f)) return
        val k0 = pp0 / denom
        val k1 = pp1 / denom
        val e = y - (ra * x + rb)
        ra += k0 * e
        rb += k1 * e
        val n00 = (p00 - k0 * pp0) / LAMBDA
        val n01 = (p01 - k0 * pp1) / LAMBDA
        val n11 = (p11 - k1 * pp1) / LAMBDA
        p00 = n00.coerceIn(1e-5f, 100f); p01 = n01.coerceIn(-100f, 100f); p11 = n11.coerceIn(1e-5f, 100f)
        if (!ra.isFinite() || !rb.isFinite()) { ra = gain; rb = -gain * deadzone; return }
        val a = ra.coerceIn(MIN_GAIN, MAX_GAIN)
        val dz = (-rb / a).coerceIn(MIN_DZ, MAX_DZ)
        gain = a
        deadzone = dz
    }

    /** Newest ring entry at or before [ns], or -1. */
    private fun lookup(ns: Long): Int {
        var i = (ringHead - 1 + RING) % RING
        for (n in 0 until ringCount) {
            if (ringNs[i] <= ns) return i
            i = (i - 1 + RING) % RING
        }
        return -1
    }
}
