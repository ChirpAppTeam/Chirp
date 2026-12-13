package cn.youzifeile.chirp.data

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ForegroundRecoveryTest {
    @Test fun startsAtResumeAndDiscardsAnInterruptedChallengeBeforeRetry() = runTest {
        val gate = ForegroundRecovery()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        var attempts = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            gate.runWhileActive {
                if (++attempts == 1) {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                attempts
            }
        }
        assertEquals(0, attempts)
        gate.resume()
        started.await()
        gate.pause()
        cancelled.await()
        yield()
        assertFalse(result.isCompleted)
        assertEquals(1, attempts)
        gate.resume()
        assertEquals(2, result.await())
    }

    @Test fun deadlinesDenialsAndCancellationDoNotReplayOnNextResume() = runTest {
        val gate = ForegroundRecovery()
        gate.resume()
        var attempts = 0
        rejects("DENIED") { gate.runWhileActive { attempts++; invalid("DENIED") } }
        assertNull(withTimeoutOrNull(5) { gate.runWhileActive { attempts++; delay(10) } })
        gate.pause()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { gate.runWhileActive { attempts++ } }
        pending.cancelAndJoin()
        gate.resume()
        yield()
        assertEquals(2, attempts)
    }

    @Test fun userPresenceCannotBeReplayedAfterTheNextPause() = runTest {
        val gate = ForegroundRecovery()
        var attempts = 0
        rejects("UNLOCK_CANCELLED") { gate.runUnlocked { attempts++ } }
        gate.resume()
        val started = CompletableDeferred<Unit>()
        val work = async {
            rejects("UNLOCK_CANCELLED") {
                gate.runUnlocked<Unit> {
                    attempts++
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        started.await()
        gate.pause()
        gate.resume()
        work.await()
        assertEquals(1, attempts)
        assertEquals(2, gate.runUnlocked { ++attempts })
    }

    @Test fun onlyLocalDeadlineExpiryIsEligibleForRecovery() {
        val directory = Directory(emptyMap(), 510L, 605L)
        directory.checkDeadline(509, 604)
        for ((elapsed, wall) in listOf(510L to 604L, 509L to 605L)) {
            val error = runCatching { directory.checkDeadline(elapsed, wall) }.exceptionOrNull()
            assertTrue(error is ExpiredAuthorization)
            assertEquals("AUTHORIZATION_STALE", (error as ChirpException).code)
        }
        val rollback = ChirpException("AUTHORIZATION_STALE")
        assertFalse(rollback is ExpiredAuthorization)
        assertFalse(rollback.interruption)
    }

    @Test fun onlyThePreviouslySelectedActiveDeviceCanContinue() {
        val slot = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, false)
        val queued = slot.copy(device = hexId(45), pending = true)
        fun index(active: IdentitySlot? = slot, selected: String? = alice.account) = AccountIndex(
            listOf(AccountChoice(alice.account, active, queued)), selected, null)
        assertEquals(slot, index().activeForRecovery(alice))
        rejects("IDENTITY_CHANGED") { index().activeForRecovery(alice.copy(id = queued.device)) }
        rejects("IDENTITY_CHANGED") { index(active = null).activeForRecovery(alice) }
        rejects("IDENTITY_CHANGED") { index(selected = null).activeForRecovery(alice) }
        rejects("IDENTITY_CHANGED") { index().activeForRecovery(alice.copy(fingerprint = bob.fingerprint)) }
        rejects("IDENTITY_CHANGED") { index().activeForRecovery(bob) }
    }

    @Test fun promotedEnrollmentsResumeWithTheOriginalEnvelopeBinding() {
        for (name in listOf("Alice", null)) {
            val form = ApplicationRecord(hexId(44), name)
            val pending = IdentitySlot(alice.account, alice.id, alice.fingerprint, form, pending = true)
            val promoted = pending.copy(pending = false)
            fun index(active: IdentitySlot?, queued: IdentitySlot?) = AccountIndex(
                listOf(AccountChoice(alice.account, active, queued)), alice.account, null)
            rejects("IDENTITY_CHANGED") { index(null, pending).activeForRecovery(alice) }
            val current = index(promoted, null)
            assertEquals(promoted, current.activeForRecovery(alice))
            assertNull(PairingAttempt(alice.account, alice.id).savedIn(current.choices))
            rejects("IDENTITY_CHANGED") { current.activeForRecovery(alice.copy(id = bob.id)) }
            if (name != null) rejects("IDENTITY_CHANGED") {
                index(promoted.copy(application = form.copy(correcting = true)), null).activeForRecovery(alice)
            }
        }
    }
}
