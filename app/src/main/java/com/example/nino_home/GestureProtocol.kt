package com.example.nino_home

import org.json.JSONObject

/** Firmware 0.8.68 serves gestures and battery on the robot's port 80. */
const val ROBOT_HTTP_PORT = 80

const val WALK_FRONT_ACTION = "walk front"

data class GestureActionReply(
    val ok: Boolean,
    val error: String? = null,
    val detail: String? = null,
)

data class GestureCatalog(
    val ok: Boolean,
    val actions: List<String> = emptyList(),
    val error: String? = null,
)

data class BatteryStatus(
    val ok: Boolean,
    val present: Boolean = false,
    val adcMv: Int? = null,
    val batteryMv: Int? = null,
    val percent: Int? = null,
    val error: String? = null,
) {
    val voltsLabel: String?
        get() = batteryMv?.let { mv ->
            String.format(java.util.Locale.US, "%.2f V", mv / 1000.0)
        }

    val levelLabel: String
        get() = when {
            !ok && error == "ESP_FAIL" -> "Could not read the battery."
            !ok -> gestureRefusalMessage(error, null)
            !present -> "No pack connected"
            else -> {
                val volts = voltsLabel ?: "— V"
                val level = percent?.let { "$it%" } ?: "—%"
                "$volts · $level"
            }
        }
}

fun parseGestureCatalog(body: String): GestureCatalog {
    val json = JSONObject(body)
    val ok = json.optBoolean("ok", false)
    val names = buildList {
        val array = json.optJSONArray("actions") ?: return@buildList
        for (i in 0 until array.length()) {
            val name = array.optString(i).trim()
            if (name.isNotEmpty()) add(name)
        }
    }
    return GestureCatalog(
        ok = ok,
        actions = names,
        error = json.optString("error").ifBlank { null },
    )
}

fun parseGestureActionReply(body: String): GestureActionReply {
    val json = JSONObject(body)
    return GestureActionReply(
        ok = json.optBoolean("ok", false),
        error = json.optString("error").ifBlank { null },
        detail = json.optString("detail").ifBlank { null },
    )
}

fun parseBatteryStatus(body: String): BatteryStatus {
    val json = JSONObject(body)
    return BatteryStatus(
        ok = json.optBoolean("ok", false),
        present = json.optBoolean("present", false),
        adcMv = if (json.has("adc_mv")) json.optInt("adc_mv") else null,
        batteryMv = if (json.has("battery_mv")) json.optInt("battery_mv") else null,
        percent = if (json.has("percent")) json.optInt("percent") else null,
        error = json.optString("error").ifBlank { null },
    )
}

fun gestureRefusalMessage(error: String?, detail: String?): String {
    return when (error) {
        "ESP_ERR_NOT_ALLOWED" -> "Pack is at or below 13.8 V."
        "ESP_ERR_INVALID_STATE" -> "Another action is already running."
        "ESP_ERR_INVALID_RESPONSE" -> {
            val which = detail?.takeIf { it.isNotBlank() }
            if (which != null) "Servo check failed: $which." else "Servo check failed."
        }
        "ESP_ERR_NOT_SUPPORTED" -> "That name is not in the robot's gesture list."
        "ESP_FAIL" -> "Could not read the battery."
        null -> "The robot refused the request."
        else -> error
    }
}
