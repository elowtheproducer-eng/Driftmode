package com.driftmode.auth

/*
 * Auth flow adapted from XStreaming (https://github.com/Geocld/XStreaming, AGPL-3.0).
 * Ports the MSAL/MSA -> Xbox Live RPS -> XSTS (gssv + xboxlive) -> xhome v2/login/user exchange.
 */

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.driftmode.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

data class DeviceCodePrompt(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val expiresInSec: Int,
    val intervalSec: Int
)

data class WebViewPkceRequest(
    val authorizeUrl: String,
    val redirectUri: String,
    val clientId: String,
    val state: String
)

data class AuthStateSummary(
    val signedIn: Boolean,
    val gamertag: String?,
    val xhomeHost: String,
    val statusText: String
)

data class OAuthRedirectParams(
    val code: String?,
    val state: String?,
    val error: String?,
    val errorDescription: String?
)

sealed class DeviceCodePollStatus {
    data object Pending : DeviceCodePollStatus()
    data object SlowDown : DeviceCodePollStatus()
    data object Authorized : DeviceCodePollStatus()
    data class Failed(val reason: String, val terminal: Boolean) : DeviceCodePollStatus()
}

/**
 * Pure JVM-testable OAuth / Xbox Live redirect & error parsing utilities.
 */
object AuthProtocol {
    const val PUBLIC_XBOX_MSAL_CLIENT_ID = "1f907974-e22b-4810-a9de-d9647380c97e"
    const val OAUTH_SCOPE = "xboxlive.signin openid profile offline_access"
    const val DESKTOP_REDIRECT_URI = "https://login.live.com/oauth20_desktop.srf"
    const val XAL_BETA_REDIRECT_URI = "ms-xal-public-beta-000000004c20a908://auth"
    const val MS_AUTHORIZE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize"

    fun buildPkceAuthorizeUrl(
        clientId: String,
        redirectUri: String,
        scope: String = OAUTH_SCOPE,
        codeChallenge: String,
        state: String
    ): String {
        val params = listOf(
            "client_id" to clientId,
            "response_type" to "code",
            "redirect_uri" to redirectUri,
            "scope" to scope,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
            "state" to state,
            "prompt" to "select_account"
        ).joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$MS_AUTHORIZE_URL?$params"
    }

    /**
     * Converts `intent://auth?code=...#Intent;scheme=ms-xal-public-beta-...;end` back into
     * `ms-xal-public-beta-...://auth?code=...` when Chromium wraps a custom scheme in an Intent URI.
     */
    fun unwrapIntentRedirectUrl(uriString: String): String {
        val trimmed = uriString.trim()
        if (!trimmed.startsWith("intent://", ignoreCase = true)) return trimmed
        val hashIdx = trimmed.indexOf("#Intent;")
        if (hashIdx < 0) return trimmed
        val body = trimmed.substring("intent://".length, hashIdx)
        val suffix = trimmed.substring(hashIdx + "#Intent;".length)
        val scheme = suffix.split(";")
            .firstOrNull { it.startsWith("scheme=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.trim()
            .orEmpty()
        return if (scheme.isNotBlank()) "$scheme://$body" else trimmed
    }

    fun isOAuthRedirectUri(uriString: String, configuredRedirectUri: String): Boolean {
        val normalized = unwrapIntentRedirectUrl(uriString)
        val parsed = runCatching { URI(normalized) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase() ?: return false
        val host = parsed.host?.lowercase().orEmpty()
        val path = parsed.path?.lowercase().orEmpty()

        if (scheme == "ms-xal-public-beta-000000004c20a908" && (host == "auth" || host.isEmpty())) {
            return true
        }
        if (scheme == "https" && host == "login.live.com" && path.startsWith("/oauth20_desktop.srf")) {
            return true
        }
        if (configuredRedirectUri.isNotBlank()) {
            val expected = runCatching { URI(configuredRedirectUri.trim()) }.getOrNull()
            if (expected != null) {
                val expScheme = expected.scheme?.lowercase().orEmpty()
                val expHost = expected.host?.lowercase().orEmpty()
                val expPath = expected.path?.lowercase().orEmpty()
                if (scheme == expScheme && host == expHost &&
                    (expPath.isEmpty() || path.startsWith(expPath))
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun parseOAuthRedirectParams(uriString: String): OAuthRedirectParams {
        val normalized = unwrapIntentRedirectUrl(uriString)
        val parsed = runCatching { URI(normalized) }.getOrNull()
        val map = linkedMapOf<String, String>()
        if (parsed != null) {
            parseQueryInto(parsed.rawQuery, map)
            parseQueryInto(parsed.rawFragment, map)
        } else {
            val qIdx = normalized.indexOf('?')
            if (qIdx >= 0) {
                val tail = normalized.substring(qIdx + 1).substringBefore('#')
                parseQueryInto(tail, map)
            }
        }
        return OAuthRedirectParams(
            code = map["code"]?.takeIf { it.isNotBlank() },
            state = map["state"]?.takeIf { it.isNotBlank() },
            error = map["error"]?.takeIf { it.isNotBlank() },
            errorDescription = map["error_description"]?.takeIf { it.isNotBlank() }
        )
    }

    private fun parseQueryInto(raw: String?, out: MutableMap<String, String>) {
        if (raw.isNullOrBlank()) return
        for (pair in raw.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val key = decodePart(if (eq >= 0) pair.substring(0, eq) else pair)
            val value = if (eq >= 0) decodePart(pair.substring(eq + 1)) else ""
            if (key.isNotBlank() && !out.containsKey(key)) {
                out[key] = value
            }
        }
    }

    private fun decodePart(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    fun classifyDeviceCodeResponse(statusCode: Int, responseBody: String): DeviceCodePollStatus {
        val json = runCatching { JSONObject(responseBody) }.getOrNull()
        if (statusCode in 200..299 && json != null && json.optString("access_token").isNotBlank()) {
            return DeviceCodePollStatus.Authorized
        }
        val err = json?.optString("error").orEmpty()
        val desc = json?.optString("error_description").orEmpty()
        return when (err) {
            "authorization_pending" -> DeviceCodePollStatus.Pending
            "slow_down" -> DeviceCodePollStatus.SlowDown
            "expired_token" -> DeviceCodePollStatus.Failed("Device code expired — please tap Sign In again", terminal = true)
            "authorization_declined" -> DeviceCodePollStatus.Failed("Sign-in declined in Microsoft prompt", terminal = true)
            "bad_verification_code" -> DeviceCodePollStatus.Failed("Invalid verification code", terminal = true)
            "invalid_grant", "unauthorized_client", "invalid_client" ->
                DeviceCodePollStatus.Failed(desc.ifBlank { "Microsoft OAuth error ($err)" }, terminal = true)
            else -> {
                val msg = desc.ifBlank { err.ifBlank { "HTTP $statusCode during Microsoft sign-in" } }
                DeviceCodePollStatus.Failed(msg, terminal = statusCode in 400..499 && err.isNotBlank())
            }
        }
    }

    fun parseServiceErrorMessage(host: String, statusCode: Int, responseBody: String): String {
        val json = runCatching { JSONObject(responseBody) }.getOrNull()
        val xErr = json?.optLong("XErr", 0L) ?: 0L
        if (xErr != 0L) {
            val detail = when (xErr) {
                2148916233L -> "This Microsoft account has no Xbox profile. Sign in once at xbox.com first."
                2148916238L -> "Child Xbox account requires adult family consent."
                2148916236L, 2148916237L -> "Adult verification required on this Xbox account."
                else -> "Xbox Live error $xErr"
            }
            return "$detail (HTTP $statusCode)"
        }
        val errDesc = json?.optString("error_description").orEmpty()
        if (errDesc.isNotBlank()) return errDesc.substringBefore("\r").substringBefore("\n")
        val err = json?.optString("error").orEmpty()
        if (err.isNotBlank()) return "$err (HTTP $statusCode from $host)"
        val message = json?.optString("message").orEmpty()
        if (message.isNotBlank()) return "$message (HTTP $statusCode from $host)"
        return "HTTP $statusCode from $host"
    }
}

/**
 * Xbox Live & xHome authentication manager.
 * Supports:
 * 1) Standard Xbox MSAL Device Code + Browser login (XStreaming msal.ts — default, no custom-scheme callback required).
 * 2) In-App WebView PKCE OAuth2 (intercepts redirect URI inside WebViewClient, bypassing Chrome App/Conf redirect blocks).
 *
 * Rule 13: Tokens and secrets are never logged.
 */
class XboxAuth(context: Context) {

    val tokenStore = TokenStore(context)

    private val configuredPkceClientId: String
        get() = BuildConfig.AZURE_CLIENT_ID.trim()

    private val activeClientId: String
        get() = tokenStore.authClientId?.takeIf { it.isNotBlank() }
            ?: AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID

    fun getConfiguredRedirectUri(): String {
        return if (configuredPkceClientId.isNotBlank()) {
            BuildConfig.AZURE_REDIRECT_URI.ifBlank { AuthProtocol.XAL_BETA_REDIRECT_URI }
        } else {
            AuthProtocol.DESKTOP_REDIRECT_URI
        }
    }

    fun getAuthSummary(): AuthStateSummary {
        val valid = tokenStore.isXhomeValid() || tokenStore.hasRefreshToken()
        val tag = tokenStore.gamertag
        val text = when {
            tokenStore.isXhomeValid() -> "Signed in${if (!tag.isNullOrBlank()) " as $tag" else ""}"
            tokenStore.hasRefreshToken() -> "Session saved${if (!tag.isNullOrBlank()) " ($tag)" else ""} — ready to refresh"
            else -> "Not signed in"
        }
        return AuthStateSummary(valid, tag, tokenStore.xhomeHost, text)
    }

    /**
     * Default sign-in flow: MSAL Device Code (`1f907974-e22b-4810-a9de-d9647380c97e`).
     * Works reliably across Chrome / HyperOS without custom-scheme redirect handoff.
     */
    fun beginSignIn(activityContext: Context): DeviceCodePrompt? =
        beginDeviceCodeSignIn(activityContext, openBrowser = true)

    fun beginDeviceCodeSignIn(activityContext: Context?, openBrowser: Boolean = true): DeviceCodePrompt {
        tokenStore.clearPendingOAuth()
        val form = formEncode(
            "client_id" to AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID,
            "scope" to AuthProtocol.OAUTH_SCOPE
        )
        val raw = postFormRaw(MS_DEVICE_CODE_URL, form)
        if (raw.first !in 200..299) {
            throw IllegalStateException(
                AuthProtocol.parseServiceErrorMessage("login.microsoftonline.com", raw.first, raw.second)
            )
        }
        val json = JSONObject(raw.second)
        val prompt = DeviceCodePrompt(
            deviceCode = json.getString("device_code"),
            userCode = json.getString("user_code"),
            verificationUri = json.optString("verification_uri", "https://microsoft.com/link"),
            verificationUriComplete = json.optString("verification_uri_complete").takeIf { it.isNotBlank() },
            expiresInSec = json.optInt("expires_in", 900),
            intervalSec = json.optInt("interval", 5)
        )
        tokenStore.pendingClientId = AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID

        if (activityContext != null) {
            copyCodeToClipboard(activityContext, prompt.userCode)
            if (openBrowser) {
                openVerificationUrl(activityContext, prompt.verificationUriComplete ?: prompt.verificationUri)
            }
        }
        return prompt
    }

    /**
     * Prepares an In-App WebView PKCE OAuth request so custom-scheme redirects (`ms-xal-public-beta-...://auth`
     * or `oauth20_desktop.srf`) are intercepted directly in-process by WebViewClient instead of Chrome Custom Tabs.
     */
    fun prepareWebViewPkceSignIn(): WebViewPkceRequest {
        val usedClientId = configuredPkceClientId.ifBlank { AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID }
        val redirectUri = if (configuredPkceClientId.isNotBlank()) {
            BuildConfig.AZURE_REDIRECT_URI.ifBlank { AuthProtocol.XAL_BETA_REDIRECT_URI }
        } else {
            AuthProtocol.DESKTOP_REDIRECT_URI
        }
        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        val state = UUID.randomUUID().toString()
        tokenStore.pendingCodeVerifier = verifier
        tokenStore.pendingState = state
        tokenStore.pendingClientId = usedClientId

        val authUrl = AuthProtocol.buildPkceAuthorizeUrl(
            clientId = usedClientId,
            redirectUri = redirectUri,
            scope = AuthProtocol.OAUTH_SCOPE,
            codeChallenge = challenge,
            state = state
        )
        return WebViewPkceRequest(
            authorizeUrl = authUrl,
            redirectUri = redirectUri,
            clientId = usedClientId,
            state = state
        )
    }

    fun copyCodeToClipboard(context: Context, userCode: String) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText("Microsoft Login Code", userCode))
        }
    }

    fun openVerificationUrl(context: Context, url: String) {
        val uri = Uri.parse(url)
        try {
            CustomTabsIntent.Builder().build().launchUrl(context, uri)
        } catch (_: Throwable) {
            val fallback = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
        }
    }

    fun handleRedirectUri(uri: Uri): Boolean = handleRedirectUriWithMessage(uri.toString()).first

    fun handleRedirectUriWithMessage(uriString: String): Pair<Boolean, String> {
        val params = AuthProtocol.parseOAuthRedirectParams(uriString)
        if (!params.error.isNullOrBlank()) {
            tokenStore.clearPendingOAuth()
            val msg = params.errorDescription ?: params.error
            return false to msg
        }
        val code = params.code
        val state = params.state
        val expectedState = tokenStore.pendingState
        val verifier = tokenStore.pendingCodeVerifier
        val usedClientId = tokenStore.pendingClientId?.takeIf { it.isNotBlank() }
            ?: configuredPkceClientId.ifBlank { AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID }
        val redirectUri = if (usedClientId == AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID) {
            AuthProtocol.DESKTOP_REDIRECT_URI
        } else {
            BuildConfig.AZURE_REDIRECT_URI.ifBlank { AuthProtocol.XAL_BETA_REDIRECT_URI }
        }

        if (code.isNullOrBlank() || state.isNullOrBlank() || expectedState.isNullOrBlank() || verifier.isNullOrBlank()) {
            return false to "Missing OAuth callback parameters"
        }
        if (state != expectedState) {
            return false to "OAuth state mismatch"
        }

        tokenStore.clearPendingOAuth()
        val form = formEncode(
            "client_id" to usedClientId,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to verifier,
            "scope" to AuthProtocol.OAUTH_SCOPE
        )
        val raw = postFormRaw(MS_TOKEN_URL, form)
        if (raw.first !in 200..299) {
            return false to AuthProtocol.parseServiceErrorMessage("login.microsoftonline.com", raw.first, raw.second)
        }
        val res = JSONObject(raw.second)
        storeMsaTokenResponse(res, usedClientId)
        exchangeMsaForStreamingTokens()
        return true to "Signed in"
    }

    fun pollDeviceCodeOnce(deviceCode: String): Boolean =
        pollDeviceCodeStep(deviceCode) == DeviceCodePollStatus.Authorized

    fun pollDeviceCodeStep(deviceCode: String): DeviceCodePollStatus {
        val form = formEncode(
            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            "client_id" to AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID,
            "device_code" to deviceCode
        )
        val raw = try {
            postFormRaw(MS_TOKEN_URL, form)
        } catch (t: Throwable) {
            return DeviceCodePollStatus.Failed(t.message ?: "Network error", terminal = false)
        }

        val status = AuthProtocol.classifyDeviceCodeResponse(raw.first, raw.second)
        if (status != DeviceCodePollStatus.Authorized) {
            return status
        }

        return try {
            val res = JSONObject(raw.second)
            tokenStore.clearPendingOAuth()
            storeMsaTokenResponse(res, AuthProtocol.PUBLIC_XBOX_MSAL_CLIENT_ID)
            exchangeMsaForStreamingTokens()
            DeviceCodePollStatus.Authorized
        } catch (t: Throwable) {
            DeviceCodePollStatus.Failed(t.message ?: "Xbox token exchange failed", terminal = true)
        }
    }

    @Synchronized
    fun ensureValidXhomeToken(): String {
        if (tokenStore.isXhomeValid()) {
            return tokenStore.xhomeGsToken!!
        }
        if (!tokenStore.isMsaAccessValid()) {
            refreshMsaToken()
        }
        exchangeMsaForStreamingTokens()
        return tokenStore.xhomeGsToken ?: error("xHome gsToken missing after exchange")
    }

    fun getTransferLptToken(): String? {
        val refresh = tokenStore.msaRefreshToken ?: return null
        val form = formEncode(
            "client_id" to activeClientId,
            "scope" to "service::http://Passport.NET/purpose::PURPOSE_XBOX_CLOUD_CONSOLE_TRANSFER_TOKEN",
            "grant_type" to "refresh_token",
            "refresh_token" to refresh
        )
        val res = postForm(LIVE_TOKEN_URL, form)
        return res.optString("access_token").takeIf { it.isNotBlank() }
    }

    fun signOut() {
        tokenStore.clearAll()
    }

    private fun refreshMsaToken() {
        val refresh = tokenStore.msaRefreshToken ?: error("Not signed in")
        val usedClientId = activeClientId
        val form = formEncode(
            "client_id" to usedClientId,
            "grant_type" to "refresh_token",
            "refresh_token" to refresh,
            "scope" to AuthProtocol.OAUTH_SCOPE
        )
        val res = postForm(MS_TOKEN_URL, form)
        storeMsaTokenResponse(res, usedClientId)
    }

    private fun storeMsaTokenResponse(res: JSONObject, clientIdUsed: String) {
        val access = res.getString("access_token")
        val refresh = res.optString("refresh_token", tokenStore.msaRefreshToken ?: "")
        val expiresIn = res.optLong("expires_in", 3600L)
        tokenStore.msaAccessToken = access
        if (refresh.isNotBlank()) tokenStore.msaRefreshToken = refresh
        tokenStore.msaExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
        tokenStore.authClientId = clientIdUsed
    }

    private fun exchangeMsaForStreamingTokens() {
        val msaAccess = tokenStore.msaAccessToken ?: error("Missing MSA access token")

        // 1) Xbox Live User Authenticate (RPS) — prefer `d=` per XStreaming, retry `t=` if 400/401
        val xblUser = authenticateXboxRps(msaAccess)
        val userToken = xblUser.getString("Token")

        // 2) XSTS for GSSV (remote play)
        val gssvXsts = authorizeXsts(userToken, "http://gssv.xboxlive.com/")
        val gssvToken = gssvXsts.getString("Token")

        // 3) XSTS for xboxlive.com (Power WakeUp via xccs.xboxlive.com + Gamertag)
        runCatching {
            val webXsts = authorizeXsts(userToken, "http://xboxlive.com")
            tokenStore.xblWebToken = webXsts.getString("Token")
            val xui0 = webXsts.optJSONObject("DisplayClaims")
                ?.optJSONArray("xui")
                ?.optJSONObject(0)
            tokenStore.xblWebUhs = xui0?.optString("uhs")
            val gtg = xui0?.optString("gtg")
            if (!gtg.isNullOrBlank()) tokenStore.gamertag = gtg
        }

        // 4) xHome login/user -> gsToken + regional host
        val loginPayload = JSONObject().apply {
            put("token", gssvToken)
            put("offeringId", "xhome")
        }
        val loginRes = postJson(
            XHOME_LOGIN_URL,
            loginPayload,
            mapOf(
                "Cache-Control" to "no-store, must-revalidate, no-cache",
                "x-gssv-client" to "XboxComBrowser"
            )
        )
        val gsToken = loginRes.getString("gsToken")
        val durationSec = loginRes.optLong("durationInSeconds", 14400L)
        tokenStore.xhomeGsToken = gsToken
        tokenStore.xhomeExpiresAtMs = System.currentTimeMillis() + durationSec * 1000L

        val regions = loginRes.optJSONObject("offeringSettings")?.optJSONArray("regions")
        if (regions != null && regions.length() > 0) {
            var chosen = regions.getJSONObject(0).optString("baseUri")
            for (i in 0 until regions.length()) {
                val r = regions.getJSONObject(i)
                if (r.optBoolean("isDefault", false)) {
                    chosen = r.optString("baseUri", chosen)
                    break
                }
            }
            if (chosen.isNotBlank()) tokenStore.xhomeHost = chosen.trimEnd('/')
        }
    }

    private fun authenticateXboxRps(msaAccess: String): JSONObject {
        val headers = mapOf(
            "x-xbl-contract-version" to "1",
            "Cache-Control" to "no-cache",
            "Origin" to "https://www.xbox.com",
            "Referer" to "https://www.xbox.com/"
        )
        val firstRaw = postJsonRaw(XBL_USER_AUTH_URL, buildRpsPayload("d=$msaAccess"), headers)
        if (firstRaw.first in 200..299) {
            return JSONObject(firstRaw.second)
        }
        if (firstRaw.first == 400 || firstRaw.first == 401) {
            val secondRaw = postJsonRaw(XBL_USER_AUTH_URL, buildRpsPayload("t=$msaAccess"), headers)
            if (secondRaw.first in 200..299) {
                return JSONObject(secondRaw.second)
            }
            throw IllegalStateException(
                AuthProtocol.parseServiceErrorMessage("user.auth.xboxlive.com", secondRaw.first, secondRaw.second)
            )
        }
        throw IllegalStateException(
            AuthProtocol.parseServiceErrorMessage("user.auth.xboxlive.com", firstRaw.first, firstRaw.second)
        )
    }

    private fun buildRpsPayload(rpsTicket: String): JSONObject = JSONObject().apply {
        put("Properties", JSONObject().apply {
            put("AuthMethod", "RPS")
            put("RpsTicket", rpsTicket)
            put("SiteName", "user.auth.xboxlive.com")
        })
        put("RelyingParty", "http://auth.xboxlive.com")
        put("TokenType", "JWT")
    }

    private fun authorizeXsts(userToken: String, relyingParty: String): JSONObject {
        val payload = JSONObject().apply {
            put("Properties", JSONObject().apply {
                put("SandboxId", "RETAIL")
                put("UserTokens", JSONArray().put(userToken))
            })
            put("RelyingParty", relyingParty)
            put("TokenType", "JWT")
        }
        return postJson(
            XSTS_AUTH_URL,
            payload,
            mapOf("x-xbl-contract-version" to "1")
        )
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    companion object {
        private const val MS_DEVICE_CODE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode"
        private const val MS_TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
        private const val LIVE_TOKEN_URL = "https://login.live.com/oauth20_token.srf"
        private const val XBL_USER_AUTH_URL = "https://user.auth.xboxlive.com/user/authenticate"
        private const val XSTS_AUTH_URL = "https://xsts.auth.xboxlive.com/xsts/authorize"
        private const val XHOME_LOGIN_URL = "https://xhome.gssv-play-prod.xboxlive.com/v2/login/user"

        private fun formEncode(vararg pairs: Pair<String, String>): String =
            pairs.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }

        private fun postFormRaw(urlStr: String, body: String): Pair<Int, String> {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Cache-Control", "no-store, must-revalidate, no-cache")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return readRawResponse(conn)
        }

        private fun postForm(urlStr: String, body: String): JSONObject {
            val (code, text) = postFormRaw(urlStr, body)
            if (code !in 200..299) {
                val host = runCatching { URL(urlStr).host }.getOrDefault("auth")
                throw IllegalStateException(AuthProtocol.parseServiceErrorMessage(host, code, text))
            }
            return JSONObject(text)
        }

        private fun postJsonRaw(
            urlStr: String,
            json: JSONObject,
            extraHeaders: Map<String, String>
        ): Pair<Int, String> {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                for ((k, v) in extraHeaders) setRequestProperty(k, v)
            }
            conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
            return readRawResponse(conn)
        }

        private fun postJson(urlStr: String, json: JSONObject, extraHeaders: Map<String, String>): JSONObject {
            val (code, text) = postJsonRaw(urlStr, json, extraHeaders)
            if (code !in 200..299) {
                val host = runCatching { URL(urlStr).host }.getOrDefault("xboxlive.com")
                throw IllegalStateException(AuthProtocol.parseServiceErrorMessage(host, code, text))
            }
            return JSONObject(text)
        }

        private fun readRawResponse(conn: HttpURLConnection): Pair<Int, String> {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else ""
            return code to text
        }
    }
}
