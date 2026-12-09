package com.driftmode.stream

import android.content.Context
import com.driftmode.latency.NetTuner
import com.driftmode.util.Diag
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages libwebrtc PeerConnection lifecycle, SDP/ICE signaling, Xbox DataChannels
 * (`chat`, `controlV1`, `input`, `messageV1`), 1 Hz RTT/ICE-port stats polling, and keepalive.
 * Video track is attached to a no-op sink since DriftMode renders on the main monitor.
 */
class PeerManager(
    private val context: Context,
    private val onInputChannelReady: (DataChannel) -> Unit = {},
    private val onStatusChanged: (String) -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val onHandshakeCompleted: () -> Unit = {},
    private val onRttUpdated: (Float) -> Unit = {},
    private val onInputMessage: (ByteArray) -> Unit = {}
) {
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    var controlChannel: ControlChannel? = null
        private set
    var inputChannel: DataChannel? = null
        private set
    private var messageChannel: DataChannel? = null
    private var chatChannel: DataChannel? = null

    private var statsTimer: ScheduledExecutorService? = null
    private val started = AtomicBoolean(false)
    private val remoteDescSet = AtomicBoolean(false)
    private val initialIceSent = AtomicBoolean(false)
    private var iceGatheringLatch = CountDownLatch(1)
    private val gatheredIce = CopyOnWriteArrayList<IceCandidate>()
    private var sentIceCount = 0
    private var activeSource: StreamSource? = null
    private val noOpSink = VideoSink { _ -> }

    fun prewarm() {
        if (factory != null) return
        val appCtx = context.applicationContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appCtx)
                .setFieldTrials(SignalingClient.buildFieldTrials(0))
                .createInitializationOptions()
        )
        val egl = EglBase.create()
        eglBase = egl
        val adm = AudioSetup.createAudioDeviceModule(appCtx)
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .createPeerConnectionFactory()
        adm.release()
        Diag.log("PeerManager: PeerConnectionFactory pre-warmed")
    }

    fun start(source: StreamSource, keepaliveSec: Int = 12) {
        if (!started.compareAndSet(false, true)) return
        activeSource = source
        remoteDescSet.set(false)
        initialIceSent.set(false)
        iceGatheringLatch = CountDownLatch(1)
        gatheredIce.clear()
        sentIceCount = 0

        onStatusChanged("Initializing WebRTC...")
        prewarm()
        val f = factory ?: error("PeerConnectionFactory failed")

        val offerConstraints = MediaConstraints()
        val rtcConfig = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        NetTuner.configureWebRtcDscp(rtcConfig, offerConstraints)

        val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                when (newState) {
                    PeerConnection.IceConnectionState.CHECKING -> onStatusChanged("Connecting ICE...")
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        onStatusChanged("Connected")
                        NetTuner.reapplyLive()
                    }
                    PeerConnection.IceConnectionState.FAILED -> onError("WebRTC ICE connection failed (check Wi-Fi/NAT)")
                    PeerConnection.IceConnectionState.DISCONNECTED -> onStatusChanged("ICE disconnected, recovering...")
                    else -> Unit
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
                if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                    iceGatheringLatch.countDown()
                    if (initialIceSent.get() && remoteDescSet.get() && sentIceCount < gatheredIce.size) {
                        sendPendingIceCandidates(source, peerConnection)
                    }
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) {
                    iceGatheringLatch.countDown()
                    return
                }
                gatheredIce.add(candidate)
                if (initialIceSent.get() && remoteDescSet.get()) {
                    sendPendingIceCandidates(source, peerConnection)
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}

            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                val track = receiver?.track()
                track?.setEnabled(true)
                if (track is VideoTrack) {
                    runCatching { track.addSink(noOpSink) }
                }
            }
        }) ?: error("createPeerConnection returned null")

        peerConnection = pc

        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )

        val chatDc = pc.createDataChannel("chat", DataChannel.Init().apply {
            ordered = true
            protocol = "chatV1"
        })
        chatChannel = chatDc

        val ctrlDc = pc.createDataChannel("control", DataChannel.Init().apply {
            ordered = true
            protocol = "controlV1"
        })
        controlChannel = ControlChannel(ctrlDc)

        val inDc = pc.createDataChannel("input", DataChannel.Init().apply {
            ordered = true
            protocol = "1.0"
        })
        inputChannel = inDc
        // Console -> client reports on the input channel (rumble / vibration)
        inDc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                runCatching {
                    val dup = buffer.data.duplicate()
                    val bytes = ByteArray(dup.remaining())
                    dup.get(bytes)
                    onInputMessage(bytes)
                }
            }
        })
        onInputChannelReady(inDc)

        val msgDc = pc.createDataChannel("message", DataChannel.Init().apply {
            ordered = true
            protocol = "messageV1"
        })
        msgDc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (msgDc.state() == DataChannel.State.OPEN) {
                    val handshake = JSONObject().apply {
                        put("type", "Handshake")
                        put("version", "messageV1")
                        put("id", UUID.randomUUID().toString())
                        put("cv", "")
                    }.toString()
                    sendChannelText(msgDc, handshake)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                runCatching {
                    val dup = buffer.data.duplicate()
                    val bytes = ByteArray(dup.remaining())
                    dup.get(bytes)
                    val obj = JSONObject(String(bytes, Charsets.UTF_8))
                    when (obj.optString("type")) {
                        "HandshakeAck" -> {
                            controlChannel?.sendAuthorization()
                            controlChannel?.sendGamepadChanged(0, true)
                            sendMessageConfig(msgDc)
                            onHandshakeCompleted()
                        }
                        "TransactionStart", "Message" -> {
                            val id = obj.optString("id")
                            val target = obj.optString("target")
                            val content = obj.optString("content")
                            if (content.contains("WarningForBeingIdle", ignoreCase = true) ||
                                target.contains("serverInitiatedDisconnect", ignoreCase = true)
                            ) {
                                controlChannel?.sendGamepadChanged(0, true)
                            }
                            if (id.isNotBlank() && obj.optString("type") == "TransactionStart") {
                                val reply = JSONObject().apply {
                                    put("type", "TransactionComplete")
                                    put("id", id)
                                    put("content", "{\"Result\":0}")
                                    put("cv", "")
                                }.toString()
                                sendChannelText(msgDc, reply)
                            }
                        }
                    }
                }
            }
        })
        messageChannel = msgDc

        onStatusChanged("Creating WebRTC offer...")
        pc.createOffer(object : SdpObserverAdapter("createOffer", onError) {
            override fun onCreateSuccess(sdp: SessionDescription) {
                val patched = SignalingClient.patchSdpForCodecAndBitrate(
                    sdp = sdp.description,
                    codecPref = 2, // H264 lightweight
                    bitrateCapMbps = 10
                )
                val localSdp = SessionDescription(sdp.type, patched)
                pc.setLocalDescription(object : SdpObserverAdapter("setLocalSdp", onError) {
                    override fun onSetSuccess() {
                        Thread {
                            runCatching {
                                onStatusChanged("Exchanging SDP with Xbox...")
                                val answerPayload = source.sendSdpOffer(patched)
                                val ansJson = JSONObject(answerPayload)
                                val answerSdp = ansJson.getString("sdp")
                                pc.setRemoteDescription(
                                    object : SdpObserverAdapter("setRemoteSdp", onError) {
                                        override fun onSetSuccess() {
                                            remoteDescSet.set(true)
                                            exchangeIce(pc, source)
                                        }
                                    },
                                    SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
                                )
                            }.onFailure {
                                val msg = "Signaling SDP failed: ${it.message ?: "unknown"}"
                                Diag.log(msg)
                                onError(msg)
                            }
                        }.start()
                    }
                }, localSdp)
            }
        }, offerConstraints)

        startStatsAndKeepalive(pc, source, keepaliveSec)
    }

    private fun exchangeIce(pc: PeerConnection, source: StreamSource) {
        Thread {
            runCatching {
                onStatusChanged("Gathering ICE candidates...")
                iceGatheringLatch.await(1500L, TimeUnit.MILLISECONDS)
                if (!started.get()) return@Thread
                initialIceSent.set(true)
                sendPendingIceCandidates(source, pc)
            }.onFailure {
                val msg = "ICE exchange error: ${it.message ?: "unknown"}"
                Diag.log(msg)
                onError(msg)
            }
        }.start()
    }

    @Synchronized
    private fun sendPendingIceCandidates(source: StreamSource, pc: PeerConnection?) {
        if (!started.get() || pc == null) return
        val total = gatheredIce.size
        if (total <= sentIceCount && sentIceCount > 0) return

        val arr = JSONArray()
        for (i in sentIceCount until total) {
            val c = gatheredIce[i]
            arr.put(JSONObject().apply {
                put("candidate", c.sdp)
                put("sdpMid", c.sdpMid)
                put("sdpMLineIndex", c.sdpMLineIndex)
            })
        }
        sentIceCount = total
        val remoteJson = source.sendIceCandidates(arr.toString())
        val remoteArr = parseRemoteIceArray(remoteJson)
        for (i in 0 until remoteArr.length()) {
            val obj = remoteArr.optJSONObject(i) ?: continue
            var cand = obj.optString("candidate").trim()
            if (cand.isBlank() || cand.contains("end-of-candidates", ignoreCase = true)) continue
            if (cand.startsWith("a=", ignoreCase = true)) cand = cand.substring(2)
            val mid = obj.optString("sdpMid", "0")
            val idx = obj.optInt("sdpMLineIndex", 0)
            pc.addIceCandidate(IceCandidate(mid, idx, cand))
        }
    }

    private fun parseRemoteIceArray(raw: String): JSONArray {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return JSONArray()
        if (trimmed.startsWith("[")) {
            return runCatching { JSONArray(trimmed) }.getOrDefault(JSONArray())
        }
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return JSONArray()
            val arr = obj.optJSONArray("candidates") ?: obj.optJSONArray("candidate")
            if (arr != null) return arr
            if (obj.has("candidate")) return JSONArray().put(obj)
        }
        return JSONArray()
    }

    private fun sendMessageConfig(dc: DataChannel) {
        val msgs = listOf(
            JSONObject().apply {
                put("type", "Message")
                put("target", "/streaming/systemUi/configuration")
                put("content", JSONObject().apply {
                    put("systemUiConfiguration", JSONObject().apply {
                        put("enableNotifications", false)
                        put("enableTitleUnattended", false)
                    })
                }.toString())
                put("cv", "")
                put("id", UUID.randomUUID().toString())
            },
            JSONObject().apply {
                put("type", "Message")
                put("target", "/streaming/properties/clientappinstallidchanged")
                put("content", JSONObject().apply {
                    put("clientAppInstallId", UUID.randomUUID().toString())
                }.toString())
                put("cv", "")
                put("id", UUID.randomUUID().toString())
            },
            JSONObject().apply {
                put("type", "Message")
                put("target", "/streaming/characteristics/orientationchanged")
                put("content", JSONObject().apply {
                    put("orientation", 0)
                }.toString())
                put("cv", "")
                put("id", UUID.randomUUID().toString())
            }
        )
        for (m in msgs) {
            sendChannelText(dc, m.toString())
        }
    }

    private fun sendChannelText(dc: DataChannel, text: String) {
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    private fun startStatsAndKeepalive(pc: PeerConnection, source: StreamSource, keepaliveSec: Int) {
        statsTimer?.shutdownNow()
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "drift-rtc-stats").apply { isDaemon = true }
        }
        statsTimer = exec
        var sec = 0
        val pulse = keepaliveSec.coerceIn(5, 30)
        exec.scheduleWithFixedDelay({
            if (!started.get()) return@scheduleWithFixedDelay
            sec++
            runCatching {
                pc.getStats { report ->
                    var rttMs = 0f
                    var activeLocalPort = 0
                    val statsMap = report.statsMap
                    var selectedPairId: String? = null
                    for ((_, s) in statsMap) {
                        if (s.type == "transport") {
                            selectedPairId = s.members["selectedCandidatePairId"] as? String
                            if (selectedPairId != null) break
                        }
                    }
                    for ((id, s) in statsMap) {
                        if (s.type == "candidate-pair") {
                            val isSelected = (selectedPairId != null && id == selectedPairId) ||
                                (s.members["selected"] as? Boolean == true) ||
                                (s.members["nominated"] as? Boolean == true && s.members["state"] == "succeeded")
                            if (isSelected) {
                                val rttSec = (s.members["currentRoundTripTime"] as? Number)?.toFloat() ?: 0f
                                if (rttSec > 0f) rttMs = rttSec * 1000f
                                val localCandId = s.members["localCandidateId"] as? String
                                if (localCandId != null) {
                                    val lc = statsMap[localCandId]
                                    val portNum = (lc?.members?.get("port") as? Number)?.toInt() ?: 0
                                    if (portNum > 0) activeLocalPort = portNum
                                }
                            }
                        }
                    }
                    if (activeLocalPort > 0 && activeLocalPort != NetTuner.lastIceLocalPort) {
                        NetTuner.onIceConnectedOrUpdated(activeLocalPort)
                    }
                    if (rttMs > 0f) {
                        onRttUpdated(rttMs)
                    }
                }
            }
            if (sec % pulse == 0) {
                runCatching { source.sendKeepalive() }
            }
        }, 1L, 1L, TimeUnit.SECONDS)
    }

    fun stop() {
        if (!started.getAndSet(false)) return
        statsTimer?.shutdownNow()
        statsTimer = null
        runCatching { activeSource?.stopSession() }
        activeSource = null
        runCatching { chatChannel?.close() }
        runCatching { controlChannel?.let { } }
        runCatching { inputChannel?.close() }
        runCatching { messageChannel?.close() }
        runCatching { peerConnection?.close() }
        peerConnection = null
        controlChannel = null
        inputChannel = null
        messageChannel = null
        chatChannel = null
        NetTuner.reset()
    }

    fun releaseFactory() {
        stop()
        runCatching { factory?.dispose() }
        factory = null
        runCatching { eglBase?.release() }
        eglBase = null
    }

    private open class SdpObserverAdapter(
        private val tag: String,
        private val onError: (String) -> Unit
    ) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) {
            Diag.log("$tag onCreateFailure: $error")
            onError("$tag failed: $error")
        }
        override fun onSetFailure(error: String) {
            Diag.log("$tag onSetFailure: $error")
            onError("$tag failed: $error")
        }
    }
}
