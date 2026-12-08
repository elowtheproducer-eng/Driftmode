package com.driftmode.stream

/*
 * Console list & 1440p tizen session ladder adapted from XStreaming
 * (https://github.com/Geocld/XStreaming, AGPL-3.0, src/xCloud/index.ts & src/web/index.ts).
 */

import com.driftmode.auth.XboxAuth
import com.driftmode.ui.ConsoleEntry
import com.driftmode.settings.ResolutionTier
import com.driftmode.util.Diag
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class HttpResponseData(val statusCode: Int, val body: String)

interface SessionHttpClient {
    fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String? = null
    ): HttpResponseData
}

class UrlConnectionHttpClient : SessionHttpClient {
    override fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?
    ): HttpResponseData {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            for ((k, v) in headers) setRequestProperty(k, v)
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val text = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else ""
        return HttpResponseData(code, text)
    }
}

data class WakeAttemptResult(
    val ok: Boolean,
    val httpCode: Int,
    val errorCode: String?,
    val userHint: String?,
    val elapsedMs: Long
)

data class SessionStartResult(
    val sessionPath: String,
    val sessionHost: String,
    val activeTier: ResolutionTier,
    val fallbackReason: String?,
    val configuration: JSONObject
)

class StreamSession(
    private val auth: XboxAuth? = null,
    private val http: SessionHttpClient = UrlConnectionHttpClient(),
    private var baseHost: String = "https://uks.gssv-play-prod.xboxlive.com",
    private var gsTokenProvider: () -> String = {
        auth?.ensureValidXhomeToken() ?: error("Auth required")
    },
    private val webTokenProvider: () -> Pair<String, String>? = {
        val tok = auth?.tokenStore?.xblWebToken
        val uhs = auth?.tokenStore?.xblWebUhs
        if (!tok.isNullOrBlank() && !uhs.isNullOrBlank()) uhs to tok else null
    },
    private val lptProvider: () -> String? = { auth?.getTransferLptToken() },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) }
) {
    @Volatile var sessionPath: String = ""
        private set
    @Volatile var sessionHost: String = baseHost
        private set
    @Volatile var activeTier: ResolutionTier = ResolutionTier.P1080_HQ_1440
        private set
    @Volatile var keepAlivePulseSeconds: Int = 20
        private set
    @Volatile var stopped: Boolean = false
        private set
    @Volatile var lastWakeResult: WakeAttemptResult? = null
        private set

    fun restoreExistingSession(host: String, path: String, tier: ResolutionTier) {
        sessionHost = host.trimEnd('/')
        sessionPath = path
        activeTier = tier
        stopped = false
    }

    fun fetchConsoles(): List<ConsoleEntry> {
        val token = gsTokenProvider()
        if (auth != null) baseHost = auth.tokenStore.xhomeHost
        val headers = mapOf(
            "Content-Type" to "application/json",
            "X-MS-Device-Info" to buildDeviceInfoHeader("windows", 1920, 1080, "chrome", "130.0"),
            "Authorization" to "Bearer $token"
        )
        val res = http.request("GET", "${baseHost.trimEnd('/')}/v6/servers/home?mr=50", headers)
        if (res.statusCode !in 200..299) {
            throw IllegalStateException("Console list failed (HTTP ${res.statusCode})")
        }
        val root = JSONObject(res.body)
        val arr = root.optJSONArray("results") ?: JSONArray()
        val list = ArrayList<ConsoleEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            list += ConsoleEntry(
                serverId = c.optString("serverId"),
                name = c.optString("deviceName", c.optString("serverId")),
                powerState = c.optString("powerState", "Unknown"),
                consoleType = c.optString("consoleType", "Xbox")
            )
        }
        return list
    }

    fun wakeConsole(consoleId: String): Boolean =
        wakeConsoleDetailed(consoleId, source = "StreamSession").ok

    fun wakeConsoleDetailed(consoleId: String, source: String = "StreamSession"): WakeAttemptResult {
        val t0Ns = System.nanoTime()
        val web = webTokenProvider()
        if (web == null) {
            val elapsedMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(0L)
            val result = WakeAttemptResult(
                ok = false,
                httpCode = 0,
                errorCode = "MISSING_XBL_WEB_TOKEN",
                userHint = "Console is waking or in Connected Standby — wait 10–15 s and retry",
                elapsedMs = elapsedMs
            )
            lastWakeResult = result
            emitWakeAttemptLog(result, source)
            return result
        }
        val (uhs, token) = web
        val body = JSONObject().apply {
            put("destination", "Xbox")
            put("type", "Power")
            put("command", "WakeUp")
            put("sessionId", UUID.randomUUID().toString())
            put("sourceId", "com.microsoft.smartglass")
            put("parameters", JSONArray())
            put("linkedXboxId", consoleId)
        }.toString()
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Authorization" to "XBL3.0 x=$uhs;$token",
            "Accept-Language" to "en-US",
            "skillplatform" to "RemoteManagement",
            "x-xbl-contract-version" to "4",
            "x-xbl-client-name" to "XboxApp",
            "x-xbl-client-type" to "UWA",
            "x-xbl-client-version" to "39.39.22001.0"
        )
        val res = runCatching {
            http.request("POST", "https://xccs.xboxlive.com/commands", headers, body)
        }.getOrElse { ex ->
            val elapsedMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(0L)
            val errCode = Diag.redactValue(ex.message ?: "NETWORK_ERROR").take(64)
            val result = WakeAttemptResult(
                ok = false,
                httpCode = 0,
                errorCode = errCode,
                userHint = "Console is waking or in Connected Standby — wait 10–15 s and retry",
                elapsedMs = elapsedMs
            )
            lastWakeResult = result
            emitWakeAttemptLog(result, source)
            return result
        }
        val elapsedMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(0L)
        val ok = res.statusCode in 200..299
        val errCode = if (ok) {
            null
        } else {
            val parsed = runCatching {
                val obj = JSONObject(res.body)
                obj.optString("errorCode").ifBlank {
                    obj.optString("status").ifBlank {
                        obj.optString("message")
                    }
                }
            }.getOrNull()
            val rawCode = parsed?.takeIf { it.isNotBlank() } ?: "HTTP_${res.statusCode}"
            Diag.redactValue(rawCode).take(64)
        }
        val userHint = if (!ok) {
            "Console is waking or in Connected Standby — wait 10–15 s and retry"
        } else {
            null
        }
        val result = WakeAttemptResult(
            ok = ok,
            httpCode = res.statusCode,
            errorCode = errCode,
            userHint = userHint,
            elapsedMs = elapsedMs
        )
        lastWakeResult = result
        emitWakeAttemptLog(result, source)
        return result
    }

    private fun emitWakeAttemptLog(result: WakeAttemptResult, source: String) {
        Diag.log("WakeAttempt ok=${result.ok} code=${result.httpCode} err=${result.errorCode ?: "OK"} ms=${result.elapsedMs} src=$source")
    }

    /**
     * Starts an xHome session with the §10.2 / §16.2 fallback ladder:
     * 1440p/1080p-HQ (`tizen`) -> 1080p (`windows`) -> 720p (`android`).
     */
    fun startWithLadder(
        consoleId: String,
        requestedTier: ResolutionTier,
        onStatus: (String) -> Unit = {}
    ): SessionStartResult {
        stopped = false
        if (auth != null) baseHost = auth.tokenStore.xhomeHost
        val ladder = buildLadder(requestedTier)
        val failureReasons = mutableListOf<String>()

        for ((idx, tier) in ladder.withIndex()) {
            onStatus("Starting ${tier.label} (${tier.osName})...")
            try {
                val res = startSingleTier(consoleId, tier, onStatus)
                activeTier = tier
                val fallbackReason = if (idx > 0) failureReasons.joinToString(" | ") else null
                return res.copy(fallbackReason = fallbackReason)
            } catch (t: Throwable) {
                val msg = "${tier.label}: ${t.message ?: "rejected"}"
                failureReasons += msg
                if (idx == ladder.lastIndex) {
                    throw IllegalStateException("All resolution tiers failed: ${failureReasons.joinToString("; ")}", t)
                }
            }
        }
        error("Unreachable")
    }

    private fun startSingleTier(
        consoleId: String,
        tier: ResolutionTier,
        onStatus: (String) -> Unit
    ): SessionStartResult {
        val token = gsTokenProvider()
        val deviceInfo = buildDeviceInfoHeader(
            osName = tier.osName,
            widthPx = 4096,
            heightPx = 2160,
            browserName = "edge",
            browserVersion = "140.0.3485.66"
        )
        val payload = JSONObject().apply {
            put("clientSessionId", "")
            put("titleId", "")
            put("systemUpdateGroup", "")
            put("settings", JSONObject().apply {
                put("nanoVersion", "V3;WebrtcTransport.dll")
                put("enableTextToSpeech", false)
                put("highContrast", 0)
                put("locale", "en-US")
                put("useIceConnection", false)
                put("timezoneOffsetMinutes", 120)
                put("sdkType", "web")
                put("osName", tier.osName)
            })
            put("serverId", consoleId)
            put("fallbackRegionNames", JSONArray())
        }.toString()

        val startRes = http.request(
            "POST",
            "${baseHost.trimEnd('/')}/v5/sessions/home/play",
            mapOf(
                "Content-Type" to "application/json",
                "X-MS-Device-Info" to deviceInfo,
                "Authorization" to "Bearer $token"
            ),
            payload
        )
        if (startRes.statusCode != 200 && startRes.statusCode != 202) {
            throw IllegalStateException("HTTP ${startRes.statusCode}")
        }
        val playJson = JSONObject(startRes.body)
        val path = playJson.optString("sessionPath")
        if (path.isBlank()) throw IllegalStateException("Missing sessionPath")

        sessionPath = path
        sessionHost = baseHost.trimEnd('/')

        waitProvisioned(onStatus)
        val config = getConfiguration()
        return SessionStartResult(
            sessionPath = sessionPath,
            sessionHost = sessionHost,
            activeTier = tier,
            fallbackReason = null,
            configuration = config
        )
    }

    private fun waitProvisioned(onStatus: (String) -> Unit) {
        val token = gsTokenProvider()
        for (attempt in 0 until 60) {
            if (stopped) throw IllegalStateException("Session cancelled")
            val res = http.request(
                "GET",
                sessionUrl("state"),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $token"
                )
            )
            if (res.statusCode !in 200..299) {
                throw IllegalStateException("State HTTP ${res.statusCode}")
            }
            val stateJson = JSONObject(res.body)
            val transferUri = stateJson.optString("transferUri")
            if (transferUri.isNotBlank()) {
                sessionHost = transferUri.trimEnd('/')
            }
            val state = stateJson.optString("state")
            onStatus("Session state: $state")
            when (state) {
                "Provisioned" -> return
                "ReadyToConnect" -> {
                    val lpt = lptProvider() ?: throw IllegalStateException("ReadyToConnect missing MSAL LPT")
                    val connectBody = JSONObject().put("userToken", lpt).toString()
                    val cRes = http.request(
                        "POST",
                        sessionUrl("connect"),
                        mapOf(
                            "Content-Type" to "application/json",
                            "Authorization" to "Bearer $token"
                        ),
                        connectBody
                    )
                    if (cRes.statusCode !in 200..299) {
                        throw IllegalStateException("Connect HTTP ${cRes.statusCode}")
                    }
                }
                "WaitingForResources", "Provisioning", "Initializing", "Connecting" -> sleepMs(1000L)
                "Failed" -> {
                    val msg = stateJson.optJSONObject("errorDetails")?.optString("message") ?: "Provisioning failed"
                    Diag.log("Session state Failed: $msg")
                    throw IllegalStateException(msg)
                }
                else -> {
                    Diag.log("Unexpected session state: $state")
                    throw IllegalStateException("Unexpected state: $state")
                }
            }
        }
        throw IllegalStateException("Session provisioning timed out")
    }

    fun getConfiguration(): JSONObject {
        val token = gsTokenProvider()
        val res = http.request(
            "GET",
            sessionUrl("configuration"),
            mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token"
            )
        )
        if (res.statusCode !in 200..299) {
            throw IllegalStateException("Configuration HTTP ${res.statusCode}")
        }
        val json = JSONObject(res.body)
        val pulse = json.optInt("keepAlivePulseInSeconds", 20)
        if (pulse > 0) keepAlivePulseSeconds = pulse
        return json
    }

    fun sendSdpOffer(sdpOffer: String): String {
        val token = gsTokenProvider()
        val body = JSONObject().apply {
            put("messageType", "offer")
            put("sdp", sdpOffer)
            put("configuration", JSONObject().apply {
                put("chatConfiguration", JSONObject().apply {
                    put("bytesPerSample", 2)
                    put("expectedClipDurationMs", 20)
                    put("format", JSONObject().apply {
                        put("codec", "opus")
                        put("container", "webm")
                    })
                    put("numChannels", 1)
                    put("sampleFrequencyHz", 24000)
                })
                put("chat", JSONObject().apply { put("minVersion", 1); put("maxVersion", 1) })
                put("control", JSONObject().apply { put("minVersion", 1); put("maxVersion", 3) })
                put("input", JSONObject().apply { put("minVersion", 1); put("maxVersion", 8) })
                put("message", JSONObject().apply { put("minVersion", 1); put("maxVersion", 1) })
            })
        }.toString()

        val postRes = http.request(
            "POST",
            sessionUrl("sdp"),
            mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token"
            ),
            body
        )
        if (postRes.statusCode !in 200..299) {
            Diag.log("SDP POST failed HTTP ${postRes.statusCode}: ${postRes.body.take(160)}")
            throw IllegalStateException("SDP POST HTTP ${postRes.statusCode}")
        }

        for (i in 0 until 45) {
            if (stopped) throw IllegalStateException("Session stopped")
            val getRes = http.request(
                "GET",
                sessionUrl("sdp"),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $token"
                )
            )
            if (getRes.statusCode in 200..299 && getRes.body.isNotBlank()) {
                val exchange = extractExchangeResponse(getRes.body)
                if (!exchange.isNullOrBlank()) return exchange
            } else if (getRes.statusCode >= 400) {
                Diag.log("SDP GET HTTP ${getRes.statusCode}: ${getRes.body.take(120)}")
            }
            sleepMs(350L)
        }
        throw IllegalStateException("SDP answer timed out")
    }

    fun sendIceCandidates(candidatesJson: String): String {
        val token = gsTokenProvider()
        val arrayBody = JSONObject().apply {
            put("messageType", "iceCandidate")
            put("candidate", JSONArray(candidatesJson))
        }.toString()

        var postRes = http.request(
            "POST",
            sessionUrl("ice"),
            mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token"
            ),
            arrayBody
        )
        if (postRes.statusCode in 400..499) {
            val strBody = JSONObject().apply {
                put("messageType", "iceCandidate")
                put("candidate", candidatesJson)
            }.toString()
            postRes = http.request(
                "POST",
                sessionUrl("ice"),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $token"
                ),
                strBody
            )
        }
        if (postRes.statusCode !in 200..299) {
            Diag.log("ICE POST failed HTTP ${postRes.statusCode}: ${postRes.body.take(160)}")
            throw IllegalStateException("ICE POST HTTP ${postRes.statusCode}")
        }

        for (i in 0 until 30) {
            if (stopped) throw IllegalStateException("Session stopped")
            val getRes = http.request(
                "GET",
                sessionUrl("ice"),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $token"
                )
            )
            if (getRes.statusCode in 200..299 && getRes.body.isNotBlank()) {
                val exchange = extractExchangeResponse(getRes.body)
                if (!exchange.isNullOrBlank()) return exchange
            } else if (getRes.statusCode >= 400) {
                Diag.log("ICE GET HTTP ${getRes.statusCode}: ${getRes.body.take(120)}")
            }
            sleepMs(350L)
        }
        return "[]"
    }

    internal fun extractExchangeResponse(body: String): String? {
        if (body.isBlank()) return null
        val obj = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return null
        if (obj.isNull("exchangeResponse")) return null
        val raw = obj.opt("exchangeResponse") ?: return null
        return when (raw) {
            is String -> raw.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            is JSONObject, is JSONArray -> raw.toString()
            else -> null
        }
    }

    fun sendKeepalive() {
        val token = gsTokenProvider()
        val res = http.request(
            "POST",
            sessionUrl("keepalive"),
            mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token"
            ),
            "{}"
        )
        if (res.statusCode !in 200..299) {
            Diag.log("Session keepalive HTTP ${res.statusCode}: ${res.body.take(120)}")
        }
    }

    fun markStopped() {
        stopped = true
    }

    fun stopSession() {
        stopped = true
        val path = sessionPath
        if (path.isBlank()) return
        sessionPath = ""
        runCatching {
            val token = gsTokenProvider()
            val base = sessionHost.trimEnd('/')
            val cleanPath = path.trimStart('/')
            val url = if (cleanPath.startsWith("http")) cleanPath else "$base/$cleanPath"
            http.request(
                "DELETE",
                url,
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $token"
                )
            )
        }
    }

    private fun sessionUrl(resource: String): String {
        val base = sessionHost.trimEnd('/')
        val cleanPath = sessionPath.trimStart('/')
        val root = if (cleanPath.startsWith("http")) cleanPath else "$base/$cleanPath"
        return if (resource.isBlank()) root else "$root/$resource"
    }

    companion object {
        fun buildLadder(requested: ResolutionTier): List<ResolutionTier> = when (requested) {
            ResolutionTier.P1080_HQ_1440 -> listOf(
                ResolutionTier.P1080_HQ_1440,
                ResolutionTier.P1080,
                ResolutionTier.P720
            )
            ResolutionTier.P1080 -> listOf(
                ResolutionTier.P1080,
                ResolutionTier.P720
            )
            ResolutionTier.P720 -> listOf(ResolutionTier.P720)
        }

        fun buildDeviceInfoHeader(
            osName: String,
            widthPx: Int,
            heightPx: Int,
            browserName: String,
            browserVersion: String
        ): String {
            return JSONObject().apply {
                put("appInfo", JSONObject().apply {
                    put("env", JSONObject().apply {
                        put("clientAppId", "www.xbox.com")
                        put("clientAppType", "browser")
                        put("clientAppVersion", "29.9.35")
                        put("clientSdkVersion", "10.6.8")
                        put("httpEnvironment", "prod")
                        put("sdkInstallId", "")
                    })
                })
                put("dev", JSONObject().apply {
                    put("hw", JSONObject().apply {
                        put("make", "Microsoft")
                        put("model", "unknown")
                        put("platformType", "desktop")
                        put("sdktype", "web")
                    })
                    put("os", JSONObject().apply {
                        put("name", osName)
                        put("ver", "22631.2715")
                        put("platform", "desktop")
                    })
                    put("displayInfo", JSONObject().apply {
                        put("dimensions", JSONObject().apply {
                            put("widthInPixels", widthPx)
                            put("heightInPixels", heightPx)
                        })
                        put("pixelDensity", JSONObject().apply {
                            put("dpiX", 1)
                            put("dpiY", 1)
                        })
                    })
                    put("browser", JSONObject().apply {
                        put("browserName", browserName)
                        put("browserVersion", browserVersion)
                    })
                })
            }.toString()
        }
    }
}
