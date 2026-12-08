package com.driftmode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.driftmode.settings.DriftSettings

data class ConsoleEntry(
    val serverId: String,
    val name: String,
    val powerState: String,
    val consoleType: String
)

@Composable
fun HomeScreen(
    consoles: List<ConsoleEntry>,
    authStatus: String,
    signedIn: Boolean,
    deviceCode: String?,
    sessionStatus: String?,
    busy: Boolean,
    onSignIn: () -> Unit,
    onInAppWebViewSignIn: () -> Unit,
    onCopyDeviceCode: () -> Unit,
    onReopenDeviceCodeBrowser: () -> Unit,
    onCancelSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onRefreshConsoles: () -> Unit,
    onLaunchDriftStream: (ConsoleEntry) -> Unit,
    onLaunchPracticeMode: () -> Unit
) {
    var rateHz by remember { mutableStateOf(DriftSettings.inputRateHz) }
    var netTierA by remember { mutableStateOf(DriftSettings.netTierAEnabled) }
    var adpf by remember { mutableStateOf(DriftSettings.adpfEnabled) }
    var wifiLock by remember { mutableStateOf(DriftSettings.wifiLowLatencyLock) }
    var osHints by remember { mutableStateOf(DriftSettings.osHintsEnabled) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "DRIFTMODE",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Latched Virtual Steering Wheel • Low-Latency Xbox Bridge",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = onLaunchPracticeMode,
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text("Practice Mode", maxLines = 1, softWrap = false)
            }
        }

        // Xbox Account Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Xbox Account: $authStatus", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Preset: ${DriftSettings.presets.firstOrNull { it.id == DriftSettings.activePresetId }?.name ?: "Custom"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (signedIn) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = onSignOut,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("Sign Out", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = onRefreshConsoles,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("Refresh", maxLines = 1)
                            }
                        }
                    }
                }

                if (!signedIn && deviceCode.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onSignIn,
                            enabled = !busy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Sign In (Code)", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onInAppWebViewSignIn,
                            enabled = !busy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("In-App Login", maxLines = 1)
                        }
                    }
                }

                if (!deviceCode.isNullOrBlank()) {
                    Text(
                        text = "Enter code $deviceCode at microsoft.com/link",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onCopyDeviceCode) { Text("Copy") }
                        OutlinedButton(onClick = onReopenDeviceCodeBrowser) { Text("Open Browser") }
                        TextButton(onClick = onCancelSignIn) { Text("Cancel") }
                    }
                }

                if (!sessionStatus.isNullOrBlank()) {
                    Text(
                        text = sessionStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Low-Latency Transport Settings Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Streaming & Latency Pipeline",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Input Tick Rate: $rateHz Hz", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                rateHz = 125
                                DriftSettings.inputRateHz = 125
                                DriftSettings.save()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("125 Hz") }
                        Button(
                            onClick = {
                                rateHz = 250
                                DriftSettings.inputRateHz = 250
                                DriftSettings.save()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("250 Hz") }
                    }
                }
                LatencyToggleRow("DSCP EF + Socket Priority (NetTier A)", netTierA) {
                    netTierA = it
                    DriftSettings.netTierAEnabled = it
                    DriftSettings.save()
                }
                LatencyToggleRow("ADPF Performance Hint", adpf) {
                    adpf = it
                    DriftSettings.adpfEnabled = it
                    DriftSettings.save()
                }
                LatencyToggleRow("Wi-Fi Full Low-Latency Lock", wifiLock) {
                    wifiLock = it
                    DriftSettings.wifiLowLatencyLock = it
                    DriftSettings.save()
                }
                LatencyToggleRow("OS GameMode Uninterruptible", osHints) {
                    osHints = it
                    DriftSettings.osHintsEnabled = it
                    DriftSettings.save()
                }
            }
        }

        // Consoles List
        Text(
            "Xbox Consoles",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (consoles.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                if (signedIn) "No consoles found. Tap Refresh or check Xbox Remote Play settings."
                                else "Sign in to connect to your Xbox, or use Practice Mode to tune your controller.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(consoles) { c ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(c.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${c.consoleType} • ${c.powerState}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Button(
                                onClick = { onLaunchDriftStream(c) },
                                enabled = !busy
                            ) {
                                Text("Launch Drift")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LatencyToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
