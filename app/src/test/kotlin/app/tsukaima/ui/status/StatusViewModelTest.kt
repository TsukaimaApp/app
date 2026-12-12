package app.tsukaima.ui.status

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import app.tsukaima.data.HermesState
import app.tsukaima.data.api.DiskDto
import app.tsukaima.data.api.PairingDto
import app.tsukaima.data.api.SessionDto
import app.tsukaima.data.api.StatusDto
import app.tsukaima.data.api.SystemStatsDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatusViewModelTest {
    private val gib = 1024L * 1024 * 1024

    private fun running() = StatusDto(
        version = "0.22.2",
        gatewayRunning = true,
        gatewayState = "running",
        gatewayPlatforms = mapOf("telegram" to JsonPrimitive("connected"), "discord" to JsonPrimitive("connected")),
        activeSessions = 3,
        disk = DiskDto(totalMb = 100_000.0, freeMb = 90_000.0, usedPercent = 10.0),
    )

    private fun stopped() = running().copy(gatewayRunning = false, gatewayState = "stopped", gatewayPlatforms = emptyMap())

    private val stats = SystemStatsDto(
        hostname = "hermes-box",
        memory = JsonObject(mapOf("total" to JsonPrimitive(8 * gib), "available" to JsonPrimitive((6.8 * gib).toLong()))),
    )

    private class FakeSource(initial: HermesState) : StatusSource {
        override val hermes = MutableStateFlow(initial)
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val signInExpired = MutableStateFlow(false)
        var statusCalls = 0
        var flipOnCall = Int.MAX_VALUE
        var flipTo: StatusDto? = null
        var stats: SystemStatsDto? = null
        var sessions: List<SessionDto> = emptyList()
        var pairing = PairingDto()
        val actions = mutableListOf<String>()

        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var onRefresh: (Int) -> Unit = {}

        override suspend fun refreshNow() {
            statusCalls++
            onRefresh(statusCalls)
            gate?.await()
            if (statusCalls >= flipOnCall) hermes.value = hermes.value.copy(status = flipTo)
        }
        override suspend fun systemStats() = stats?.let { Result.success(it) } ?: Result.failure(IllegalStateException())
        var sessionsFail = false
        var cached: List<SessionDto> = emptyList()
        override suspend fun sessions(limit: Int) =
            if (sessionsFail) Result.failure(IllegalStateException("offline")) else Result.success(sessions)
        override suspend fun cachedSessions() = cached
        override suspend fun pairing() = Result.success(pairing)
        var pairingResult: Result<Unit> = Result.success(Unit)
        override var serverUrl = ""
        override suspend fun approvePairing(platform: String, requestId: String) = pairingResult.also { actions += "approve $platform $requestId" }
        override suspend fun revokePairing(platform: String, userId: String) = Result.success(Unit).also { actions += "revoke $platform $userId" }
        var actionResult: Result<Unit> = Result.success(Unit)
        override suspend fun gatewayStart() = actionResult.also { actions += "start" }
        override suspend fun gatewayStop() = Result.success(Unit).also { actions += "stop" }
        override suspend fun gatewayRestart() = Result.success(Unit).also { actions += "restart" }
    }

    private val created = mutableListOf<StatusViewModel>()

    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() {
        created.forEach { it.viewModelScope.cancel() } // nothing may outlive the test and touch Main after resetMain
        Dispatchers.resetMain()
    }

    private val toasts = mutableListOf<String>()

    private fun vm(src: StatusSource, now: Long = 0L) =
        StatusViewModel(src, clock = { now }, pollMs = 1_000, toast = { toasts += it }).also { created += it }

    @Test
    fun factsShowDangerWhenStopped() = runTest {
        val src = FakeSource(HermesState(status = stopped(), lastSeenAt = 0L)).apply { stats = this@StatusViewModelTest.stats }
        val vm = vm(src)
        advanceUntilIdle()
        val gateway = vm.state.value.facts()[1]
        assertEquals("Gateway stopped", gateway.title)
        assertTrue(gateway.danger)

        src.hermes.value = HermesState(status = running(), lastSeenAt = 0L)
        advanceUntilIdle()
        val facts = vm.state.value.facts()
        assertEquals("Hermes 0.22.2", facts[0].title)
        assertEquals("hermes-box", facts[0].subtitle)
        assertEquals("Gateway running", facts[1].title)
        assertFalse(facts[1].danger)
        assertEquals("Telegram · Discord", facts[1].subtitle)
        assertEquals("3 active sessions", facts[3].title)
        assertEquals("Memory 1.2 / 8.0 GB", facts[4].title)
        assertEquals("Disk 10% used", facts[4].subtitle)
    }

    @Test
    fun gatewayActionFailureToastsDetail() = runTest {
        val src = FakeSource(HermesState(status = stopped(), lastSeenAt = 0L)).apply {
            actionResult = Result.failure(
                app.tsukaima.data.api.ApiException.fromResponse(409, """{"detail":"Gateway is already starting"}"""),
            )
        }
        val vm = vm(src)
        advanceUntilIdle()
        val polls = src.statusCalls
        vm.startGateway()
        advanceUntilIdle()
        assertEquals(listOf("Couldn’t start the gateway: Gateway is already starting"), toasts)
        assertEquals("no polling after a refused action", polls, src.statusCalls)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun stopGatewayPollsUntilStopped() = runTest {
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L)).apply { flipTo = stopped() }
        val vm = vm(src)
        advanceUntilIdle()
        val before = src.statusCalls
        src.flipOnCall = before + 3 // the 3rd status poll after the stop call sees "stopped"
        vm.stopGateway()
        advanceUntilIdle()
        assertEquals(listOf("stop"), src.actions)
        assertEquals(3, src.statusCalls - before)
        assertFalse(vm.state.value.busy)
        assertEquals("stopped", vm.state.value.hermes.status?.gatewayState)
    }

    @Test
    fun offlineUsesLastKnownStatus() = runTest {
        val src = FakeSource(HermesState(reachable = false, status = running(), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        assertTrue(vm.state.value.offline)
        assertEquals("Gateway running", vm.state.value.facts()[1].title)
    }

    @Test
    fun lastKnownMinutesLabel() = runTest {
        val now = 100 * 60_000L
        val src = FakeSource(HermesState(reachable = false, status = running(), lastSeenAt = now - 14 * 60_000L))
        val vm = vm(src, now)
        advanceUntilIdle()
        assertEquals("Last known · 14 min ago", vm.lastKnownLabel())

        src.hermes.value = HermesState(reachable = false, status = running(), lastSeenAt = null)
        advanceUntilIdle()
        assertEquals("Last known", vm.lastKnownLabel())
        assertNull(vm.state.value.confirm)
    }

    @Test
    fun `an expired sign-in shows until it is renewed, and the renewal reloads the screen once`() = runTest {
        // D8: the Status section says "Sign in again to see status." while this holds.
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L)).apply { stats = this@StatusViewModelTest.stats }
        val vm = vm(src)
        advanceUntilIdle()
        assertFalse(vm.state.value.signInExpired)
        val calls = src.statusCalls

        src.signInExpired.value = true
        advanceUntilIdle()
        assertTrue(vm.state.value.signInExpired)
        assertEquals("the expiry itself reloads nothing", calls, src.statusCalls)
        assertEquals("the facts are kept for after the renewal", 5, vm.state.value.facts().size)

        src.signInExpired.value = false
        advanceUntilIdle()
        assertFalse(vm.state.value.signInExpired)
        assertEquals("what was refused loads again", calls + 1, src.statusCalls)
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun `a sign-in renewed while a refresh is in flight loads once more when it ends`() = runTest {
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L))
        src.signInExpired.value = true
        val vm = vm(src)
        advanceUntilIdle()
        assertTrue(vm.state.value.signInExpired)
        val calls = src.statusCalls

        val gate = CompletableDeferred<Unit>()
        src.gate = gate
        vm.refresh()
        runCurrent()
        src.signInExpired.value = false
        runCurrent()
        assertEquals("not a second refresh in parallel", calls + 1, src.statusCalls)
        src.gate = null
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("one more pass after the one in flight", calls + 2, src.statusCalls)
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun aRestartIsNotSettledByTheHeartbeatAlone() = runTest {
        // sm-b26: gateway_updated_at moves every few seconds while the old gateway still runs, so it settled a
        // restart before the gateway went down. Same pid and never down: the restart runs out of polls instead.
        val src = FakeSource(HermesState(status = running().copy(gatewayUpdatedAt = "t0", gatewayPid = 41), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        val before = src.statusCalls
        src.onRefresh = { n ->
            // n == before + 1 is the pid read at tap time; before + 4 is the third poll.
            if (n == before + 4) src.hermes.value = HermesState(status = running().copy(gatewayUpdatedAt = "t1", gatewayPid = 41), lastSeenAt = 0L)
        }
        vm.restartGateway()
        repeat(5) { advanceTimeBy(1_001) } // polls 1 to 5: still "running", the heartbeat moved on poll 3
        runCurrent()
        assertTrue("a heartbeat alone does not end the restart", vm.state.value.busy)
        advanceUntilIdle()
        assertEquals("the pid read at tap time and all 10 polls", 11, src.statusCalls - before)
        assertFalse(vm.state.value.busy)
        assertEquals(listOf("restart"), src.actions)
        assertTrue("running out of polls is silent", toasts.isEmpty())
    }

    @Test
    fun aRestartSettlesWhenTheGatewayRunsUnderANewPidReadAgainstTheFreshPidAtTapTime() = runTest {
        val src = FakeSource(HermesState(status = running().copy(gatewayPid = 40), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        val before = src.statusCalls
        src.onRefresh = { n ->
            when (n) {
                // The cached pid 40 is stale; the read at tap time says 41.
                before + 1 -> src.hermes.value = HermesState(status = running().copy(gatewayPid = 41), lastSeenAt = 0L)
                // The second poll sees the new process, never having seen it down.
                before + 3 -> src.hermes.value = HermesState(status = running().copy(gatewayPid = 42), lastSeenAt = 0L)
            }
        }
        vm.restartGateway()
        advanceUntilIdle()
        assertEquals("the pid read and two polls", 3, src.statusCalls - before)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun aRestartWithNoPidAndNoUpdatedAtSettlesOnceTheGatewayWentDownAndCameBack() = runTest {
        // sm-b27: with neither field the old check compared null with null and polled to the end every time.
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        val before = src.statusCalls
        src.onRefresh = { n ->
            when (n) {
                before + 2 -> src.hermes.value = HermesState(status = stopped(), lastSeenAt = 0L)
                before + 3 -> src.hermes.value = HermesState(status = running(), lastSeenAt = 0L)
            }
        }
        vm.restartGateway()
        advanceUntilIdle()
        assertEquals("the pid read, down on poll 1, running on poll 2", 3, src.statusCalls - before)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun anUnreachablePollDuringARestartDoesNotCountAsTheGatewayGoingDown() = runTest {
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        val before = src.statusCalls
        src.onRefresh = { n ->
            // Poll 1 fails over a stale cached "stopped" (an earlier read); it says nothing about this restart.
            if (n == before + 2) src.hermes.value = HermesState(reachable = false, status = stopped(), lastSeenAt = 0L)
            if (n == before + 3) src.hermes.value = HermesState(status = running(), lastSeenAt = 0L)
        }
        vm.restartGateway()
        advanceUntilIdle()
        assertEquals("no down seen, no pid: all 10 polls", 11, src.statusCalls - before)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun refreshIgnoredWhileInFlight() = runTest {
        val src = FakeSource(HermesState(status = running())).apply { gate = CompletableDeferred() }
        val vm = vm(src)
        runCurrent()
        assertTrue(vm.state.value.refreshing)
        vm.refresh()
        vm.refresh()
        runCurrent()
        assertEquals(1, src.statusCalls)
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.state.value.refreshing)
        vm.refresh()
        advanceUntilIdle()
        assertEquals(2, src.statusCalls)
    }

    @Test
    fun aPlatformsChangedDuringARefreshRunsItOnceMoreWhenItEnds() = runTest {
        // sm-b28: the tick was dropped, so the card kept the platforms from before the change.
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L)).apply { gate = CompletableDeferred() }
        val vm = vm(src)
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.map { it.refreshing }.distinctUntilChanged().collect { seen += it }
        }
        vm.setVisible(true)
        runCurrent()
        assertEquals("the first refresh waits at the gate", 1, src.statusCalls)
        src.changes.emit(Unit)
        advanceTimeBy(1_001)
        runCurrent()
        src.changes.emit(Unit)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals("both ticks wait for the refresh in flight", 1, src.statusCalls)
        val refreshingDuringRerun = mutableListOf<Boolean>()
        src.onRefresh = { refreshingDuringRerun += vm.state.value.refreshing }
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("two ticks in one flight give exactly one more pass", 2, src.statusCalls)
        assertEquals(listOf(true), refreshingDuringRerun)
        assertEquals("refreshing stays true across the rerun", listOf(true, false), seen)
    }

    @Test
    fun platformsChangedRefreshesWhileVisibleDebounced() = runTest {
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        val initial = src.statusCalls

        src.changes.emit(Unit)
        advanceUntilIdle()
        assertEquals("not on screen: ignored", initial, src.statusCalls)

        vm.setVisible(true)
        runCurrent()
        src.changes.emit(Unit)
        advanceTimeBy(400)
        src.changes.emit(Unit)
        advanceTimeBy(999)
        runCurrent()
        assertEquals("debounced", initial, src.statusCalls)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(initial + 1, src.statusCalls)

        vm.setVisible(false)
        runCurrent()
        src.changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(initial + 1, src.statusCalls)
    }

    @Test
    fun pairingApproveIsToastedAndADoubleTapSendsOnce() = runTest {
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L))
        val vm = vm(src)
        advanceUntilIdle()
        val entry = app.tsukaima.ui.settings.PairingEntry("telegram", "alice", "req-1", "42")
        vm.approvePairing(entry)
        vm.approvePairing(entry) // the second tap of a double tap
        advanceUntilIdle()
        assertEquals(listOf("approve telegram req-1"), src.actions)
        assertEquals(listOf("Approved alice"), toasts)

        src.pairingResult = Result.failure(java.io.IOException("boom"))
        vm.approvePairing(entry) // the guard is released once the first call finished
        advanceUntilIdle()
        assertEquals(2, src.actions.size)
        assertEquals("Couldn’t approve alice", toasts.last())

        vm.revokePairing(entry)
        vm.revokePairing(entry)
        advanceUntilIdle()
        assertEquals("revoke telegram 42", src.actions.last())
        assertEquals(3, src.actions.size)
        assertEquals("Revoked alice", toasts.last())
    }

    @Test
    fun offlineCaptionNamesTheHost() = runTest {
        val src = FakeSource(HermesState(reachable = false)).apply { serverUrl = "http://100.64.1.2:9119" }
        val vm = vm(src)
        advanceUntilIdle()
        assertTrue(vm.state.value.offlineCaption, vm.state.value.offlineCaption.startsWith("Hermes at 100.64.1.2:9119 didn’t answer."))
        assertTrue(StatusUiState().offlineCaption.startsWith("Hermes didn’t answer."))
    }

    @Test
    fun offlineAtColdStartFallsBackToTheNewestCachedChat() = runTest {
        val src = FakeSource(HermesState(reachable = false)).apply {
            sessionsFail = true
            cached = listOf(
                SessionDto(id = "gone", archived = true),
                SessionDto(id = "cron_daily_1", source = app.tsukaima.data.api.CRON_SOURCE),
                SessionDto(id = "kept"),
            )
        }
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals("kept", vm.state.value.lastSession?.id)
    }

    @Test
    fun cachedChatsAreNotConsultedWhenTheServerAnswers() = runTest {
        val src = FakeSource(HermesState(status = running(), lastSeenAt = 0L)).apply {
            sessions = listOf(SessionDto(id = "live"))
            cached = listOf(SessionDto(id = "kept"))
        }
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals("live", vm.state.value.lastSession?.id)
    }

    @Test
    fun stoppingPlatformsJoinWithCommasAndAnd() {
        fun with(vararg names: String) = StatusUiState(
            hermes = HermesState(status = running().copy(gatewayPlatforms = names.associateWith { JsonPrimitive("connected") })),
        ).stoppingPlatforms
        assertEquals("Messaging platforms", with())
        assertEquals("Telegram", with("telegram"))
        assertEquals("Telegram and Discord", with("telegram", "discord"))
        assertEquals("Telegram, Discord and Slack", with("telegram", "discord", "slack"))
    }
}
