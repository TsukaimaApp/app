package app.tsukaima.ui.chat.components

import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DeviceRequest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The "Always for …" item of the phone access card's "Allow for…" sheet. */
class AlwaysLabelTest {
    private val request = DeviceRequest("r", "health.summary", JsonObject(emptyMap()), "l", 0.0)

    private fun prompt(
        chips: List<String>,
        keys: Set<String>,
        tool: String = "Health · read",
        capability: Capability = Capability.Health,
    ) = DevicePrompt(request, "Hermes wants your health data", tool, chips, facts = emptyList(), keys = keys, capability = capability)

    @Test
    fun `one single-word metric is named in lower case`() {
        assertEquals("Always for steps", alwaysLabel(prompt(listOf("Steps"), setOf("health.read:steps"))))
    }

    @Test
    fun `a metric of several words is named in full, not cut to its first word`() {
        assertEquals("Always for heart rate", alwaysLabel(prompt(listOf("Heart rate"), setOf("health.read:heart_rate"))))
        assertEquals(
            "Always for resting heart rate",
            alwaysLabel(prompt(listOf("Resting heart rate"), setOf("health.read:resting_heart_rate"))),
        )
    }

    @Test
    fun `a logged entry is named by its metric, not by the entry's chip`() {
        assertEquals("Always for body fat", alwaysLabel(prompt(listOf("Body fat 21.5 %"), setOf("health.write:body_fat"))))
    }

    @Test
    fun `two entries of one metric still name the metric`() {
        assertEquals(
            "Always for water",
            alwaysLabel(prompt(listOf("Water 250 mL", "Water 500 mL"), setOf("health.write:water"))),
        )
    }

    @Test
    fun `several kinds of health data read as these`() {
        assertEquals(
            "Always for these",
            alwaysLabel(prompt(listOf("Steps", "Heart rate"), setOf("health.read:steps", "health.read:heart_rate"))),
        )
    }

    @Test
    fun `other capabilities are named by their grant key, in Settings' words`() {
        assertEquals(
            "Always for calendar: read events",
            alwaysLabel(prompt(listOf("Work"), setOf("calendar.read"), tool = "Calendar · read", capability = Capability.Calendar)),
        )
        assertEquals(
            "Always for location: current position",
            alwaysLabel(prompt(emptyList(), setOf("location.read"), tool = "Location · read", capability = Capability.Location)),
        )
    }

    @Test
    fun `setting an alarm says the always choice also lets Hermes cancel alarms`() {
        assertEquals(
            "Always for alarms: set and cancel",
            alwaysLabel(prompt(listOf("7:00"), setOf("alarms.manage"), tool = "Alarms · set", capability = Capability.Alarms)),
        )
        assertEquals(
            "Always for alarms: set and cancel",
            alwaysLabel(prompt(listOf("Tea"), setOf("alarms.manage"), tool = "Alarms · cancel", capability = Capability.Alarms)),
        )
    }

    @Test
    fun `a capability without grant keys falls back to its tool`() {
        assertEquals(
            "Always for contacts: look up",
            alwaysLabel(prompt(listOf("Ann"), emptySet(), tool = "Contacts · look up", capability = Capability.Contacts)),
        )
    }
}
