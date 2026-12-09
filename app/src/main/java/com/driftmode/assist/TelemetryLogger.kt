package com.driftmode.assist

import com.driftmode.telemetry.ForzaTelemetry
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Locale

/**
 * CSV recorder for tuning the assist gains. The input thread calls [log] (non-blocking, zero
 * allocation, drops the row when the ring is full); a separate daemon thread drains the ring and
 * writes the file. Single producer, single consumer, no locks on the producer side.
 *
 * Files rotate at [maxFileBytes] (default 20 MB).
 */
class TelemetryLogger(private val maxFileBytes: Long = 20L * 1024L * 1024L) {
    companion object {
        const val CAPACITY = 4096 // rows, power of two
        const val COLS = 40       // float columns (time is stored separately)
        const val HEADER =
            "time_ms,raw_stick,shaped_stick,assist_out,a,beta_rad,beta_dot_rad_s,speed_ms,vx,vz," +
                "angvel_y,steer,accel,brake,handbrake,gear,slip_fl,slip_fr,slip_rl,slip_rr,car_ordinal," +
                "assist_mode,buttons_mask,pad_lx,pad_ly,pad_rx,pad_ry,pad_lt,pad_rt,snap_event," +
                "target_beta_rad,engagement,latched,fresh,pkt_age_ms,adapt_gain,adapt_damp," +
                "osc_score,lag_score,xbox_steer_out,sent_to_xbox"
    }

    private val times = LongArray(CAPACITY)
    private val data = FloatArray(CAPACITY * COLS)

    @Volatile private var head = 0L   // written by the producer only
    @Volatile private var tail = 0L   // written by the consumer only

    @Volatile var active: Boolean = false
        private set
    @Volatile var currentPath: String = ""
        private set
    @Volatile var droppedRows: Long = 0L
        private set
    @Volatile var writtenRows: Long = 0L
        private set
    @Volatile var lastError: String = ""
        private set

    private var thread: Thread? = null
    @Volatile private var running = false
    private var dir: File? = null
    private var stamp: String = ""
    private var partIndex = 0

    /** Starts recording into [directory]. Returns the first file path, or null on failure. */
    @Synchronized
    fun start(directory: File, stampText: String): String? {
        if (active) return currentPath
        return try {
            directory.mkdirs()
            dir = directory
            stamp = stampText
            partIndex = 0
            head = 0L
            tail = 0L
            droppedRows = 0L
            writtenRows = 0L
            lastError = ""
            val first = nextFile()
            currentPath = first.absolutePath
            running = true
            val t = Thread({ writerLoop(first) }, "drift-log-writer")
            t.isDaemon = true
            thread = t
            t.start()
            active = true
            currentPath
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            running = false
            active = false
            null
        }
    }

    /**
     * Starts recording to an already-opened [OutputStream] (e.g. MediaStore Downloads/driftmode).
     * [displayPath] is shown in the UI.
     */
    @Synchronized
    fun startStream(displayPath: String, stream: OutputStream): String? {
        if (active) return currentPath
        return try {
            dir = null
            stamp = ""
            partIndex = 0
            head = 0L
            tail = 0L
            droppedRows = 0L
            writtenRows = 0L
            lastError = ""
            currentPath = displayPath
            running = true
            val t = Thread({ writerStreamLoop(stream) }, "drift-log-writer")
            t.isDaemon = true
            thread = t
            t.start()
            active = true
            currentPath
        } catch (e: Exception) {
            runCatching { stream.close() }
            lastError = e.message ?: e.javaClass.simpleName
            running = false
            active = false
            null
        }
    }

    @Synchronized
    fun stop() {
        active = false // producer stops first
        running = false
        val t = thread
        thread = null
        if (t != null) runCatching { t.join(2000L) }
    }

    /**
     * Called from the 125/250 Hz input thread. No allocation, no I/O, no locks. [t] may be null.
     */
    fun log(
        timeMs: Long,
        rawStick: Float,
        shaped: Float,
        assistOut: Float,
        a: Float,
        beta: Float,
        betaDot: Float,
        t: ForzaTelemetry?,
        assistMode: Int = 1,
        buttonsMask: Int = 0,
        padLx: Float = 0f,
        padLy: Float = 0f,
        padRx: Float = 0f,
        padRy: Float = 0f,
        padLt: Float = 0f,
        padRt: Float = 0f,
        snapEvent: Int = 0,
        targetBeta: Float = 0f,
        engagement: Float = 0f,
        latched: Int = 0,
        fresh: Int = 0,
        pktAgeMs: Float = -1f,
        adaptGain: Float = 1f,
        adaptDamp: Float = 1f,
        oscScore: Float = 0f,
        lagScore: Float = 0f,
        xboxSteerOut: Float = assistOut,
        sentToXbox: Int = 0
    ) {
        if (!active) return
        val h = head
        if (h - tail >= CAPACITY) {
            droppedRows++
            return
        }
        val idx = (h and (CAPACITY - 1).toLong()).toInt()
        times[idx] = timeMs
        val o = idx * COLS
        val d = data
        d[o] = rawStick
        d[o + 1] = shaped
        d[o + 2] = assistOut
        d[o + 3] = a
        d[o + 4] = beta
        d[o + 5] = betaDot
        if (t != null) {
            d[o + 6] = t.speed
            d[o + 7] = t.vx
            d[o + 8] = t.vz
            d[o + 9] = t.angVelY
            d[o + 10] = t.steer.toFloat()
            d[o + 11] = t.accel.toFloat()
            d[o + 12] = t.brake.toFloat()
            d[o + 13] = t.handBrake.toFloat()
            d[o + 14] = t.gear.toFloat()
            d[o + 15] = t.slipFL
            d[o + 16] = t.slipFR
            d[o + 17] = t.slipRL
            d[o + 18] = t.slipRR
            d[o + 19] = t.carOrdinal.toFloat()
        } else {
            for (i in 6..19) d[o + i] = 0f
        }
        d[o + 20] = assistMode.toFloat()
        d[o + 21] = buttonsMask.toFloat()
        d[o + 22] = padLx
        d[o + 23] = padLy
        d[o + 24] = padRx
        d[o + 25] = padRy
        d[o + 26] = padLt
        d[o + 27] = padRt
        d[o + 28] = snapEvent.toFloat()
        d[o + 29] = targetBeta
        d[o + 30] = engagement
        d[o + 31] = latched.toFloat()
        d[o + 32] = fresh.toFloat()
        d[o + 33] = pktAgeMs
        d[o + 34] = adaptGain
        d[o + 35] = adaptDamp
        d[o + 36] = oscScore
        d[o + 37] = lagScore
        d[o + 38] = xboxSteerOut
        d[o + 39] = sentToXbox.toFloat()
        head = h + 1 // publish the row
    }

    private fun nextFile(): File {
        val suffix = if (partIndex == 0) "" else "_part$partIndex"
        partIndex++
        return File(dir, "driftmode_telemetry_$stamp$suffix.csv")
    }

    private fun openWriter(f: File): BufferedWriter {
        val w = BufferedWriter(OutputStreamWriter(FileOutputStream(f), Charsets.UTF_8), 1 shl 16)
        w.write(HEADER)
        w.write("\n")
        return w
    }

    private fun writerLoop(first: File) {
        var open: BufferedWriter? = null // what the finally block closes
        var bytes = 0L
        val sb = StringBuilder(256)
        try {
            var w: BufferedWriter = openWriter(first)
            open = w
            bytes = (HEADER.length + 1).toLong()
            while (true) {
                val h = head
                var t = tail
                if (t == h) {
                    if (!running) break
                    w.flush()
                    Thread.sleep(15L)
                    continue
                }
                while (t < h) {
                    val idx = (t and (CAPACITY - 1).toLong()).toInt()
                    sb.setLength(0)
                    appendRow(sb, times[idx], idx * COLS)
                    w.write(sb.toString())
                    bytes += sb.length
                    writtenRows++
                    t++
                    tail = t
                    if (bytes >= maxFileBytes) {
                        w.flush()
                        w.close()
                        val f = nextFile()
                        currentPath = f.absolutePath
                        w = openWriter(f)
                        open = w
                        bytes = (HEADER.length + 1).toLong()
                    }
                }
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            active = false
            running = false
        } finally {
            runCatching { open?.flush() }
            runCatching { open?.close() }
        }
    }

    private fun writerStreamLoop(stream: OutputStream) {
        var open: BufferedWriter? = null
        val sb = StringBuilder(256)
        try {
            val w = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), 1 shl 16)
            open = w
            w.write(HEADER)
            w.write("\n")
            while (true) {
                val h = head
                var t = tail
                if (t == h) {
                    if (!running) break
                    w.flush()
                    Thread.sleep(15L)
                    continue
                }
                while (t < h) {
                    val idx = (t and (CAPACITY - 1).toLong()).toInt()
                    sb.setLength(0)
                    appendRow(sb, times[idx], idx * COLS)
                    w.write(sb.toString())
                    writtenRows++
                    t++
                    tail = t
                }
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            active = false
            running = false
        } finally {
            runCatching { open?.flush() }
            runCatching { open?.close() }
        }
    }

    private fun appendRow(sb: StringBuilder, timeMs: Long, o: Int) {
        sb.append(timeMs)
        for (i in 0 until COLS) {
            sb.append(',')
            val v = data[o + i]
            when {
                !v.isFinite() -> sb.append('0')
                i in 10..14 || i == 19 || i == 20 || i == 21 || i == 28 || i == 31 || i == 32 || i == 39 ->
                    sb.append(v.toInt())
                else -> sb.append(String.format(Locale.US, "%.5f", v))
            }
        }
        sb.append('\n')
    }
}
