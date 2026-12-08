package com.driftmode.util

import android.os.Trace
import android.util.Log
import com.driftmode.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

object Perf {
    inline fun trace(section: String, block: () -> Unit) {
        if (BuildConfig.TRACE) {
            Trace.beginSection(section)
            try {
                block()
            } finally {
                Trace.endSection()
            }
        } else {
            block()
        }
    }
}

object Diag {
    private const val MAX_LINES = 512
    private val lines = Array(MAX_LINES) { "" }
    private val writeIdx = AtomicInteger(0)

    private val bearerRegex = Regex("""Bearer\s+[A-Za-z0-9._\-+/=]+""", RegexOption.IGNORE_CASE)
    private val xblRegex = Regex("""XBL3\.0\s+x=[^;\s"']+;[A-Za-z0-9._\-+/=]+""", RegexOption.IGNORE_CASE)
    private val jsonSecretRegex = Regex(
        """("(?:refresh_token|access_token|gsToken|userToken|xsts|uhs|client_secret|password|secret|token|authorization|xbl_token|gamertag|xuid|email)"\s*:\s*")([^"]*)(")""",
        RegexOption.IGNORE_CASE
    )
    private val emailRegex = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val ipv4Regex = Regex("""\b(?:(?:25[0-5]|2[0-4]\d|[01]?\d\d?)\.){3}(?:25[0-5]|2[0-4]\d|[01]?\d\d?)\b""")

    fun redactValue(raw: String): String {
        if (raw.isEmpty()) return raw
        var s = bearerRegex.replace(raw, "Bearer [REDACTED]")
        s = xblRegex.replace(s, "XBL3.0 [REDACTED]")
        s = jsonSecretRegex.replace(s) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        s = emailRegex.replace(s, "[EMAIL_REDACTED]")
        s = ipv4Regex.replace(s, "[IP4_REDACTED]")
        return s
    }

    fun log(msg: String) {
        val clean = redactValue(msg)
        val idx = writeIdx.getAndIncrement() and (MAX_LINES - 1)
        lines[idx] = clean
        if (BuildConfig.TRACE) {
            runCatching { Log.d("DriftMode", clean) }
        }
    }

    fun recentLines(limit: Int = 64): List<String> {
        val n = limit.coerceIn(1, MAX_LINES)
        val cur = writeIdx.get()
        val out = ArrayList<String>(n)
        val start = (cur - n).coerceAtLeast(0)
        for (i in start until cur) {
            val line = lines[i and (MAX_LINES - 1)]
            if (line.isNotEmpty()) out.add(line)
        }
        return out
    }
}
