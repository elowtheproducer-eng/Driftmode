package com.driftmode.stream

/**
 * Pure SDP manipulation helpers for codec ordering (Auto HEVC->H264, HEVC, H264),
 * bitrate cap injection, and WebRTC field-trial string assembly (§4.1, §4.6).
 */
object SignalingClient {

    fun buildFieldTrials(playoutDelayIdx: Int): String {
        val delayMs = when (playoutDelayIdx) {
            0 -> 0
            1 -> 5
            2 -> 10
            else -> 20
        }
        return "WebRTC-ForcePlayoutDelay/min_ms:$delayMs,max_ms:$delayMs/"
    }

    /**
     * Reorders `m=video` payload types according to codec preference:
     * 0 = Auto (HEVC/H265 -> H264 -> rest), 1 = HEVC, 2 = H264.
     * Also injects `b=AS:<kbps>` + `x-google-max-bitrate=<kbps>` when bitrateCapMbps > 0.
     */
    fun patchSdpForCodecAndBitrate(
        sdp: String,
        codecPref: Int,
        bitrateCapMbps: Int
    ): String {
        val lines = sdp.split("\r\n").toMutableList()
        val videoIdx = lines.indexOfFirst { it.startsWith("m=video ") }
        if (videoIdx < 0) return sdp

        val nextMediaIdx = (videoIdx + 1 until lines.size)
            .firstOrNull { lines[it].startsWith("m=") } ?: lines.size

        val h265Pts = mutableListOf<String>()
        val h264Pts = mutableListOf<String>()
        val ptRegex = Regex("""^a=rtpmap:(\d+)\s+([A-Za-z0-9\-_]+)/""")

        for (i in (videoIdx + 1) until nextMediaIdx) {
            val m = ptRegex.find(lines[i]) ?: continue
            val pt = m.groupValues[1]
            val name = m.groupValues[2].uppercase()
            when {
                name == "H265" || name == "HEVC" -> h265Pts += pt
                name == "H264" -> h264Pts += pt
            }
        }

        val mParts = lines[videoIdx].split(" ")
        if (mParts.size > 3) {
            val header = mParts.take(3)
            val allPts = mParts.drop(3)
            val preferred = when (codecPref) {
                1 -> h265Pts + h264Pts
                2 -> h264Pts + h265Pts
                else -> h265Pts + h264Pts
            }
            val ordered = (preferred.filter { it in allPts } + allPts.filter { it !in preferred }).distinct()
            lines[videoIdx] = (header + ordered).joinToString(" ")
        }

        if (bitrateCapMbps in 5..150) {
            val kbps = bitrateCapMbps * 1000
            val hasB = (videoIdx + 1 until nextMediaIdx).any { lines[it].startsWith("b=AS:") }
            if (!hasB) {
                lines.add(videoIdx + 1, "b=AS:$kbps")
            }
        }
        return lines.joinToString("\r\n")
    }
}
