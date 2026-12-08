package com.driftmode.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Encrypted persistence for MSA, XBL, XSTS, and GSSV streaming tokens (Rule 13: never logged).
 */
class TokenStore(context: Context) {

    private val prefs: SharedPreferences

    init {
        val appCtx = context.applicationContext
        val masterKey = MasterKey.Builder(appCtx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        prefs = EncryptedSharedPreferences.create(
            appCtx,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    var msaAccessToken: String?
        get() = prefs.getString(KEY_MSA_ACCESS, null)
        set(v) = prefs.edit().putString(KEY_MSA_ACCESS, v).apply()

    var msaRefreshToken: String?
        get() = prefs.getString(KEY_MSA_REFRESH, null)
        set(v) = prefs.edit().putString(KEY_MSA_REFRESH, v).apply()

    var msaExpiresAtMs: Long
        get() = prefs.getLong(KEY_MSA_EXPIRES, 0L)
        set(v) = prefs.edit().putLong(KEY_MSA_EXPIRES, v).apply()

    var xhomeGsToken: String?
        get() = prefs.getString(KEY_XHOME_GS, null)
        set(v) = prefs.edit().putString(KEY_XHOME_GS, v).apply()

    var xhomeHost: String
        get() = prefs.getString(KEY_XHOME_HOST, DEFAULT_XHOME_HOST) ?: DEFAULT_XHOME_HOST
        set(v) = prefs.edit().putString(KEY_XHOME_HOST, v).apply()

    var xhomeExpiresAtMs: Long
        get() = prefs.getLong(KEY_XHOME_EXPIRES, 0L)
        set(v) = prefs.edit().putLong(KEY_XHOME_EXPIRES, v).apply()

    var xblWebToken: String?
        get() = prefs.getString(KEY_WEB_TOKEN, null)
        set(v) = prefs.edit().putString(KEY_WEB_TOKEN, v).apply()

    var xblWebUhs: String?
        get() = prefs.getString(KEY_WEB_UHS, null)
        set(v) = prefs.edit().putString(KEY_WEB_UHS, v).apply()

    var gamertag: String?
        get() = prefs.getString(KEY_GAMERTAG, null)
        set(v) = prefs.edit().putString(KEY_GAMERTAG, v).apply()

    var pendingCodeVerifier: String?
        get() = prefs.getString(KEY_PKCE_VERIFIER, null)
        set(v) = prefs.edit().putString(KEY_PKCE_VERIFIER, v).apply()

    var pendingState: String?
        get() = prefs.getString(KEY_OAUTH_STATE, null)
        set(v) = prefs.edit().putString(KEY_OAUTH_STATE, v).apply()

    var pendingClientId: String?
        get() = prefs.getString(KEY_PENDING_CLIENT_ID, null)
        set(v) = prefs.edit().putString(KEY_PENDING_CLIENT_ID, v).apply()

    var authClientId: String?
        get() = prefs.getString(KEY_AUTH_CLIENT_ID, null)
        set(v) = prefs.edit().putString(KEY_AUTH_CLIENT_ID, v).apply()

    fun hasRefreshToken(): Boolean = !msaRefreshToken.isNullOrBlank()

    fun isXhomeValid(nowMs: Long = System.currentTimeMillis()): Boolean {
        return !xhomeGsToken.isNullOrBlank() && xhomeExpiresAtMs - nowMs > 60_000L
    }

    fun isMsaAccessValid(nowMs: Long = System.currentTimeMillis()): Boolean {
        return !msaAccessToken.isNullOrBlank() && msaExpiresAtMs - nowMs > 60_000L
    }

    fun clearPendingOAuth() {
        prefs.edit()
            .remove(KEY_PKCE_VERIFIER)
            .remove(KEY_OAUTH_STATE)
            .remove(KEY_PENDING_CLIENT_ID)
            .apply()
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_FILE = "gyrostream_secure_tokens"
        private const val DEFAULT_XHOME_HOST = "https://uks.gssv-play-prod.xboxlive.com"

        private const val KEY_MSA_ACCESS = "msa_access"
        private const val KEY_MSA_REFRESH = "msa_refresh"
        private const val KEY_MSA_EXPIRES = "msa_expires_ms"
        private const val KEY_XHOME_GS = "xhome_gs"
        private const val KEY_XHOME_HOST = "xhome_host"
        private const val KEY_XHOME_EXPIRES = "xhome_expires_ms"
        private const val KEY_WEB_TOKEN = "xbl_web_token"
        private const val KEY_WEB_UHS = "xbl_web_uhs"
        private const val KEY_GAMERTAG = "gamertag"
        private const val KEY_PKCE_VERIFIER = "pkce_verifier"
        private const val KEY_OAUTH_STATE = "oauth_state"
        private const val KEY_PENDING_CLIENT_ID = "pending_client_id"
        private const val KEY_AUTH_CLIENT_ID = "auth_client_id"
    }
}
