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

        SettingToggle("Setup card (Xbox steps)", showSetup, true) { showSetup = it }
        if (showSetup) {
            SetupCard(nets = nets, port = assist.telemetryPort, onRefreshIp = onRefreshIp)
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
private fun SetupCard(nets: List<NetInfo.Candidate>, port: Int, onRefreshIp: () -> Unit) {
    val best = nets.firstOrNull()
    val ip = best?.ip
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0E131B))
            .border(1.dp, PanelBorder, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text("Forza Horizon 6 setup", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Mono(
                    "Phone IP:  ${ip ?: "not found"}${if (best != null) "  (${best.kind.label}, ${best.iface})" else ""}",
                    if (ip != null) Good else Bad
                )
                Mono("Port:      $port", Good)
            }
            OutlinedButton(
                onClick = onRefreshIp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
            ) { Text("Refresh", fontSize = 11.sp) }
        }
        if (nets.size > 1) {
            Text("Other addresses on this phone:", color = Muted, fontSize = 11.sp)
            for (n in nets.drop(1)) Mono("${n.iface}  ${n.ip}  (${n.kind.label})", Muted)
        }
        if (ip == null) {
            Text(
                "No usable address. Turn the phone hotspot on (or join Wi-Fi), then tap Refresh.",
                color = Bad, fontSize = 11.sp
            )
        }
        Text("1. On the Xbox open Settings > HUD and Gameplay.", color = Muted, fontSize = 11.sp)
        Text("2. Data Out: On.", color = Muted, fontSize = 11.sp)
        Text("3. Data Out IP Address: ${ip ?: "the phone IP above"}.", color = Muted, fontSize = 11.sp)
        Text("4. Data Out IP Port: $port.", color = Muted, fontSize = 11.sp)
        Text("5. Drive. The chip at the top should say LIVE.", color = Muted, fontSize = 11.sp)
        val broadcastIp = best?.broadcast
        if (broadcastIp != null) {
            Text(
                "Still nothing? Also try $broadcastIp as the Data Out IP Address. That is this network's " +
                    "broadcast address: the phone receives it whatever its own address is. Check the " +
                    "Xbox's own Gateway (Settings > General > Network settings > Advanced settings) " +
                    "matches the Phone IP above.",
                color = Muted, fontSize = 11.sp
            )
        }
        if (best?.kind == NetInfo.Kind.HOTSPOT) {
            Text(
                "Hotspot setup: the Xbox is connected to this phone's hotspot, so the phone's hotspot " +
                    "address above is the right one. No router settings needed, but Android can pick a new " +
                    "hotspot address whenever the hotspot is switched off and on: if it changed, type the new " +
                    "address into the Xbox again. Keep the hotspot on while you play.",
                color = Color(0xFF2CC8E8), fontSize = 11.sp
            )
        } else if (best != null) {
            Text(
                "Phone and Xbox must be on the same network with no client isolation. Give the phone a " +
                    "fixed IP (DHCP reservation in the router), otherwise the Xbox setting breaks when it changes. " +
                    "If the Xbox is on this phone's hotspot instead, turn the hotspot on and tap Refresh.",
                color = Color(0xFFFFB020), fontSize = 11.sp
            )
        }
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
