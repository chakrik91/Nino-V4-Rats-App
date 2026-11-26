package com.example.nino_home

import org.junit.Assert.assertEquals
import org.junit.Test

class GestureProtocolTest {
    @Test
    fun refusalMessagesMatchFirmware() {
        assertEquals("Pack is at or below 13.8 V.", gestureRefusalMessage("ESP_ERR_NOT_ALLOWED", null))
        assertEquals("Another action is already running.", gestureRefusalMessage("ESP_ERR_INVALID_STATE", null))
        assertEquals("Servo check failed: left shoulder.", gestureRefusalMessage("ESP_ERR_INVALID_RESPONSE", "left shoulder"))
        assertEquals("That name is not in the robot's gesture list.", gestureRefusalMessage("ESP_ERR_NOT_SUPPORTED", null))
        assertEquals("Could not read the battery.", gestureRefusalMessage("ESP_FAIL", null))
    }

    @Test
    fun batteryLevelUsesPackMillivoltsAndPercent() {
        val status = BatteryStatus(
            ok = true,
            present = true,
            adcMv = 3250,
            batteryMv = 14830,
            percent = 78,
        )
        assertEquals("14.83 V", status.voltsLabel)
        assertEquals("14.83 V · 78%", status.levelLabel)
    }

    @Test
    fun missingPackDoesNotShowALevel() {
        val status = BatteryStatus(ok = true, present = false, batteryMv = 0, percent = 0)
        assertEquals("No pack connected", status.levelLabel)
    }
}
