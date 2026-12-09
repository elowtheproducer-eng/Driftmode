package com.driftmode.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.driftmode.input.DriftEngine
import com.driftmode.input.DriftState
import com.driftmode.assist.AssistMode
import com.driftmode.assist.AssistTelemetry
import com.driftmode.assist.TelemetryLogger
import com.driftmode.input.DriftTelemetry
import com.driftmode.latency.NetTuner
import com.driftmode.settings.DriftSettings
import com.driftmode.settings.SnapButtonOption
import com.driftmode.settings.SteeringStick
import com.driftmode.telemetry.NetInfo
import com.driftmode.telemetry.ReceiverState
import com.driftmode.telemetry.TelemetryReceiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private fun stateColor(state: DriftState): Color = when (state) {
    DriftState.HOLD -> Color(0xFF2CC8E8)
    DriftState.MOVING -> Color(0xFF35D099)
    DriftState.CROSS_BOOST -> Color(0xFFFFB020)
    DriftState.DECAY -> Color(0xFFA77BFF)
    DriftState.CENTERED -> Color(0xFFE8FFF8)
    DriftState.LIMIT -> Color(0xFFFF4D4D)
}

@Composable
fun DriftOverlayScreen(
    telemetry: DriftTelemetry,
    linkStatus: String,
    rttMs: Float,
    practiceMode: Boolean,
    onSnapTouch: () -> Unit,
    onLeave: () -> Unit,
    telemetryReceiver: TelemetryReceiver,
    assistTelemetry: AssistTelemetry,
    telemetryLogger: TelemetryLogger,
    onTelemetryPortChanged: (Int, String) -> Unit,
    onRecordToggle: (Boolean) -> Unit,
    onSelfTest: () -> Unit
) {
    var wheelVal by remember { mutableFloatStateOf(0f) }
    var outVal by remember { mutableFloatStateOf(0f) }
    var stickX by remember { mutableFloatStateOf(0f) }
    var driftState by remember { mutableStateOf(DriftState.HOLD) }
    var rateDps by remember { mutableFloatStateOf(0f) }
    var decayProgress by remember { mutableFloatStateOf(0f) }
    var maxLock by remember { mutableFloatStateOf(1f) }
    var padConnected by remember { mutableStateOf(false) }
    var padName by remember { mutableStateOf("No controller") }

    var showSettings by remember { mutableStateOf(false) }
    var settingsLocked by remember { mutableStateOf(DriftSettings.settingsLocked) }
    var tuning by remember { mutableStateOf(DriftSettings.tuning) }
    var activePresetId by remember { mutableStateOf(DriftSettings.activePresetId) }
    var customPresetName by remember { mutableStateOf("") }
    var panel by remember { mutableStateOf(AssistPanelState()) }
    var nets by remember { mutableStateOf(NetInfo.candidates()) }

    // System back / back gesture closes the settings drawer first (takes priority over the activity's exit handler)
    BackHandler(enabled = showSettings) { showSettings = false }

    // Keep the Forza Data Out listener on the port of the active preset (idempotent for the same port)
    LaunchedEffect(tuning.assist.telemetryPort, tuning.assist.telemetryBindIp) {
        onTelemetryPortChanged(tuning.assist.telemetryPort, tuning.assist.telemetryBindIp)
    }

    // Passive 60/120fps display readback off the input thread
    LaunchedEffect(telemetry) {
        while (true) {
            withFrameNanos {
                val snap = telemetry.snapshot // one coherent tick per frame
                wheelVal = snap.wheelValue
                outVal = snap.outputValue
                stickX = snap.rawStickX
                driftState = snap.state
                rateDps = snap.rateDegPerSec
                decayProgress = snap.decayCountdownProgress
                maxLock = snap.maxLock
                padConnected = snap.controllerConnected
                padName = snap.controllerName
                panel = readAssistPanelState(telemetryReceiver, assistTelemetry, telemetryLogger, System.nanoTime())
            }
        }
    }

    val pulseAnim = rememberInfiniteTransition(label = "decayPulse")
    val decayPulseAlpha by pulseAnim.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(tween(450), RepeatMode.Reverse),
        label = "alpha"
    )

    val activeColor = stateColor(driftState)
    val glowAlpha = when {
        !tuning.borderGlowEnabled -> 0f
        driftState == DriftState.DECAY -> decayPulseAlpha
        driftState == DriftState.CENTERED -> 0.95f
        driftState == DriftState.LIMIT || driftState == DriftState.CROSS_BOOST -> 0.85f
        else -> 0.55f
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF07090D))
            .then(
                if (glowAlpha > 0f) {
                    Modifier.border(
                        width = 5.dp,
                        brush = Brush.linearGradient(
                            listOf(
                                activeColor.copy(alpha = glowAlpha),
                                activeColor.copy(alpha = glowAlpha * 0.65f),
                                activeColor.copy(alpha = glowAlpha)
                            )
                        ),
                        shape = RoundedCornerShape(10.dp)
                    )
                } else Modifier
            )
            .safeDrawingPadding() // stay clear of the camera cutout / system gesture bars
            .padding(12.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top Status Strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Pills scroll sideways instead of pushing the buttons off screen (long status text, RTT, NetTuner)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        label = if (padConnected) padName.take(16) else "No Controller",
                        color = if (padConnected) Color(0xFF35D099) else Color(0xFFFF6B6B)
                    )
                    StatusPill(
                        label = when {
                            panel.live -> "LIVE ${panel.pps} Hz"
                            panel.receiverState == ReceiverState.ERROR -> "UDP ERROR"
                            panel.external > 0L && panel.accepted == 0L -> "UNUSABLE ${panel.lastExternalLength}B"
                            panel.external > 0L -> "STALLED"
                            else -> "NO DATA"
                        },
                        color = when {
                            panel.live -> Color(0xFF35D099)
                            panel.receiverState == ReceiverState.ERROR || (panel.external > 0L && panel.accepted == 0L) -> Color(0xFFFF6B6B)
                            panel.external > 0L -> Color(0xFFFFB020)
                            else -> Color(0xFF7D8A9C)
                        }
                    )
                    StatusPill(
                        label = if (practiceMode) "PRACTICE" else linkStatus,
                        color = if (practiceMode) Color(0xFF2CC8E8) else Color(0xFF35D099)
                    )
                    if (!practiceMode && rttMs > 0f) {
                        StatusPill(
                            label = "${rttMs.roundToInt()} ms",
                            color = if (rttMs < 25f) Color(0xFF35D099) else Color(0xFFFFB020)
                        )
                    }
                    if (!practiceMode) {
                        Text(
                            text = NetTuner.statusText,
                            color = Color(0xFF7D8A9C),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // Buttons never shrink or scroll: Settings / Exit are always reachable
                Row(
                    modifier = Modifier.padding(start = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Quick compare button: deliberately works even while settings are locked
                    OutlinedButton(
                        onClick = {
                            val nextMode = if (tuning.assist.mode == AssistMode.ASSIST) AssistMode.HOLD_WHEEL else AssistMode.ASSIST
                            val next = tuning.copy(assist = tuning.assist.copy(mode = nextMode))
                            tuning = next
                            DriftSettings.tuning = next
                            DriftSettings.save()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(if (tuning.assist.mode == AssistMode.ASSIST) "Assist: ON" else "Assist: OFF", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { showSettings = !showSettings },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(if (showSettings) "Close" else "Settings", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onLeave,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text("Exit", maxLines = 1)
                    }
                }
            }

            // Main Peripheral HUD Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Wheel Dial + Stick Input Dot
                Box(
                    modifier = Modifier
                        .weight(1.1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    WheelDialCanvas(
                        wheelValue = wheelVal,
                        rawStickX = stickX,
                        maxLock = maxLock,
                        accentColor = activeColor,
                        modifier = Modifier.fillMaxSize()
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val deg = (wheelVal * DriftEngine.FULL_LOCK_DEG).roundToInt()
                        val pct = (wheelVal * 100f).roundToInt()
                        Text(
                            text = "${if (deg > 0) "+" else ""}$deg°",
                            color = Color.White,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "${if (pct > 0) "+" else ""}$pct%",
                            color = activeColor,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // Center: State Chips + Linear Bar + Wheel vs Output + Rate
                Column(
                    modifier = Modifier
                        .weight(1.35f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceEvenly,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // 6 State Chips (only active state lit)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StateChip("HOLD", DriftState.HOLD, driftState, Modifier.weight(1f))
                        StateChip("MOVING", DriftState.MOVING, driftState, Modifier.weight(1f))
                        StateChip("CROSS-BOOST", DriftState.CROSS_BOOST, driftState, Modifier.weight(1.2f))
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            StateChip("DECAY", DriftState.DECAY, driftState, Modifier.fillMaxWidth())
                            if (tuning.decayEnabled && decayProgress > 0f && decayProgress < 1f) {
                                DecayCountdownRing(
                                    progress = decayProgress,
                                    modifier = Modifier
                                        .align(Alignment.CenterEnd)
                                        .padding(end = 4.dp)
                                        .size(14.dp)
                                )
                            }
                        }
                        StateChip("CENTERED", DriftState.CENTERED, driftState, Modifier.weight(1f))
                        StateChip("LIMIT", DriftState.LIMIT, driftState, Modifier.weight(0.9f))
                    }

                    // Linear Left/Right Bar with Max-Lock Ghost Markers
                    LinearWheelBar(
                        wheelValue = wheelVal,
                        maxLock = maxLock,
                        accentColor = activeColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                    )

                    // Rate + Wheel vs Output Side-by-Side Readout
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        MetricBox(
                            title = "WHEEL",
                            value = String.format("%+.2f", wheelVal),
                            accent = Color.White,
                            modifier = Modifier.weight(1f)
                        )
                        MetricBox(
                            title = "XBOX OUT",
                            value = String.format("%+.2f", outVal),
                            accent = activeColor,
                            modifier = Modifier.weight(1f)
                        )
                        MetricBox(
                            title = "RATE",
                            value = "${rateDps.roundToInt()} °/s",
                            accent = Color(0xFF9FB0C4),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (tuning.assist.mode == AssistMode.ASSIST) {
                        AssistLiveReadout(panel, Modifier.fillMaxWidth())
                    }
                }

                // Right: Large Touch Snap Backup Zone
                Box(
                    modifier = Modifier
                        .weight(0.65f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF141B24))
                        .border(2.dp, Color(0xFF283445), RoundedCornerShape(14.dp))
                        .clickable { onSnapTouch() }
                        .padding(10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "SNAP",
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "CENTER",
                            color = Color(0xFF35D099),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Btn: ${tuning.snapButton.name}",
                            color = Color(0xFF7D8A9C),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // Slide-over Settings & Presets Drawer (hidden while driving)
        if (showSettings) {
            // Tap anywhere outside the drawer to close it
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { showSettings = false }
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxWidth(0.54f)
                    .fillMaxHeight()
                    .padding(top = 42.dp),
                shape = RoundedCornerShape(14.dp),
                color = Color(0xF5131820),
                tonalElevation = 8.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(14.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        OutlinedButton(
                            onClick = { showSettings = false },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
                        ) { Text("Close  ✕", color = Color.White) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Drift Mode Settings",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                        Button(
                            onClick = {
                                settingsLocked = !settingsLocked
                                DriftSettings.settingsLocked = settingsLocked
                                DriftSettings.save()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (settingsLocked) Color(0xFFFF4D4D) else Color(0xFF35D099)
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(if (settingsLocked) "LOCKED" else "UNLOCKED", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }

                    // Presets Row
                    Text("Game / Car Presets", color = Color(0xFF9FB0C4), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (preset in DriftSettings.presets.take(4)) {
                            FilterChip(
                                selected = activePresetId == preset.id,
                                onClick = {
                                    if (!settingsLocked) {
                                        DriftSettings.selectPreset(preset.id)
                                        activePresetId = DriftSettings.activePresetId
                                        tuning = DriftSettings.tuning
                                    }
                                },
                                label = { Text(preset.name, fontSize = 11.sp, maxLines = 1) }
                            )
                        }
                    }

                    if (!settingsLocked) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = customPresetName,
                                onValueChange = { customPresetName = it },
                                placeholder = { Text("Save preset name...", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(onClick = {
                                if (customPresetName.isNotBlank()) {
                                    DriftSettings.saveCurrentAsPreset(customPresetName)
                                    activePresetId = DriftSettings.activePresetId
                                    customPresetName = ""
                                }
                            }) { Text("Save") }
                        }
                    }

                    val enabled = !settingsLocked
                    val updateTuning: ((com.driftmode.settings.DriftTuning) -> com.driftmode.settings.DriftTuning) -> Unit = { fn ->
                        if (!settingsLocked) {
                            val next = fn(tuning)
                            tuning = next
                            DriftSettings.tuning = next
                            DriftSettings.save()
                        }
                    }

                    SettingToggle("Controller vibration", tuning.rumbleEnabled, enabled) { v ->
                        updateTuning { it.copy(rumbleEnabled = v) }
                    }
                    SettingSlider("Vibration Strength", "${(tuning.rumbleStrength * 100).roundToInt()}%", tuning.rumbleStrength, 0f..1f, enabled) { v ->
                        updateTuning { it.copy(rumbleStrength = v) }
                    }
                    AssistSettingsSection(
                        assist = tuning.assist,
                        enabled = enabled,
                        panel = panel,
                        nets = nets,
                        onChange = { fn -> updateTuning { it.copy(assist = fn(it.assist)) } },
                        onRefreshIp = { nets = NetInfo.candidates() },
                        onRecordToggle = onRecordToggle,
                        onSelfTest = onSelfTest
                    )

                    SettingSlider("Max Rate", "${String.format("%.1f", tuning.maxRatePerSec)} x/s", tuning.maxRatePerSec, 0.5f..5.0f, enabled) { v ->
                        updateTuning { it.copy(maxRatePerSec = v) }
                    }
                    SettingSlider("Rate Curve Shape", String.format("%.2f", tuning.rateCurveShape), tuning.rateCurveShape, 1.0f..3.5f, enabled) { v ->
                        updateTuning { it.copy(rateCurveShape = v) }
                    }
                    SettingSlider("Stick Deadzone", "${(tuning.stickDeadzone * 100).roundToInt()}%", tuning.stickDeadzone, 0.02f..0.25f, enabled) { v ->
                        updateTuning { it.copy(stickDeadzone = v) }
                    }
                    SettingSlider("Cross-Through Boost", "${String.format("%.2f", tuning.crossBoostMultiplier)}x", tuning.crossBoostMultiplier, 1.0f..3.5f, enabled) { v ->
                        updateTuning { it.copy(crossBoostMultiplier = v) }
                    }
                    SettingSlider("Max Lock Limit", "${(tuning.maxLock * 100).roundToInt()}%", tuning.maxLock, 0.25f..1.0f, enabled) { v ->
                        updateTuning { it.copy(maxLock = v) }
                    }
                    SettingSlider("Output Curve Gamma", String.format("%.2f", tuning.outputCurveGamma), tuning.outputCurveGamma, 0.5f..2.0f, enabled) { v ->
                        updateTuning { it.copy(outputCurveGamma = v) }
                    }
                    SettingSlider("Output Inner Lift", "${(tuning.outputInnerDeadzone * 100).roundToInt()}%", tuning.outputInnerDeadzone, 0f..0.20f, enabled) { v ->
                        updateTuning { it.copy(outputInnerDeadzone = v) }
                    }
                    SettingSlider("Output Scale", "${(tuning.outputScale * 100).roundToInt()}%", tuning.outputScale, 0.5f..1.25f, enabled) { v ->
                        updateTuning { it.copy(outputScale = v) }
                    }
                    SettingToggle("Invert Steering Output", tuning.invertOutput, enabled) { v ->
                        updateTuning { it.copy(invertOutput = v) }
                    }
                    SettingSlider("Snap Ramp Time", if (tuning.snapRampMs == 0) "Instant" else "${tuning.snapRampMs} ms", tuning.snapRampMs.toFloat(), 0f..300f, enabled) { v ->
                        updateTuning { it.copy(snapRampMs = v.roundToInt()) }
                    }
                    SettingSlider("Snap Stick Gate", "${(tuning.snapStickGateRadius * 100).roundToInt()}%", tuning.snapStickGateRadius, 0.05f..0.80f, enabled) { v ->
                        updateTuning { it.copy(snapStickGateRadius = v) }
                    }

                    // Snap Button Picker
                    Text("Snap Button (not sent to Xbox while Drift Mode is on)", color = Color(0xFF9FB0C4), fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (opt in listOf(SnapButtonOption.L3, SnapButtonOption.R3, SnapButtonOption.LB, SnapButtonOption.RB, SnapButtonOption.Y)) {
                            FilterChip(
                                selected = tuning.snapButton == opt,
                                onClick = { updateTuning { it.copy(snapButton = opt) } },
                                label = { Text(opt.name, fontSize = 11.sp) }
                            )
                        }
                    }

                    // Steering Stick Picker
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Steering Stick", color = Color.White, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (st in SteeringStick.entries) {
                                FilterChip(
                                    selected = tuning.steeringStick == st,
                                    onClick = { updateTuning { it.copy(steeringStick = st) } },
                                    label = { Text(st.label, fontSize = 11.sp) }
                                )
                            }
                        }
                    }

                    // Decay Controls
                    SettingToggle("Slow Decay (Idle Return)", tuning.decayEnabled, enabled) { v ->
                        updateTuning { it.copy(decayEnabled = v) }
                    }
                    if (tuning.decayEnabled) {
                        SettingSlider("Decay Delay", "${tuning.decayDelayMs} ms", tuning.decayDelayMs.toFloat(), 400f..2500f, enabled) { v ->
                            updateTuning { it.copy(decayDelayMs = v.roundToInt()) }
                        }
                        SettingSlider("Decay Speed", "${String.format("%.2f", tuning.decaySpeedPerSec)} /s", tuning.decaySpeedPerSec, 0.05f..1.5f, enabled) { v ->
                            updateTuning { it.copy(decaySpeedPerSec = v) }
                        }
                    }

                    // Feedback Toggles
                    SettingToggle("Center Click Sound", tuning.clickEnabled, enabled) { v ->
                        updateTuning { it.copy(clickEnabled = v) }
                    }
                    if (tuning.clickEnabled) {
                        SettingSlider("Click Volume", "${(tuning.clickVolume * 100).roundToInt()}%", tuning.clickVolume, 0.05f..1.0f, enabled) { v ->
                            updateTuning { it.copy(clickVolume = v) }
                        }
                    }
                    SettingToggle("State Border Glow", tuning.borderGlowEnabled, enabled) { v ->
                        updateTuning { it.copy(borderGlowEnabled = v) }
                    }
                }
            }
        }
    }
}

@Composable
private fun WheelDialCanvas(
    wheelValue: Float,
    rawStickX: Float,
    maxLock: Float,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val radius = (minOf(size.width, size.height) * 0.42f).coerceAtLeast(24f)
        val cx = size.width / 2f
        val cy = size.height / 2f
        val topLeft = Offset(cx - radius, cy - radius)
        val arcSize = Size(radius * 2f, radius * 2f)

        // Background track arc (-135 to +135 around top -90)
        drawArc(
            color = Color(0xFF1E2633),
            startAngle = 135f,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = 14.dp.toPx(), cap = StrokeCap.Round)
        )

        // Active wheel fill from top centre (-90 deg)
        val sweep = wheelValue * 135f
        if (kotlin.math.abs(sweep) > 0.5f) {
            drawArc(
                color = accentColor,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = 14.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        // Centre tick at top (-90 deg)
        drawLine(
            color = Color.White.copy(alpha = 0.7f),
            start = Offset(cx, cy - radius - 14.dp.toPx()),
            end = Offset(cx, cy - radius + 14.dp.toPx()),
            strokeWidth = 3.dp.toPx()
        )

        // Max lock markers
        for (dir in listOf(-1f, 1f)) {
            val angleRad = (-90f + dir * maxLock * 135f) * (PI.toFloat() / 180f)
            val ix = cx + cos(angleRad) * (radius - 12.dp.toPx())
            val iy = cy + sin(angleRad) * (radius - 12.dp.toPx())
            val ox = cx + cos(angleRad) * (radius + 12.dp.toPx())
            val oy = cy + sin(angleRad) * (radius + 12.dp.toPx())
            drawLine(
                color = Color(0xFFFF4D4D).copy(alpha = 0.85f),
                start = Offset(ix, iy),
                end = Offset(ox, oy),
                strokeWidth = 3.dp.toPx()
            )
        }

        // Raw stick input dot along outer ring
        val stickAngleRad = (-90f + rawStickX * 135f) * (PI.toFloat() / 180f)
        val dotR = radius + 20.dp.toPx()
        val dx = cx + cos(stickAngleRad) * dotR
        val dy = cy + sin(stickAngleRad) * dotR
        drawCircle(
            color = Color(0xFFFFD166),
            radius = 6.dp.toPx(),
            center = Offset(dx, dy)
        )
    }
}

@Composable
private fun LinearWheelBar(
    wheelValue: Float,
    maxLock: Float,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val h = size.height
        val w = size.width
        val mid = w / 2f

        // Background
        drawRoundRect(
            color = Color(0xFF151C26),
            cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx())
        )

        // Ghost max lock markers
        val lockOffset = (maxLock * mid).coerceIn(0f, mid)
        drawLine(
            color = Color(0xFFFF4D4D).copy(alpha = 0.6f),
            start = Offset(mid - lockOffset, 2.dp.toPx()),
            end = Offset(mid - lockOffset, h - 2.dp.toPx()),
            strokeWidth = 2.dp.toPx()
        )
        drawLine(
            color = Color(0xFFFF4D4D).copy(alpha = 0.6f),
            start = Offset(mid + lockOffset, 2.dp.toPx()),
            end = Offset(mid + lockOffset, h - 2.dp.toPx()),
            strokeWidth = 2.dp.toPx()
        )

        // Fill from centre
        val fillW = wheelValue * mid
        if (kotlin.math.abs(fillW) > 1f) {
            val left = if (fillW >= 0f) mid else mid + fillW
            drawRoundRect(
                color = accentColor,
                topLeft = Offset(left, 4.dp.toPx()),
                size = Size(kotlin.math.abs(fillW), h - 8.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            )
        }

        // Centre line
        drawLine(
            color = Color.White.copy(alpha = 0.7f),
            start = Offset(mid, 0f),
            end = Offset(mid, h),
            strokeWidth = 2.dp.toPx()
        )
    }
}

@Composable
private fun StateChip(
    label: String,
    target: DriftState,
    active: DriftState,
    modifier: Modifier = Modifier
) {
    val isLit = target == active
    val c = stateColor(target)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (isLit) c.copy(alpha = 0.22f) else Color(0xFF121720))
            .border(
                width = if (isLit) 1.5.dp else 1.dp,
                color = if (isLit) c else Color(0xFF232C3B),
                shape = RoundedCornerShape(8.dp)
            )
            .padding(vertical = 7.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (isLit) c else Color(0xFF556275),
            fontSize = 10.sp,
            fontWeight = if (isLit) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun DecayCountdownRing(progress: Float, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        drawArc(
            color = Color(0xFFA77BFF),
            startAngle = -90f,
            sweepAngle = (1f - progress) * 360f,
            useCenter = false,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun MetricBox(
    title: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF121720))
            .border(1.dp, Color(0xFF232C3B), RoundedCornerShape(10.dp))
            .padding(vertical = 8.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(title, color = Color(0xFF7D8A9C), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Text(value, color = accent, fontSize = 17.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
internal fun StatusPill(label: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF131922))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(color)
        )
        Text(label, color = Color.White, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
internal fun SettingSlider(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, color = Color.White, fontSize = 12.sp)
            Text(valueLabel, color = Color(0xFF35D099), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            enabled = enabled
        )
    }
}

@Composable
internal fun SettingToggle(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = Color.White, fontSize = 13.sp)
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
