package cn.youzifeile.chirp.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.Header
import okhttp3.internal.http2.Http2Stream
import org.junit.Assert.*
import org.junit.Test

class TunnelProfileTest {
    private val wire = profileWire
    private val cbor = cborHeader

    private suspend fun refused(code: String, temporary: Boolean = false, reply: (Http2Stream) -> Unit) = coroutineScope {
        TunnelPeer().use { peer ->
            val attempts = mutableListOf<String>()
            val dial = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    peer.connect(RequestTrace { attempts += it; null }).use { it.post("/login", fields("account" to alice.account)) }
                }
            }
            reply(peer.declaration())
            val error = withTimeout(3000) { dial.await() }.exceptionOrNull() as Exception
            assertEquals(code, error.clientFailure().code)
            assertEquals(temporary, error.interruption)
            assertFalse(peer.client.isOpen)
            assertEquals(listOf("/session/profile"), attempts)
            assertTrue(peer.streams.isEmpty())
        }
    }

    @Test fun wrongVersionEncodingOrMediaTypeStopsBeforeLogin() = runBlocking {
        for (body in listOf(
            byteArrayOf(), byteArrayOf(0xa0.toByte()), wire.copyOf(31), wire + 0,
            wire.copyOf().apply { this[lastIndex] = '2'.code.toByte() },
            Cbor.encode(fields("profile" to 1)), Cbor.encode(fields("profile" to APPLICATION_PROFILE, "x" to 1)),
            byteArrayOf(0xb8.toByte(), 1) + wire.drop(1).toByteArray(),
        )) refused("PROFILE_MISMATCH") { it.answer(200, body) }
        for (headers in listOf(emptyList(), listOf(cbor, cbor), listOf(Header("content-type", "text/plain")),
            listOf(Header("content-type", "application/cbor; charset=utf-8")), listOf(cbor, Header("content-length", "31")))) {
            refused("PROFILE_MISMATCH") { it.answer(200, wire, headers) }
        }
    }

    @Test fun absentRouteRedirectAndOldPreLoginDenialCannotFallBack() = runBlocking {
        for (status in listOf(204, 307, 400, 404, 415, 501)) {
            refused("PROFILE_MISMATCH") { it.answer(status, byteArrayOf(), emptyList()) }
        }
        refused("PROFILE_MISMATCH") { it.answer(403, Cbor.encode("DENIED")) }
        for (error in listOf("PROFILE_MISMATCH", "PROFILE_REQUIRED")) {
            refused("PROFILE_MISMATCH") { it.answer(409, Cbor.encode(error)) }
        }
    }

    @Test fun temporaryFailuresAndInterruptedStreamsAreNotVersionErrors() = runBlocking {
        refused("CLIENT_NETWORK_TIMEOUT", true) { it.answer(408, byteArrayOf(), emptyList()) }
        refused("CLIENT_RATE_LIMITED", true) { it.answer(429, Cbor.encode("BUSY")) }
        refused("BUSY", true) { it.answer(503, Cbor.encode("BUSY")) }
        refused("MAINTENANCE") { it.answer(503, Cbor.encode("MAINTENANCE")) }
        refused("INTERNAL", true) { it.answer(500, Cbor.encode("INTERNAL")) }
        refused("CLIENT_HTTP_FAILURE", true) { it.answer(502, "proxy".utf8(), emptyList()) }
        refused("CLIENT_NETWORK_FAILURE", true) { it.connection.close() }
        refused("CLIENT_NETWORK_FAILURE", true) {
            it.answer(200, wire, finish = false)
            it.close(ErrorCode.CANCEL, null)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aValidPrefixWithoutEndStreamStillHasATotalDeadline() = runTest {
        TunnelPeer().use { peer ->
            val dial = async(start = CoroutineStart.UNDISPATCHED) { runCatching { peer.connect() } }
            val stream = peer.declaration()
            testScheduler.advanceTimeBy(9000)
            stream.answer(200, wire, finish = false)
            val error = dial.await().exceptionOrNull() as Exception
            assertEquals("CLIENT_NETWORK_TIMEOUT", error.clientFailure().code)
            assertEquals(10_000L, testScheduler.currentTime)
            assertFalse(peer.client.isOpen)
            assertTrue(peer.streams.isEmpty())
        }
    }

    @Test fun cancellationClosesTheUnpublishedSocket() = runBlocking {
        TunnelPeer().use { peer ->
            val dial = async(start = CoroutineStart.UNDISPATCHED) { peer.connect() }
            peer.declaration()
            dial.cancelAndJoin()
            assertFalse(peer.client.isOpen)
            assertTrue(peer.streams.isEmpty())
        }
    }

    @Test fun loginPairingEventsAndSignalWaitForEofOnEachNewConnection() = runBlocking {
        repeat(2) {
            TunnelPeer().use { peer ->
                val dial = async(start = CoroutineStart.UNDISPATCHED) { peer.connect() }
                val calls = listOf<suspend (TunnelRequests) -> Unit>(
                    { it.post("/login", fields("account" to alice.account)) },
                    { it.post("/pair/pickup") },
                    { it.statusTargets(alice) },
                    { it.events("/events") {} },
                    { it.signal("room", hexId(1), null, Channel()) {} },
                ).map { call ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        try { call(dial.await()); fail("Expected denial") }
                        catch (e: IOException) { e.clientFailure().code }
                    }
                }
                val first = peer.declaration()
                first.answer(200, wire, finish = false)
                // Keep the callers' dispatcher free to actually race the declaration.
                assertNull(withContext(Dispatchers.IO) { peer.streams.poll(100, TimeUnit.MILLISECONDS) })
                assertFalse(dial.isCompleted)
                first.sink.close()
                dial.await().use { session ->
                    assertTrue(session.isOpen)
                    val paths = List(calls.size) {
                        val stream = peer.next()
                        val path = stream.takeHeaders(callerIsIdle = true)[":path"]
                        stream.answer(403, Cbor.encode("DENIED"))
                        path
                    }
                    assertEquals(setOf("/login", "/pair/pickup", "/status/targets", "/events", "/room/signal"), paths.toSet())
                    assertEquals(List(3) { "DENIED" }, withTimeout(3000) { calls.awaitAll() }.take(3))
                }
                assertFalse(peer.client.isOpen)
            }
        }
    }
}
