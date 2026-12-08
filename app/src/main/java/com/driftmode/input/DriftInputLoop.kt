package com.driftmode.input

import android.os.Process
import com.driftmode.audio.CenterClickAudio
import com.driftmode.settings.DriftSettings
import com.driftmode.settings.SteeringStick
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * Dedicated high-priority input thread (`drift-input`, THREAD_PRIORITY_URGENT_AUDIO).
 * Runs a fixed-rate tick decoupled from controller event rate, replaces ONLY the configured
 * steering axis with DriftEngine's output, passes all other inputs through unchanged,
 * and pumps packets via InputChannel.
 */
class DriftInputLoop(
    private val physicalPad: PhysicalPad,
    private val driftEngine: DriftEngine,
    private val telemetry: DriftTelemetry,
    private val clickAudio: CenterClickAudio,
    private val inputChannelProvider: () -> InputChannel? = { null }
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    private val mergedState = GamepadState()
    private val sendLimiter = InputSendLimiter()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        sendLimiter.reset()
        driftEngine.reset()
        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runLoop()
        }, "drift-input")
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        thread?.let { LockSupport.unpark(it) }
        thread?.join(250L)
        thread = null
    }

    private fun runLoop() {
        var lastTickNs = System.nanoTime()
        var nextWakeNs = lastTickNs
        while (running.get()) {
            val rateHz = if (DriftSettings.inputRateHz == 125) 125 else 250
            val periodNs = 1_000_000_000L / rateHz

            // Absolute deadline scheduling: tick work time does not stretch the period, so the
            // loop holds its real rate instead of sagging to (work + sleep).
            nextWakeNs += periodNs
            val sleepNs = nextWakeNs - System.nanoTime()
            if (sleepNs > 0L) {
                LockSupport.parkNanos(sleepNs)
            } else {
                nextWakeNs = System.nanoTime() // fell behind: resync instead of bursting
            }
            if (!running.get()) break

            val nowNs = System.nanoTime()
            val dtSec = ((nowNs - lastTickNs).coerceAtLeast(100_000L)) / 1_000_000_000f
            lastTickNs = nowNs

            val tuning = DriftSettings.tuning
            val rawSteerX = when (tuning.steeringStick) {
                SteeringStick.LEFT_X -> physicalPad.lx
                SteeringStick.RIGHT_X -> physicalPad.rx
            }

            driftEngine.tick(rawSteerX, dtSec, tuning)

            if (tuning.clickEnabled && (driftEngine.crossedCenterThisTick || driftEngine.snapCompletedThisTick)) {
                clickAudio.play(tuning.clickVolume)
            }

            // Passthrough all non-steering inputs unchanged; substitute only steering axis
            mergedState.buttons = physicalPad.buttonMask
            mergedState.lt = physicalPad.lt
            mergedState.rt = physicalPad.rt
            when (tuning.steeringStick) {
                SteeringStick.LEFT_X -> {
                    mergedState.lx = driftEngine.outputValue
                    mergedState.ly = physicalPad.ly
                    mergedState.rx = physicalPad.rx
                    mergedState.ry = physicalPad.ry
                }
                SteeringStick.RIGHT_X -> {
                    mergedState.lx = physicalPad.lx
                    mergedState.ly = physicalPad.ly
                    mergedState.rx = driftEngine.outputValue
                    mergedState.ry = physicalPad.ry
                }
            }

            // Update passive telemetry for UI
            telemetry.publish(
                wheelValue = driftEngine.wheelValue,
                outputValue = driftEngine.outputValue,
                rawStickX = rawSteerX,
                state = driftEngine.state,
                rateDegPerSec = driftEngine.rateDegPerSec,
                decayCountdownProgress = driftEngine.decayCountdownProgress,
                maxLock = tuning.maxLock,
                controllerConnected = physicalPad.controllerConnected,
                controllerName = physicalPad.controllerName
            )

            val ch = inputChannelProvider()
            if (ch != null) {
                val hasEdge = ch.gate.pendingCount() > 0
                if (sendLimiter.shouldSendNow(mergedState, nowNs, rateHz, hasEdge)) {
                    if (ch.submitAndPump(mergedState, nowNs)) {
                        sendLimiter.markSent(mergedState, nowNs)
                    }
                }
            }
        }
    }
}
