package com.driftmode.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthProtocolTest {

    @Test
    fun matchesCustomSchemeAndDesktopRedirectsOnly() {
        val cfg = AuthProtocol.XAL_BETA_REDIRECT_URI
        assertTrue(AuthProtocol.isOAuthRedirectUri("ms-xal-public-beta-000000004c20a908://auth?code=abc&state=s1", cfg))
        assertTrue(AuthProtocol.isOAuthRedirectUri("https://login.live.com/oauth20_desktop.srf?code=abc&state=s1", cfg))
        assertTrue(
            AuthProtocol.isOAuthRedirectUri(
                "intent://auth?code=abc&state=s1#Intent;scheme=ms-xal-public-beta-000000004c20a908;end",
                cfg
            )
        )
        assertFalse(AuthProtocol.isOAuthRedirectUri("https://account.live.com/App/Conf", cfg))
        assertFalse(AuthProtocol.isOAuthRedirectUri("https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize", cfg))
    }

    @Test
    fun parsesCodeStateAndErrorsFromIntentAndQueryOrFragment() {
        val fromIntent = AuthProtocol.parseOAuthRedirectParams(
            "intent://auth?code=M.R3_BAY.123&state=st-42#Intent;scheme=ms-xal-public-beta-000000004c20a908;end"
        )
        assertEquals("M.R3_BAY.123", fromIntent.code)
        assertEquals("st-42", fromIntent.state)
        assertNull(fromIntent.error)

        val errParams = AuthProtocol.parseOAuthRedirectParams(
            "ms-xal-public-beta-000000004c20a908://auth#error=access_denied&error_description=User%20cancelled&state=st-9"
        )
        assertNull(errParams.code)
        assertEquals("access_denied", errParams.error)
        assertEquals("User cancelled", errParams.errorDescription)
        assertEquals("st-9", errParams.state)
    }

    @Test
    fun classifiesDeviceCodeResponsesCorrectly() {
        assertEquals(
            DeviceCodePollStatus.Pending,
            AuthProtocol.classifyDeviceCodeResponse(400, """{"error":"authorization_pending"}""")
        )
        assertEquals(
            DeviceCodePollStatus.SlowDown,
            AuthProtocol.classifyDeviceCodeResponse(400, """{"error":"slow_down"}""")
        )
        assertEquals(
            DeviceCodePollStatus.Authorized,
            AuthProtocol.classifyDeviceCodeResponse(200, """{"access_token":"tok","refresh_token":"ref"}""")
        )
        val expired = AuthProtocol.classifyDeviceCodeResponse(400, """{"error":"expired_token"}""")
        assertTrue(expired is DeviceCodePollStatus.Failed && expired.terminal)
    }

    @Test
    fun formatsXboxXErrAndOAuthErrorsClearly() {
        val noProfile = AuthProtocol.parseServiceErrorMessage(
            "xsts.auth.xboxlive.com",
            401,
            """{"XErr":2148916233}"""
        )
        assertTrue(noProfile.contains("no Xbox profile", ignoreCase = true))

        val child = AuthProtocol.parseServiceErrorMessage(
            "xsts.auth.xboxlive.com",
            401,
            """{"XErr":2148916238}"""
        )
        assertTrue(child.contains("Child", ignoreCase = true))
    }

    @Test
    fun buildsValidPkceAuthorizeUrl() {
        val url = AuthProtocol.buildPkceAuthorizeUrl(
            clientId = "eeb2e464-9a54-44c2-a12a-bd300c420dc8",
            redirectUri = AuthProtocol.XAL_BETA_REDIRECT_URI,
            codeChallenge = "chal123",
            state = "state-xyz"
        )
        assertTrue(url.startsWith(AuthProtocol.MS_AUTHORIZE_URL))
        assertTrue(url.contains("client_id=eeb2e464-9a54-44c2-a12a-bd300c420dc8"))
        assertTrue(url.contains("code_challenge=chal123"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("state=state-xyz"))
    }
}
