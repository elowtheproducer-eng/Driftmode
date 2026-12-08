package com.driftmode.input

import com.driftmode.settings.DriftTuning
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

enum class DriftState {
    HOLD,
    MOVING,
    CROSS_BOOST,
    DECAY,
    CENTERED,
    LIMIT
}

/**
 * Lock-free, zero-allocation passive telemetry for the Compose UI to read off the input thread.
 */
class DriftSnapshot {
    @JvmField var wheelValue: Float = 0f
    @JvmField var outputValue: Float = 0f
    @JvmField var rawStickX: Float = 0f
    @JvmField var state: DriftState = DriftState.HOLD
    @JvmField var rateDegPerSec: Float = 0f
    @JvmField var decayCountdownProgress: Float = 0f
    @JvmField var maxLock: Float = 1.0f
    @JvmField var controllerConnected: Boolean = false
    @JvmField var controllerName: String = "No controller"
}

/**
 * The input thread publishes one complete [DriftSnapshot] per tick (ring of three preallocated
 * buffers, then a single volatile swap). The UI reads [snapshot] once per frame, so all fields it
 * shows come from the same tick instead of being a mix of two different ticks.
 */
class DriftTelemetry {
    private val buffers = arrayOf(DriftSnapshot(), DriftSnapshot(), DriftSnapshot())
    private var next = 1

    @Volatile
    var snapshot: DriftSnapshot = buffers[0]
        private set

    fun publish(
        wheelValue: Float,
        outputValue: Float,
        rawStickX: Float,
        state: DriftState,
        rateDegPerSec: Float,
        decayCountdownProgress: Float,
        maxLock: Float,
        controllerConnected: Boolean,
        controllerName: String
    ) {
        val s = buffers[next]
        next = (next + 1) % buffers.size
        s.wheelValue = wheelValue
        s.outputValue = outputValue
        s.rawStickX = rawStickX
        s.state = state
        s.rateDegPerSec = rateDegPerSec
        s.decayCountdownProgress = decayCountdownProgress
        s.maxLock = maxLock
        s.controllerConnected = controllerConnected
        s.controllerName = controllerName
        snapshot = s
    }
}

/**
 * Virtual steering wheel with latched angle, nonlinear rate control, cross-through boost,
 * stick-gated center snap ramp, optional slow decay, max-lock limit, and per-game output curve.
 *
 * Pure Kotlin, zero heap allocations on [tick].
 */
class DriftEngine {
    companion object {
        const val FULL_LOCK_DEG = 450f
        const val CENTERED_FLASH_SEC = 0.35f
        private const val EPS = 0.0005f
    }

    var wheelValue: Float = 0f
        private set
    var outputValue: Float = 0f
        private set
    var state: DriftState = DriftState.HOLD
        private set
    var rateDegPerSec: Float = 0f
        private set
    var decayCountdownProgress: Float = 0f
        private set

    var crossedCenterThisTick: Boolean = false
        private set
    var snapCompletedThisTick: Boolean = false
        private set

    private var idleTimeSec: Float = 0f
    private var centeredFlashSec: Float = 0f
    private var snapActive: Boolean = false
    private var snapStartWheel: Float = 0f
    private var snapElapsedSec: Float = 0f
    private var snapDurationSec: Float = 0.1f

    @Volatile
    private var pendingSnapRequested: Boolean = false

    fun reset() {
        wheelValue = 0f
        outputValue = 0f
        state = DriftState.HOLD
        rateDegPerSec = 0f
        decayCountdownProgress = 0f
        crossedCenterThisTick = false
        snapCompletedThisTick = false
        idleTimeSec = 0f
        centeredFlashSec = 0f
        snapActive = false
        pendingSnapRequested = false
    }

    /** Thread-safe trigger from PhysicalPad key event or on-screen touch snap zone. */
    fun requestSnap() {
        pendingSnapRequested = true
    }

    fun tick(rawStickX: Float, dtSec: Float, tuning: DriftTuning) {
        crossedCenterThisTick = false
        snapCompletedThisTick = false

        // NaN/Infinity guards: coerceIn() lets NaN straight through, which would poison the wheel
        // value permanently. A stalled thread is capped to 50 ms so the wheel cannot jump.
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0001f, 0.05f) else 0.0001f
        val stick = if (rawStickX.isFinite()) rawStickX.coerceIn(-1f, 1f) else 0f
        val prevWheel = wheelValue

        // 1. Handle pending snap request with stick-gate check
        if (pendingSnapRequested) {
            pendingSnapRequested = false
            if (abs(stick) <= tuning.snapStickGateRadius) {
                if (abs(wheelValue) <= EPS) {
                    wheelValue = 0f
                    snapActive = false
                    centeredFlashSec = CENTERED_FLASH_SEC
                    snapCompletedThisTick = true
                } else if (tuning.snapRampMs <= 0) {
                    wheelValue = 0f
                    snapActive = false
                    centeredFlashSec = CENTERED_FLASH_SEC
                    snapCompletedThisTick = true
                } else {
                    snapActive = true
                    snapStartWheel = wheelValue
                    snapElapsedSec = 0f
                    snapDurationSec = tuning.snapRampMs / 1000f
                }
            }
        }

        if (centeredFlashSec > 0f) {
            centeredFlashSec = (centeredFlashSec - dt).coerceAtLeast(0f)
        }

        // 2. Rescale stick beyond deadzone
        val absStick = abs(stick)
        val stickActive = absStick > tuning.stickDeadzone

        // A running snap ramp is only interrupted once the stick leaves the snap gate. Previously
        // any stick beyond the deadzone killed the ramp on the very tick it started, which made a
        // gate radius larger than the deadzone meaningless.
        if (snapActive && absStick > maxOf(tuning.snapStickGateRadius, tuning.stickDeadzone)) {
            snapActive = false
        }
        val steering = stickActive && !snapActive
        val effectiveStick = if (!stickActive) {
            0f
        } else {
            val norm = ((absStick - tuning.stickDeadzone) / (1f - tuning.stickDeadzone)).coerceIn(0f, 1f)
            norm * sign(stick)
        }

        var nextState = DriftState.HOLD
        var activeRateNorm = 0f

        if (steering) {
            // Stick input cancels any active snap or decay immediately
            snapActive = false
            idleTimeSec = 0f
            decayCountdownProgress = 0f
            centeredFlashSec = 0f

            val mag = abs(effectiveStick).pow(tuning.rateCurveShape)
            var rate = sign(effectiveStick) * mag * tuning.maxRatePerSec

            // Cross-through boost when pushing against held angle
            val opposing = (wheelValue * effectiveStick) < 0f && abs(wheelValue) > 0.005f
            if (opposing && tuning.crossBoostMultiplier > 1.0f) {
                rate *= tuning.crossBoostMultiplier
                nextState = DriftState.CROSS_BOOST
            } else {
                nextState = DriftState.MOVING
            }

            // If crossing centre mid-step, only apply boost up to centre
            val delta = rate * dt
            if (opposing && (wheelValue + delta) * wheelValue <= 0f) {
                val timeToCenter = abs(wheelValue / rate)
                val remTime = (dt - timeToCenter).coerceAtLeast(0f)
                val baseRate = sign(effectiveStick) * mag * tuning.maxRatePerSec
                wheelValue = baseRate * remTime
            } else {
                wheelValue += delta
            }
            activeRateNorm = rate
        } else if (snapActive) {
            idleTimeSec = 0f
            decayCountdownProgress = 0f
            snapElapsedSec += dt
            val t = (snapElapsedSec / snapDurationSec).coerceIn(0f, 1f)
            wheelValue = snapStartWheel * (1f - t)
            activeRateNorm = if (snapDurationSec > 0f) -snapStartWheel / snapDurationSec else 0f
            nextState = DriftState.CENTERED
            if (t >= 1f || abs(wheelValue) <= EPS) {
                wheelValue = 0f
                snapActive = false
                centeredFlashSec = CENTERED_FLASH_SEC
                snapCompletedThisTick = true
            }
        } else if (tuning.decayEnabled && abs(wheelValue) > EPS) {
            idleTimeSec += dt
            val delaySec = (tuning.decayDelayMs / 1000f).coerceAtLeast(0.05f)
            decayCountdownProgress = (idleTimeSec / delaySec).coerceIn(0f, 1f)
            if (idleTimeSec >= delaySec) {
                val step = tuning.decaySpeedPerSec * dt
                if (abs(wheelValue) <= step) {
                    wheelValue = 0f
                    activeRateNorm = 0f
                } else {
                    val dir = -sign(wheelValue)
                    wheelValue += dir * step
                    activeRateNorm = dir * tuning.decaySpeedPerSec
                }
                nextState = DriftState.DECAY
            } else {
                nextState = DriftState.HOLD
            }
        } else {
            idleTimeSec = 0f
            decayCountdownProgress = 0f
            nextState = if (centeredFlashSec > 0f) DriftState.CENTERED else DriftState.HOLD
        }

        // 3. Enforce max lock limit
        val lock = tuning.maxLock.coerceIn(0.20f, 1.0f)
        if (wheelValue > lock) {
            wheelValue = lock
        } else if (wheelValue < -lock) {
            wheelValue = -lock
        }

        if (abs(wheelValue) >= lock - EPS && nextState != DriftState.CROSS_BOOST && !snapActive) {
            nextState = DriftState.LIMIT
        }

        // 4. Detect centre crossing for soft click audio
        if (prevWheel != 0f && ((prevWheel < 0f && wheelValue > 0f) || (prevWheel > 0f && wheelValue < 0f))) {
            crossedCenterThisTick = true
        } else if (prevWheel != 0f && wheelValue == 0f && !snapCompletedThisTick) {
            crossedCenterThisTick = true
        }

        // 5. Map wheelValue through output curve
        outputValue = trimOutput(mapOutput(wheelValue, tuning.outputCurveGamma, tuning.outputInnerDeadzone), tuning)
        rateDegPerSec = activeRateNorm * FULL_LOCK_DEG
        state = nextState
    }

    /** Final per-game gain and optional inversion, applied after the output curve. */
    private fun trimOutput(v: Float, tuning: DriftTuning): Float {
        val scaled = (v * tuning.outputScale.coerceIn(0.25f, 1.5f)).coerceIn(-1f, 1f)
        return when {
            scaled == 0f -> 0f
            tuning.invertOutput -> -scaled
            else -> scaled
        }
    }

    fun mapOutput(wheel: Float, gamma: Float, innerDeadzone: Float): Float {
        val a = abs(wheel)
        if (a < EPS) return 0f
        val curved = a.pow(gamma)
        val lifted = innerDeadzone + (1f - innerDeadzone) * curved
        return (sign(wheel) * lifted).coerceIn(-1f, 1f)
    }
}
