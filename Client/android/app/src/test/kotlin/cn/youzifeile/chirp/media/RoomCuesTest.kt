package cn.youzifeile.chirp.media

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomCuesTest {
    private fun request(id: String, local: Boolean = true, expires: Long = 30_000) = WaitingRequest(
        RoomMember(id, "a", "b", false, null), WaitingStatus.verification,
        if (local) listOf(WaitingPair(RoomMember("self", "c", "d", true, null), TrustResult.missing, null))
        else emptyList(), expires, true)

    private class Playback(scope: TestScope) : CuePlayer {
        val played = mutableListOf<Pair<Long, PresenceSound>>()
        val sounds = RoomCues(scope, { scope.testScheduler.currentTime }, this)
        private val scheduler = scope.testScheduler
        var playing = false
        override var verificationFinished = false
        var fail = false
        var prepareMS = 0L

        override suspend fun play(sound: PresenceSound, valid: () -> Boolean) {
            check(!playing)
            delay(prepareMS)
            if (!valid()) return
            played.add(scheduler.currentTime to sound)
            if (fail) throw IllegalStateException()
            playing = true
            try { delay(1_000) } finally { playing = false }
        }
        override fun releaseVerification() {}
        fun update(vararg requests: WaitingRequest, started: Boolean = true, listening: Boolean = true,
                   muted: Set<String> = emptySet(), roster: Set<String>? = null) {
            sounds.update("self", roster, started, listening, requests.map { it.id }.toSet(), requests.toList(), muted)
        }
    }

    @Test fun repeatsFiveSecondsAfterCompletionAndOnlyForOutstandingLocalWork() = runTest {
        val p = Playback(this)
        val target = request("a")
        p.update(target, started = false)
        runCurrent()
        assertTrue(p.played.isEmpty())
        p.update(target)
        advanceTimeBy(500)
        p.update(target, request("b", local = false))
        advanceTimeBy(5_500)
        assertEquals(listOf(0L to PresenceSound.Verification), p.played)
        runCurrent()
        assertEquals(6_000L to PresenceSound.Verification, p.played.last())
        p.update(request("a", local = false), request("b", local = false))
        advanceUntilIdle()
        assertEquals(2, p.played.size)
        assertFalse(p.playing)
    }

    @Test fun verificationArrivingAfterPlaybackButBeforeItsCallbackGetsAFreshCue() = runTest {
        val p = Playback(this)
        val first = request("a", local = false)
        p.update(first)
        runCurrent()
        p.verificationFinished = true
        p.update(first, request("b", local = false))
        p.verificationFinished = false
        runCurrent()
        assertEquals(listOf(PresenceSound.Verification, PresenceSound.Verification), p.played.map { it.second })
        advanceUntilIdle()
        assertEquals(2, p.played.size)
    }

    @Test fun mutedRequestsAreIndependentAndPausedPlaybackDoesNotReplayHistory() = runTest {
        val p = Playback(this)
        val one = request("one")
        val two = request("two")
        p.update(one, two, request("self"))
        runCurrent()
        p.update(one, two, muted = setOf("one"))
        runCurrent()
        assertTrue(p.playing)
        p.update(one, two, muted = setOf("one", "two"))
        runCurrent()
        assertFalse(p.playing)
        p.update(one, request("other", local = false), listening = false, roster = setOf("self"))
        p.update(one, request("other", local = false), roster = setOf("self", "new"))
        runCurrent()
        assertEquals(listOf(PresenceSound.Verification, PresenceSound.Verification), p.played.map { it.second })
        p.update()
        advanceUntilIdle()
        assertEquals(2, p.played.size)
    }

    @Test fun aQueuedOrPreparingCueChecksItsDeadlineAgainBeforePlayback() = runTest {
        val p = Playback(this)
        p.update(request("a", expires = 500), roster = setOf("self"))
        advanceUntilIdle()
        assertEquals(listOf(0L to PresenceSound.Joined), p.played)
        p.prepareMS = 500
        p.update(request("b", expires = testScheduler.currentTime + 250))
        advanceUntilIdle()
        assertEquals(1, p.played.size)
    }

    @Test fun routeChangeDropsOldCuesButKeepsTheRepeatIntervalAndStopDiscardsEverything() = runTest {
        val p = Playback(this)
        p.update(request("a"))
        advanceTimeBy(100)
        p.update(request("a"), roster = setOf("self"))
        p.sounds.outputChanged()
        runCurrent()
        assertFalse(p.playing)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(0L to PresenceSound.Verification, 5_100L to PresenceSound.Verification), p.played)
        p.sounds.silence()
        advanceUntilIdle()
        assertFalse(p.playing)
        assertEquals(2, p.played.size)
    }

    @Test fun coalescesConsecutiveMembershipCuesAndContinuesAfterPlaybackFailure() = runTest {
        val p = Playback(this)
        p.update(roster = setOf("self"))
        runCurrent()
        p.update(roster = setOf("self", "a"))
        p.update(roster = setOf("self", "a", "b"))
        p.update(roster = setOf("self", "b"))
        advanceUntilIdle()
        assertEquals(listOf(PresenceSound.Joined, PresenceSound.Joined, PresenceSound.Left), p.played.map { it.second })
        p.fail = true
        p.update(request("a", expires = 10_000))
        advanceUntilIdle()
        assertEquals(listOf(3_000L, 8_000L), p.played.drop(3).map { it.first })
    }
}
