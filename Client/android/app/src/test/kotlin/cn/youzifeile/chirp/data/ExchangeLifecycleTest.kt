package cn.youzifeile.chirp.data

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ExchangeLifecycleTest {
    private val id = hexId(32).unhex()
    private val initial = "pair-candidate".utf8()
    private val digest = sha384(initial)
    private val paths = mutableListOf<String>()

    private fun relay(hash: ByteArray? = null, cancel: suspend () -> Unit = {}, join: suspend () -> Reply) =
        TestGateway { path, wire, _ ->
            paths += path
            val body = Cbor.decode(wire).obj()
            assertArrayEquals(id, body.bin("id"))
            when (path) {
                "/sas/join" -> {
                    if (hash == null) assertEquals(setOf("id"), body.keys)
                    else assertArrayEquals(hash, body.bin("hash"))
                    join()
                }
                "/sas/cancel" -> {
                    assertEquals(setOf("id"), body.keys)
                    cancel()
                    Reply(200, null)
                }
                else -> error("Unexpected request to $path")
            }
        }

    @Test fun aSuccessfulJoinOrDefiniteRejectionNeedsNoExtraRequest() = runTest {
        for (hash in listOf(null, digest)) {
            paths.clear()
            val accepted = relay(hash) { Reply(200, initial) }
            assertArrayEquals(initial, accepted.joinExchange(id, hash) { it })
            val denied = relay(hash) { Reply(403, "DENIED") }
            rejects("DENIED") { denied.joinExchange(id, hash) { fail() } }
            assertEquals(listOf("/sas/join", "/sas/join"), paths)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aLostJoinReplyReleasesOnlyThatOfferWithoutReplayingIt() = runTest {
        val failure = IOException("lost response")
        val client = relay(cancel = { delay(30_000) }) { throw failure }
        val result = runCatching { client.joinExchange(id) { fail() } }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(listOf("/sas/join", "/sas/cancel"), paths)
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test fun cancellationStillCompletesBoundedCleanup() = runTest {
        val arrived = CompletableDeferred<Unit>()
        var released = false
        val client = relay(digest, cancel = { delay(50); released = true }) {
            arrived.complete(Unit)
            awaitCancellation()
        }
        val request = async { client.joinExchange(id, digest) { fail() } }
        arrived.await()
        request.cancelAndJoin()
        assertTrue(released)
        assertEquals(listOf("/sas/join", "/sas/cancel"), paths)
    }

    @Test fun incorrectInitialDataAndLocalSetupFailureReleaseTheOffer() = runTest {
        rejects("IDENTITY_CHANGED") {
            relay(digest) { Reply(200, byteArrayOf(1)) }.joinExchange(id, digest) { fail() }
        }
        rejects {
            relay { Reply(200, 7L) }.joinExchange(id) { fail() }
        }
        rejects("NATIVE_REJECTED") {
            relay { Reply(200, initial) }.joinExchange<Unit>(id) { invalid("NATIVE_REJECTED") }
        }
        assertEquals(List(3) { listOf("/sas/join", "/sas/cancel") }.flatten(), paths)
    }
}
