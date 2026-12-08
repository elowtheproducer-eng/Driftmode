package com.driftmode.input

import com.driftmode.settings.DriftSettings
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

interface InputTransportSink {
    val isOpen: Boolean
    val bufferedAmountBytes: Long
    fun sendBinary(buffer: ByteBuffer): Boolean
}

class WebRtcInputTransportSink(private val channel: DataChannel) : InputTransportSink {
    private val packetBuf = DataChannel.Buffer(ByteBuffer.allocateDirect(GamepadState.PACKET_BYTES), true)

    override val isOpen: Boolean
        get() = channel.state() == DataChannel.State.OPEN

    override val bufferedAmountBytes: Long
        get() = channel.bufferedAmount()

    override fun sendBinary(buffer: ByteBuffer): Boolean {
        if (!isOpen) return false
        val dst = packetBuf.data
        dst.clear()
        dst.put(buffer)
        dst.flip()
        return channel.send(packetBuf)
    }
}

/**
 * Newest-Wins input gate + 8-slot button edge ring with >= 20 ms tap preservation.
 * Zero heap allocations on submit/pump hot path.
 */
class InputGate {
    private val latest = GamepadState()
    private var hasPending = false

    private val edgeButtons = IntArray(8)
    private val edgeUntilNs = LongArray(8)
    private var edgeHead = 0
    private var edgeTail = 0
    private var edgeCount = 0

    private var activeEdgeHoldMask = 0
    private var activeEdgeExpireNs = 0L
    private var prevButtons = 0

    private val scratchOut = GamepadState()

    fun submit(state: GamepadState, nowNs: Long) {
        latest.copyFrom(state)
        hasPending = true

        val pressedEdges = state.buttons and prevButtons.inv()
        if (pressedEdges != 0 && edgeCount < 8) {
            edgeButtons[edgeTail] = pressedEdges
            edgeUntilNs[edgeTail] = nowNs + MIN_TAP_HOLD_NS
            edgeTail = (edgeTail + 1) and 7
            edgeCount++
        }
        prevButtons = state.buttons
    }

    fun pollForSend(
        bufferedAmount: Long,
        gateEnabled: Boolean,
        nowNs: Long
    ): GamepadState? {
        if (gateEnabled && bufferedAmount > 0L) {
            return null
        }
        if (!hasPending && edgeCount == 0 && activeEdgeHoldMask == 0) {
            return null
        }

        scratchOut.copyFrom(latest)
        hasPending = false

        if (activeEdgeHoldMask != 0) {
            if (nowNs < activeEdgeExpireNs) {
                scratchOut.buttons = scratchOut.buttons or activeEdgeHoldMask
            } else {
                activeEdgeHoldMask = 0
            }
        }
        if (activeEdgeHoldMask == 0 && edgeCount > 0) {
            activeEdgeHoldMask = edgeButtons[edgeHead]
            activeEdgeExpireNs = nowNs + MIN_TAP_HOLD_NS
            edgeHead = (edgeHead + 1) and 7
            edgeCount--
            scratchOut.buttons = scratchOut.buttons or activeEdgeHoldMask
        }

        return scratchOut
    }

    fun pendingCount(): Int = (if (hasPending) 1 else 0) + edgeCount

    fun reset() {
        latest.clear()
        hasPending = false
        edgeHead = 0; edgeTail = 0; edgeCount = 0
        activeEdgeHoldMask = 0; activeEdgeExpireNs = 0L
        prevButtons = 0
    }

    companion object {
        const val MIN_TAP_HOLD_NS = 20_000_000L
    }
}

class InputChannel(
    private val sink: InputTransportSink
) {
    private val directPacket = ByteBuffer.allocateDirect(GamepadState.PACKET_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val metaBuf = ByteBuffer.allocateDirect(15).order(ByteOrder.LITTLE_ENDIAN)
    val gate = InputGate()
    val sentPackets = AtomicLong(0L)
    private var seq = 1
    private var metadataSent = false

    @Synchronized
    fun sendClientMetadataIfNeeded(maxTouchpoints: Int = 1) {
        if (metadataSent || !sink.isOpen) return
        metaBuf.clear()
        metaBuf.putShort(0, 8.toShort()) // ReportTypes.ClientMetadata
        metaBuf.putInt(2, seq++)
        metaBuf.putDouble(6, System.nanoTime() / 1_000_000.0)
        metaBuf.put(14, maxTouchpoints.coerceIn(1, 10).toByte())
        metaBuf.position(0)
        metaBuf.limit(15)
        if (sink.sendBinary(metaBuf)) {
            metadataSent = true
        }
    }

    @Synchronized
    fun submitAndPump(state: GamepadState, nowNs: Long): Boolean {
        if (!sink.isOpen) return false
        sendClientMetadataIfNeeded()
        gate.submit(state, nowNs)
        val ready = gate.pollForSend(
            bufferedAmount = sink.bufferedAmountBytes,
            gateEnabled = DriftSettings.inputGateEnabled,
            nowNs = nowNs
        ) ?: return false

        val pktSeq = seq++
        ready.writePacket38(directPacket, pktSeq, nowNs / 1_000_000.0, 0)
        val sent = sink.sendBinary(directPacket)
        if (sent) {
            sentPackets.incrementAndGet()
        }
        return sent
    }
}
