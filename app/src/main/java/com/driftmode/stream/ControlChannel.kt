package com.driftmode.stream

/*
 * controlV1 DataChannel messages ported from xbox-xcloud-player
 * (https://github.com/unknownskl/xbox-xcloud-player, MIT, src/channel/control.ts).
 */

import com.driftmode.util.Diag
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer

class ControlChannel(private val channel: DataChannel) : DataChannel.Observer {

    @Volatile var isOpen: Boolean = false
        private set
    @Volatile private var sentInitialAuth = false

    init {
        channel.registerObserver(this)
    }

    override fun onBufferedAmountChange(previousAmount: Long) {}

    override fun onStateChange() {
        val state = channel.state()
        isOpen = (state == DataChannel.State.OPEN)
        Diag.log("ControlChannel state -> $state")
        if (isOpen && !sentInitialAuth) {
            sentInitialAuth = true
            sendAuthorization()
            sendGamepadChanged(0, true)
        }
    }

    override fun onMessage(buffer: DataChannel.Buffer) {
        runCatching {
            val dup = buffer.data.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            val txt = String(bytes, Charsets.UTF_8)
            Diag.log("ControlChannel rx: ${txt.take(140)}")
        }
    }

    fun sendAuthorization() {
        val payload = JSONObject().apply {
            put("message", "authorizationRequest")
            put("accessKey", ACCESS_KEY)
        }.toString()
        sendText(payload)
    }

    fun sendGamepadChanged(gamepadIndex: Int = 0, wasAdded: Boolean = true) {
        val payload = JSONObject().apply {
            put("message", "gamepadChanged")
            put("gamepadIndex", gamepadIndex)
            put("wasAdded", wasAdded)
        }.toString()
        sendText(payload)
    }

    fun requestKeyframe(ifrRequested: Boolean = true) {
        if (!isOpen) return
        val payload = JSONObject().apply {
            put("message", "videoKeyframeRequested")
            put("ifrRequested", ifrRequested)
        }.toString()
        sendText(payload)
    }

    private fun sendText(json: String) {
        if (channel.state() != DataChannel.State.OPEN) return
        val bytes = json.toByteArray(Charsets.UTF_8)
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    fun close() {
        runCatching { channel.unregisterObserver() }
        runCatching { channel.close() }
    }

    companion object {
        private const val ACCESS_KEY = "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E"
    }
}
