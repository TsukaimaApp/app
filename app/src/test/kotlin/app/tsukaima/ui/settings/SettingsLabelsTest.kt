package app.tsukaima.ui.settings

import app.tsukaima.data.api.ToolsetDto
import app.tsukaima.device.DeviceUiState
import app.tsukaima.diagnostics.CrashRecord
import app.tsukaima.domain.assist.AssistModel
import app.tsukaima.domain.chat.ToolRisk
import app.tsukaima.domain.device.Capability
import app.tsukaima.ui.chat.components.riskText
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The one-line labels Settings and the tool rows show: [crashSummary], [offlineSendLabel], [assistModelLabel],
 * [riskText] and the [settingsSummary] pages SettingsHubUiTest leaves out (Toolsets, Pairing with entries, Phone,
 * Offline above 0, Lock, Diagnostics after a crash). All pure functions, so a plain JVM test pins them.
 */
class SettingsLabelsTest {
    private fun crash(stack: String, appVersion: String = "0.8.0 (18)") =
        CrashRecord(at = 1L, thread = "main", appVersion = appVersion, android = "a", device = "d", stack = stack)

    private fun pairing(who: String) = PairingEntry(platform = "telegram", who = who, requestId = "r-$who", userId = who)

    @Test
    fun `a crash summary names the exception class and version but never the message`() {
        assertEquals(
            "IllegalStateException · version 0.8.0 (18)",
            crashSummary(crash("java.lang.IllegalStateException: secret msg\n\tat x")),
        )
    }

    @Test
    fun `a crash summary drops the version when the app version is empty`() {
        assertEquals("IllegalStateException", crashSummary(crash("java.lang.IllegalStateException: secret msg", appVersion = "")))
    }

    @Test
    fun `an empty stack is summarised as an unknown error`() {
        assertEquals("Unknown error · version 0.8.0 (18)", crashSummary(crash("")))
        assertEquals("Unknown error", crashSummary(crash("", appVersion = "")))
    }

    @Test
    fun `a nested class keeps its dollar sign in the crash summary`() {
        assertEquals("Foo\$Bar", crashSummary(crash("app.tsukaima.Foo\$Bar: x", appVersion = "")))
    }

    @Test
    fun `offline send waits read as never, minutes or hours`() {
        assertEquals("Never", offlineSendLabel(0))
        assertEquals("1 minute", offlineSendLabel(1))
        assertEquals("30 minutes", offlineSendLabel(30))
        assertEquals("1 hour", offlineSendLabel(60))
        assertEquals("2 hours", offlineSendLabel(120))
    }

    @Test
    fun `the assistant model row names the picked model or says it follows new chats`() {
        assertEquals("Same as new chats", assistModelLabel(null))
        assertEquals("kimi-k3", assistModelLabel(AssistModel("kimi-k3", "moonshot")))
    }

    @Test
    fun `the toolsets summary counts the switched-on toolsets`() {
        val s = SettingsUiState(toolsets = listOf(ToolsetDto("web", enabled = true), ToolsetDto("x", enabled = false)))
        assertEquals("1 of 2 on", settingsSummary(SettingsPage.Toolsets, s))
        assertEquals("Loads once you are signed in", settingsSummary(SettingsPage.Toolsets, SettingsUiState()))
    }

    @Test
    fun `the pairing summary puts waiting requests before paired accounts`() {
        val approved = listOf(pairing("ada"))
        assertEquals(
            "2 waiting for approval",
            settingsSummary(SettingsPage.Pairing, SettingsUiState(pendingPairing = listOf(pairing("bob"), pairing("eve")), approvedPairing = approved)),
        )
        assertEquals("1 paired", settingsSummary(SettingsPage.Pairing, SettingsUiState(approvedPairing = approved)))
    }

    @Test
    fun `the phone summary is off or lists the capabilities in their own order`() {
        assertEquals("Off", settingsSummary(SettingsPage.Phone, SettingsUiState()))
        val s = SettingsUiState(phone = DeviceUiState(enabled = setOf(Capability.Contacts, Capability.Health)))
        assertEquals("Health, Contacts", settingsSummary(SettingsPage.Phone, s))
    }

    @Test
    fun `the offline summary says how long a draft waits before it is sent`() {
        assertEquals("Send within 1 hour", settingsSummary(SettingsPage.Offline, SettingsUiState(offlineSendMinutes = 60)))
        assertEquals("Send within 10 minutes", settingsSummary(SettingsPage.Offline, SettingsUiState(offlineSendMinutes = 10)))
    }

    @Test
    fun `the lock summary says off or when the app locks`() {
        assertEquals("Off", settingsSummary(SettingsPage.Lock, SettingsUiState(appLock = false)))
        assertEquals("On · locks after 5 minutes", settingsSummary(SettingsPage.Lock, SettingsUiState(appLock = true, appLockAfterSeconds = 300)))
    }

    @Test
    fun `the diagnostics summary warns after a crash`() {
        assertEquals("The app crashed last time", settingsSummary(SettingsPage.Diagnostics, SettingsUiState(lastCrash = crash("x"))))
    }

    @Test
    fun `a flagged output lists its risk level, findings and redaction`() {
        assertEquals(
            "Output flagged: high risk · prompt injection · redacted",
            riskText(ToolRisk("high", listOf("prompt_injection"), redacted = true)),
        )
        assertEquals("Output flagged: low risk", riskText(ToolRisk("low", emptyList(), redacted = false)))
    }
}
