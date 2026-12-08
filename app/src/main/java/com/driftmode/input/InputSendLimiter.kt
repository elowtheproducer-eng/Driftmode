package com.driftmode.input

/**
 * Pure zero-allocation rate-cap + state-change + 125 ms keepalive scheduler.
 */
class InputSendLimiter {
    companion object {
        const val KEEPALIVE_NS = 125_000_000L // 125 ms keepalive (~8 Hz idle)
    }

    private var hasSentOnce = false
    private var lastAttemptSendNs = 0L
    private var prevButtons = 0
    private var prevLxQ: Short = 0
    private var prevLyQ: Short = 0
    private var prevRxQ: Short = 0
    private var prevRyQ: Short = 0
    private var prevLtQ: Short = 0
    private var prevRtQ: Short = 0

    fun isMinPeriodElapsed(nowNs: Long, rateHz: Int): Boolean {
        if (!hasSentOnce || lastAttemptSendNs == 0L) return true
        val periodNs = 1_000_000_000L / rateHz.coerceAtLeast(1)
        return (nowNs - lastAttemptSendNs) >= periodNs
    }

    fun remainingWaitNs(nowNs: Long, rateHz: Int): Long {
        if (!hasSentOnce || lastAttemptSendNs == 0L) return 0L
        val periodNs = 1_000_000_000L / rateHz.coerceAtLeast(1)
        return (periodNs - (nowNs - lastAttemptSendNs)).coerceAtLeast(0L)
    }

    fun shouldSendNow(
        state: GamepadState,
        nowNs: Long,
        rateHz: Int,
        hasActiveEdgeHold: Boolean = false
    ): Boolean {
        if (!isMinPeriodElapsed(nowNs, rateHz)) return false

        val lxQ = GamepadState.normAxis(state.lx)
        val lyQ = GamepadState.normAxis(state.ly)
        val rxQ = GamepadState.normAxis(state.rx)
        val ryQ = GamepadState.normAxis(state.ry)
        val ltQ = GamepadState.normTrigger(state.lt)
        val rtQ = GamepadState.normTrigger(state.rt)

        val changed = !hasSentOnce ||
            hasActiveEdgeHold ||
            state.buttons != prevButtons ||
            lxQ != prevLxQ ||
            lyQ != prevLyQ ||
            rxQ != prevRxQ ||
            ryQ != prevRyQ ||
            ltQ != prevLtQ ||
            rtQ != prevRtQ

        val keepaliveDue = !hasSentOnce || (nowNs - lastAttemptSendNs) >= KEEPALIVE_NS
        return changed || keepaliveDue
    }

    fun markSent(state: GamepadState, nowNs: Long) {
        hasSentOnce = true
        lastAttemptSendNs = nowNs
        prevButtons = state.buttons
        prevLxQ = GamepadState.normAxis(state.lx)
        prevLyQ = GamepadState.normAxis(state.ly)
        prevRxQ = GamepadState.normAxis(state.rx)
        prevRyQ = GamepadState.normAxis(state.ry)
        prevLtQ = GamepadState.normTrigger(state.lt)
        prevRtQ = GamepadState.normTrigger(state.rt)
    }

    fun reset() {
        hasSentOnce = false
        lastAttemptSendNs = 0L
        prevButtons = 0
        prevLxQ = 0; prevLyQ = 0; prevRxQ = 0; prevRyQ = 0; prevLtQ = 0; prevRtQ = 0
    }
}
