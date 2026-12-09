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
    val engageAngleDeg: Float = DEFAULT_ENGAGE_DEG       // 3..12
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

        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val RESERVED_PORT_FIRST = 5200
        const val RESERVED_PORT_LAST = 5300

        /** The game binds its own socket in 5200..5300, so those ports are refused. */
        fun isPortAllowed(port: Int): Boolean =
            port in MIN_PORT..MAX_PORT && port !in RESERVED_PORT_FIRST..RESERVED_PORT_LAST

        private fun finiteOr(v: Double, fallback: Double): Double = if (v.isFinite()) v else fallback

        fun fromJson(obj: JSONObject): AssistTuning {
            val port = obj.optInt("telemetryPort", DEFAULT_PORT)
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
                    .toFloat().coerceIn(3f, 12f)
            )
        }
    }
}
