package com.driftmode.input

import android.os.Process
import com.driftmode.assist.AssistController
import com.driftmode.assist.AssistMode
import com.driftmode.assist.AssistOutput
import com.driftmode.assist.AssistStyle
import com.driftmode.assist.GameSteerModel
import com.driftmode.assist.AssistTelemetry
import com.driftmode.assist.SteerEstimator
import com.driftmode.assist.StickShaper
import com.driftmode.assist.TelemetryLogger
import com.driftmode.audio.CenterClickAudio
import com.driftmode.settings.DriftSettings
import com.driftmode.settings.SteeringStick
import com.driftmode.telemetry.TelemetryReceiver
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
    private val inputChannelProvider: () -> InputChannel? = { null },
    private val telemetryReceiver: TelemetryReceiver? = null,
    private val assistTelemetry: AssistTelemetry = AssistTelemetry(),
    private val telemetryLogger: TelemetryLogger? = null
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    private val mergedState = GamepadState()
    private val sendLimiter = InputSendLimiter()

    // Stage 2: Telemetry Drift Assist (second steering source, selected per tick by tuning.assist.mode)
    private val stickShaper = StickShaper()
    private val assistController = AssistController()
    private val steerEstimator = SteerEstimator()
    /** Counter-steer only: learns the game's real steering response and closes the loop on it. */
    val gameSteerModel = GameSteerModel()
    private var assistWasOn = false
    // Settings-change tracking for the log: DriftTuning is an immutable data class swapped by reference
    // on every edit, so a reference compare is a free, allocation-free change detector.
    private var lastLoggedTuning: Any? = null
    private var settingsSeq = 0
    @Volatile private var snapPending = false

    fun requestSnap() {
        snapPending = true
        driftEngine.requestSnap()
        assistController.requestSnap()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        sendLimiter.reset()
        driftEngine.reset()
        assistWasOn = false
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

            val snapThisTick = if (snapPending) {
                snapPending = false
                1
            } else 0
            val assistOn = tuning.assist.mode == AssistMode.ASSIST
            val latestTelemetry = telemetryReceiver?.latest
            val wheelForUi: Float
            val steerOut: Float
            var assistStick = 0f
            var assistShaped = 0f
            if (assistOn) {
                // Assist: dead-zone, shape the stick, then let the controller add the telemetry-based part.
                if (!assistWasOn) {
                    assistWasOn = true
                    stickShaper.reset(0f)
                    assistController.reset(driftEngine.wheelValue) // ease from where the wheel was
                    steerEstimator.reset()
                    gameSteerModel.clearTrim() // keep the learned curve across mode toggles
                }
                assistStick = AssistOutput.applyDeadzone(rawSteerX, tuning.stickDeadzone)
                assistShaped = stickShaper.process(assistStick, dtSec, tuning.assist.smoothness)
                wheelForUi = assistController.tick(
                    assistStick, assistShaped, stickShaper.flickThisTick,
                    nowNs, dtSec, latestTelemetry, tuning.assist, tuning.maxLock
                )
                val fallbackOut = AssistOutput.trim(wheelForUi, tuning)
                val at = tuning.assist
                if (at.assistStyle == AssistStyle.COUNTERSTEER_ONLY && at.csGameFeedback) {
                    // wheelForUi is the in-game steering we want; send what actually lands there.
                    // invertOutput games steer opposite to the Xbox value, so model in "game sign".
                    val inv = tuning.invertOutput
                    val fbSigned = if (inv) -fallbackOut else fallbackOut
                    val sendEff = gameSteerModel.toSend(wheelForUi, fbSigned, at.csFeedbackStrength)
                    steerOut = if (inv) -sendEff else sendEff
                    gameSteerModel.observe(
                        nowNs, dtSec, sendEff, wheelForUi,
                        latestTelemetry?.steer ?: 0, latestTelemetry?.rxNs ?: 0L, latestTelemetry?.seq ?: -1L,
                        assistController.telemetryFresh, at.csGameDelayMs, at.csFeedbackStrength
                    )
                } else {
                    steerOut = fallbackOut
                }
                if (latestTelemetry != null) steerEstimator.update(steerOut, latestTelemetry.steer, dtSec)
            } else {
                if (assistWasOn) {
                    assistWasOn = false
                    driftEngine.reset() // hold-wheel starts from centre again
                }
                driftEngine.tick(rawSteerX, dtSec, tuning)
                if (tuning.clickEnabled && (driftEngine.crossedCenterThisTick || driftEngine.snapCompletedThisTick)) {
                    clickAudio.play(tuning.clickVolume)
                }
                wheelForUi = driftEngine.wheelValue
                steerOut = driftEngine.outputValue
            }

            // Passthrough all non-steering inputs unchanged; substitute only steering axis
            mergedState.buttons = physicalPad.buttonMask
            mergedState.lt = physicalPad.lt
            mergedState.rt = physicalPad.rt
            when (tuning.steeringStick) {
                SteeringStick.LEFT_X -> {
                    mergedState.lx = steerOut
                    mergedState.ly = physicalPad.ly
                    mergedState.rx = physicalPad.rx
                    mergedState.ry = physicalPad.ry
                }
                SteeringStick.RIGHT_X -> {
                    mergedState.lx = physicalPad.lx
                    mergedState.ly = physicalPad.ly
                    mergedState.rx = steerOut
                    mergedState.ry = physicalPad.ry
                }
            }

            // Update passive telemetry for UI
            telemetry.publish(
                wheelValue = wheelForUi,
                outputValue = steerOut,
                rawStickX = rawSteerX,
                state = if (assistOn) DriftState.HOLD else driftEngine.state,
                rateDegPerSec = if (assistOn) 0f else driftEngine.rateDegPerSec,
                decayCountdownProgress = if (assistOn) 0f else driftEngine.decayCountdownProgress,
                maxLock = tuning.maxLock,
                controllerConnected = physicalPad.controllerConnected,
                controllerName = physicalPad.controllerName
            )

            assistTelemetry.publish(
                assistMode = assistOn,
                rawStick = assistStick,
                shaped = assistShaped,
                wheelOut = wheelForUi,
                xboxOut = steerOut,
                weight = if (assistOn) assistController.assistWeight else 0f,
                engagement = if (assistOn) assistController.engagement else 0f,
                betaRad = assistController.beta,
                betaDotRad = assistController.betaDot,
                targetBetaRad = assistController.targetBeta,
                fresh = assistOn && assistController.telemetryFresh,
                latched = assistOn && assistController.latched,
                packetDtSec = assistController.packetDtSec,
                steerRatio = steerEstimator.ratio
            )

            var sentToXbox = 0
            val ch = inputChannelProvider()
            if (ch != null) {
                val hasEdge = ch.gate.pendingCount() > 0
                if (sendLimiter.shouldSendNow(mergedState, nowNs, rateHz, hasEdge)) {
                    if (ch.submitAndPump(mergedState, nowNs)) {
                        sendLimiter.markSent(mergedState, nowNs)
                        sentToXbox = 1
                    }
                }
            }

            if (telemetryLogger != null && telemetryLogger.active) {
                var settingsChanged = 0
                if (tuning !== lastLoggedTuning) {
                    // Count only real changes (equals), not a re-save of identical values.
                    if (lastLoggedTuning == null || tuning != lastLoggedTuning) {
                        settingsSeq++
                        settingsChanged = 1
                    }
                    lastLoggedTuning = tuning
                }
                val pktAgeMs = if (latestTelemetry != null && latestTelemetry.rxNs != 0L) {
                    ((nowNs - latestTelemetry.rxNs).coerceAtLeast(0L)) / 1_000_000f
                } else -1f
                telemetryLogger.log(
                    timeMs = nowNs / 1_000_000L,
                    rawStick = rawSteerX,
                    shaped = assistShaped,
                    assistOut = wheelForUi,
                    a = if (assistOn) assistController.assistWeight else 0f,
                    beta = assistController.beta,
                    betaDot = assistController.betaDot,
                    t = latestTelemetry,
                    assistMode = if (assistOn) 1 else 0,
                    buttonsMask = mergedState.buttons,
                    padLx = physicalPad.lx,
                    padLy = physicalPad.ly,
                    padRx = physicalPad.rx,
                    padRy = physicalPad.ry,
                    padLt = physicalPad.lt,
                    padRt = physicalPad.rt,
                    snapEvent = snapThisTick,
                    targetBeta = assistController.targetBeta,
                    engagement = if (assistOn) assistController.engagement else 0f,
                    latched = if (assistOn && assistController.latched) 1 else 0,
                    fresh = if (assistOn && assistController.telemetryFresh) 1 else 0,
                    pktAgeMs = pktAgeMs,
                    adaptGain = assistController.adaptGain,
                    adaptDamp = assistController.adaptDamp,
                    oscScore = assistController.oscScore,
                    lagScore = assistController.lagScore,
                    xboxSteerOut = steerOut,
                    sentToXbox = sentToXbox,
                    tuning = tuning,
                    settingsSeq = settingsSeq,
                    settingsChanged = settingsChanged,
                    steerModel = gameSteerModel,
                    idle = assistController.csIdle,
                    intent = assistController.csIntent,
                    deadzonedStick = assistStick
                )
            }
        }
    }
}
