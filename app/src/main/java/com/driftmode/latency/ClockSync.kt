package com.driftmode.latency

import kotlin.math.abs

/**
 * Clock domain synchronization between Android uptime/boottime timestamps
 * and System.nanoTime() (CLOCK_MONOTONIC). Lock-free & allocation-free on hot paths.
 */
class ClockSync {
    @Volatile
    var offsetNs: Long = 0L
        private set

    @Volatile
    var driftPpm: Float = 0f
        private set

    @Volatile
    var bestRttNs: Long = Long.MAX_VALUE
        private set

    @Volatile
    var sampleCount: Int = 0
        private set

    private var anchorBootNs: Long = 0L
    private var anchorOffsetNs: Long = 0L
    private var offsetBootNs: Long = 0L

    fun reset() {
        offsetNs = 0L
        driftPpm = 0f
        bestRttNs = Long.MAX_VALUE
        sampleCount = 0
        anchorBootNs = 0L
        anchorOffsetNs = 0L
        offsetBootNs = 0L
    }

    fun update(monoANs: Long, bootENs: Long, monoBNs: Long) {
        val rtt = monoBNs - monoANs
        if (rtt < 0L) return

        val monoMid = monoANs + (rtt ushr 1)
        val candOffset = monoMid - bootENs

        if (sampleCount == 0) {
            offsetNs = candOffset
            bestRttNs = rtt
            anchorBootNs = bootENs
            anchorOffsetNs = candOffset
            offsetBootNs = bootENs
            sampleCount = 1
            return
        }

        val dtBoot = bootENs - anchorBootNs
        if (dtBoot >= 10_000_000_000L && rtt <= bestRttNs * 2L + 50_000L) {
            val dOff = candOffset - anchorOffsetNs
            driftPpm = (dOff.toDouble() / dtBoot.toDouble() * 1_000_000.0).toFloat()
            anchorBootNs = bootENs
            anchorOffsetNs = candOffset
        }

        if (rtt <= bestRttNs || abs(candOffset - offsetNs) > 500_000L) {
            offsetNs = candOffset
            offsetBootNs = bootENs
            bestRttNs = rtt
        } else {
            val predicted = offsetNs + (driftPpm * 1e-6 * (bootENs - offsetBootNs).toDouble()).toLong()
            val step = ((candOffset - predicted) * 0.1).toLong()
            offsetNs = predicted + step
            offsetBootNs = bootENs
            bestRttNs = (bestRttNs * 999L + rtt) / 1000L
        }
        sampleCount++
    }

    fun bootToMono(bootNs: Long): Long {
        val dtSec = if (offsetBootNs > 0L) (bootNs - offsetBootNs) * 1e-9 else 0.0
        val driftCorr = (driftPpm * 1e-6 * dtSec * 1e9).toLong()
        return bootNs + offsetNs + driftCorr
    }
}
