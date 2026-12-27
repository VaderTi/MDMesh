package com.mdmesh.core.transport

import com.mdmesh.core.testing.protoVector
import com.mdmesh.proto.AgentCheckInRequest
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.async
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class TransportManagerTest {

    /**
     * Behaves like OkHttp 4.12's RealWebSocket: a close the server starts reaches the listener as `onClosing` only,
     * and `onClosed` follows only once the client answers with its own `close()`.
     */
    private class FakeSocket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        /** Closed or cancelled by the agent, or dead on its own (failed). */
        var cancelled = false
        var closedByAgentWith: Int? = null
        /** Hold onClosed back, as OkHttp does until the close frame is written. */
        var deferOnClosed = false
        private var serverClosing: Pair<Int, String>? = null
        override fun request() = request
        override fun queueSize() = 0L
        val sent = mutableListOf<String>()
        override fun send(text: String) = sent.add(text)
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?): Boolean {
            if (cancelled) return false
            cancelled = true
            closedByAgentWith = code
            if (!deferOnClosed) serverClosing?.let { (c, r) -> listener.onClosed(this, c, r) }
            return true
        }
        override fun cancel() { cancelled = true }

        fun open() = listener.onOpen(this, Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build())
        fun fail() { cancelled = true; listener.onFailure(this, IOException("reset"), null) }
        /** The server sends a close frame. */
        fun serverClose(code: Int, reason: String = "") {
            serverClosing = code to reason
            listener.onClosing(this, code, reason)
        }
        fun wake() = listener.onMessage(this, """{"wake":"commands"}""")
    }

    private class FakeSockets : WebSocket.Factory {
        val opened = mutableListOf<FakeSocket>()
        /** Like OkHttp when its dispatcher rejects the call: onFailure on the calling thread, before returning. */
        var failSynchronously = false
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            FakeSocket(request, listener).also {
                opened += it
                if (failSynchronously) it.fail()
            }
        val live get() = opened.filterNot { it.cancelled }
    }

    private val scope = TestScope()
    private val sockets = FakeSockets()
    private val wakes = mutableListOf<WakeSignal>()
    private val logs = mutableListOf<String>()
    private var baseUrl: () -> String = { "https://mdm.example" }
    private val checkInSucceeded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val metrics = com.mdmesh.core.store.AgentPerformance { 0L }
    private val transport = TransportManager(
        sockets = sockets,
        baseUrl = { baseUrl() },
        scope = scope,
        env = TransportManager.Env(
            clock = { scope.currentTime },
            random = Random(1), // the real jitter, seeded: tests assert bounds, not exact waits
            log = { logs += it },
        ),
        serverReachable = checkInSucceeded,
        performance = metrics,
    )

    @Test
    fun negotiatedExchangeHandlesOldServersDisconnectsAndLateReplies() {
        val vector = protoVector("wake-signal.json").getValue("exchange").jsonObject
        val pull = vector.getValue("pull").jsonObject
        val request = ProtocolJson.json.decodeFromString<AgentCheckInRequest>(pull.getValue("request").toString())
        fun exchange() = scope.async { transport.exchange("Bearer sek", request) }
        start()
        val socket = sockets.opened.single()
        socket.open()
        val legacy = exchange()
        scope.runCurrent()
        assertTrue(legacy.isCompleted)
        assertTrue(socket.sent.isEmpty())
        fun receive(key: String) = socket.listener.onMessage(socket, vector.getValue(key).toString())
        receive("hello")
        val first = exchange()
        scope.runCurrent()
        assertEquals(pull, ProtocolJson.json.parseToJsonElement(socket.sent.single()))
        receive("reply")
        scope.runCurrent()
        val delivered = requireNotNull(first.getCompleted()?.data)
        assertEquals("device.lock", delivered.commands.single().type)
        assertFalse(transport.receipt(delivered.copy()))
        assertTrue(transport.receipt(delivered))
        assertEquals(vector.getValue("receipt").jsonPrimitive.content, socket.sent.last())
        val second = exchange()
        scope.runCurrent()
        receive("reply")
        scope.runCurrent()
        assertFalse(second.isCompleted)
        socket.fail()
        scope.runCurrent()
        assertEquals(null, second.getCompleted())
    }

    @Test
    fun configProgressUsesASeparateExchangeDuringInstallation() {
        val vector = protoVector("wake-signal.json").getValue("exchange").jsonObject
        val frame = vector.getValue("progress").jsonObject
        val request = ProtocolJson.json.decodeFromString<AgentCheckInRequest>(frame.getValue("request").toString())
        start()
        val socket = sockets.opened.single()
        socket.open()
        socket.listener.onMessage(socket, vector.getValue("hello").toString())
        val progress = scope.async { transport.exchange("Bearer sek", request, progress = true) }
        scope.runCurrent()
        assertEquals(frame, ProtocolJson.json.parseToJsonElement(socket.sent.single()))
        socket.listener.onMessage(socket, """{"sync":1,"response":{"status":"OK"}}""")
        scope.runCurrent()
        assertEquals(true, progress.getCompleted()?.isOk)
        val timeout = scope.async { transport.exchange("Bearer sek", request, progress = true) }
        advance(1_501)
        assertEquals(null, timeout.getCompleted())
    }

    @Test
    fun progressTimeoutKeepsTheOriginalBatchEligibleForSocketResults() {
        val vector = protoVector("wake-signal.json").getValue("exchange").jsonObject
        val frame = vector.getValue("progress").jsonObject
        val request = ProtocolJson.json.decodeFromString<AgentCheckInRequest>(frame.getValue("request").toString())
        start()
        val socket = sockets.opened.single()
        socket.open()
        socket.listener.onMessage(socket, vector.getValue("hello").toString())
        val pull = scope.async {
            transport.exchange("Bearer sek", request.copy(results = emptyList(), telemetryDeferred = true))
        }
        scope.runCurrent()
        socket.listener.onMessage(socket, vector.getValue("reply").toString())
        scope.runCurrent()
        val batch = requireNotNull(pull.getCompleted()?.data)
        assertTrue(transport.receipt(batch))
        val timeout = scope.async { transport.exchange("Bearer sek", request, progress = true) }
        advance(1_501)
        assertEquals(null, timeout.getCompleted())
        assertTrue(transport.receipt(batch))
        assertEquals("received:1", socket.sent.last())
        val result = scope.async { transport.exchange("Bearer sek", request.copy(telemetryDeferred = true)) }
        scope.runCurrent()
        socket.listener.onMessage(socket, """{"sync":2,"response":{"status":"OK"}}""")
        scope.runCurrent()
        assertFalse(result.isCompleted)
        socket.listener.onMessage(socket, """{"sync":3,"response":{"status":"OK","data":{}}}""")
        scope.runCurrent()
        assertEquals(true, result.getCompleted()?.isOk)
    }

    @Test
    fun socketTimeoutFallsBackAndReconnectsTheStalledChannel() {
        start()
        val socket = sockets.opened.single()
        socket.open()
        socket.listener.onMessage(socket, """{"syncReady":1}""")
        val request = AgentCheckInRequest(
            deviceId = "dev-1", capabilities = com.mdmesh.proto.Capabilities(), telemetryDeferred = true,
        )
        val attempt = scope.async {
            assertEquals(null, transport.exchange("Bearer wrong", request))
            assertEquals(null, transport.exchange("Bearer sek", request.copy(telemetryDeferred = false)))
            assertEquals(null, transport.exchange("Bearer sek", request))
            assertEquals(null, transport.exchange("Bearer sek", request))
        }
        advance(15_001)
        attempt.getCompleted()
        assertEquals(1, socket.sent.size)
        assertTrue(socket.cancelled)
        assertEquals("Backoff", transport.stateName)
        advance(lastRetryMs())
        val replacement = sockets.live.single()
        replacement.open()
        replacement.listener.onMessage(replacement, """{"syncReady":1}""")
        val next = scope.async { transport.exchange("Bearer sek", request) }
        scope.runCurrent()
        socket.listener.onMessage(socket, """{"sync":2,"response":{"status":"OK"}}""")
        scope.runCurrent()
        assertFalse(next.isCompleted)
        replacement.listener.onMessage(replacement, """{"sync":2,"response":{"status":"OK","data":{}}}""")
        scope.runCurrent()
        assertEquals(true, next.getCompleted()?.isOk)
    }

    private fun advance(ms: Long) { scope.advanceTimeBy(ms); scope.runCurrent() }

    private fun start() = transport.start("dev-1", "sek") { wakes += it }

    @Test
    fun `reconnect metrics ignore first opens and late callbacks`() {
        start()
        val first = sockets.opened.single()
        first.open()
        first.fail()
        advance(lastRetryMs())
        first.open()
        assertEquals(0, metrics.snapshot().reconnects)
        sockets.opened.last().open()
        assertEquals(1, metrics.snapshot().reconnects)
        transport.start("other", "secret") {}
        sockets.opened.last().open()
        assertEquals(1, metrics.snapshot().reconnects)
    }

    @Test
    fun `a dropped socket reconnects after the backoff`() {
        start()
        sockets.opened[0].fail()
        val wait = lastRetryMs()
        assertTrue(wait.toString(), wait in 500L..1_500L)
        advance(wait - 1)
        assertEquals(1, sockets.opened.size)
        advance(1)
        assertEquals(2, sockets.opened.size)
    }

    @Test
    fun `stop closes the socket and cancels a pending reconnect`() {
        start()
        sockets.opened[0].fail()
        transport.stop()
        scope.advanceTimeBy(10 * 60_000L); scope.runCurrent()
        assertEquals(1, sockets.opened.size)

        start()
        transport.stop()
        assertTrue("socket left open after stop()", sockets.live.isEmpty())
    }

    @Test
    fun `a reconnect pending across stop and start does not open a second socket`() {
        start()
        sockets.opened[0].fail() // reconnect due in 1s
        transport.stop() // screen off
        start() // screen on: socket #2
        scope.advanceTimeBy(10 * 60_000L); scope.runCurrent()

        assertEquals(2, sockets.opened.size)
        assertEquals(listOf(sockets.opened[1]), sockets.live)
    }

    @Test
    fun `a superseded socket's late callbacks are ignored`() {
        start()
        val old = sockets.opened[0]
        transport.stop()
        start()
        // The cancelled socket's callbacks arrive after the new one is up.
        old.open()
        old.wake()
        old.serverClose(1000, "replaced")
        old.fail()
        scope.advanceTimeBy(10 * 60_000L); scope.runCurrent()

        assertEquals("no reconnect from a superseded socket", 2, sockets.opened.size)
        assertFalse("the current socket must stay up", sockets.opened[1].cancelled)
        assertTrue("no wake from a superseded socket", wakes.isEmpty())
    }

    @Test
    fun `one dead socket schedules one reconnect even when it reports twice`() {
        start()
        sockets.opened[0].serverClose(1000)
        sockets.opened[0].fail()
        scope.advanceTimeBy(10 * 60_000L); scope.runCurrent()
        assertEquals(2, sockets.opened.size)
    }

    @Test
    fun `the current socket's wake reaches the host`() {
        start()
        sockets.opened[0].open()
        sockets.opened[0].wake()
        scope.runCurrent()
        assertEquals(listOf(WakeSignal("commands")), wakes)
        assertTrue(sockets.opened[0].sent.isEmpty())
    }

    @Test
    fun `a tracked wake gets a receipt and still reaches the host`() {
        start()
        val socket = sockets.opened[0]
        socket.open()
        socket.listener.onMessage(socket, """{"wake":"commands","wakeId":42}""")
        scope.runCurrent()
        assertEquals(listOf("ack:42"), socket.sent)
        assertEquals(listOf(WakeSignal("commands", wakeId = 42)), wakes)
    }

    @Test
    fun `the backoff doubles per failure up to five minutes`() {
        start()
        val bounds = mutableListOf<Long>()
        repeat(12) {
            sockets.opened.last().fail()
            bounds += lastBoundMs()
            val wait = lastRetryMs()
            assertTrue("$wait within ${bounds.last()}", wait in 500L..maxOf(1_500L, bounds.last()))
            val count = sockets.opened.size
            advance(wait)
            assertEquals("reconnects when its wait is over", count + 1, sockets.opened.size)
        }
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 64, 128, 256, 300, 300, 300).map { it * 1_000 }, bounds)
    }

    @Test
    fun `a stable session resets the backoff, a short one does not`() {
        start()
        repeat(3) { sockets.opened.last().fail(); advance(10 * 60_000L) } // failures = 3
        sockets.opened.last().open()
        advance(5_000)
        sockets.opened.last().fail()
        assertEquals(8_000L, lastBoundMs())

        advance(10 * 60_000L)
        sockets.opened.last().open()
        advance(TransportManager.STABLE_SESSION_MS)
        sockets.opened.last().fail()
        assertEquals(1_000L, lastBoundMs())
    }

    @Test
    fun `network return cuts a backoff short`() {
        start()
        repeat(6) { sockets.opened.last().fail(); advance(10 * 60_000L) }
        sockets.opened.last().fail() // next try in 64s
        assertEquals("Backoff", transport.stateName)

        transport.onNetworkAvailable()
        transport.onNetworkAvailable()
        checkInSucceeded.tryEmit(Unit)
        scope.runCurrent()
        assertEquals("Backoff", transport.stateName)
        advance(5_000L)
        assertEquals(8, sockets.opened.size)
        assertEquals("Connecting", transport.stateName)
        advance(10 * 60_000L)
        assertEquals("the cancelled backoff must not connect again", 8, sockets.opened.size)
    }

    @Test
    fun `a successful check-in cuts a backoff short`() {
        start()
        repeat(9) { sockets.opened.last().fail(); advance(10 * 60_000L) }
        sockets.opened.last().fail() // next try in 5 min: the server was down
        assertEquals("Backoff", transport.stateName)

        checkInSucceeded.tryEmit(Unit) // the server answered a check-in: it is back
        scope.runCurrent()
        assertEquals("Connecting", transport.stateName)
        assertEquals(11, sockets.opened.size)
        assertTrue(logs.any { it == "server reachable, retrying now" })
    }

    @Test
    fun networkRecoveryDoesNotPostponeAnEarlierDial() {
        start()
        sockets.opened.single().fail()
        advance(lastRetryMs() - 1)
        transport.onNetworkAvailable()
        advance(1)
        assertEquals(2, sockets.opened.size)
        advance(5_000L)
        assertEquals(2, sockets.opened.size)
    }

    @Test
    fun `network return does nothing unless backing off`() {
        transport.onNetworkAvailable()
        assertEquals("Stopped", transport.stateName)
        start()
        sockets.opened[0].open()
        transport.onNetworkAvailable()
        assertEquals(1, sockets.opened.size)
        assertEquals("Connected", transport.stateName)
    }

    @Test
    fun `transitions are logged without the device id or secret`() {
        start()
        sockets.opened[0].open()
        sockets.opened[0].fail()
        transport.stop()
        assertEquals(4, logs.size)
        assertEquals("Stopped -> Connecting gen=1", logs[0])
        assertEquals("Connecting -> Connected gen=1", logs[1])
        val backoff = Regex("Connected -> Backoff gen=2 retry in \\d+ms bound=1000ms failures=1")
        assertTrue(logs[2], backoff.matches(logs[2]))
        assertEquals("Backoff -> Stopped gen=3", logs[3])
        assertTrue(logs.none { "dev-1" in it || "sek" in it || "mdm.example" in it })
    }

    @Test
    fun `full jitter stays between half a second and the bound`() {
        val random = Random(42)
        val bound = 64_000L
        val picks = (1..1_000).map { TransportManager.fullJitter(bound, random) }
        assertTrue(picks.all { it in 500L..bound })
        assertTrue("spread, not lock-step", picks.toSet().size > 900)
    }

    /** The wait the last backoff chose, from its log line. */
    private fun lastRetryMs(): Long =
        Regex("retry in (\\d+)ms").find(logs.last { "retry in" in it })!!.groupValues[1].toLong()

    /** The bound the last backoff drew its wait under. */
    private fun lastBoundMs(): Long =
        Regex("bound=(\\d+)ms").find(logs.last { "bound=" in it })!!.groupValues[1].toLong()

    @Test
    fun `a close from the server is answered and backs off at once`() {
        start()
        val socket = sockets.opened[0]
        socket.open()
        socket.serverClose(1000, "replaced")

        assertEquals("answered with our own close", 1000, socket.closedByAgentWith)
        assertEquals("Backoff", transport.stateName)
        advance(10 * 60_000L)
        assertEquals("one reconnect, not one per callback", 2, sockets.opened.size)
    }

    @Test
    fun `an accept-then-close server makes the backoff grow`() {
        start()
        val waits = mutableListOf<Long>()
        repeat(5) {
            sockets.opened.last().open()
            advance(500)
            sockets.opened.last().serverClose(1000)
            waits += lastBoundMs()
            advance(10 * 60_000L)
        }
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 16_000), waits)
    }

    @Test
    fun `an unauthorized close never resets the backoff and starts at a 64s bound`() {
        // A device deleted in the console: the server accepts, then closes with 1008 "unauthorized".
        start()
        val bounds = mutableListOf<Long>()
        repeat(3) {
            sockets.opened.last().open()
            advance(TransportManager.STABLE_SESSION_MS + 1)
            sockets.opened.last().serverClose(1008, "unauthorized")
            bounds += lastBoundMs()
            advance(10 * 60_000L)
        }
        assertEquals(listOf(64_000L, 128_000, 256_000), bounds)
    }

    @Test
    fun `an unauthorized close waits at least half its bound, never a quick retry`() {
        // Many devices, many draws: a deleted device must never come back within seconds.
        start()
        repeat(40) {
            sockets.opened.last().open()
            advance(1_000)
            sockets.opened.last().serverClose(1008, "unauthorized")
            val wait = lastRetryMs()
            val bound = lastBoundMs()
            assertTrue("$wait not in [${bound / 2}, $bound]", wait in bound / 2..bound)
            advance(wait)
        }
        assertTrue("never under 32s", logs.filter { "close=1008" in it }.all { line ->
            Regex("retry in (\\d+)ms").find(line)!!.groupValues[1].toLong() >= 32_000L
        })
    }

    @Test
    fun `a policy draw stays within the upper half of its bound`() {
        val random = Random(3)
        val picks = (1..1_000).map { TransportManager.policyJitter(64_000L, random) }
        assertTrue(picks.all { it in 32_000L..64_000L })
        assertTrue("spread", picks.toSet().size > 900)
    }

    @Test
    fun `a close after a long healthy session is retried promptly`() {
        // An outage pushed the backoff to its cap; days later the session ends in a close that doesn't reset.
        start()
        repeat(9) { sockets.opened.last().fail(); advance(10 * 60_000L) }
        sockets.opened.last().open()
        advance(TransportManager.LONG_SESSION_MS)
        sockets.opened.last().serverClose(1000, "replaced")
        assertEquals(1_000L, lastBoundMs())
    }

    @Test
    fun `a server close moves on at once, before the socket reports it closed`() {
        // OkHttp delivers onClosed only after our close() is written; the state must not wait for it.
        start()
        val socket = sockets.opened[0]
        socket.open()
        socket.deferOnClosed = true
        socket.serverClose(1000)
        assertEquals("Backoff", transport.stateName)
        assertEquals(1000, socket.closedByAgentWith)
    }

    @Test
    fun `a session the server replaced does not reset the backoff`() {
        start()
        repeat(3) { sockets.opened.last().fail(); advance(10 * 60_000L) }
        sockets.opened.last().open()
        advance(TransportManager.STABLE_SESSION_MS + 1)
        sockets.opened.last().serverClose(1000, "replaced")
        assertEquals(8_000L, lastBoundMs())
    }

    @Test
    fun `a server shutting down after a stable session is retried soon`() {
        start()
        repeat(3) { sockets.opened.last().fail(); advance(10 * 60_000L) }
        sockets.opened.last().open()
        advance(TransportManager.STABLE_SESSION_MS + 1)
        sockets.opened.last().serverClose(1001, "going away")
        assertEquals(1_000L, lastBoundMs())
    }

    @Test
    fun `a check-in that came through the socket does not cut the backoff`() {
        // open -> server wakes -> check-in succeeds -> the socket is cut: retrying "because the server is up" would
        // dial, get woken, check in and be cut again, forever.
        scope.runCurrent() // the check-in listener is subscribed
        start()
        sockets.opened[0].open()
        sockets.opened[0].wake()
        sockets.opened[0].fail()
        checkInSucceeded.tryEmit(Unit)
        scope.runCurrent()

        assertEquals("Backoff", transport.stateName)
        assertEquals(1, sockets.opened.size)
    }

    @Test
    fun `the first retry is spread too`() {
        val random = Random(7)
        val picks = (1..1_000).map { TransportManager.fullJitter(TransportManager.backoffBound(0), random) }
        assertTrue(picks.toString(), picks.all { it in 500L..1_500L })
        assertTrue("not lock-step", picks.toSet().size > 500)
    }

    @Test
    fun `a socket that fails while being created still backs off`() {
        sockets.failSynchronously = true
        start()
        assertEquals("Backoff", transport.stateName)
        sockets.failSynchronously = false
        advance(10 * 60_000L)
        assertEquals("Connecting", transport.stateName)
    }

    @Test
    fun `a stop after a stable session starts the next one with a short backoff`() {
        start()
        repeat(3) { sockets.opened.last().fail(); advance(10 * 60_000L) }
        sockets.opened.last().open()
        advance(TransportManager.STABLE_SESSION_MS + 1)
        transport.stop() // screen off
        start() // screen on
        sockets.opened.last().fail()
        assertEquals(1_000L, lastBoundMs())
    }

    @Test
    fun `a malformed server address backs off instead of crashing`() {
        baseUrl = { "not a url" }
        start()
        assertEquals("Backoff", transport.stateName)
        assertTrue(sockets.opened.isEmpty())
    }

    @Test
    fun `the same credentials again leave the running socket alone`() {
        start()
        sockets.opened[0].open()
        start()
        assertEquals(1, sockets.opened.size)
        assertEquals(listOf(sockets.opened[0]), sockets.live)
    }

    @Test
    fun `new credentials replace the open socket at once`() {
        // A recovered enrollment: same device, the secret the server holds now.
        start()
        sockets.opened[0].open()
        transport.start("dev-1", "sek-2") { wakes += it }
        assertEquals(2, sockets.opened.size)
        assertEquals("one socket, on the new secret", listOf(sockets.opened[1]), sockets.live)
        assertEquals("Bearer sek-2", sockets.opened[1].request().header("Authorization"))
        assertEquals("Connecting", transport.stateName)
        sockets.opened[0].fail() // the old one's late report changes nothing
        assertEquals("Connecting", transport.stateName)
        assertTrue(logs.none { "dev-1" in it || "sek" in it })
    }

    @Test
    fun `new credentials end a refused secret's long backoff with a fresh one`() {
        // The old secret was refused (1008) a few times, so its retry waits minutes; the recovered one dials now.
        start()
        repeat(3) {
            sockets.opened.last().open()
            sockets.opened.last().serverClose(1008, "unauthorized")
            advance(lastRetryMs())
        }
        sockets.opened.last().open()
        sockets.opened.last().serverClose(1008, "unauthorized")
        assertEquals("Backoff", transport.stateName)
        val before = sockets.opened.size

        transport.start("dev-1", "sek-2") { wakes += it }
        assertEquals("dialled at once", before + 1, sockets.opened.size)
        assertEquals("Bearer sek-2", sockets.opened.last().request().header("Authorization"))
        advance(10 * 60_000L)
        assertEquals("the old backoff never fires", before + 1, sockets.opened.size)

        sockets.opened.last().fail()
        assertEquals("a fresh backoff for the new secret", 1_000L, lastBoundMs())
    }

    @Test
    fun `new credentials while stopped connect with them and a fresh backoff`() {
        start()
        sockets.opened[0].open()
        sockets.opened[0].serverClose(1008, "unauthorized")
        transport.stop()
        transport.start("dev-2", "sek-2") { wakes += it }
        assertEquals(listOf(sockets.opened.last()), sockets.live)
        assertTrue(sockets.opened.last().request().url.toString().endsWith("/agent/ws/dev-2"))
        sockets.opened.last().fail()
        assertEquals(1_000L, lastBoundMs())
    }
}

