package cn.youzifeile.chirp.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.Header
import okhttp3.internal.http2.Http2Stream
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class DirectoryTunnelTest {
    private val seq = Header("content-type", "application/cbor-seq")
    private val own = DirectoryVector.own
    private val wire = DirectoryVector.wire

    // Establish the profile on real time before running the directory's virtual deadline.
    private fun TunnelPeer.ready() = runBlocking {
        val dial = async(start = CoroutineStart.UNDISPATCHED) { connect() }
        declaration().answer(200, profileWire)
        dial.await()
    }
    private fun TunnelPeer.request(): Http2Stream {
        val stream = next()
        val headers = stream.takeHeaders(callerIsIdle = true)
        assertEquals("POST", headers[":method"])
        assertEquals("/status/targets", headers[":path"])
        assertEquals(listOf("application/cbor"), headers.values("content-type"))
        stream.readTimeout().timeout(3, TimeUnit.SECONDS)
        assertArrayEquals(byteArrayOf(0xa0.toByte()), stream.source.buffer().readByteArray())
        return stream
    }

    @Test fun onlySuccessUsesSequenceAndErrorsKeepTheirStatus() = runBlocking {
        TunnelPeer().use { peer ->
            peer.ready().use { session ->
                suspend fun reject(code: String, status: Int = 0, send: (Http2Stream) -> Unit) {
                    val call = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.statusTargets(own) } }
                    send(peer.request())
                    val failure = withTimeout(3000) { call.await() }.exceptionOrNull() as Exception
                    assertEquals(code, failure.clientFailure().code)
                    if (status != 0) assertEquals(status, (failure as ChirpException).status)
                    assertEquals(code == "CLIENT_NETWORK_FAILURE", failure.interruption)
                }
                reject("DIRECTORY_LIMIT", 413) { it.answer(413, Cbor.encode("DIRECTORY_LIMIT")) }
                reject("DENIED", 403) { it.answer(403, Cbor.encode("DENIED")) }
                reject("CLIENT_HTTP_FAILURE", 403) { it.answer(403, Cbor.encode("DIRECTORY_LIMIT")) }
                reject("CLIENT_HTTP_FAILURE", 413) { it.answer(413, Cbor.encode("DIRECTORY_LIMIT"), listOf(seq)) }
                for (headers in listOf(listOf(cborHeader), listOf(seq, seq), emptyList(),
                    listOf(seq, Header("content-length", "6649")))) {
                    reject("DIRECTORY_INVALID") { it.answer(200, wire, headers) }
                }
                reject("DIRECTORY_LIMIT") {
                    it.answer(200, byteArrayOf(), listOf(seq, Header("content-length", "8388609")))
                }
                reject("DIRECTORY_INVALID") { it.answer(200, wire.copyOf(wire.size - 1), listOf(seq)) }
                reject("DIRECTORY_INVALID") { it.answer(200, wire + 0x5a.toByte(), listOf(seq), finish = false) }
                reject("CLIENT_NETWORK_FAILURE") {
                    it.answer(200, wire, listOf(seq), finish = false)
                    it.close(ErrorCode.CANCEL, null)
                }
                val valid = async(start = CoroutineStart.UNDISPATCHED) { session.statusTargets(own) }
                val stream = peer.request()
                stream.answer(200, wire, listOf(seq, Header("content-length", wire.size.toString())), finish = false)
                assertFalse(valid.isCompleted)
                stream.sink.close()
                assertEquals(33, withTimeout(3000) { valid.await() }.single().devices.size)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun noEofAtTwelveSecondsInterruptsTheReadWithoutClosingTheTunnel() = runTest {
        TunnelPeer().use { peer ->
            peer.ready().use { session ->
                val call = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.statusTargets(own) } }
                val stream = peer.request()
                testScheduler.advanceTimeBy(9000)
                stream.answer(200, wire, listOf(seq), finish = false)
                val failure = call.await().exceptionOrNull() as ChirpException
                assertEquals("CLIENT_NETWORK_TIMEOUT", failure.code)
                assertTrue(failure.interruption)
                assertEquals(12_000L, testScheduler.currentTime)
                assertTrue(session.isOpen)
                val blocked = List(32) {
                    async(start = CoroutineStart.UNDISPATCHED) { session.statusTargets(own) }
                }
                repeat(32) { peer.request() }
                blocked.forEach { it.cancel() }
                blocked.joinAll()
            }
        }
    }

    @Test fun cancellationOfBlockedHeadersAndBodyReturnsEverySlot() = runBlocking {
        TunnelPeer().use { peer ->
            peer.ready().use { session ->
                for (body in listOf(false, true)) {
                    val blocked = List(32) {
                        async(start = CoroutineStart.UNDISPATCHED) { session.statusTargets(own) }
                    }
                    repeat(32) {
                        val stream = peer.request()
                        if (body) stream.answer(200, wire, listOf(seq), finish = false)
                    }
                    val waiting = async(start = CoroutineStart.UNDISPATCHED) { session.statusTargets(own) }
                    assertTrue(peer.streams.isEmpty())
                    withTimeout(3000) {
                        blocked.forEach { it.cancel() }
                        blocked.joinAll()
                        peer.request().answer(200, wire, listOf(seq))
                        assertEquals(33, waiting.await().single().devices.size)
                    }
                    assertTrue(session.isOpen)
                }
            }
        }
    }
}
