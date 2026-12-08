package com.driftmode.stream

import com.driftmode.settings.ResolutionTier
import org.json.JSONObject

interface StreamSource {
    val id: String
    val displayName: String

    fun startSession(
        requestedTier: ResolutionTier,
        onStatus: (String) -> Unit = {}
    ): SessionStartResult

    fun sendSdpOffer(sdpOffer: String): String
    fun sendIceCandidates(candidatesJson: String): String
    fun getConfiguration(): JSONObject
    fun sendKeepalive()
    fun stopSession()
}

class HomeConsoleSource(
    override val id: String,
    override val displayName: String,
    private val session: StreamSession,
    private val wakeBeforePlay: Boolean = true
) : StreamSource {

    @Volatile var lastWakeResult: WakeAttemptResult? = null
        private set

    override fun startSession(
        requestedTier: ResolutionTier,
        onStatus: (String) -> Unit
    ): SessionStartResult {
        if (wakeBeforePlay) {
            onStatus("Waking console...")
            val wakeRes = runCatching { session.wakeConsoleDetailed(id, source = "HomeConsoleSource") }.getOrNull()
            lastWakeResult = wakeRes
            if (wakeRes?.ok == true) {
                runCatching { Thread.sleep(1200L) }
            } else if (wakeRes?.userHint != null) {
                onStatus(wakeRes.userHint)
            }
        }
        return session.startWithLadder(id, requestedTier, onStatus)
    }

    override fun sendSdpOffer(sdpOffer: String): String = session.sendSdpOffer(sdpOffer)
    override fun sendIceCandidates(candidatesJson: String): String = session.sendIceCandidates(candidatesJson)
    override fun getConfiguration(): JSONObject = session.getConfiguration()
    override fun sendKeepalive() = session.sendKeepalive()
    override fun stopSession() = session.stopSession()
}
