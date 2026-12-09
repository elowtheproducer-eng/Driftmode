package com.driftmode.assist

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Single-track (bicycle) slide model at constant speed, in the same frame and sign conventions as the
 * assist: x right, z forward, beta = atan2(vx, vz) (positive: travelling right of the nose),
 * yaw rate positive clockwise, steering positive right.
 *
 * It does NOT try to match Forza. It exists to catch instability and sign errors in the controller:
 * a rear axle held at its (power-reduced) grip limit and a front axle that can steer the slide.
 */
class BicyclePlant(
    val speed: Float = 18f,
    private val mass: Float = 1500f,
    private val inertia: Float = 2700f,
    private val a: Float = 1.3f,            // CG to front axle
    private val b: Float = 1.4f,            // CG to rear axle
    private val frontStiffness: Float = 90_000f,
    private val rearStiffness: Float = 100_000f,
    private val rearGripFraction: Float = 0.6f, // lateral grip left after the drive force
    private val maxSteerRad: Float = 0.9f,
    var beta: Float = 0f,
    var yawRate: Float = 0f
) {
    private val g = 9.81f
    private val nf = mass * g * b / (a + b)
    private val nr = mass * g * a / (a + b)

    /** Advance by [dt] seconds with the (delayed) steering command in -1..1. */
    fun step(dt: Float, steerCmd: Float) {
        val delta = steerCmd.coerceIn(-1f, 1f) * maxSteerRad
        val u = speed * cos(beta)
        val v = speed * sin(beta)
        val alphaF = atan2(v + a * yawRate, u) - delta
        val alphaR = atan2(v - b * yawRate, u)
        val fyf = -nf * tanh(frontStiffness * alphaF / nf)
        val capR = rearGripFraction * nr
        val fyr = -capR * tanh(rearStiffness * alphaR / capR)
        val fyTotal = fyf * cos(delta) + fyr
        val betaDot = fyTotal * cos(beta) / (mass * speed) - yawRate
        val yawAcc = (a * fyf * cos(delta) - b * fyr) / inertia
        beta += betaDot * dt
        yawRate += yawAcc * dt
    }
}

/** Closed-loop harness: plant + 40 ms input delay + noisy packets at about 100 Hz + the real controller. */
class SimResult(
    val betaTrace: FloatArray,   // sampled every 4 ms
    val outTrace: FloatArray,
    val dt: Float
) {
    fun betaAt(t: Float): Float = betaTrace[((t / dt).toInt()).coerceIn(0, betaTrace.size - 1)]
}

object AssistSim {
    private class Lcg(var s: Long) {
        fun nextGaussian(): Float {
            // sum of 12 uniforms - 6 ~ N(0,1)
            var acc = 0.0
            for (i in 0 until 12) {
                s = s * 6364136223846793005L + 1442695040888963407L
                acc += ((s ushr 11).toDouble() / (1L shl 53).toDouble())
            }
            return (acc - 6.0).toFloat()
        }
    }

    fun run(
        plant: BicyclePlant,
        tuning: AssistTuning,
        stickAt: (Float) -> Float,
        seconds: Float,
        loopDelayMs: Int = 40,
        noiseV: Float = 0.12f,
        seed: Long = 7L,
        maxLock: Float = 1f
    ): SimResult {
        val ctl = AssistController().also { it.reset(0f) }
        val shaper = StickShaper().also { it.reset(stickAt(0f)) }
        val tel = com.driftmode.telemetry.ForzaTelemetry()
        val rng = Lcg(seed)

        val tickDt = 0.004f
        val ticks = (seconds / tickDt).toInt()
        val delayTicks = (loopDelayMs / 4).coerceAtLeast(0)
        val queue = FloatArray(delayTicks + 1)
        var qi = 0
        var applied = 0f
        val betaTrace = FloatArray(ticks)
        val outTrace = FloatArray(ticks)
        var seq = 0L
        var tsMs = 100000
        var nextPacketAt = 0.0f
        var tNow = 0f
        val sub = 4 // 1 ms plant steps per 4 ms tick
        var nowNs = 5_000_000_000L

        for (k in 0 until ticks) {
            tNow = k * tickDt
            nowNs += 4_000_000L
            // telemetry packet about every 10 ms, sampled from the plant, with noise
            if (tNow >= nextPacketAt) {
                nextPacketAt = tNow + 0.010f
                seq++
                tsMs += 10
                val u = plant.speed * cos(plant.beta)
                val v = plant.speed * sin(plant.beta)
                tel.vx = v + rng.nextGaussian() * noiseV
                tel.vz = u + rng.nextGaussian() * noiseV * 0.5f
                tel.speed = plant.speed
                tel.raceOn = 1
                tel.timestampMs = tsMs
                tel.rxNs = nowNs
                tel.seq = seq
            }
            val stick = stickAt(tNow)
            val shaped = shaper.process(stick, tickDt, tuning.smoothness)
            val out = ctl.tick(stick, shaped, shaper.flickThisTick, nowNs, tickDt,
                if (seq == 0L) null else tel, tuning, maxLock)
            // input delay line: what the game sees now was commanded loopDelayMs ago
            queue[qi] = out
            qi = (qi + 1) % queue.size
            applied = queue[qi]
            for (i in 0 until sub) plant.step(tickDt / sub, applied)
            betaTrace[k] = plant.beta
            outTrace[k] = out
        }
        return SimResult(betaTrace, outTrace, tickDt)
    }

    fun peakToPeak(x: FloatArray, from: Int, to: Int): Float {
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (i in from until to) { lo = minOf(lo, x[i]); hi = maxOf(hi, x[i]) }
        return hi - lo
    }

    fun mean(x: FloatArray, from: Int, to: Int): Float {
        var s = 0.0
        for (i in from until to) s += x[i]
        return (s / (to - from)).toFloat()
    }

}
