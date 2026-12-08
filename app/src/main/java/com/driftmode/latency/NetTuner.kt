package com.driftmode.latency

import com.driftmode.settings.DriftSettings
import com.driftmode.util.Diag
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection

/**
 * Network Tier A:
 * 1. Configures WebRTC DSCP (`enableDscp` / `googDscp`).
 * 2. Harvests active ICE UDP socket fd by localPort and applies DSCP EF (0xB8),
 *    SO_PRIORITY 6, SO_RCVBUF 1 MiB, SO_BUSY_POLL, and ADPF thread census.
 */
object NetTuner {
    @Volatile var lastIceLocalPort: Int = 0
        private set
    @Volatile var webrtcDscpConfigured: Boolean = false
        private set
    @Volatile var statusText: String = "pending"
        private set

    fun configureWebRtcDscp(rtcConfig: PeerConnection.RTCConfiguration, constraints: MediaConstraints) {
        val enable = DriftSettings.netTierAEnabled
        var ok = false
        runCatching {
            val field = rtcConfig.javaClass.getField("enableDscp")
            field.setBoolean(rtcConfig, enable)
            ok = true
        }
        constraints.optional.add(MediaConstraints.KeyValuePair("googDscp", if (enable) "true" else "false"))
        webrtcDscpConfigured = ok || enable
    }

    fun onIceConnectedOrUpdated(localPort: Int) {
        if (localPort > 0) {
            lastIceLocalPort = localPort
        }
        reapplyLive()
    }

    fun reapplyLive() {
        val port = lastIceLocalPort
        val netTierA = DriftSettings.netTierAEnabled
        val adpf = DriftSettings.adpfEnabled

        val arr = NativeCore.tuneIceNetwork(port, netTierA, adpf)
        if (arr == null || arr.size < 8) {
            statusText = if (netTierA) {
                if (webrtcDscpConfigured) "WebRTC-DSCP" else "fallback"
            } else {
                "OFF (BE)"
            }
            return
        }

        val fd = arr[0]
        val rcvActual = arr[1]
        val census = arr[2]
        val tosOk = arr[3] != 0
        val tclassOk = arr[4] != 0
        val prioOk = arr[5] != 0
        val adpfOk = arr[7] != 0

        val newStatus = buildString {
            append(if (netTierA) "TierA ON" else "TierA OFF")
            append(" fd=").append(fd)
            if (tosOk || tclassOk) append(" DSCP=").append(if (netTierA) "EF" else "BE")
            if (prioOk) append(" prio=").append(if (netTierA) 6 else 0)
            if (rcvActual > 0) append(" rcv=${rcvActual / 1024}KB")
            if (adpfOk) append(" ADPF($census)")
        }
        if (newStatus != statusText) {
            statusText = newStatus
            Diag.log("NetTuner: $newStatus")
        }
    }

    fun reset() {
        lastIceLocalPort = 0
        webrtcDscpConfigured = false
        statusText = "pending"
    }
}
