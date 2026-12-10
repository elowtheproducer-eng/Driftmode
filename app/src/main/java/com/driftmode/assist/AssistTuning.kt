package com.driftmode.assist

import org.json.JSONObject

enum class AssistMode(val label: String) {
    HOLD_WHEEL("Hold Wheel"),
    ASSIST("Assist")
}

enum class AssistStyle(val label: String) {
    ANGLE_HOLD("Angle hold"),
    COUNTERSTEER_ONLY("Counter-steer only")
}

/**
 * Drift Assist settings. Stored inside [com.driftmode.settings.DriftTuning] so they are saved per
 * preset. [fromJson] tolerates missing or out-of-range fields, so presets saved before Assist
 * existed load with these defaults.
 */
data class AssistTuning(
    val mode: AssistMode = AssistMode.HOLD_WHEEL,
    val assistStyle: AssistStyle = AssistStyle.ANGLE_HOLD,
    val assistStrength: Float = DEFAULT_STRENGTH,        // 0..1 (shown as 0..100%)
    val maxDriftAngleDeg: Float = DEFAULT_MAX_ANGLE_DEG, // 15..60
    val smoothness: Float = DEFAULT_SMOOTHNESS,          // 0..1 (shown as 0..100%)
    val telemetryPort: Int = DEFAULT_PORT,               // 1024..65535, never 5200..5300
    val telemetryBindIp: String = "",                    // phone IPv4 typed by the user, empty = all interfaces
    val kff: Float = DEFAULT_KFF,                        // per rad (advanced)
    val kp: Float = DEFAULT_KP,                          // per rad (advanced)
    val kd: Float = DEFAULT_KD,                          // seconds (advanced)
    val engageAngleDeg: Float = DEFAULT_ENGAGE_DEG,      // 3..12
    // ---- Counter-steer only: in-game steering feedback ----
    val csGameFeedback: Boolean = true,                  // learn the game's steering curve and send what lands
    val csFeedbackStrength: Float = DEFAULT_CS_FEEDBACK, // 0..1 closed-loop trim on the game's steer position
    val csGameDelayMs: Int = DEFAULT_CS_DELAY_MS,        // 0..80 ms: send -> game steer report delay
    // ---- Counter-steer only: stick-centre idle decay ----
    val csDecayEnabled: Boolean = true,
    val csCentreThreshold: Float = 0.05f,  // 0.02..0.40 stick counts as "let go" below this
    val csDecayDelayMs: Int = 60,         // 0..1500 hold where the wheel was before self-centring
    val csDecayRate: Float = 4.0f,         // 0.1..6 /s wheel self-centring speed
    val csDecayCurve: Float = 0.3f,        // 0 = constant speed, 1 = fast then soft into centre
    val csAssistFloor: Float = 0.10f,      // 0..1 share of the assist's counter-steer kept hands-off
    val csAssistDecayRate: Float = 5.0f,   // 0.1..4 /s how fast the assist share fades to the floor
    val csRegrabMs: Int = 60,              // 0..300 fade of the held wheel after you take the stick again
    // ---- Counter-steer only: smart taps + over-input guard ----
    val csTapSmart: Boolean = true,
    val csTapGapMs: Int = 110,             // 0..400 centre time between taps that still counts as one held input
    val csTapLevel: Float = 0.75f,         // 0 = average of tapping (duty), 1 = tap peak
    val csAttackRate: Float = 18f,         // 2..60 /s how fast the wheel follows a push
    val csReleaseRate: Float = 10f,         // 1..20 /s how fast it follows a partial lift
    val csOverGuard: Float = 0.7f,         // 0..1 over-input guard strength (0 = off)
    val csNeedGain: Float = 1.4f,          // 0.5..3 counter-steer needed per rad of slip angle
    val csLookaheadMs: Int = 200,          // 0..500 how far ahead the guard predicts the slide
    val csTransitionMs: Int = 180,         // 50..500 full-stick hold that releases the guard (switchbacks)
    val csFullStickOverride: Boolean = false, // old behaviour: full stick / flick pulls the assist back
    val csCatchBase: Float = 0.30f,        // 0..1 share of the assist's counter-steer that is always on (1 = old always-on)
    val csCatchSens: Float = 1.0f,         // 0.5..3 how early a growing / deep slide switches the full catch on
    val csTuneVersion: Int = CS_TUNE_VERSION // bumps when defaults are retuned; older saves get the new ones
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode.name)
        put("assistStyle", assistStyle.name)
        put("assistStrength", assistStrength.toDouble())
        put("maxDriftAngleDeg", maxDriftAngleDeg.toDouble())
        put("smoothness", smoothness.toDouble())
        put("telemetryPort", telemetryPort)
        put("telemetryBindIp", telemetryBindIp)
        put("kff", kff.toDouble())
        put("kp", kp.toDouble())
        put("kd", kd.toDouble())
        put("engageAngleDeg", engageAngleDeg.toDouble())
        put("csGameFeedback", csGameFeedback)
        put("csFeedbackStrength", csFeedbackStrength.toDouble())
        put("csGameDelayMs", csGameDelayMs)
        put("csDecayEnabled", csDecayEnabled)
        put("csCentreThreshold", csCentreThreshold.toDouble())
        put("csDecayDelayMs", csDecayDelayMs)
        put("csDecayRate", csDecayRate.toDouble())
        put("csDecayCurve", csDecayCurve.toDouble())
        put("csAssistFloor", csAssistFloor.toDouble())
        put("csAssistDecayRate", csAssistDecayRate.toDouble())
        put("csRegrabMs", csRegrabMs)
        put("csTapSmart", csTapSmart)
        put("csTapGapMs", csTapGapMs)
        put("csTapLevel", csTapLevel.toDouble())
        put("csAttackRate", csAttackRate.toDouble())
        put("csReleaseRate", csReleaseRate.toDouble())
        put("csOverGuard", csOverGuard.toDouble())
        put("csNeedGain", csNeedGain.toDouble())
        put("csLookaheadMs", csLookaheadMs)
        put("csTransitionMs", csTransitionMs)
        put("csFullStickOverride", csFullStickOverride)
        put("csCatchBase", csCatchBase.toDouble())
        put("csCatchSens", csCatchSens.toDouble())
        put("csTuneVersion", csTuneVersion)
    }

    companion object {
        const val DEFAULT_STRENGTH = 0.70f
        const val DEFAULT_MAX_ANGLE_DEG = 40f
        const val DEFAULT_SMOOTHNESS = 0.50f
        const val DEFAULT_PORT = 20440
        const val DEFAULT_KFF = 0.9f
        const val DEFAULT_KP = 0.6f
        const val DEFAULT_KD = 0.08f
        const val DEFAULT_ENGAGE_DEG = 6f
        const val DEFAULT_CS_FEEDBACK = 0.5f
        const val DEFAULT_CS_DELAY_MS = 16
        const val CS_TUNE_VERSION = 2

        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val RESERVED_PORT_FIRST = 5200
        const val RESERVED_PORT_LAST = 5300

        /** The game binds its own socket in 5200..5300, so those ports are refused. */
        fun isPortAllowed(port: Int): Boolean =
            port in MIN_PORT..MAX_PORT && port !in RESERVED_PORT_FIRST..RESERVED_PORT_LAST

        private fun finiteOr(v: Double, fallback: Double): Double = if (v.isFinite()) v else fallback

        private fun f(obj: JSONObject, key: String, def: Float, lo: Float, hi: Float): Float =
            finiteOr(obj.optDouble(key, def.toDouble()), def.toDouble()).toFloat().coerceIn(lo, hi)

        fun fromJson(obj: JSONObject): AssistTuning {
            val port = obj.optInt("telemetryPort", DEFAULT_PORT)
            val old = obj.optInt("csTuneVersion", 0) < CS_TUNE_VERSION // retuned defaults replace old saved values
            return AssistTuning(
                mode = runCatching {
                    AssistMode.valueOf(obj.optString("mode", AssistMode.HOLD_WHEEL.name))
                }.getOrDefault(AssistMode.HOLD_WHEEL),
                assistStyle = runCatching {
                    AssistStyle.valueOf(obj.optString("assistStyle", AssistStyle.ANGLE_HOLD.name))
                }.getOrDefault(AssistStyle.ANGLE_HOLD),
                assistStrength = finiteOr(obj.optDouble("assistStrength", DEFAULT_STRENGTH.toDouble()), DEFAULT_STRENGTH.toDouble())
                    .toFloat().coerceIn(0f, 1f),
                maxDriftAngleDeg = finiteOr(obj.optDouble("maxDriftAngleDeg", DEFAULT_MAX_ANGLE_DEG.toDouble()), DEFAULT_MAX_ANGLE_DEG.toDouble())
                    .toFloat().coerceIn(15f, 60f),
                smoothness = finiteOr(obj.optDouble("smoothness", DEFAULT_SMOOTHNESS.toDouble()), DEFAULT_SMOOTHNESS.toDouble())
                    .toFloat().coerceIn(0f, 1f),
                telemetryPort = if (isPortAllowed(port)) port else DEFAULT_PORT,
                telemetryBindIp = obj.optString("telemetryBindIp", "").trim(),
                kff = finiteOr(obj.optDouble("kff", DEFAULT_KFF.toDouble()), DEFAULT_KFF.toDouble())
                    .toFloat().coerceIn(0f, 3f),
                kp = finiteOr(obj.optDouble("kp", DEFAULT_KP.toDouble()), DEFAULT_KP.toDouble())
                    .toFloat().coerceIn(0f, 3f),
                kd = finiteOr(obj.optDouble("kd", DEFAULT_KD.toDouble()), DEFAULT_KD.toDouble())
                    .toFloat().coerceIn(0f, 0.5f),
                engageAngleDeg = finiteOr(obj.optDouble("engageAngleDeg", DEFAULT_ENGAGE_DEG.toDouble()), DEFAULT_ENGAGE_DEG.toDouble())
                    .toFloat().coerceIn(3f, 12f),
                csGameFeedback = obj.optBoolean("csGameFeedback", true),
                csFeedbackStrength = finiteOr(obj.optDouble("csFeedbackStrength", DEFAULT_CS_FEEDBACK.toDouble()), DEFAULT_CS_FEEDBACK.toDouble())
                    .toFloat().coerceIn(0f, 1f),
                csGameDelayMs = obj.optInt("csGameDelayMs", DEFAULT_CS_DELAY_MS).coerceIn(0, 80),
                csDecayEnabled = obj.optBoolean("csDecayEnabled", true),
                csCentreThreshold = if (old) 0.05f else f(obj, "csCentreThreshold", 0.05f, 0.02f, 0.40f),
                csDecayDelayMs = if (old) 60 else obj.optInt("csDecayDelayMs", 60).coerceIn(0, 1500),
                csDecayRate = if (old) 4.0f else f(obj, "csDecayRate", 4.0f, 0.1f, 10f),
                csDecayCurve = if (old) 0.3f else f(obj, "csDecayCurve", 0.3f, 0f, 1f),
                csAssistFloor = if (old) 0.10f else f(obj, "csAssistFloor", 0.10f, 0f, 1f),
                csAssistDecayRate = if (old) 5.0f else f(obj, "csAssistDecayRate", 5.0f, 0.1f, 12f),
                csRegrabMs = if (old) 60 else obj.optInt("csRegrabMs", 60).coerceIn(0, 300),
                csTapSmart = obj.optBoolean("csTapSmart", true),
                csTapGapMs = if (old) 110 else obj.optInt("csTapGapMs", 110).coerceIn(0, 400),
                csTapLevel = f(obj, "csTapLevel", 0.75f, 0f, 1f),
                csAttackRate = f(obj, "csAttackRate", 18f, 2f, 60f),
                csReleaseRate = if (old) 10f else f(obj, "csReleaseRate", 10f, 1f, 20f),
                csOverGuard = f(obj, "csOverGuard", 0.7f, 0f, 1f),
                csNeedGain = f(obj, "csNeedGain", 1.4f, 0.5f, 3f),
                csLookaheadMs = obj.optInt("csLookaheadMs", 200).coerceIn(0, 500),
                csTransitionMs = obj.optInt("csTransitionMs", 180).coerceIn(50, 500),
                csFullStickOverride = obj.optBoolean("csFullStickOverride", false),
                csCatchBase = if (old) 0.30f else f(obj, "csCatchBase", 0.30f, 0f, 1f),
                csCatchSens = f(obj, "csCatchSens", 1.0f, 0.5f, 3f),
                csTuneVersion = CS_TUNE_VERSION
            )
        }
    }
}
