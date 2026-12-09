package com.driftmode.telemetry

import com.driftmode.assist.AssistTuning
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import java.util.concurrent.CopyOnWriteArrayList

enum class ReceiverState { STOPPED, STARTING, LISTENING, ERROR }

/**
 * Listens for racing game "Data Out" UDP telemetry packets and publishes each usable packet into a
 * ring of preallocated [ForzaTelemetry] buffers with a single volatile swap.
 * The input thread only ever reads [latest]; it never blocks on this class.
 *
 * By default ([bindIp] empty), binds to IPv4 wildcard `0.0.0.0` so packets arriving on Wi-Fi,
 * hotspot, or broadcast are all received regardless of interface. If [bindIp] is specified and
 * fails to bind (e.g. IP changed), falls back to `0.0.0.0` instead of failing.
 *
 * Besides the configured port it also listens on common Xbox racing game UDP ports ([PROBE_PORTS])
 * when [listenOnExtraPorts] is true; [lastExternalPort] says which port the last packet arrived on.
 *
 * Never throws on socket problems: they are reported through [state] and [errorMessage].
 */
class TelemetryReceiver {
    companion object {
        private const val BUFFER_COUNT = 4
        private const val RECV_BUF_BYTES = 1 shl 18
        private const val PACKET_BUF_BYTES = 4096
        private const val SOCKET_TIMEOUT_MS = 200
        private const val PROBE_TIMEOUT_MS = 500
        private const val LIVE_WINDOW_NS = 1_000_000_000L
        private const val JOIN_MS = 800L
        private const val PROBE_JOIN_MS = 100L
        private const val SAMPLE_INTERVAL_NS = 500_000_000L
        private const val HEX_BYTES = 24
        private val WILDCARD_IPV4: InetAddress = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        private val IPV4_REGEX = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /** Switch for the extra listening ports below. */
        @JvmField @Volatile var listenOnExtraPorts: Boolean = true

        /** Common Xbox Series X racing game telemetry ports. The configured port is always listened on too. */
        @JvmField val PROBE_PORTS: IntArray = intArrayOf(
            20440, 20777, 20778, 5606, 9999, 8888, 8000, 7777, 6000, 5555, 5400, 4444, 1234, 12345, 10000, 4843, 9000, 30000, 50000
        )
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
    /** Length of the last datagram that did not come from our own self-test. */
    @Volatile var lastLength: Int = 0
        private set
    @Volatile var acceptedCount: Long = 0L
        private set
    @Volatile var rejectedCount: Long = 0L
        private set
    @Volatile var lastRejectReason: String = ""
        private set
    /** Every datagram that reached any of our sockets, including our own self-test. 0 means nothing arrives at all. */
    @Volatile var receivedCount: Long = 0L
        private set
    /** Datagrams that did NOT come from our own self-test, i.e. from the Xbox (or anything else on the network). */
    @Volatile var externalCount: Long = 0L
        private set
    @Volatile var lastSender: String = ""
        private set
    @Volatile var lastExternalSender: String = ""
        private set
    @Volatile var lastExternalLength: Int = 0
        private set
    /** Local port the last external datagram arrived on (the configured port, or one of [PROBE_PORTS]). */
    @Volatile var lastExternalPort: Int = 0
        private set
    /** First bytes of the last external datagram in hex, refreshed twice a second. */
    @Volatile var lastHeadHex: String = ""
        private set
    @Volatile var boundTo: String = ""
        private set
    /** How many extra probe ports are bound (can be fewer than [PROBE_PORTS] when another app owns some). */
    @Volatile var probePortsBound: Int = 0
        private set
    @Volatile var selfTestResult: String = ""
        private set

    /** Optional phone IPv4 address typed by the user. Empty = listen on every interface (0.0.0.0). */
    @Volatile var bindIp: String = ""
        private set

    @Volatile private var selfPort: Int = 0
    private var worker: Worker? = null
    private val probes = CopyOnWriteArrayList<Worker>()

    // Shared publish state, only touched under rxLock (all sockets feed the same ring)
    private val rxLock = Any()
    private var nextIdx = 0
    private var seq = 0L
    private var windowStartNs = System.nanoTime()
    private var windowCount = 0
    private var lastSenderNs = 0L
    private var lastSampleNs = 0L

    /** The extra ports that are actually bound right now. */
    fun boundProbePorts(): List<Int> = probes.filter { it.bound && it.alive }.map { it.workerPort }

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
        val w = Worker(newPort, primary = true, owner = null)
        worker = w
        val t = Thread(w, "forza-telemetry")
        t.isDaemon = true
        w.thread = t
        t.start()
    }

    /**
     * Sends a synthetic packet to this app's own port (127.0.0.1 and each address in [localIps]) and
     * reports which ones arrive. Proves socket, bind and parser independently of the Xbox. Blocking
     * (about 0.4 s per target): call from a background thread. Test packets are counted in
     * [receivedCount] but never published and never counted as [externalCount].
     */
    fun selfTest(localIps: List<String>) {
        val p = port
        if (state != ReceiverState.LISTENING) {
            selfTestResult = "Receiver is $state, nothing to test"
            return
        }
        selfTestResult = "testing..."
        val payload = ByteArray(ForzaOffsets.PACKET_LENGTH)
        val sb = StringBuilder()
        try {
            DatagramSocket().use { s ->
                selfPort = s.localPort
                val targets = (listOf("127.0.0.1") + localIps).distinct()
                for (target in targets) {
                    val before = receivedCount
                    val ok = try {
                        s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(target), p))
                        val end = System.nanoTime() + 400_000_000L
                        while (receivedCount == before && System.nanoTime() < end) Thread.sleep(10)
                        receivedCount > before
                    } catch (e: Exception) {
                        false
                    }
                    sb.append(target).append(if (ok) ": OK  " else ": NO  ")
                }
            }
        } catch (e: Exception) {
            sb.append("error: ").append(e.message)
        } finally {
            selfPort = 0
        }
        selfTestResult = sb.toString().trim()
    }

    /** Sets port and the optional phone IP to listen on. Empty IP = all interfaces (0.0.0.0). */
    @Synchronized
    fun configure(newPort: Int, newBindIp: String) {
        val b = newBindIp.trim()
        if (b != bindIp) {
            bindIp = b
            stopInternal()
            state = ReceiverState.STOPPED
        }
        start(newPort)
    }

    @Synchronized
    fun stop() {
        stopInternal()
        state = ReceiverState.STOPPED
    }

    /**
     * Closes every socket and binds them again on the current port. Used when the phone's addresses change
     * (Wi-Fi/hotspot switched off/on) so no socket is left attached to an interface that went away.
     * Does nothing if the receiver was never started. Blocks up to about a second: never call on UI thread.
     */
    @Synchronized
    fun restart() {
        val p = port
        if (p == 0) return
        stopInternal()
        state = ReceiverState.STOPPED
        start(p)
    }

    private fun stopInternal() {
        val w = worker
        worker = null
        if (w != null) {
            w.alive = false
            runCatching { w.socket?.close() }
            runCatching { w.channel?.close() }
        }
        val ps = probes.toList()
        probes.clear()
        for (pw in ps) {
            pw.alive = false
            runCatching { pw.socket?.close() }
            runCatching { pw.channel?.close() }
        }
        for (pw in ps) {
            val t = pw.thread
            if (t != null && t !== Thread.currentThread()) runCatching { t.join(PROBE_JOIN_MS) }
        }
        val t = w?.thread
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(JOIN_MS) }
        }
        probePortsBound = 0
    }

    private fun resetStats() {
        synchronized(rxLock) {
            packetsPerSec = 0
            lastPacketNs = 0L
            lastLength = 0
            acceptedCount = 0L
            rejectedCount = 0L
            lastRejectReason = ""
            receivedCount = 0L
            externalCount = 0L
            lastSender = ""
            lastExternalSender = ""
            lastExternalLength = 0
            lastExternalPort = 0
            lastHeadHex = ""
            boundTo = ""
            probePortsBound = 0
            windowStartNs = System.nanoTime()
            windowCount = 0
            lastSenderNs = 0L
            lastSampleNs = 0L
        }
    }

    /** Rolls the packets-per-second window; called on every loop pass of the main worker, also while idle. */
    private fun rollWindow() {
        synchronized(rxLock) {
            val t = System.nanoTime()
            val elapsed = t - windowStartNs
            if (elapsed >= 1_000_000_000L) {
                packetsPerSec = ((windowCount * 1_000_000_000L + elapsed / 2) / elapsed).toInt()
                windowCount = 0
                windowStartNs = t
            }
        }
    }

    private fun isOwnSelfTest(from: InetAddress?, fromPort: Int): Boolean {
        val sp = selfPort
        if (sp == 0 || fromPort != sp) return false
        if (from == null || from.isLoopbackAddress) return true
        return try {
            NetworkInterface.getByInetAddress(from) != null
        } catch (_: Exception) {
            false
        }
    }

    /** One datagram from any of our sockets. Everything lands here so the counters and the ring stay consistent. */
    private fun handle(buf: ByteArray, len: Int, from: InetAddress?, fromPort: Int, localPort: Int) {
        val own = isOwnSelfTest(from, fromPort)
        synchronized(rxLock) {
            val now = System.nanoTime()
            if (now - lastSenderNs > SAMPLE_INTERVAL_NS) {
                lastSenderNs = now
                lastSender = "${from?.hostAddress}:$fromPort"
            }
            if (own) {
                receivedCount++
                return
            }

            lastLength = len
            lastExternalLength = len
            lastExternalPort = localPort
            if (now - lastSampleNs > SAMPLE_INTERVAL_NS) {
                lastSampleNs = now
                lastExternalSender = "${from?.hostAddress}:$fromPort"
                lastHeadHex = hexHead(buf, len)
            }

            val out = buffers[nextIdx]
            val result = ForzaPacket.parse(buf, len, out)
            if (ForzaPacket.isUsable(result)) {
                seq++
                out.rxNs = now
                out.seq = seq
                latest = out // single volatile swap
                nextIdx = (nextIdx + 1) % BUFFER_COUNT
                lastPacketNs = now
                windowCount++
                acceptedCount++
            } else {
                lastRejectReason = ForzaPacket.reasonText(result) + " (len $len)"
                rejectedCount++
            }
            receivedCount++
            externalCount++
        }
    }

    private fun hexHead(buf: ByteArray, len: Int): String {
        val n = if (len < HEX_BYTES) len else HEX_BYTES
        val sb = StringBuilder(n * 3)
        for (i in 0 until n) {
            val v = buf[i].toInt() and 0xFF
            sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 0x0F])
            if (i < n - 1) sb.append(' ')
        }
        return sb.toString()
    }

    private fun startProbes(primary: Worker) {
        if (!listenOnExtraPorts) return
        for (p in PROBE_PORTS) {
            if (!primary.alive) return
            if (p == primary.workerPort || !AssistTuning.isPortAllowed(p)) continue
            val pw = Worker(p, primary = false, owner = primary)
            probes.add(pw)
            val t = Thread(pw, "forza-probe-$p")
            t.isDaemon = true
            pw.thread = t
            t.start()
        }
    }

    private fun openUdpSocket(): Pair<DatagramChannel?, DatagramSocket> {
        return try {
            val ch = DatagramChannel.open(StandardProtocolFamily.INET)
            val s = ch.socket()
            ch to s
        } catch (_: Exception) {
            null to DatagramSocket(null)
        }
    }

    private inner class Worker(
        val workerPort: Int,
        private val primary: Boolean,
        private val owner: Worker?
    ) : Runnable {
        @Volatile var alive = true
        @Volatile var bound = false
        @Volatile var socket: DatagramSocket? = null
        @Volatile var channel: DatagramChannel? = null
        @Volatile var thread: Thread? = null

        private fun running(): Boolean = alive && (owner == null || owner.alive)

        override fun run() {
            var resolvedBoundLabel = "0.0.0.0:$workerPort"
            val sock: DatagramSocket = try {
                val (ch, s) = openUdpSocket()
                channel = ch
                socket = s
                s.reuseAddress = true
                runCatching { s.broadcast = true }
                runCatching { s.receiveBufferSize = RECV_BUF_BYTES }

                val typedIp = bindIp
                if (typedIp.isNotEmpty() && IPV4_REGEX.matches(typedIp)) {
                    try {
                        s.bind(InetSocketAddress(InetAddress.getByName(typedIp), workerPort))
                        resolvedBoundLabel = "$typedIp:$workerPort"
                    } catch (_: Exception) {
                        // Typed IP is not owned by any local interface (or changed via DHCP):
                        // fall back to 0.0.0.0 so we still receive packets.
                        s.bind(InetSocketAddress(WILDCARD_IPV4, workerPort))
                        resolvedBoundLabel = "0.0.0.0:$workerPort"
                    }
                } else {
                    s.bind(InetSocketAddress(WILDCARD_IPV4, workerPort))
                    resolvedBoundLabel = "0.0.0.0:$workerPort"
                }
                s.soTimeout = if (primary) SOCKET_TIMEOUT_MS else PROBE_TIMEOUT_MS
                s
            } catch (e: Exception) {
                if (primary && alive && worker === this) {
                    errorMessage = "Cannot listen on $workerPort: ${e.message ?: e.javaClass.simpleName}"
                    state = ReceiverState.ERROR
                }
                runCatching { socket?.close() }
                runCatching { channel?.close() }
                return
            }
            if (!running()) {
                runCatching { sock.close() }
                runCatching { channel?.close() }
                return
            }
            bound = true
            if (primary) {
                boundTo = resolvedBoundLabel
                state = ReceiverState.LISTENING
                startProbes(this)
            } else {
                synchronized(rxLock) { probePortsBound++ }
            }

            val buf = ByteArray(PACKET_BUF_BYTES)
            val pkt = DatagramPacket(buf, buf.size)

            while (running()) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                    handle(buf, pkt.length, pkt.address, pkt.port, workerPort)
                } catch (e: SocketTimeoutException) {
                    // normal: lets us notice stop() and refresh packets/s while idle
                } catch (e: IOException) {
                    if (primary && alive && worker === this) {
                        errorMessage = "Socket error: ${e.message ?: e.javaClass.simpleName}"
                        state = ReceiverState.ERROR
                    }
                    break
                } catch (e: RuntimeException) {
                    if (primary && alive && worker === this) {
                        errorMessage = "Receiver error: ${e.javaClass.simpleName}"
                        state = ReceiverState.ERROR
                    }
                    break
                }
                if (primary) rollWindow()
            }
            runCatching { sock.close() }
            runCatching { channel?.close() }
        }
    }
}
