package com.driftmode.ui

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import com.driftmode.assist.AssistTelemetry
import com.driftmode.assist.TelemetryLogger
import com.driftmode.audio.CenterClickAudio
import com.driftmode.auth.XboxAuth
import com.driftmode.input.DriftEngine
import com.driftmode.input.DriftInputLoop
import com.driftmode.input.DriftTelemetry
import com.driftmode.input.InputChannel
import com.driftmode.input.PhysicalPad
import com.driftmode.input.RumbleOutput
import com.driftmode.input.VibrationParser
import com.driftmode.input.VibrationReport
import com.driftmode.input.WebRtcInputTransportSink
import com.driftmode.latency.OsHints
import com.driftmode.settings.DriftSettings
import com.driftmode.settings.ResolutionTier
import com.driftmode.stream.HomeConsoleSource
import com.driftmode.stream.PeerManager
import com.driftmode.stream.StreamSession
import com.driftmode.telemetry.NetInfo
import com.driftmode.telemetry.TelemetryReceiver
import com.driftmode.util.Diag
import java.text.SimpleDateFormat
import java.util.concurrent.Executors
import java.util.Date
import java.util.Locale

class DriftActivity : ComponentActivity() {
    companion object {
        const val EXTRA_CONSOLE_ID = "console_id"
        const val EXTRA_CONSOLE_NAME = "console_name"
        const val EXTRA_SESSION_HOST = "session_host"
        const val EXTRA_SESSION_PATH = "session_path"
        const val EXTRA_ACTIVE_TIER = "active_tier"
        const val EXTRA_PRACTICE_MODE = "practice_mode"
    }

    private lateinit var osHints: OsHints
    private lateinit var clickAudio: CenterClickAudio
    private lateinit var driftEngine: DriftEngine
    private lateinit var telemetry: DriftTelemetry
    private lateinit var physicalPad: PhysicalPad
    private lateinit var inputLoop: DriftInputLoop
    private val telemetryReceiver = TelemetryReceiver()
    private val assistTelemetry = AssistTelemetry()
    private val telemetryLogger = TelemetryLogger()
    private lateinit var rumble: RumbleOutput

    @Volatile private var inputChannel: InputChannel? = null
    private var peerManager: PeerManager? = null

    private val telemetryExec = Executors.newSingleThreadExecutor { r -> Thread(r, "udp-ctrl").apply { isDaemon = true } }
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var netWatchRunning = false
    private var netWatchThread: Thread? = null

    private var lastBackMs = 0L
    private var linkStatus by mutableStateOf("Connecting...")
    private var rttMs by mutableFloatStateOf(0f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DriftSettings.init(this)

        // Let Compose see the cutout / gesture insets so the HUD is laid out inside the safe area
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = lp

        osHints = OsHints(this)
        osHints.applyAll()

        clickAudio = CenterClickAudio().apply { init() }
        rumble = RumbleOutput(this)
        driftEngine = DriftEngine()
        telemetry = DriftTelemetry()
        physicalPad = PhysicalPad(
            snapKeyCodeProvider = { DriftSettings.tuning.snapButton.keyCode },
            onSnapTriggered = { inputLoop.requestSnap() }
        )
        inputLoop = DriftInputLoop(
            physicalPad = physicalPad,
            driftEngine = driftEngine,
            telemetry = telemetry,
            clickAudio = clickAudio,
            inputChannelProvider = { inputChannel },
            telemetryReceiver = telemetryReceiver,
            assistTelemetry = assistTelemetry,
            telemetryLogger = telemetryLogger
        )
        // Forza "Data Out" listener: runs from the start so the chip / debug screen can be checked
        // before any steering is changed. The overlay restarts it when the port setting changes.
        val initPort = DriftSettings.tuning.assist.telemetryPort
        val initIp = DriftSettings.tuning.assist.telemetryBindIp
        telemetryExec.execute { telemetryReceiver.configure(initPort, initIp) }
        startNetWatch()

        val practiceMode = intent.getBooleanExtra(EXTRA_PRACTICE_MODE, false)
        if (practiceMode) {
            linkStatus = "PRACTICE"
        } else {
            startXboxWebRtcSession()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Back gesture / button: a second press within 2 s exits, so a stray edge swipe
                // mid-drive does not drop the stream. (An open settings drawer closes first, in Compose.)
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackMs < 2000L) {
                    leaveDriftMode()
                } else {
                    lastBackMs = now
                    Toast.makeText(this@DriftActivity, "Swipe back again to exit", Toast.LENGTH_SHORT).show()
                }
            }
        })

        setContent {
            val colorScheme = darkColorScheme(
                primary = Color(0xFF35D099),
                background = Color(0xFF07090D),
                surface = Color(0xFF131820),
                surfaceVariant = Color(0xFF1C232E)
            )
            MaterialTheme(colorScheme = colorScheme) {
                DriftOverlayScreen(
                    telemetry = telemetry,
                    linkStatus = linkStatus,
                    rttMs = rttMs,
                    practiceMode = practiceMode,
                    onSnapTouch = { inputLoop.requestSnap() },
                    onLeave = { leaveDriftMode() },
                    telemetryReceiver = telemetryReceiver,
                    assistTelemetry = assistTelemetry,
                    telemetryLogger = telemetryLogger,
                    onTelemetryPortChanged = { port, ip -> telemetryExec.execute { telemetryReceiver.configure(port, ip) } },
                    onRecordToggle = { on -> setRecording(on) },
                    onSelfTest = {
                        val ips = com.driftmode.telemetry.NetInfo.candidates().map { it.ip }
                        Thread { telemetryReceiver.selfTest(ips) }.start()
                    }
                )
            }
        }

        hideSystemBars()
        inputLoop.start()
    }

    private fun startXboxWebRtcSession() {
        val consoleId = intent.getStringExtra(EXTRA_CONSOLE_ID).orEmpty()
        val consoleName = intent.getStringExtra(EXTRA_CONSOLE_NAME) ?: "Xbox"
        val host = intent.getStringExtra(EXTRA_SESSION_HOST).orEmpty()
        val path = intent.getStringExtra(EXTRA_SESSION_PATH).orEmpty()
        val tierName = intent.getStringExtra(EXTRA_ACTIVE_TIER) ?: ResolutionTier.P720.name
        val tier = runCatching { ResolutionTier.valueOf(tierName) }.getOrDefault(ResolutionTier.P720)

        val auth = XboxAuth(this)
        val session = StreamSession(auth).apply {
            if (host.isNotBlank() && path.isNotBlank()) {
                restoreExistingSession(host, path, tier)
            }
        }
        val source = HomeConsoleSource(consoleId, consoleName, session, wakeBeforePlay = false)

        val pm = PeerManager(
            context = this,
            onInputChannelReady = { dc ->
                inputChannel = InputChannel(WebRtcInputTransportSink(dc))
            },
            onStatusChanged = { msg ->
                runOnUiThread { linkStatus = msg }
            },
            onError = { err ->
                Diag.log("PeerManager error: $err")
                runOnUiThread { linkStatus = err }
            },
            onHandshakeCompleted = {
                runOnUiThread { linkStatus = "Xbox Live" }
            },
            onRttUpdated = { rtt ->
                runOnUiThread { rttMs = rtt }
            },
            onInputMessage = { bytes ->
                val report = VibrationReport()
                if (VibrationParser.parse(bytes, bytes.size, report)) rumble.onReport(report)
            }
        )
        peerManager = pm
        Thread {
            runCatching { pm.start(source, session.keepAlivePulseSeconds) }
                .onFailure {
                    Diag.log("PeerManager start failed: ${it.message}")
                    runOnUiThread { linkStatus = "Start failed: ${it.message}" }
                }
        }.start()
    }

    // The stream start, system dialogs and gesture swipes can bring the bars back: hide them again.
    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun setRecording(on: Boolean) {
        if (on) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "driftmode_telemetry_$stamp.csv"
            Thread {
                val startedViaMediaStore = runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/driftmode")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return@runCatching false
                    val os = contentResolver.openOutputStream(uri, "w") ?: return@runCatching false
                    telemetryLogger.startStream("Downloads/driftmode/$fileName", os) != null
                }.getOrDefault(false)
                if (!startedViaMediaStore) {
                    val dir = getExternalFilesDir(null) ?: filesDir
                    telemetryLogger.start(dir, stamp)
                }
            }.start()
        } else {
            Thread { telemetryLogger.stop() }.start()
        }
    }

    private fun hideSystemBars() {
        window.insetsController?.let { ctrl ->
            ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (physicalPad.onKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (physicalPad.onGenericMotionEvent(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * Keeps the UDP listener healthy while the hotspot is switched on/off or changes address:
     * holds a Wi-Fi multicast lock (some chipsets drop broadcast/multicast UDP without one) and restarts the
     * listener whenever the phone's set of addresses changes, so no socket stays tied to a dead interface.
     */
    private fun startNetWatch() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wm?.createMulticastLock("DriftMode:Udp")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        }
        if (netWatchRunning) return
        netWatchRunning = true
        val t = Thread({
            var lastSig = NetInfo.signature()
            while (netWatchRunning) {
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!netWatchRunning) break
                val sig = NetInfo.signature()
                if (sig != lastSig) {
                    lastSig = sig
                    telemetryExec.execute { telemetryReceiver.restart() }
                }
            }
        }, "net-watch")
        t.isDaemon = true
        netWatchThread = t
        t.start()
    }

    private fun stopNetWatch() {
        netWatchRunning = false
        netWatchThread?.interrupt()
        netWatchThread = null
        runCatching {
            val lock = multicastLock
            if (lock != null && lock.isHeld) lock.release()
        }
        multicastLock = null
    }

    private fun leaveDriftMode() {
        stopNetWatch()
        inputLoop.stop()
        telemetryLogger.stop()
        telemetryExec.shutdownNow()
        telemetryReceiver.stop()
        rumble.stop()
        peerManager?.releaseFactory()
        peerManager = null
        osHints.release()
        clickAudio.release()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopNetWatch()
        inputLoop.stop()
        telemetryLogger.stop()
        telemetryExec.shutdownNow()
        telemetryReceiver.stop()
        rumble.stop()
        peerManager?.releaseFactory()
        peerManager = null
        osHints.release()
        clickAudio.release()
    }
}
