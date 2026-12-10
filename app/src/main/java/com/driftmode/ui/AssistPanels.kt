package com.driftmode.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.driftmode.assist.AssistMode
import com.driftmode.assist.AssistStyle
import com.driftmode.assist.AssistTelemetry
import com.driftmode.assist.AssistTuning
import com.driftmode.assist.TelemetryLogger
import com.driftmode.telemetry.ForzaPacket
import com.driftmode.telemetry.NetInfo
import com.driftmode.telemetry.ReceiverState
import com.driftmode.telemetry.TelemetryReceiver
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Everything the assist UI shows, copied once per frame so Compose can compare values. */
internal data class AssistPanelState(
    val live: Boolean = false,
    val pps: Int = 0,
    val receiverState: ReceiverState = ReceiverState.STOPPED,
    val error: String = "",
    val port: Int = 0,
    val packetLength: Int = 0,
    val rejected: Long = 0L,
    val received: Long = 0L,
    /** Datagrams that did not come from our own self-test, i.e. really from the network / Xbox. */
    val external: Long = 0L,
    val accepted: Long = 0L,
    val lastExternalSender: String = "",
    val lastExternalLength: Int = 0,
    val lastExternalPort: Int = 0,
    val headHex: String = "",
    val extraPortsBound: Int = 0,
    val lastSender: String = "",
    val boundTo: String = "",
    val selfTest: String = "",
    val lastReject: String = "",
    val raceOn: Int = 0,
    val speed: Float = 0f,
    val vx: Float = 0f,
    val vz: Float = 0f,
    val hasPacket: Boolean = false,
    val speedOk: Boolean = true,
    val gameSteer: Int = 0,
    val assistMode: Boolean = false,
    val weight: Float = 0f,
    val engagement: Float = 0f,
    val betaDeg: Float = 0f,
    val betaDotDeg: Float = 0f,
    val targetDeg: Float = 0f,
    val fresh: Boolean = false,
    val latched: Boolean = false,
    val xboxOut: Float = 0f,
    val steerRatio: Float = 0f,
    val packetDtMs: Float = 0f,
    val recording: Boolean = false,
    val logPath: String = "",
    val logDropped: Long = 0L,
    val logError: String = ""
)

private fun round1(v: Float): Float = (v * 10f).roundToInt() / 10f
private fun round2(v: Float): Float = (v * 100f).roundToInt() / 100f
private const val RAD_TO_DEG = 57.29578f

internal fun readAssistPanelState(
    receiver: TelemetryReceiver,
    assist: AssistTelemetry,
    logger: TelemetryLogger,
    nowNs: Long
): AssistPanelState {
    val t = receiver.latest
    val a = assist.snapshot
    val hasPacket = t.seq != 0L
    return AssistPanelState(
        live = receiver.isLive(nowNs),
        pps = receiver.packetsPerSec,
        receiverState = receiver.state,
        error = receiver.errorMessage,
        port = receiver.port,
        packetLength = receiver.lastLength,
        rejected = receiver.rejectedCount,
        received = receiver.receivedCount,
        external = receiver.externalCount,
        accepted = receiver.acceptedCount,
        lastExternalSender = receiver.lastExternalSender,
        lastExternalLength = receiver.lastExternalLength,
        lastExternalPort = receiver.lastExternalPort,
        headHex = receiver.lastHeadHex,
        extraPortsBound = receiver.probePortsBound,
        lastSender = receiver.lastSender,
        boundTo = receiver.boundTo,
        selfTest = receiver.selfTestResult,
        lastReject = receiver.lastRejectReason,
        raceOn = t.raceOn,
        speed = round2(t.speed),
        vx = round2(t.vx),
        vz = round2(t.vz),
        hasPacket = hasPacket,
        speedOk = !hasPacket || ForzaPacket.speedMatchesVelocity(t.speed, t.vx, t.vz),
        gameSteer = t.steer,
        assistMode = a.assistMode,
        weight = round2(a.weight),
        engagement = round2(a.engagement),
        betaDeg = round1(a.betaRad * RAD_TO_DEG),
        betaDotDeg = round1(a.betaDotRad * RAD_TO_DEG),
        targetDeg = round1(a.targetBetaRad * RAD_TO_DEG),
        fresh = a.fresh,
        latched = a.latched,
        xboxOut = round2(a.xboxOut),
        steerRatio = round2(a.steerRatio),
        packetDtMs = round1(a.packetDtSec * 1000f),
        recording = logger.active,
        logPath = logger.currentPath,
        logDropped = logger.droppedRows,
        logError = logger.lastError
    )
}

private val PanelBg = Color(0xFF121720)
private val PanelBorder = Color(0xFF232C3B)
private val Muted = Color(0xFF9FB0C4)
private val Good = Color(0xFF35D099)
private val Bad = Color(0xFFFF4D4D)

@Composable
private fun Mono(text: String, color: Color = Color.White) {
    Text(text, color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
}

/** "Drift Assist" block for the settings drawer. [onChange] works like the drawer's updateTuning. */
@Composable
internal fun AssistSettingsSection(
    assist: AssistTuning,
    enabled: Boolean,
    panel: AssistPanelState,
    nets: List<NetInfo.Candidate>,
    onChange: ((AssistTuning) -> AssistTuning) -> Unit,
    onRefreshIp: () -> Unit,
    onRecordToggle: (Boolean) -> Unit,
    onSelfTest: () -> Unit
) {
    var showSetup by remember { mutableStateOf(false) }
    var showDebug by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var portText by remember(assist.telemetryPort) { mutableStateOf(assist.telemetryPort.toString()) }
    var ipText by remember(assist.telemetryBindIp) { mutableStateOf(assist.telemetryBindIp) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PanelBg)
            .border(1.dp, PanelBorder, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Drift Assist", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)

        Text("Mode", color = Muted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (m in AssistMode.entries) {
                FilterChip(
                    selected = assist.mode == m,
                    onClick = { if (enabled) onChange { it.copy(mode = m) } },
                    label = { Text(m.label, fontSize = 11.sp) }
                )
            }
        }

        Text("Assist style", color = Muted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (st in AssistStyle.entries) {
                FilterChip(
                    selected = assist.assistStyle == st,
                    onClick = { if (enabled) onChange { it.copy(assistStyle = st) } },
                    label = { Text(st.label, fontSize = 11.sp) }
                )
            }
        }

        SettingSlider("Assist Strength", "${(assist.assistStrength * 100).roundToInt()}%", assist.assistStrength, 0f..1f, enabled) { v ->
            onChange { it.copy(assistStrength = v) }
        }
        SettingSlider("Max Drift Angle", "${assist.maxDriftAngleDeg.roundToInt()}°", assist.maxDriftAngleDeg, 15f..60f, enabled) { v ->
            onChange { it.copy(maxDriftAngleDeg = v) }
        }
        SettingSlider("Stick Smoothness", "${(assist.smoothness * 100).roundToInt()}%", assist.smoothness, 0f..1f, enabled) { v ->
            onChange { it.copy(smoothness = v) }
        }
        SettingSlider("Engage Angle", "${assist.engageAngleDeg.roundToInt()}°", assist.engageAngleDeg, 3f..12f, enabled) { v ->
            onChange { it.copy(engageAngleDeg = v) }
        }

        if (assist.assistStyle == AssistStyle.COUNTERSTEER_ONLY) {
            Text("Counter-steer: in-game steering feedback", color = Muted, fontSize = 12.sp)
            SettingToggle("Use game steering position", assist.csGameFeedback, enabled) { v ->
                onChange { it.copy(csGameFeedback = v) }
            }
            if (assist.csGameFeedback) {
                SettingSlider("Feedback correction", "${(assist.csFeedbackStrength * 100).roundToInt()}%", assist.csFeedbackStrength, 0f..1f, enabled) { v ->
                    onChange { it.copy(csFeedbackStrength = v) }
                }
                SettingSlider("Game steer delay", "${assist.csGameDelayMs} ms", assist.csGameDelayMs.toFloat(), 0f..80f, enabled) { v ->
                    onChange { it.copy(csGameDelayMs = v.roundToInt()) }
                }
            }

            Text("Counter-steer: hands-off self-centring", color = Muted, fontSize = 12.sp)
            SettingToggle("Idle decay (stick centred)", assist.csDecayEnabled, enabled) { v ->
                onChange { it.copy(csDecayEnabled = v) }
            }
            if (assist.csDecayEnabled) {
                SettingSlider("Centre threshold", "${(assist.csCentreThreshold * 100).roundToInt()}%", assist.csCentreThreshold, 0.02f..0.40f, enabled) { v ->
                    onChange { it.copy(csCentreThreshold = v) }
                }
                SettingSlider("Hold before centring", "${assist.csDecayDelayMs} ms", assist.csDecayDelayMs.toFloat(), 0f..1500f, enabled) { v ->
                    onChange { it.copy(csDecayDelayMs = v.roundToInt()) }
                }
                SettingSlider("Self-centre speed", String.format("%.2f /s", assist.csDecayRate), assist.csDecayRate, 0.1f..10f, enabled) { v ->
                    onChange { it.copy(csDecayRate = v) }
                }
                SettingSlider("Centring curve", if (assist.csDecayCurve < 0.05f) "Linear" else "${(assist.csDecayCurve * 100).roundToInt()}% soft", assist.csDecayCurve, 0f..1f, enabled) { v ->
                    onChange { it.copy(csDecayCurve = v) }
                }
                SettingSlider("Assist kept hands-off", "${(assist.csAssistFloor * 100).roundToInt()}%", assist.csAssistFloor, 0f..1f, enabled) { v ->
                    onChange { it.copy(csAssistFloor = v) }
                }
                SettingSlider("Assist fade speed", String.format("%.2f /s", assist.csAssistDecayRate), assist.csAssistDecayRate, 0.1f..12f, enabled) { v ->
                    onChange { it.copy(csAssistDecayRate = v) }
                }
                SettingSlider("Re-grab blend", "${assist.csRegrabMs} ms", assist.csRegrabMs.toFloat(), 0f..300f, enabled) { v ->
                    onChange { it.copy(csRegrabMs = v.roundToInt()) }
                }
            }

            Text("Counter-steer: taps & over-input", color = Muted, fontSize = 12.sp)
            SettingToggle("Smart taps (taps -> steady lock)", assist.csTapSmart, enabled) { v ->
                onChange { it.copy(csTapSmart = v) }
            }
            if (assist.csTapSmart) {
                SettingSlider("Tap gap", "${assist.csTapGapMs} ms", assist.csTapGapMs.toFloat(), 0f..400f, enabled) { v ->
                    onChange { it.copy(csTapGapMs = v.roundToInt()) }
                }
                SettingSlider("Tap level", "${(assist.csTapLevel * 100).roundToInt()}% of peak", assist.csTapLevel, 0f..1f, enabled) { v ->
                    onChange { it.copy(csTapLevel = v) }
                }
                SettingSlider("Push response", String.format("%.0f /s", assist.csAttackRate), assist.csAttackRate, 2f..60f, enabled) { v ->
                    onChange { it.copy(csAttackRate = v) }
                }
                SettingSlider("Lift response", String.format("%.1f /s", assist.csReleaseRate), assist.csReleaseRate, 1f..20f, enabled) { v ->
                    onChange { it.copy(csReleaseRate = v) }
                }
            }
            SettingSlider("Assist always-on share", "${(assist.csCatchBase * 100).roundToInt()}%", assist.csCatchBase, 0f..1f, enabled) { v ->
                onChange { it.copy(csCatchBase = v) }
            }
            SettingSlider("Catch sensitivity", String.format("%.2f", assist.csCatchSens), assist.csCatchSens, 0.5f..3f, enabled) { v ->
                onChange { it.copy(csCatchSens = v) }
            }
            SettingSlider("Over-input guard", "${(assist.csOverGuard * 100).roundToInt()}%", assist.csOverGuard, 0f..1f, enabled) { v ->
                onChange { it.copy(csOverGuard = v) }
            }
            if (assist.csOverGuard > 0f) {
                SettingSlider("Counter-steer needed / rad", String.format("%.2f", assist.csNeedGain), assist.csNeedGain, 0.5f..3f, enabled) { v ->
                    onChange { it.copy(csNeedGain = v) }
                }
                SettingSlider("Guard look-ahead", "${assist.csLookaheadMs} ms", assist.csLookaheadMs.toFloat(), 0f..500f, enabled) { v ->
                    onChange { it.copy(csLookaheadMs = v.roundToInt()) }
                }
                SettingSlider("Switchback hold", "${assist.csTransitionMs} ms", assist.csTransitionMs.toFloat(), 50f..500f, enabled) { v ->
                    onChange { it.copy(csTransitionMs = v.roundToInt()) }
                }
            }
            SettingToggle("Full stick pulls assist back (old)", assist.csFullStickOverride, enabled) { v ->
                onChange { it.copy(csFullStickOverride = v) }
            }
        }

        // Telemetry port
        val typedPort = portText.toIntOrNull()
        val portProblem: String? = when {
            typedPort == null -> "Enter a port number"
            typedPort in AssistTuning.RESERVED_PORT_FIRST..AssistTuning.RESERVED_PORT_LAST ->
                "Ports 5200 to 5300 are used by the game. Pick another."
            !AssistTuning.isPortAllowed(typedPort) -> "Port must be 1024 to 65535"
            else -> null
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Telemetry Port", color = Color.White, fontSize = 12.sp)
            OutlinedTextField(
                value = portText,
                onValueChange = { raw ->
                    val digits = raw.filter { c -> c.isDigit() }.take(5)
                    portText = digits
                    val p = digits.toIntOrNull()
                    if (p != null && AssistTuning.isPortAllowed(p)) {
                        onChange { it.copy(telemetryPort = p) }
                    }
                },
                singleLine = true,
                enabled = enabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
        }
        if (portProblem != null) {
            Text(portProblem, color = Bad, fontSize = 11.sp)
        }

        // Optional bind IP. Empty = listen on all interfaces (0.0.0.0), which receives Wi-Fi, hotspot, and broadcast.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Bind IP (optional)", color = Color.White, fontSize = 12.sp)
            OutlinedTextField(
                value = ipText,
                onValueChange = { raw ->
                    val v = raw.filter { c -> c.isDigit() || c == '.' }.take(15)
                    ipText = v
                    val ok = v.isEmpty() || Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(v)
                    if (ok) onChange { it.copy(telemetryBindIp = v) }
                },
                singleLine = true,
                enabled = enabled,
                placeholder = { Text("empty = all (0.0.0.0)", fontSize = 11.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
        }
        if (ipText.isNotEmpty() && !Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(ipText)) {
            Text("Type the full address, like 192.168.1.50 (or leave empty for all)", color = Bad, fontSize = 11.sp)
        }

        SettingToggle("Setup card (Xbox steps)", showSetup, true) {
            showSetup = it
            if (it) onRefreshIp()
        }
        if (showSetup) {
            SetupCard(port = assist.telemetryPort, manualIp = assist.telemetryBindIp, nets = nets, onRefreshIp = onRefreshIp)
        }

        SettingToggle("Debug screen", showDebug, true) { showDebug = it }
        if (showDebug) {
            DebugPanel(panel, onSelfTest)
        }

        SettingToggle("Advanced gains", showAdvanced, true) { showAdvanced = it }
        if (showAdvanced) {
            SettingSlider("Kff (per rad)", String.format("%.2f", assist.kff), assist.kff, 0f..3f, enabled) { v ->
                onChange { it.copy(kff = v) }
            }
            SettingSlider("Kp (per rad)", String.format("%.2f", assist.kp), assist.kp, 0f..3f, enabled) { v ->
                onChange { it.copy(kp = v) }
            }
            SettingSlider("Kd (seconds)", String.format("%.3f", assist.kd), assist.kd, 0f..0.5f, enabled) { v ->
                onChange { it.copy(kd = v) }
            }
        }

        SettingToggle("Record CSV log", panel.recording, true) { on -> onRecordToggle(on) }
        if (panel.recording || panel.logPath.isNotEmpty()) {
            Mono(panel.logPath.ifEmpty { "(starting)" }, Muted)
            if (panel.recording) Mono("dropped rows: ${panel.logDropped}", Muted)
        }
        if (panel.logError.isNotEmpty()) {
            Text("Log error: ${panel.logError}", color = Bad, fontSize = 11.sp)
        }
    }
}

@Composable
private fun SetupCard(
    port: Int,
    manualIp: String,
    nets: List<NetInfo.Candidate>,
    onRefreshIp: () -> Unit
) {
    val context = LocalContext.current
    val detectedIp = nets.firstOrNull()?.ip
    val targetIp = manualIp.ifEmpty { detectedIp }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0E131B))
            .border(1.dp, PanelBorder, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text("Xbox Series X UDP Telemetry Setup", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        if (nets.isEmpty()) {
            Mono("Phone IP:  ${manualIp.ifEmpty { "not detected (check Wi-Fi)" }}", if (manualIp.isNotEmpty()) Good else Bad)
        } else {
            for (c in nets) {
                Mono("Phone (${c.kind.label}):  ${c.ip}", Good)
            }
        }
        Mono("Port:      $port", Good)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (targetIp != null) {
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Phone IP", targetIp))
                        Toast.makeText(context, "Copied $targetIp", Toast.LENGTH_SHORT).show()
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("Copy IP", fontSize = 11.sp) }
            }
            OutlinedButton(
                onClick = onRefreshIp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
            ) { Text("Refresh IP", fontSize = 11.sp) }
        }
        Text("1. In your game on Xbox (Forza Horizon 4/5/6, Forza Motorsport, F1, DiRT/WRC): open Telemetry / Data Out settings.", color = Muted, fontSize = 11.sp)
        Text("2. Set Data Out / UDP Telemetry: On.", color = Muted, fontSize = 11.sp)
        Text("3. Enter IP Address: ${targetIp ?: "this phone's Wi-Fi IP"}.", color = Muted, fontSize = 11.sp)
        Text("4. Enter Port: $port.", color = Muted, fontSize = 11.sp)
        Text("5. Drive (unpaused). The chip at the top will turn green: LIVE.", color = Muted, fontSize = 11.sp)
    }
}

/** Puts a plain-text summary of the network / receiver state on the clipboard so it can be pasted into a message. */
private fun copyReport(context: Context, p: AssistPanelState) {
    val sb = StringBuilder()
    sb.append("DriftMode UDP report\n")
    sb.append("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
    sb.append("receiver: ${p.receiverState.name}  bound ${p.boundTo.ifEmpty { "-" }}  port ${p.port}  extra ports ${p.extraPortsBound}\n")
    if (p.error.isNotEmpty()) sb.append("error: ${p.error}\n")
    sb.append("datagrams from outside: ${p.external}  total incl. self-test: ${p.received}\n")
    sb.append("last from: ${p.lastExternalSender.ifEmpty { "-" }}  len ${p.lastExternalLength}  on port ${p.lastExternalPort}\n")
    sb.append("accepted: ${p.accepted}  rejected: ${p.rejected} ${p.lastReject}\n")
    sb.append("self-test: ${p.selfTest.ifEmpty { "-" }}\n")
    for (c in NetInfo.candidates()) {
        sb.append("offered: ${c.iface} ${c.ip} (${c.kind.label}) broadcast ${c.broadcast ?: "-"}\n")
    }
    for (line in NetInfo.describeAll()) sb.append(line).append('\n')
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("DriftMode report", sb.toString()))
    Toast.makeText(context, "Report copied", Toast.LENGTH_SHORT).show()
}

@Composable
private fun DebugPanel(p: AssistPanelState, onSelfTest: () -> Unit) {
    val context = LocalContext.current
    var ifaces by remember { mutableStateOf(NetInfo.describeAll()) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0E131B))
            .border(1.dp, PanelBorder, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text("Debug", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Mono("receiver: ${p.receiverState.name}  bound ${p.boundTo.ifEmpty { "-" }}")
        if (p.error.isNotEmpty()) Mono(p.error, Bad)
        if (p.extraPortsBound > 0) {
            Mono("also listening on ${p.extraPortsBound} extra common ports (in case Forza uses another one)", Muted)
        }
        Mono(
            "datagrams from the Xbox: ${p.external}" +
                if (p.external == 0L) "  <- nothing has arrived from outside" else "",
            if (p.external == 0L) Bad else Good
        )
        if (p.received > p.external) {
            Mono("(plus ${p.received - p.external} from this app's own self-test, not counted above)", Muted)
        }
        if (p.external > 0L) {
            Mono("last from: ${p.lastExternalSender.ifEmpty { "-" }}  len ${p.lastExternalLength}  on port ${p.lastExternalPort}")
            if (p.headHex.isNotEmpty()) Mono("first bytes: ${p.headHex}", Muted)
            if (p.lastExternalPort != 0 && p.lastExternalPort != p.port) {
                Mono("Packets arrive on port ${p.lastExternalPort}, not ${p.port}: set Forza's Data Out port to ${p.port} (data is still being used meanwhile).", Good)
            }
        } else if (p.receiverState == ReceiverState.LISTENING) {
            Mono("Check on the Xbox: Data Out ON, IP = this phone's hotspot address, port ${p.port}, and drive (not paused).", Muted)
        }
        Mono("accepted: ${p.accepted}   valid packets/s: ${p.pps}")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onSelfTest,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
            ) { Text("Self-test", fontSize = 11.sp) }
            OutlinedButton(
                onClick = { ifaces = NetInfo.describeAll() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
            ) { Text("Refresh interfaces", fontSize = 11.sp) }
            OutlinedButton(
                onClick = { copyReport(context, p) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
            ) { Text("Copy report", fontSize = 11.sp) }
        }
        if (p.selfTest.isNotEmpty()) Mono("self-test: ${p.selfTest}", if (p.selfTest.contains("NO")) Bad else Good)
        for (line in ifaces) Mono(line, Muted)
        Mono("rejected: ${p.rejected}${if (p.lastReject.isNotEmpty()) " (${p.lastReject})" else ""}")
        if (!p.hasPacket) {
            Mono("no packet received yet", Muted)
        } else {
            val h = hypot(p.vx, p.vz)
            Mono(
                "Speed ${String.format("%.2f", p.speed)}  vs  hypot(vx,vz) ${String.format("%.2f", h)}  " +
                    if (p.speedOk) "OK" else "MISMATCH: OFFSETS WRONG",
                if (p.speedOk) Good else Bad
            )
            Mono("IsRaceOn: ${p.raceOn}   vx ${p.vx}  vz ${p.vz}")
            Mono("game Steer: ${p.gameSteer}  (${String.format("%+.2f", p.gameSteer / 127f)})")
        }
        Mono("our output: ${String.format("%+.2f", p.xboxOut)}   Steer/out ratio: ${String.format("%.2f", p.steerRatio)}")
        Mono("beta: ${p.betaDeg}°   betaDot: ${p.betaDotDeg}°/s   pkt dt: ${p.packetDtMs} ms")
        Mono("a (engagement): ${String.format("%.2f", p.engagement)}   weight: ${String.format("%.2f", p.weight)}   latched: ${p.latched}")
    }
}

/** Live readout on the HUD while Assist mode is on: beta, target vs actual, engagement bar. */
@Composable
internal fun AssistLiveReadout(p: AssistPanelState, modifier: Modifier = Modifier) {
    val accent = if (!p.fresh) Color(0xFF7D8A9C) else if (p.latched) Color(0xFF35D099) else Color(0xFF2CC8E8)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(PanelBg)
            .border(1.dp, accent.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
            .padding(vertical = 8.dp, horizontal = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("ASSIST", color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Text(
                if (!p.fresh) "no telemetry" else if (p.latched) "engaged" else "standby",
                color = Muted, fontSize = 11.sp
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("β ${String.format("%+.1f", p.betaDeg)}°", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Text("target ${String.format("%+.1f", p.targetDeg)}°", color = Muted, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0xFF1E2633))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction = p.weight.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(accent)
            )
        }
    }
}
