package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.ChirpException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelecomLifetimeTest {
    @Test fun cancellingWhileAndroidOpensDisconnectsALateHandleWithoutActivatingIt() = runTest {
        val reply = CompletableDeferred<String>()
        val disconnected = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val join = launch(start = CoroutineStart.UNDISPATCHED) {
            withTelecomCall<String>(backgroundScope, register = { ready ->
                ready(reply.await())
                disconnected.await()
                events += "closed"
            }, disconnected = { false }, disconnect = {
                events += "release $it"
                disconnected.complete(Unit)
            }) { events += "activated $it" }
        }
        join.cancel()
        runCurrent()
        assertFalse(join.isCompleted)
        reply.complete("old entry")
        join.join()
        assertEquals(listOf("release old entry", "closed"), events)
    }

    @Test fun cancellationAfterOpenClosesMediaBeforeThePlatformRegistration() = runTest {
        val activated = CompletableDeferred<Unit>()
        val disconnect = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val call = launch {
            withTelecomCall<Int>(backgroundScope, register = { ready ->
                ready(8)
                disconnect.await()
                delay(20)
                events += "released"
            }, disconnected = { false }, disconnect = {
                events += "disconnect $it"
                disconnect.complete(Unit)
            }) {
                activated.complete(Unit)
                try { awaitCancellation() }
                finally { events += "media retired" }
            }
        }
        activated.await()
        call.cancelAndJoin()
        assertEquals(listOf("media retired", "disconnect 8", "released"), events)
    }

    @Test fun systemHangupLetsTheRegistrationFinishWithoutASecondDisconnect() = runTest {
        val hangup = CompletableDeferred<Unit>()
        var closing = false
        var active = false
        var released = false
        val join = launch {
            withTelecomCall<Int>(backgroundScope, register = { ready ->
                ready(7)
                hangup.await()
                closing = true
                delay(30)
                released = true
            }, disconnected = { closing }, disconnect = { fail("Duplicate disconnect") }) {
                active = true
                try { awaitCancellation() } finally { active = false }
            }
        }
        runCurrent()
        assertTrue(active)
        hangup.complete(Unit)
        runCurrent()
        join.cancelAndJoin()
        assertTrue(released)
        assertFalse(active)
    }

    @Test fun immediateSystemEndAndUnexpectedRemoteEndNeverLeaveWorkRunning() = runTest {
        withTelecomCall<Int>(backgroundScope, register = { ready -> ready(1) },
            disconnected = { false }, disconnect = { fail() }) { fail("Already ended") }
        val inUse = CompletableDeferred<Unit>()
        var retired = false
        withTelecomCall<Int>(backgroundScope, register = { ready -> ready(2); inUse.await() },
            disconnected = { false }, disconnect = { fail() }) {
            inUse.complete(Unit)
            try { awaitCancellation() } finally { retired = true }
        }
        assertTrue(retired)
    }

    @Test fun aHandleInFlightAtTimeoutIsReleasedWithoutStartingTheCall() = runTest {
        val closed = CompletableDeferred<Int>()
        val outcome = runCatching {
            withTelecomCall<Int>(backgroundScope, register = { ready ->
                delay(6_100)
                ready(23)
                closed.await()
            }, disconnected = { false }, disconnect = { closed.complete(it) }) { fail("Activated too late") }
        }
        assertEquals("CALL_SERVICE_UNAVAILABLE", (outcome.exceptionOrNull() as ChirpException).code)
        assertEquals(23, closed.await())
    }

    @Test fun failedAndTimedOutRegistrationOrDisconnectHaveBoundedCleanup() = runTest {
        val denied = IllegalStateException("Denied by Telecom")
        val result = runCatching {
            // Match the app's SupervisorJob. The test scheduler's backgroundScope
            // also reports failures of observed async results to the test itself.
            supervisorScope {
                withTelecomCall<Int>(this, register = { throw denied },
                    disconnected = { false }, disconnect = { fail() }) { fail() }
            }
        }
        // Coroutine stack-trace recovery may wrap a copy around the original exception.
        val failure = result.exceptionOrNull()
        assertTrue(failure is IllegalStateException && generateSequence<Throwable>(failure) { it.cause }.any { it === denied })
        for (deliver in listOf(false, true)) {
            val started = testScheduler.currentTime
            var cancelled = false
            val outcome = runCatching {
                withTelecomCall<Int>(backgroundScope, register = { ready ->
                    try {
                        if (deliver) ready(9)
                        awaitCancellation()
                    } finally { cancelled = true }
                }, disconnected = { false }, disconnect = { awaitCancellation() }) { check(deliver) }
            }
            runCurrent()
            assertTrue(cancelled)
            if (deliver) outcome.getOrThrow()
            else assertEquals("CALL_SERVICE_UNAVAILABLE", (outcome.exceptionOrNull() as ChirpException).code)
            assertTrue(testScheduler.currentTime - started <= if (deliver) 3_000 else 7_000)
        }
    }
}
