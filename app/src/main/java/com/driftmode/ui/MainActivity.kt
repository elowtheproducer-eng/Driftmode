package com.driftmode.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.CookieManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.driftmode.auth.DeviceCodePollStatus
import com.driftmode.auth.DeviceCodePrompt
import com.driftmode.auth.WebViewPkceRequest
import com.driftmode.auth.XboxAuth
import com.driftmode.settings.DriftSettings
import com.driftmode.stream.HomeConsoleSource
import com.driftmode.stream.StreamSession
import com.driftmode.util.Diag
import com.driftmode.util.PermissionGate
import java.util.concurrent.atomic.AtomicLong

class MainActivity : ComponentActivity() {
    private var consoles by mutableStateOf<List<ConsoleEntry>>(emptyList())
    private var authStatus by mutableStateOf("Not signed in")
    private var signedIn by mutableStateOf(false)
    private var deviceCode by mutableStateOf<String?>(null)
    private var devicePrompt by mutableStateOf<DeviceCodePrompt?>(null)
    private var webViewPkceRequest by mutableStateOf<WebViewPkceRequest?>(null)
    private var sessionStatus by mutableStateOf<String?>(null)
    private var busy by mutableStateOf(false)
    private val signInGeneration = AtomicLong(0L)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            for ((perm, granted) in results) {
                Diag.log("permission $perm: ${if (granted) "granted" else "denied"}")
            }
            if (results.values.any { !it }) {
                Toast.makeText(
                    this,
                    "Some permissions were denied. You can allow them in Android Settings > Apps > DriftMode.",
                    Toast.LENGTH_LONG
                ).show()
            }
            askBatteryExemptionOnce()
        }

    /**
     * Asks (once per install) to be exempt from battery optimisation so Android does not throttle the
     * network or the app while it listens for telemetry. Uses the system's own yes/no dialog.
     */
    private fun askBatteryExemptionOnce() {
        runCatching {
            val prefs = getSharedPreferences("driftmode_boot", Context.MODE_PRIVATE)
            if (prefs.getBoolean("battery_asked", false)) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            prefs.edit().putBoolean("battery_asked", true).apply()
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }
    }

    private lateinit var auth: XboxAuth
    private lateinit var streamSession: StreamSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        DriftSettings.init(this)
        if (savedInstanceState == null) {
            // Ask on every launch for whatever is still missing; already-granted permissions are skipped.
            val missing = PermissionGate.missing(this)
            if (missing.isNotEmpty()) permissionLauncher.launch(missing) else askBatteryExemptionOnce()
        }
        auth = XboxAuth(this)
        streamSession = StreamSession(auth)

        refreshAuthSummary()
        if (auth.tokenStore.hasRefreshToken() || auth.tokenStore.isXhomeValid()) {
            refreshConsolesAsync()
        }

        handleIncomingIntent(intent)

        setContent {
            val colorScheme = darkColorScheme(
                primary = Color(0xFF35D099),
                background = Color(0xFF0D1015),
                surface = Color(0xFF131820),
                surfaceVariant = Color(0xFF1C232E)
            )
            MaterialTheme(colorScheme = colorScheme) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    HomeScreen(
                        consoles = consoles,
                        authStatus = authStatus,
                        signedIn = signedIn,
                        deviceCode = deviceCode,
                        sessionStatus = sessionStatus,
                        busy = busy,
                        onSignIn = { startDeviceCodeSignInAsync() },
                        onInAppWebViewSignIn = { startWebViewSignIn() },
                        onCopyDeviceCode = {
                            deviceCode?.let { code ->
                                auth.copyCodeToClipboard(this@MainActivity, code)
                                Toast.makeText(this@MainActivity, "Copied code $code", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onReopenDeviceCodeBrowser = {
                            val p = devicePrompt
                            if (p != null) {
                                auth.copyCodeToClipboard(this@MainActivity, p.userCode)
                                auth.openVerificationUrl(
                                    this@MainActivity,
                                    p.verificationUriComplete ?: p.verificationUri
                                )
                            }
                        },
                        onCancelSignIn = { cancelSignIn() },
                        onSignOut = {
                            signInGeneration.incrementAndGet()
                            auth.signOut()
                            runCatching { CookieManager.getInstance().removeAllCookies(null) }
                            consoles = emptyList()
                            deviceCode = null
                            devicePrompt = null
                            webViewPkceRequest = null
                            busy = false
                            sessionStatus = null
                            refreshAuthSummary()
                        },
                        onRefreshConsoles = { refreshConsolesAsync() },
                        onLaunchDriftStream = { console -> startConsoleStreamAsync(console) },
                        onLaunchPracticeMode = { launchPracticeMode() }
                    )
                    val activeWebReq = webViewPkceRequest
                    if (activeWebReq != null) {
                        OAuthWebViewDialog(
                            authorizeUrl = activeWebReq.authorizeUrl,
                            redirectUri = activeWebReq.redirectUri,
                            onRedirectCaptured = { redirectUrl ->
                                webViewPkceRequest = null
                                completeRedirectUriAsync(redirectUrl)
                            },
                            onSwitchToDeviceCode = {
                                webViewPkceRequest = null
                                auth.tokenStore.clearPendingOAuth()
                                startDeviceCodeSignInAsync()
                            },
                            onDismiss = {
                                webViewPkceRequest = null
                                auth.tokenStore.clearPendingOAuth()
                                sessionStatus = "Sign-in cancelled"
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "ms-xal-public-beta-000000004c20a908") {
            completeRedirectUriAsync(uri.toString())
        }
    }

    private fun refreshAuthSummary() {
        signedIn = auth.tokenStore.hasRefreshToken() || auth.tokenStore.isXhomeValid()
        authStatus = when {
            auth.tokenStore.isXhomeValid() -> {
                val gt = auth.tokenStore.gamertag ?: "Signed in"
                "$gt (ready)"
            }
            auth.tokenStore.hasRefreshToken() -> "Signed in (refreshing)"
            else -> "Not signed in"
        }
    }

    private fun startWebViewSignIn() {
        signInGeneration.incrementAndGet()
        deviceCode = null
        devicePrompt = null
        busy = false
        val req = auth.prepareWebViewPkceSignIn()
        webViewPkceRequest = req
        sessionStatus = "Complete Microsoft sign-in in the popup..."
    }

    private fun cancelSignIn() {
        signInGeneration.incrementAndGet()
        auth.tokenStore.clearPendingOAuth()
        deviceCode = null
        devicePrompt = null
        webViewPkceRequest = null
        busy = false
        sessionStatus = "Sign-in cancelled"
    }

    private fun startDeviceCodeSignInAsync() {
        val myGen = signInGeneration.incrementAndGet()
        busy = true
        sessionStatus = "Requesting Microsoft device code..."
        Thread {
            runCatching {
                val prompt = auth.beginDeviceCodeSignIn(activityContext = null, openBrowser = false)
                runOnUiThread {
                    if (signInGeneration.get() != myGen) return@runOnUiThread
                    devicePrompt = prompt
                    deviceCode = prompt.userCode
                    sessionStatus = "Code ${prompt.userCode} copied — complete sign-in in browser..."
                    auth.copyCodeToClipboard(this, prompt.userCode)
                    auth.openVerificationUrl(this, prompt.verificationUriComplete ?: prompt.verificationUri)
                }
                val deadline = System.currentTimeMillis() + prompt.expiresInSec * 1000L
                val intervalMs = (prompt.intervalSec.coerceAtLeast(3) * 1000L)
                var finished = false
                while (!finished && System.currentTimeMillis() < deadline && signInGeneration.get() == myGen) {
                    Thread.sleep(intervalMs)
                    if (signInGeneration.get() != myGen) return@runCatching
                    when (val res = auth.pollDeviceCodeStep(prompt.deviceCode)) {
                        is DeviceCodePollStatus.Pending -> Unit
                        is DeviceCodePollStatus.SlowDown -> Thread.sleep(3000L)
                        is DeviceCodePollStatus.Authorized -> {
                            finished = true
                            // pollDeviceCodeStep already stored the MSA tokens and did the Xbox exchange
                            runOnUiThread {
                                if (signInGeneration.get() != myGen) return@runOnUiThread
                                deviceCode = null
                                devicePrompt = null
                                busy = false
                                sessionStatus = "Signed in as ${auth.tokenStore.gamertag ?: "Xbox user"}"
                                refreshAuthSummary()
                                refreshConsolesAsync()
                            }
                        }
                        is DeviceCodePollStatus.Failed -> {
                            finished = true
                            runOnUiThread {
                                if (signInGeneration.get() != myGen) return@runOnUiThread
                                deviceCode = null
                                devicePrompt = null
                                busy = false
                                sessionStatus = "Sign-in failed: ${res.reason}"
                            }
                        }
                    }
                }
            }.onFailure {
                Diag.log("Device code sign-in error: ${it.message}")
                runOnUiThread {
                    if (signInGeneration.get() != myGen) return@runOnUiThread
                    busy = false
                    sessionStatus = "Sign-in error: ${it.message}"
                }
            }
        }.start()
    }

    private fun completeRedirectUriAsync(redirectUri: String) {
        val myGen = signInGeneration.incrementAndGet()
        busy = true
        sessionStatus = "Exchanging Xbox tokens..."
        Thread {
            runCatching {
                val (ok, message) = auth.handleRedirectUriWithMessage(redirectUri)
                if (!ok) error(message)
                runOnUiThread {
                    if (signInGeneration.get() != myGen) return@runOnUiThread
                    busy = false
                    sessionStatus = "Signed in as ${auth.tokenStore.gamertag ?: "Xbox user"}"
                    refreshAuthSummary()
                    refreshConsolesAsync()
                }
            }.onFailure {
                Diag.log("Redirect sign-in error: ${it.message}")
                runOnUiThread {
                    if (signInGeneration.get() != myGen) return@runOnUiThread
                    busy = false
                    sessionStatus = "Sign-in error: ${it.message}"
                }
            }
        }.start()
    }

    private fun refreshConsolesAsync() {
        busy = true
        sessionStatus = "Fetching Xbox consoles..."
        Thread {
            runCatching {
                val list = streamSession.fetchConsoles()
                runOnUiThread {
                    consoles = list
                    busy = false
                    sessionStatus = if (list.isEmpty()) "No consoles found" else "${list.size} console(s) ready"
                    refreshAuthSummary()
                }
            }.onFailure {
                Diag.log("Console fetch error: ${it.message}")
                runOnUiThread {
                    busy = false
                    sessionStatus = "Console list failed: ${it.message}"
                }
            }
        }.start()
    }

    private fun startConsoleStreamAsync(console: ConsoleEntry) {
        busy = true
        sessionStatus = "Connecting to ${console.name}..."
        Thread {
            runCatching {
                val source = HomeConsoleSource(console.serverId, console.name, streamSession, wakeBeforePlay = true)
                val res = source.startSession(DriftSettings.resolutionTier) { msg ->
                    runOnUiThread { sessionStatus = msg }
                }
                runOnUiThread {
                    busy = false
                    sessionStatus = null
                    startActivity(Intent(this, DriftActivity::class.java).apply {
                        putExtra(DriftActivity.EXTRA_CONSOLE_ID, console.serverId)
                        putExtra(DriftActivity.EXTRA_CONSOLE_NAME, console.name)
                        putExtra(DriftActivity.EXTRA_SESSION_HOST, res.sessionHost)
                        putExtra(DriftActivity.EXTRA_SESSION_PATH, res.sessionPath)
                        putExtra(DriftActivity.EXTRA_ACTIVE_TIER, res.activeTier.name)
                        putExtra(DriftActivity.EXTRA_PRACTICE_MODE, false)
                    })
                }
            }.onFailure {
                Diag.log("Start stream error: ${it.message}")
                runOnUiThread {
                    busy = false
                    sessionStatus = "Connect failed: ${it.message}"
                }
            }
        }.start()
    }

    private fun launchPracticeMode() {
        startActivity(Intent(this, DriftActivity::class.java).apply {
            putExtra(DriftActivity.EXTRA_CONSOLE_NAME, "Practice Mode (Offline)")
            putExtra(DriftActivity.EXTRA_PRACTICE_MODE, true)
        })
    }
}
