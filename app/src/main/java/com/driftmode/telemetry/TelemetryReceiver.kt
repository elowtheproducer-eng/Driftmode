package com.driftmode.telemetry

import com.driftmode.assist.AssistTuning
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

enum class ReceiverState { STOPPED, STARTING, LISTENING, ERROR }

/**
 * Listens for Forza "Data Out" UDP packets on its own daemon thread and publishes each valid packet
 * into a ring of preallocated [ForzaTelemetry] buffers with a single volatile swap (same idea as
 * DriftTelemetry). The input thread only ever reads [latest]; it never blocks on this class.
 *
 * Never throws on socket problems: they are reported through [state] and [errorMessage].
 */
class TelemetryReceiver {
    companion object {
        private const val BUFFER_COUNT = 4
        private const val RECV_BUF_BYTES = 1 shl 18
        private const val PACKET_BUF_BYTES = 2048
        private const val SOCKET_TIMEOUT_MS = 200
        private const val LIVE_WINDOW_NS = 1_000_000_000L
        private const val JOIN_MS = 800L
    }

    private val buffers = Array(BUFFER_COUNT) { ForzaTelemetry() }

    @Volatile var latest: ForzaTelemetry = buffers[0]
        private set
    @Volatile var state: ReceiverState = ReceiverState.STOPPED
        private set
    @Volatile var errorMessage: String = ""
        private set
    @Volatile var port: Int = 0
        private set
    @Volatile var packetsPerSec: Int = 0
        private set
    @Volatile var lastPacketNs: Long = 0L
        private set
    @Volatile var lastLength: Int = 0
        private set
    @Volatile var acceptedCount: Long = 0L
        private set
    @Volatile var rejectedCount: Long = 0L
        private set
    @Volatile var lastRejectReason: String = ""
        private set

    private var worker: Worker? = null

    /** True when packets are arriving: listening and the last accepted packet is under 1 s old. */
    fun isLive(nowNs: Long): Boolean {
        val last = lastPacketNs
        return state == ReceiverState.LISTENING && last != 0L && (nowNs - last) in 0..LIVE_WINDOW_NS
    }

    /**
     * Starts listening on [newPort]. Calling it again with the port already running is a no-op;
     * a different port restarts cleanly. The bind happens on the worker thread, so watch [state].
     */
    @Synchronized
    fun start(newPort: Int) {
        val running = worker
        if (running != null && running.alive && port == newPort &&
            (state == ReceiverState.LISTENING || state == ReceiverState.STARTING)
        ) return

        stopInternal()
        port = newPort
        resetStats()
        if (!AssistTuning.isPortAllowed(newPort)) {
            state = ReceiverState.ERROR
            errorMessage = if (newPort in AssistTuning.RESERVED_PORT_FIRST..AssistTuning.RESERVED_PORT_LAST) {
                "Port $newPort is reserved by the game (5200-5300)"
            } else {
                "Port must be ${AssistTuning.MIN_PORT}-${AssistTuning.MAX_PORT}"
            }
            return
        }
        state = ReceiverState.STARTING
        errorMessage = ""
        val w = Worker(newPort)
        worker = w
        val t = Thread(w, "forza-telemetry")
        t.isDaemon = true
        w.thread = t
        t.start()
    }

    @Synchronized
    fun stop() {
        stopInternal()
        state = ReceiverState.STOPPED
    }

    private fun stopInternal() {
        val w = worker ?: return
        worker = null
        w.alive = false
        runCatching { w.socket?.close() } // unblocks receive()
        val t = w.thread
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(JOIN_MS) }
        }
    }

    private fun resetStats() {
        packetsPerSec = 0
        lastPacketNs = 0L
        lastLength = 0
        acceptedCount = 0L
        rejectedCount = 0L
        lastRejectReason = ""
    }

    private inner class Worker(private val workerPort: Int) : Runnable {
        @Volatile var alive = true
        @Volatile var socket: DatagramSocket? = null
        @Volatile var thread: Thread? = null

        override fun run() {
            val sock: DatagramSocket = try {
                val s = DatagramSocket(null)
                socket = s
                s.reuseAddress = true
                runCatching { s.receiveBufferSize = RECV_BUF_BYTES }
                s.bind(InetSocketAddress(workerPort))
                s.soTimeout = SOCKET_TIMEOUT_MS
                s
            } catch (e: Exception) {
                if (alive && worker === this) {
                    errorMessage = "Cannot listen on $workerPort: ${e.message ?: e.javaClass.simpleName}"
                    state = ReceiverState.ERROR
                }
                runCatching { socket?.close() }
                return
            }
            if (!alive) {
                runCatching { sock.close() }
                return
            }
            state = ReceiverState.LISTENING

            val buf = ByteArray(PACKET_BUF_BYTES)
            val pkt = DatagramPacket(buf, buf.size)
            var nextIdx = 0
            var seq = 0L
            var windowStartNs = System.nanoTime()
            var windowCount = 0

            while (alive) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                    val now = System.nanoTime()
                    val len = pkt.length
                    lastLength = len
                    val out = buffers[nextIdx]
                    val result = ForzaPacket.parse(buf, len, out)
                    if (result == ForzaPacket.OK) {
                        seq++
                        out.rxNs = now
                        out.seq = seq
                        latest = out // single volatile swap
                        nextIdx = (nextIdx + 1) % BUFFER_COUNT
                        lastPacketNs = now
                        acceptedCount++
                        windowCount++
                    } else {
                        rejectedCount++
                        lastRejectReason = ForzaPacket.reasonText(result) + " (len $len)"
                    }
                } catch (e: SocketTimeoutException) {
                    // normal: lets us notice stop() and refresh packets/s while idle
                } catch (e: IOException) {
                    if (alive && worker === this) {
                        errorMessage = "Socket error: ${e.message ?: e.javaClass.simpleName}"
                        state = ReceiverState.ERROR
                    }
                    break
                } catch (e: RuntimeException) {
                    if (alive && worker === this) {
                        errorMessage = "Receiver error: ${e.javaClass.simpleName}"
                        state = ReceiverState.ERROR
                    }
                    break
                }

                val t = System.nanoTime()
                val elapsed = t - windowStartNs
                if (elapsed >= 1_000_000_000L) {
                    packetsPerSec = ((windowCount * 1_000_000_000L + elapsed / 2) / elapsed).toInt()
                    windowCount = 0
                    windowStartNs = t
                }
            }
            runCatching { sock.close() }
        }
    }
}
