package cn.youzifeile.chirp.data

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentBandwidthTest {
    @Test fun totalDeadlineIncludesAuthorizationWaitsAndDoesNotSwallowEarlierCancellation() = runTest {
        val error = runCatching {
            withinTransferLimit {
                delay(899_500)
                delay(1_000)
                error("expired transfer proceeded")
            }
        }.exceptionOrNull()
        assertEquals("CLIENT_NETWORK_TIMEOUT", (error as? ChirpException)?.code)
        assertTrue(checkNotNull(error).let { it is ChirpException && it.retryTransfer })
        assertEquals(900_000L, testScheduler.currentTime)
        val user = async { withinTransferLimit { delay(20_000); true } }
        runCurrent()
        user.cancelAndJoin()
        assertTrue(user.isCancelled)
        assertEquals(900_000L, testScheduler.currentTime)
    }

    @Test fun queuedRangeUsesNewVoiceBudgetAndRetriesShareTheDirection() = runTest {
        val budget = AttachmentBandwidth({ testScheduler.currentTime }, { delay(it) })
        assertEquals(128 * 1024, budget.acquire(NETWORK_CHUNK, false))
        val queued = async { budget.acquire(NETWORK_CHUNK, false) }
        runCurrent()
        assertFalse(queued.isCompleted)
        budget.policy = AttachmentPolicy.Constrained
        assertEquals(64 * 1024, queued.await())
        assertEquals(16L, testScheduler.currentTime)
        assertEquals(64 * 1024, budget.acquire(64 * 1024, false))
        assertEquals(141L, testScheduler.currentTime)
        assertEquals(9, budget.acquire(9, false))
        assertEquals(266L, testScheduler.currentTime)
    }

    @Test fun pausingClearsOldPacingDebtButDoesNotBankCredit() = runTest {
        val budget = AttachmentBandwidth({ testScheduler.currentTime }, { delay(it) })
        budget.policy = AttachmentPolicy.Constrained
        assertEquals(NETWORK_CHUNK, budget.acquire(NETWORK_CHUNK, true))
        budget.policy = AttachmentPolicy.Paused
        val next = async { budget.acquire(NETWORK_CHUNK, true) }
        advanceTimeBy(50)
        budget.policy = AttachmentPolicy.Normal
        assertEquals(NETWORK_CHUNK, next.await())
        assertEquals(100L, testScheduler.currentTime)
        advanceTimeBy(5_000)
        budget.acquire(NETWORK_CHUNK, true)
        budget.acquire(NETWORK_CHUNK, true)
        assertEquals(5_225L, testScheduler.currentTime)
    }

    @Test fun pausedTransferRechecksItsMediaPermit() = runTest {
        val budget = AttachmentBandwidth({ testScheduler.currentTime }, { delay(it) })
        budget.policy = AttachmentPolicy.Paused
        var permitted = true
        val waiting = async {
            runCatching { budget.acquire(64 * 1024, upload = false) { verify(permitted, "GROUP_LEASE_LOST") } }
        }
        runCurrent()
        permitted = false
        advanceTimeBy(30)
        assertTrue(waiting.isCompleted)
        assertEquals("GROUP_LEASE_LOST", (waiting.await().exceptionOrNull() as? ChirpException)?.code)
    }

    @Test fun queuedDownloadsCheckRevocationIndependentlyAndFreeCancelledSlots() = runTest {
        val budget = AttachmentBandwidth({ testScheduler.currentTime }, { delay(it) })
        budget.policy = AttachmentPolicy.Paused
        val first = async { budget.acquire(1024, upload = false) }
        var permission = true
        val later = async {
            runCatching { budget.acquire(1024, upload = false) { verify(permission, "GROUP_LEASE_LOST") } }
        }
        val rest = List(6) { async { budget.acquire(1024, upload = false) } }
        runCurrent()
        rejects("ATTACHMENT_BUSY") { budget.acquire(1024, upload = false) }
        permission = false
        advanceTimeBy(26)
        assertEquals("GROUP_LEASE_LOST", (later.await().exceptionOrNull() as? ChirpException)?.code)
        assertFalse(first.isCompleted)
        first.cancelAndJoin()
        rest.forEach { it.cancelAndJoin() }
        budget.policy = AttachmentPolicy.Normal
        assertEquals(37, budget.acquire(37, upload = false))
    }

    @Test fun directionsHaveSeparateBudgetsAndPausedRequestsAreCancellable() = runTest {
        val budget = AttachmentBandwidth({ testScheduler.currentTime }, { delay(it) })
        budget.policy = AttachmentPolicy.Constrained
        budget.acquire(NETWORK_CHUNK, true)
        budget.acquire(NETWORK_CHUNK, false)
        assertEquals(0, testScheduler.currentTime)
        budget.acquire(NETWORK_CHUNK, true)
        assertEquals(2000, testScheduler.currentTime)
        budget.policy = AttachmentPolicy.Paused
        var sent = false
        val pending = launch { budget.acquire(NETWORK_CHUNK, false); sent = true }
        advanceTimeBy(3000); assertFalse(sent)
        pending.cancelAndJoin()
        budget.policy = AttachmentPolicy.Normal
        budget.acquire(NETWORK_CHUNK, false)
        assertFalse(sent)
    }
}
