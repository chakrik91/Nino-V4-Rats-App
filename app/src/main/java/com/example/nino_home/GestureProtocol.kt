package com.example.nino_home

import org.json.JSONArray
import org.json.JSONObject

/** Gestures and battery are on the robot's port 80. Firmware 0.8.36 pairs an action with a phone clip under "audio". */
const val ROBOT_HTTP_PORT = 80

const val WALK_FRONT_ACTION = "walk front"

data class GestureActionReply(
    val ok: Boolean,
    val name: String? = null,
    val audio: String? = null,
    val error: String? = null,
    val detail: String? = null,
)

data class GestureCatalog(
    val ok: Boolean,
    val actions: List<String> = emptyList(),
    /** Action name → clip tag. Tag `happy_dance` is the asset `happy_dance.wav`. */
    val audioByAction: Map<String, String> = emptyMap(),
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
    val audio = linkedMapOf<String, String>()
    val names = buildList {
        val array = json.optJSONArray("actions") ?: return@buildList
        for (i in 0 until array.length()) {
            val item = array.opt(i)
            if (item is JSONObject) {
                val name = item.optString("name").trim()
                if (name.isEmpty()) continue
                add(name)
                val tag = item.optString("audio").trim()
                if (tag.isNotEmpty()) audio[name] = tag
            } else {
                val name = array.optString(i).trim()
                if (name.isNotEmpty()) add(name)
            }
        }
    }
    when (val listed = json.opt("audio")) {
        is JSONObject -> {
            val keys = listed.keys()
            while (keys.hasNext()) {
                val name = keys.next().trim()
                val tag = listed.optString(name).trim()
                if (name.isNotEmpty() && tag.isNotEmpty()) audio[name] = tag
            }
        }
        is JSONArray -> {
            for (i in 0 until listed.length()) {
                val tag = listed.optString(i).trim()
                val name = names.getOrNull(i) ?: continue
                if (tag.isNotEmpty()) audio.putIfAbsent(name, tag)
            }
        }
    }
    return GestureCatalog(
        ok = ok,
        actions = names,
        audioByAction = audio,
        error = json.optString("error").ifBlank { null },
    )
}

fun parseGestureActionReply(body: String): GestureActionReply {
    val json = JSONObject(body)
    return GestureActionReply(
        ok = json.optBoolean("ok", false),
        name = json.optString("name").ifBlank { null },
        audio = json.optString("audio").ifBlank { null },
        error = json.optString("error").ifBlank { null },
        detail = json.optString("detail").ifBlank { null },
    )
}

/** `happy_dance` and `happy_dance.wav` both resolve to the asset file `happy_dance.wav`. */
fun gestureWavAssetName(tag: String): String? {
    val cleaned = tag.trim().removeSuffix(".wav").trim()
    if (cleaned.isEmpty() || !cleaned.matches(Regex("[A-Za-z0-9_\\- ]+"))) return null
    return "$cleaned.wav"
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
