package com.driftmode.assist

import com.driftmode.settings.DriftTuning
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
        const val COLS = 100       // float columns (time is stored separately)
        const val G = 9.80665f
        /** Horizontal g above this on one packet is flagged as a likely wall / car contact. */
        const val IMPACT_G = 3.0f
        const val HEADER =
            "time_ms,raw_stick,shaped_stick,assist_out,a,beta_rad,beta_dot_rad_s,speed_ms,vx,vz," +
                "angvel_y,steer,accel,brake,handbrake,gear,slip_fl,slip_fr,slip_rl,slip_rr,car_ordinal," +
                "assist_mode,buttons_mask,pad_lx,pad_ly,pad_rx,pad_ry,pad_lt,pad_rt,snap_event," +
                "target_beta_rad,engagement,latched,fresh,pkt_age_ms,adapt_gain,adapt_damp," +
                "osc_score,lag_score,xbox_steer_out,sent_to_xbox," +
                // v2: game state + g-forces (car-local, in g) + in-game steering position
                "race_on,g_lat,g_vert,g_long,g_horiz,impact,game_steer_norm," +
                // v2: the settings in force on this row; settings_changed = 1 on the first row after a change
                "assist_style,strength,smoothness,kff,kp,kd,engage_deg,max_angle_deg,max_lock," +
                "stick_deadzone,output_scale,output_gamma,output_inner_dz,settings_seq,settings_changed," +
                // v3 (section 2): in-game steering feedback state + its settings
                "gs_deadzone,gs_gain,gs_conf,gs_trim,gs_wanted_at_pkt,gs_alive," +
                "cs_set_feedback,cs_set_fb_strength,cs_set_delay_ms," +
                // v4 (section 3): idle decay state + its settings
                "cs_idle_state,cs_residual,cs_assist_scale," +
                "cs_set_decay_on,cs_set_centre_thr,cs_set_decay_delay_ms,cs_set_decay_rate,cs_set_decay_curve," +
                "cs_set_assist_floor,cs_set_assist_decay_rate,cs_set_regrab_ms," +
                // v5 (section 4): smart taps + over-input guard
                "cs_intent,cs_tap_holding,cs_guard_cap,cs_guard_active,raw_deadzoned_stick," +
                "cs_set_tap_smart,cs_set_tap_gap_ms,cs_set_tap_level,cs_set_attack,cs_set_release," +
                "cs_set_over_guard,cs_set_need_gain,cs_set_lookahead_ms,cs_set_transition_ms,cs_set_fullstick_override," +
                // v6 (round 2): catch-only gate
                "cs_catch_gate,cs_set_catch_base,cs_set_catch_sens"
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
        sentToXbox: Int = 0,
        tuning: DriftTuning? = null,
        settingsSeq: Int = 0,
        settingsChanged: Int = 0,
        steerModel: GameSteerModel? = null,
        idle: CsIdleDecay? = null,
        intent: CsIntent? = null,
        deadzonedStick: Float = 0f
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
        if (t != null) {
            d[o + 40] = t.raceOn.toFloat()
            val gx = t.accX / G
            val gy = t.accY / G
            val gz = t.accZ / G
            d[o + 41] = gx
            d[o + 42] = gy
            d[o + 43] = gz
            val gh = kotlin.math.sqrt(gx * gx + gz * gz)
            d[o + 44] = gh
            d[o + 45] = if (gh.isFinite() && gh > IMPACT_G) 1f else 0f
            d[o + 46] = t.steer.coerceIn(-127, 127) / 127f
        } else {
            for (i in 40..46) d[o + i] = 0f
        }
        if (tuning != null) {
            val at = tuning.assist
            d[o + 47] = at.assistStyle.ordinal.toFloat()
            d[o + 48] = at.assistStrength
            d[o + 49] = at.smoothness
            d[o + 50] = at.kff
            d[o + 51] = at.kp
            d[o + 52] = at.kd
            d[o + 53] = at.engageAngleDeg
            d[o + 54] = at.maxDriftAngleDeg
            d[o + 55] = tuning.maxLock
            d[o + 56] = tuning.stickDeadzone
            d[o + 57] = tuning.outputScale
            d[o + 58] = tuning.outputCurveGamma
            d[o + 59] = tuning.outputInnerDeadzone
        } else {
            for (i in 47..59) d[o + i] = -1f
        }
        d[o + 60] = settingsSeq.toFloat()
        d[o + 61] = settingsChanged.toFloat()
        if (steerModel != null) {
            d[o + 62] = steerModel.deadzone
            d[o + 63] = steerModel.gain
            d[o + 64] = steerModel.confidence
            d[o + 65] = steerModel.trim
            d[o + 66] = steerModel.wantedAtPacket
            d[o + 67] = if (steerModel.steerTelemetryAlive) 1f else 0f
        } else {
            for (i in 62..67) d[o + i] = 0f
        }
        if (tuning != null) {
            d[o + 68] = if (tuning.assist.csGameFeedback) 1f else 0f
            d[o + 69] = tuning.assist.csFeedbackStrength
            d[o + 70] = tuning.assist.csGameDelayMs.toFloat()
        } else {
            for (i in 68..70) d[o + i] = -1f
        }
        if (idle != null) {
            d[o + 71] = idle.state.toFloat()
            d[o + 72] = idle.residual
            d[o + 73] = idle.assistScale
        } else {
            d[o + 71] = 0f; d[o + 72] = 0f; d[o + 73] = 1f
        }
        if (tuning != null) {
            val at = tuning.assist
            d[o + 74] = if (at.csDecayEnabled) 1f else 0f
            d[o + 75] = at.csCentreThreshold
            d[o + 76] = at.csDecayDelayMs.toFloat()
            d[o + 77] = at.csDecayRate
            d[o + 78] = at.csDecayCurve
            d[o + 79] = at.csAssistFloor
            d[o + 80] = at.csAssistDecayRate
            d[o + 81] = at.csRegrabMs.toFloat()
        } else {
            for (i in 74..81) d[o + i] = -1f
        }
        if (intent != null) {
            d[o + 82] = intent.intent
            d[o + 83] = if (intent.tapHolding) 1f else 0f
            d[o + 84] = intent.cap
            d[o + 85] = if (intent.guardActive) 1f else 0f
            d[o + 97] = intent.catchGate
        } else {
            d[o + 82] = 0f; d[o + 83] = 0f; d[o + 84] = 1f; d[o + 85] = 0f
        }
        d[o + 86] = deadzonedStick
        if (tuning != null) {
            val at = tuning.assist
            d[o + 87] = if (at.csTapSmart) 1f else 0f
            d[o + 88] = at.csTapGapMs.toFloat()
            d[o + 89] = at.csTapLevel
            d[o + 90] = at.csAttackRate
            d[o + 91] = at.csReleaseRate
            d[o + 92] = at.csOverGuard
            d[o + 93] = at.csNeedGain
            d[o + 94] = at.csLookaheadMs.toFloat()
            d[o + 95] = at.csTransitionMs.toFloat()
            d[o + 96] = if (at.csFullStickOverride) 1f else 0f
            d[o + 98] = at.csCatchBase
            d[o + 99] = at.csCatchSens
        } else {
            for (i in 87..96) d[o + i] = -1f; d[o + 98] = -1f; d[o + 99] = -1f
        }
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
                i in 10..14 || i == 19 || i == 20 || i == 21 || i == 28 || i == 31 || i == 32 || i == 39 ||
                    i == 40 || i == 45 || i == 47 || i == 60 || i == 61 || i == 67 || i == 68 || i == 70 ||
                    i == 71 || i == 74 || i == 76 || i == 81 ||
                    i == 83 || i == 85 || i == 87 || i == 88 || i in 94..96 ->
                    sb.append(v.toInt())
                else -> sb.append(String.format(Locale.US, "%.5f", v))
            }
        }
        sb.append('\n')
    }
}
