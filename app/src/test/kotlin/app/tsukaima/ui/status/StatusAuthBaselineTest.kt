package app.tsukaima.ui.status

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import app.tsukaima.data.HermesState
import app.tsukaima.data.api.AuthException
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

/**
 * Baseline for the Status home after the sign-in expired ([AuthException] on every Hermes call), pinned before the
 * 'Sign in again to see status.' state (D8, from r1-states-14) is added.
 *
 * The fake follows what [app.tsukaima.data.ConnectionManager.refreshNow] publishes for a 401 status poll: the server
 * answered, so Hermes stays reachable with `lastSeenAt` moved on, and the last known status is kept (none at a cold
 * start). Today [StatusViewModel] does not know about the auth failure at all:
 *
 * - at a cold start the Status section is empty: not offline (no offline card), no status, not refreshing (so no
 *   skeleton rows), no facts, no stats, no pairing, and no toast;
 * - a failed sessions call (an [AuthException] like any other failure) still offers the newest cached chat;
 * - after a good load, a refresh that fails with [AuthException] keeps every earlier value, so the screen shows the
 *   old status as if current;
 * - Retry ([StatusViewModel.refresh]) asks every call again, with nothing in the state saying why it is empty.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StatusAuthBaselineTest {
    private fun running() = StatusDto(
        version = "1.0.0",
        gatewayRunning = true,
        gatewayState = "running",
        gatewayPlatforms = mapOf("telegram" to JsonPrimitive("connected")),
        activeSessions = 2,
    )

    private val stats = SystemStatsDto(
        hostname = "hermes-box",
        memory = JsonObject(mapOf("total" to JsonPrimitive(8L * 1024 * 1024 * 1024), "available" to JsonPrimitive(4L * 1024 * 1024 * 1024))),
    )

    private val pending = PairingDto(
        pending = listOf(
            JsonObject(
                mapOf(
                    "platform" to JsonPrimitive("telegram"),
                    "user_id" to JsonPrimitive("42"),
                    "user_name" to JsonPrimitive("alice"),
                    "request_id" to JsonPrimitive("req-1"),
                ),
            ),
        ),
    )

    /** A Hermes whose sign-in can be made to expire ([expired]): then every call fails with [AuthException]. */
    private inner class FakeSource(initial: HermesState = HermesState()) : StatusSource {
        override val hermes = MutableStateFlow(initial)
        var expired = true
        var clock = 1_000L
        var goodStatus: StatusDto = running()
        var cached: List<SessionDto> = emptyList()
        var refreshes = 0
        var statsCalls = 0
        var sessionsCalls = 0
        var pairingCalls = 0

        override suspend fun refreshNow() {
            refreshes++
            val prev = hermes.value
            hermes.value = if (expired) {
                // ConnectionManager: "The server answered; the credentials are the problem."
                prev.copy(reachable = true, lastSeenAt = clock++)
            } else {
                HermesState(reachable = true, status = goodStatus, lastSeenAt = clock++)
            }
        }

        override suspend fun systemStats(): Result<SystemStatsDto> {
            statsCalls++
            return if (expired) Result.failure(AuthException()) else Result.success(stats)
        }

        override suspend fun sessions(limit: Int): Result<List<SessionDto>> {
            sessionsCalls++
            return if (expired) Result.failure(AuthException()) else Result.success(listOf(SessionDto(id = "live")))
        }

        override suspend fun cachedSessions() = cached

        override suspend fun pairing(): Result<PairingDto> {
            pairingCalls++
            return if (expired) Result.failure(AuthException()) else Result.success(pending)
        }

        override suspend fun approvePairing(platform: String, requestId: String) = Result.success(Unit)
        override suspend fun revokePairing(platform: String, userId: String) = Result.success(Unit)
        override suspend fun gatewayStart() = Result.success(Unit)
        override suspend fun gatewayStop() = Result.success(Unit)
        override suspend fun gatewayRestart() = Result.success(Unit)
    }

    private val created = mutableListOf<StatusViewModel>()
    private val toasts = mutableListOf<String>()

    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() {
        created.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun vm(src: StatusSource) = StatusViewModel(src, clock = { 0L }, toast = { toasts += it }).also { created += it }

    @Test
    fun `an expired sign-in at a cold start leaves an empty status section that is neither offline nor loading`() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(1, src.refreshes)
        assertTrue("the server answered the poll", s.hermes.reachable)
        assertFalse("so no offline card", s.offline)
        assertNull(s.hermes.status)
        assertFalse("so no skeleton rows either", s.refreshing)
        assertTrue(s.facts().isEmpty())
        assertNull(s.stats)
        assertNull(s.pairing)
        assertNull(s.pendingPairing)
        assertNull(s.lastSession)
        assertFalse(s.busy)
        assertFalse("not running: no gateway buttons", s.running)
        assertTrue("nothing says the sign-in expired", toasts.isEmpty())
    }

    @Test
    fun `an expired sign-in at a cold start still offers the newest cached chat`() = runTest {
        val src = FakeSource().apply {
            cached = listOf(SessionDto(id = "gone", archived = true), SessionDto(id = "kept"), SessionDto(id = "older"))
        }
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals("kept", vm.state.value.lastSession?.id)
        assertTrue(vm.state.value.facts().isEmpty())
    }

    @Test
    fun `a sign-in that expires after a good load keeps showing every earlier value`() = runTest {
        val src = FakeSource().apply { expired = false }
        val vm = vm(src)
        advanceUntilIdle()
        val good = vm.state.value
        assertEquals(5, good.facts().size)
        assertEquals("live", good.lastSession?.id)
        assertEquals("alice", good.pendingPairing?.who)

        src.expired = true
        vm.refresh()
        advanceUntilIdle()
        val after = vm.state.value
        assertEquals(2, src.refreshes)
        assertFalse(after.offline)
        assertFalse(after.refreshing)
        assertEquals("the last known status stays, shown as current", good.hermes.status, after.hermes.status)
        assertEquals(good.facts(), after.facts())
        assertEquals(stats, after.stats)
        assertEquals("live", after.lastSession?.id)
        assertEquals("alice", after.pendingPairing?.who)
        assertTrue(toasts.isEmpty())
    }

    @Test
    fun `retry while the sign-in is expired asks every call again and changes nothing`() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        val before = vm.state.value

        vm.refresh()
        advanceUntilIdle()
        assertEquals(2, src.refreshes)
        assertEquals(2, src.statsCalls)
        assertEquals(2, src.sessionsCalls)
        assertEquals(2, src.pairingCalls)
        val after = vm.state.value
        // Only lastSeenAt moved: the poll was answered again.
        assertEquals(before.copy(hermes = before.hermes.copy(lastSeenAt = after.hermes.lastSeenAt)), after)
        assertTrue(after.facts().isEmpty())
        assertTrue(toasts.isEmpty())
    }
}
