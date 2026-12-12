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
import org.junit.Test
import java.net.ProtocolException

/**
 * How [GatewayClient] backs off after an ordinary drop today, which the D21 work (a slower backoff after Hermes refused
 * the socket: HTTP 403 on the upgrade, close 4513) must keep for every other drop:
 *
 * - A failed upgrade (HTTP 500), a server close (1011) and the client's own heartbeat close (4000) all wait 1 s, 2 s,
 *   5 s, then 10 s between attempts, and stay at 10 s however long the outage lasts.
 * - A socket that said `gateway.ready` starts the next outage at 1 s again.
 * - [GatewayClient.connect] while the client is Reconnecting is a no-op: no attempt starts early and the backoff does
 *   not start over.
 *
 * The client runs on virtual time ([StandardTestDispatcher]) with the constructor's own backoff (not passed here), and
 * its OkHttp client is a fake that plays one scripted socket per attempt, so no real socket or clock is involved. An
 * attempt is the ticket fetch that starts it. Deliberately not pinned: 403 and 4513 (D21 changes them), the log lines,
 * and anything about requests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientBackoffBaselineTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))

    /** Virtual time of every ticket fetch: one per connection attempt. */
    private val attempts = mutableListOf<Long>()

    /** Virtual time and code of every close the client sent on a socket. */
    private val closes = mutableListOf<Pair<Long, Int>>()

    private val gateways = mutableListOf<GatewayClient>()

    /** What the server does with one attempt's socket, once the client asked for it. */
    private enum class Play {
        /** The upgrade is answered HTTP 500 (OkHttp's onFailure with the response). */
        Http500,

        /** The socket opens, then the server closes it with 1011 before any `gateway.ready`. */
        Close1011,

        /** The socket opens and the server never says anything: the client's heartbeat gives up. */
        Silent,

        /** The socket opens and the server answers `client.capabilities` with `gateway.ready`. */
        Ready,
    }

    /** One socket of the fake: records the client's closes, answers capabilities with ready when asked to. */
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
        override fun close(code: Int, reason: String?): Boolean {
            closes += scheduler.currentTime to code
            return true
        }
        override fun cancel() = Unit

        /** The server closes this socket (OkHttp reports it as onClosing). */
        fun serverClose(code: Int) = listener.onClosing(this, code, "")
    }

    /** An OkHttp client whose every websocket plays the next entry of [script] (the last one repeats). */
    private inner class FakeOkHttp(private val script: List<Play>) : OkHttpClient() {
        val sockets = mutableListOf<FakeSocket>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val play = script[sockets.size.coerceAtMost(script.lastIndex)]
            val socket = FakeSocket(request, listener, ready = play == Play.Ready)
            sockets += socket
            when (play) {
                Play.Http500 -> listener.onFailure(
                    socket, ProtocolException("Expected HTTP 101 response but was '500 Server Error'"), response(request, 500, "Server Error"),
                )
                Play.Close1011 -> {
                    listener.onOpen(socket, response(request, 101, "Switching Protocols"))
                    socket.serverClose(1011)
                }
                Play.Silent, Play.Ready -> listener.onOpen(socket, response(request, 101, "Switching Protocols"))
            }
            return socket
        }
    }

    private fun response(request: Request, code: Int, message: String) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message(message).build()

    /** A client with the constructor's own backoff, on virtual time. */
    private fun gateway(okHttp: OkHttpClient) = GatewayClient(
        client = okHttp,
        baseUrl = { "http://hermes.test:9119" },
        ticket = {
            attempts += scheduler.currentTime
            "tk"
        },
        scope = scope,
        clock = { scheduler.currentTime },
        heartbeatMs = HEARTBEAT_MS,
        deadlineMs = DEADLINE_MS,
        cleartextAllowed = { true },
    ).also { gateways += it }

    /** Moves virtual time to [t] (absolute) and runs everything due by then, [t] included. */
    private fun at(t: Long) {
        scheduler.advanceTimeBy(t - scheduler.currentTime)
        scheduler.runCurrent()
    }

    private fun gaps(times: List<Long>) = times.zipWithNext { a, b -> b - a }

    @After
    fun tearDown() {
        gateways.forEach { it.disconnect() }
        scheduler.runCurrent()
        scope.cancel()
    }

    @Test
    fun aFailedUpgradeWithHttp500BacksOffOneTwoFiveThenTenSecondsAndStaysAtTen() {
        val gw = gateway(FakeOkHttp(listOf(Play.Http500)))
        gw.connect()
        scheduler.runCurrent()
        assertEquals("the first attempt goes at once", listOf(0L), attempts)
        assertEquals(ConnectionState.Reconnecting, gw.state.value)

        at(48_000)

        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L, 18_000L, 28_000L, 38_000L, 48_000L), attempts)
        assertEquals(ConnectionState.Reconnecting, gw.state.value)
    }

    @Test
    fun aServerCloseWith1011BacksOffOneTwoFiveThenTenSecondsAndStaysAtTen() {
        val gw = gateway(FakeOkHttp(listOf(Play.Close1011)))
        gw.connect()
        at(48_000)

        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 10_000L, 10_000L, 10_000L), gaps(attempts))
        assertEquals(ConnectionState.Reconnecting, gw.state.value)
    }

    @Test
    fun aHeartbeatTimeoutClosesWith4000AndBacksOffOneTwoFiveThenTenSecondsAndStaysAtTen() {
        val gw = gateway(FakeOkHttp(listOf(Play.Silent)))
        gw.connect()
        // Every socket opens and stays silent: each is closed DEADLINE_MS after it opened, then the wait follows.
        at(7 * DEADLINE_MS + 40_000)

        val heartbeatCloses = closes.filter { it.second == HEARTBEAT_CLOSE }.map { it.first }
        assertEquals(
            "each silent socket is closed with 4000 once the deadline passed",
            attempts.take(heartbeatCloses.size).map { it + DEADLINE_MS },
            heartbeatCloses,
        )
        val waits = heartbeatCloses.zip(attempts.drop(1)) { closed, next -> next - closed }
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 10_000L, 10_000L), waits.take(6))
        assertEquals(ConnectionState.Reconnecting, gw.state.value)
    }

    @Test
    fun aSocketThatSaidReadyStartsTheNextOutageAtOneSecondAgain() {
        // Three failed upgrades (waits 1 s, 2 s, 5 s), then a socket that says ready, then failed upgrades again.
        val okHttp = FakeOkHttp(listOf(Play.Http500, Play.Http500, Play.Http500, Play.Ready, Play.Http500))
        val gw = gateway(okHttp)
        gw.connect()
        at(8_000)
        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L), attempts)
        assertEquals(ConnectionState.Connected, gw.state.value)

        at(20_000)
        okHttp.sockets.last().serverClose(1011)
        scheduler.runCurrent()
        assertEquals(ConnectionState.Reconnecting, gw.state.value)
        at(23_000)

        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L, 21_000L, 23_000L), attempts)
    }

    @Test
    fun connectWhileReconnectingNeitherStartsAnAttemptEarlyNorStartsTheBackoffOver() {
        val gw = gateway(FakeOkHttp(listOf(Play.Http500)))
        gw.connect()
        scheduler.runCurrent()
        assertEquals(ConnectionState.Reconnecting, gw.state.value)

        gw.connect()
        scheduler.runCurrent()
        at(999)
        assertEquals("no attempt before the 1 s wait is over", listOf(0L), attempts)

        at(8_000)
        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L), attempts)

        // Deep into the outage (the next wait is 10 s): connect() again changes nothing.
        at(12_000)
        gw.connect()
        scheduler.runCurrent()
        at(17_999)
        assertEquals("no attempt before the 10 s wait is over", listOf(0L, 1_000L, 3_000L, 8_000L), attempts)
        at(18_000)
        at(28_000)
        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L, 18_000L, 28_000L), attempts)
        assertEquals(ConnectionState.Reconnecting, gw.state.value)
    }

    private companion object {
        const val HEARTBEAT_MS = 15_000L
        const val DEADLINE_MS = 45_000L
        const val HEARTBEAT_CLOSE = 4000
        const val READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":1}}}"""
    }
}
