package app.tsukaima.data.gateway

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ProtocolException

/**
 * D21: when Hermes refuses the chat socket (HTTP 403 on the upgrade, or close 4513), [GatewayClient.refused] says so
 * and the next attempt waits the constructor's refused backoff instead of 1 s, 2 s, 5 s, 10 s: 30 s, 1 min, 2 min, then
 * 5 min for each further refusal in a row. The wait
 * ends early only through [GatewayClient.retryNow] (foreground, sign-in) or [GatewayClient.disconnect] (a URL or
 * credentials change); [GatewayClient.connect], which the poll loop calls every round, changes nothing.
 *
 * Same harness as [GatewayClientBackoffBaselineTest]: virtual time, and an OkHttp fake that plays one scripted socket
 * per attempt. An attempt is the ticket fetch that starts it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientRefusalTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))

    /** Virtual time of every ticket fetch: one per connection attempt. */
    private val attempts = mutableListOf<Long>()

    private val gateways = mutableListOf<GatewayClient>()

    private enum class Play {
        /** The upgrade is answered HTTP 403. */
        Http403,

        /** The upgrade is answered HTTP 500. */
        Http500,

        /** The socket opens, then the server closes it with 4513 before any `gateway.ready`. */
        Close4513,

        /** The socket opens and the server answers `client.capabilities` with `gateway.ready`. */
        Ready,
    }

    private inner class FakeSocket(
        private val upgrade: Request,
        private val listener: WebSocketListener,
        private val ready: Boolean,
    ) : WebSocket {
        override fun request() = upgrade
        override fun queueSize() = 0L
        override fun send(text: String): Boolean {
            if (ready && "\"client.capabilities\"" in text) listener.onMessage(this, READY)
            return true
        }
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }

    /** An OkHttp client whose every websocket plays the next entry of [script] (the last one repeats). */
    private inner class FakeOkHttp(private val script: List<Play>) : OkHttpClient() {
        var count = 0

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val play = script[count.coerceAtMost(script.lastIndex)]
            count++
            val socket = FakeSocket(request, listener, ready = play == Play.Ready)
            when (play) {
                Play.Http403 -> listener.onFailure(
                    socket, ProtocolException("Expected HTTP 101 response but was '403 Forbidden'"), response(request, 403, "Forbidden"),
                )
                Play.Http500 -> listener.onFailure(
                    socket, ProtocolException("Expected HTTP 101 response but was '500 Server Error'"), response(request, 500, "Server Error"),
                )
                Play.Close4513 -> {
                    listener.onOpen(socket, response(request, 101, "Switching Protocols"))
                    listener.onClosing(socket, 4513, "")
                }
                Play.Ready -> listener.onOpen(socket, response(request, 101, "Switching Protocols"))
            }
            return socket
        }
    }

    private fun response(request: Request, code: Int, message: String) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message(message).build()

    /** A client with the constructor's own backoffs, on virtual time. */
    private fun gateway(script: List<Play>) = GatewayClient(
        client = FakeOkHttp(script),
        baseUrl = { "http://hermes.test:9119" },
        ticket = {
            attempts += scheduler.currentTime
            "tk"
        },
        scope = scope,
        clock = { scheduler.currentTime },
        cleartextAllowed = { true },
    ).also { gateways += it }

    /** Moves virtual time to [t] (absolute) and runs everything due by then, [t] included. */
    private fun at(t: Long) {
        scheduler.advanceTimeBy(t - scheduler.currentTime)
        scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        gateways.forEach { it.disconnect() }
        scheduler.runCurrent()
        scope.cancel()
    }

    @Test
    fun anUpgradeRefusedWith403SetsRefusedAndWaitsLongerAfterEachRefusalUpToFiveMinutes() {
        val gw = gateway(listOf(Play.Http403))
        gw.connect()
        scheduler.runCurrent()
        assertTrue(gw.refused.value)
        assertEquals(ConnectionState.Reconnecting, gw.state.value)

        at(FIRST_REFUSED_MS - 1)
        assertEquals("no attempt before the refused wait is over", listOf(0L), attempts)
        at(810_000)
        // Waits of 30 s, 1 min, 2 min, then 5 min, and 5 min again.
        assertEquals(listOf(0L, 30_000L, 90_000L, 210_000L, 510_000L, 810_000L), attempts)
        assertTrue(gw.refused.value)
    }

    @Test
    fun aServerCloseWith4513SetsRefusedAndWaitsTheRefusedBackoff() {
        val gw = gateway(listOf(Play.Close4513))
        gw.connect()
        scheduler.runCurrent()
        assertTrue(gw.refused.value)

        at(FIRST_REFUSED_MS)
        assertEquals(listOf(0L, FIRST_REFUSED_MS), attempts)
        assertTrue("the next socket opened, and was refused again", gw.refused.value)
    }

    @Test
    fun connectWhileRefusedNeitherStartsAnAttemptNorClearsTheFlag() {
        val gw = gateway(listOf(Play.Http403))
        gw.connect()
        scheduler.runCurrent()

        at(20_000)
        gw.connect()
        scheduler.runCurrent()

        assertEquals(listOf(0L), attempts)
        assertTrue(gw.refused.value)
    }

    @Test
    fun retryNowWhileRefusedStartsTheNextAttemptAtOnce() {
        val gw = gateway(listOf(Play.Http403, Play.Ready))
        gw.connect()
        scheduler.runCurrent()

        at(20_000)
        gw.retryNow()
        scheduler.runCurrent()

        assertEquals(listOf(0L, 20_000L), attempts)
        assertEquals(ConnectionState.Connected, gw.state.value)
        assertFalse("a socket that opened was not refused", gw.refused.value)
        // The fake never answers pings, so the heartbeat deadline drops and redials this socket every 46 s from here
        // on; none of those redials lands on the cancelled refused wait's own moment.
        at(600_000)
        assertFalse("the cancelled refused wait does not fire later", FIRST_REFUSED_MS in attempts)
    }

    @Test
    fun retryNowDuringAnOrdinaryBackoffChangesNothing() {
        val gw = gateway(listOf(Play.Http500))
        gw.connect()
        scheduler.runCurrent()
        assertFalse(gw.refused.value)

        gw.retryNow()
        scheduler.runCurrent()
        at(999)
        assertEquals("no attempt before the 1 s wait is over", listOf(0L), attempts)
        at(3_000)
        assertEquals(listOf(0L, 1_000L, 3_000L), attempts)
    }

    @Test
    fun anOrdinaryFailureAfterARefusalClearsTheFlagAndGoesBackToTheShortBackoff() {
        val gw = gateway(listOf(Play.Http403, Play.Http500))
        gw.connect()
        scheduler.runCurrent()
        at(FIRST_REFUSED_MS)
        assertFalse(gw.refused.value)
        assertEquals(listOf(0L, FIRST_REFUSED_MS), attempts)

        at(FIRST_REFUSED_MS + 10_000)
        assertTrue("the next wait is the ordinary backoff's (10 s at most)", attempts.size >= 3)
        assertTrue(attempts[2] - FIRST_REFUSED_MS <= 10_000L)
    }

    @Test
    fun disconnectClearsTheFlagAndTheNextConnectGoesAtOnce() {
        val gw = gateway(listOf(Play.Http403, Play.Ready))
        gw.connect()
        scheduler.runCurrent()
        at(20_000)

        gw.disconnect()
        scheduler.runCurrent()
        assertFalse(gw.refused.value)
        assertEquals(ConnectionState.Disconnected, gw.state.value)

        gw.connect()
        scheduler.runCurrent()
        assertEquals(listOf(0L, 20_000L), attempts)
        assertEquals(ConnectionState.Connected, gw.state.value)
    }

    private companion object {
        /** The first step of the constructor's refused backoff. */
        const val FIRST_REFUSED_MS = 30_000L
        const val READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":1}}}"""
    }
}
