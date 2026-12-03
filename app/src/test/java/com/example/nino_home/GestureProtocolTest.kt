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

    @Test
    fun catalogPairsAudioTagWithActionName() {
        val catalog = parseGestureCatalog(
            """
            {"ok":true,"actions":["look around","happy dance trail"],"audio":{"happy dance trail":"happy_dance"}}
            """.trimIndent(),
        )
        assertEquals(listOf("look around", "happy dance trail"), catalog.actions)
        assertEquals("happy_dance", catalog.audioByAction["happy dance trail"])
        assertEquals(null, catalog.audioByAction["look around"])
    }

    @Test
    fun catalogAcceptsAudioOnEachAction() {
        val catalog = parseGestureCatalog(
            """
            {"ok":true,"actions":[{"name":"happy dance trail","audio":"happy_dance"},{"name":"clap"}]}
            """.trimIndent(),
        )
        assertEquals(listOf("happy dance trail", "clap"), catalog.actions)
        assertEquals(mapOf("happy dance trail" to "happy_dance"), catalog.audioByAction)
    }

    @Test
    fun playReplyCarriesTheAudioTag() {
        val reply = parseGestureActionReply(
            """{"ok":true,"name":"happy dance trail","audio":"happy_dance"}""",
        )
        assertEquals(true, reply.ok)
        assertEquals("happy dance trail", reply.name)
        assertEquals("happy_dance", reply.audio)
    }

    @Test
    fun audioTagMapsToWavAsset() {
        assertEquals("happy_dance.wav", gestureWavAssetName("happy_dance"))
        assertEquals("happy_dance.wav", gestureWavAssetName("happy_dance.wav"))
        assertEquals(null, gestureWavAssetName("../secret"))
    }
}
