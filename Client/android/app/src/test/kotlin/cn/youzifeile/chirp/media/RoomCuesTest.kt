package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.media.RoomSound.*
import cn.youzifeile.chirp.media.SecurityLevel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomCuesTest {
    private class Playback(scope: TestScope) : CuePlayer {
        val played = mutableListOf<RoomClip>()
        val finished = mutableListOf<RoomSound>()
        val effects = mutableListOf<Pair<Long, Long>>()
        var key = SecurityScope("room", "session", "self", 1)
        val now = { scope.testScheduler.currentTime }
        val gate = WarningGate(scope, now, { key }) { effects.add(now() to it) }
        var chinese = true
        var output: CueResult? = null
        var fail = false
        var prepare = 0L
        var busy = false
        val sounds = RoomCues(scope, now, this, gate, { chinese }) { output }

        override suspend fun play(clip: RoomClip, deadline: Long, started: suspend (Long) -> Unit): CueResult {
            check(!busy)
            busy = true
            try {
                delay(prepare)
                if (fail) error("synthetic failure")
                output?.let { return it }
                if (now() >= deadline) return CueResult.Failed
                played.add(clip)
                started(now())
                delay(1000)
                finished.add(clip.sound)
                return CueResult.Started
            } finally { busy = false }
        }
        fun update(level: SecurityLevel, count: Int = 2, revision: Long = key.rosterRevision,
                   ready: Boolean = true, listen: Boolean = true) {
            key = key.copy(rosterRevision = revision)
            val roster = (1 until count).map { "peer$it" }.toSet() + key.entry
            sounds.update(RoomSecurity(level, key), roster.takeIf { ready }, listen)
        }
        fun change(id: Long, to: SecurityLevel = Limited) =
            SecurityChange(key, id, if (to == Limited) Verified else Limited, to, 0, 1)
        fun downgrade(id: Long = 1) = change(id).also { gate.arm(it); sounds.changed(it) }
    }

    @Test fun waitingSoloNewcomerRepeatedSnapshotsAndUnchangedGradesHaveNoAlerts() = runTest {
        val p = Playback(this)
        p.sounds.update(RoomSecurity.Connecting, null, true)
        p.update(Solo, 1)
        advanceUntilIdle()
        p.update(Pending, 2, 2, ready = false)
        p.update(Limited, 2, 2)
        advanceUntilIdle()
        p.update(Pending)
        p.update(Limited, 3, 3)
        p.update(Limited, 3)
        advanceUntilIdle()
        p.update(Solo, 1, 4)
        advanceUntilIdle()
        assertEquals(listOf(Joined, Joined, Joined, Left), p.finished)
        val newcomer = Playback(this)
        newcomer.update(Limited, 3)
        advanceUntilIdle()
        assertEquals(listOf(Joined), newcomer.finished)
    }

    @Test fun snapshotFirstDowngradeReplacesJoinBeforePermitAndKeepsPlayingThroughRenewal() = runTest {
        val p = Playback(this)
        p.update(Verified)
        advanceUntilIdle()
        p.key = p.key.copy(rosterRevision = 2)
        val event = p.change(1)
        p.gate.arm(event)
        p.update(Limited, 3, ready = false)
        p.update(Limited, 3)
        runCurrent()
        assertEquals(listOf(Joined), p.finished)
        p.sounds.changed(event)
        p.sounds.changed(event)
        runCurrent()
        p.sounds.update(RoomSecurity.Pending, null, true)
        p.update(Pending, 3)
        p.update(Limited, 3)
        p.sounds.membership(false)
        p.sounds.membership(true)
        advanceUntilIdle()
        assertEquals(listOf(Joined, Warning), p.finished)
        assertEquals(listOf(1000L to 1300L, 1000L to 0L), p.effects)
    }

    @Test fun pendingHoldsAnOrdinaryJoinOnlyWithinItsOriginalLifetime() = runTest {
        val p = Playback(this)
        p.update(Verified)
        advanceUntilIdle()
        p.update(Pending, 3, 2)
        advanceTimeBy(100)
        p.chinese = false
        p.update(Verified, 3)
        advanceUntilIdle()
        assertEquals(listOf(RoomClip(Joined, true), RoomClip(Joined, true)), p.played)
        p.update(Pending, 4, 3)
        advanceTimeBy(3000)
        p.update(Verified, 4)
        p.update(Pending, 5, 4)
        advanceTimeBy(100)
        p.update(Limited, 5)
        p.downgrade()
        advanceUntilIdle()
        assertEquals(listOf(Joined, Joined, Warning), p.finished)
        assertEquals("sounds/EN/WarningEN.mp3", p.played.last().path)
    }

    @Test fun finalVerificationPlaysOneRecoveryEvenIfTheRouteIsStillOpening() = runTest {
        val p = Playback(this)
        p.sounds.membership(false)
        p.update(Limited)
        p.update(Pending)
        p.update(Verified)
        p.output = CueResult.Unavailable
        val event = p.change(1, Verified).copy(done = 1)
        p.sounds.changed(event)
        advanceTimeBy(150)
        p.sounds.routeChanged()
        p.output = null
        repeat(3) {
            p.update(Verified)
            p.sounds.changed(event)
        }
        advanceUntilIdle()
        assertEquals(listOf(Restored), p.finished)
        assertEquals("sounds/CN/SecurityRestoredCN.mp3", p.played.single().path)
        assertTrue(p.effects.isEmpty())
    }

    @Test fun noDelayedRecoveryAfterMuteRosterChangeOrRouteTimeout() = runTest {
        for (reason in listOf("mute", "roster", "timeout")) {
            val p = Playback(this)
            p.sounds.membership(false)
            p.update(Limited)
            p.update(Verified)
            p.output = CueResult.Unavailable
            val event = p.change(1, Verified).copy(done = 1)
            p.sounds.changed(event)
            advanceTimeBy(100)
            when (reason) {
                "mute" -> p.update(Verified, listen = false)
                "roster" -> p.update(Pending, 3, 2)
                "timeout" -> {
                    advanceTimeBy(2500)
                    p.sounds.routeChanged()
                    advanceTimeBy(500)
                }
            }
            p.output = null
            p.update(Verified)
            p.sounds.changed(event)
            advanceUntilIdle()
            assertTrue(reason, p.played.isEmpty())
        }
    }

    @Test fun announcementsFollowTheEventLanguageAndANewWarningPreemptsRecovery() = runTest {
        val p = Playback(this)
        p.sounds.membership(false)
        p.update(Limited)
        p.update(Verified)
        p.sounds.changed(p.change(1, Verified))
        runCurrent()
        p.update(Limited)
        p.chinese = false
        p.downgrade(2)
        runCurrent()
        p.chinese = true
        p.update(Verified)
        p.sounds.changed(p.change(3, Verified))
        advanceUntilIdle()
        assertEquals(listOf("sounds/CN/SecurityRestoredCN.mp3", "sounds/EN/WarningEN.mp3",
            "sounds/CN/SecurityRestoredCN.mp3"), p.played.map { it.path })
        assertEquals(listOf(Warning, Restored), p.finished)
    }

    @Test fun timeoutIsFromTheBarrierAndALateOutputDoesNotRequeueOrReleaseTheNextWarning() = runTest {
        val p = Playback(this)
        p.update(Limited, ready = false)
        val event = p.change(1)
        p.gate.arm(event)
        advanceTimeBy(245)
        p.prepare = 100
        p.sounds.changed(event)
        advanceTimeBy(54)
        assertEquals(300L, p.gate.until)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(0L, p.gate.until)
        assertTrue(p.played.isEmpty())
        p.sounds.changed(event)
        advanceTimeBy(10)
        val next = p.downgrade(3)
        advanceTimeBy(40)
        assertFalse(p.gate.acknowledge(event, CueResult.Started))
        assertEquals(610L, p.gate.until)
        assertEquals(listOf(Warning), p.played.map { it.sound })
        advanceUntilIdle()
        assertEquals(listOf(Warning, Warning), p.finished)
        assertEquals(listOf(0L to 300L, 300L to 0L, 310L to 610L, 610L to 0L), p.effects)
        p.gate.arm(next)
        assertEquals(0L, p.gate.until)
    }

    @Test fun fiveFieldsAndTheCurrentRosterMustMatchAndAcknowledgementIsSingleUse() = runTest {
        val p = Playback(this)
        val event = p.change(9)
        p.gate.arm(event)
        val key = p.key
        for (other in listOf(key.copy(entry = "old"), key.copy(room = "old"), key.copy(session = "old"),
            key.copy(rosterRevision = 2))) {
            assertFalse(p.gate.acknowledge(event.copy(scope = other), CueResult.Started))
            p.key = other
            assertFalse(p.gate.acknowledge(event, CueResult.Muted))
            p.key = key
        }
        assertFalse(p.gate.acknowledge(event.copy(eventId = 8), CueResult.Started))
        assertTrue(p.gate.acknowledge(event, CueResult.Started))
        assertFalse(p.gate.acknowledge(event, CueResult.Failed))
        p.gate.arm(p.change(10))
        advanceTimeBy(300)
        assertFalse(p.gate.acknowledge(p.change(10), CueResult.Started))
        assertEquals(0L, p.gate.until)
    }

    @Test fun mutedUnavailableAndPlayerFailuresReleaseWithoutReplayingAfterRecovery() = runTest {
        for (outcome in listOf(CueResult.Muted, CueResult.Unavailable, CueResult.Failed)) {
            val p = Playback(this)
            p.output = outcome
            p.update(Limited)
            val event = p.downgrade()
            assertEquals(0L, p.gate.until)
            p.output = null
            p.update(Limited)
            p.sounds.changed(event)
            p.fail = true
            p.downgrade(3)
            runCurrent()
            assertEquals(0L, p.gate.until)
            advanceUntilIdle()
            assertTrue(p.played.isEmpty())
        }
    }

    @Test fun interruptionBeforeStartAndStaleRosterDiscardWaitingWork() = runTest {
        val p = Playback(this)
        p.prepare = 200
        p.update(Limited)
        p.downgrade()
        runCurrent()
        p.update(Limited, listen = false)
        assertEquals(0L, p.gate.until)
        p.update(Limited)
        p.sounds.invitations(setOf("one"))
        p.sounds.invitations(emptySet())
        p.downgrade(3)
        runCurrent()
        p.update(Solo, 1, 2)
        advanceUntilIdle()
        assertEquals(listOf(Left), p.finished)
        p.update(Verified, 2, 3)
        p.sounds.silence()
        p.update(Verified, 2)
        advanceUntilIdle()
        assertEquals(listOf(Left), p.finished)
    }

    @Test fun invitationIdsAreConsumedOnceIncludingWhenMutedAndSurviveTheOrdinaryToggle() = runTest {
        val p = Playback(this)
        p.update(Verified, listen = false)
        p.sounds.invitations(setOf("one"))
        p.sounds.membership(false)
        p.update(Verified)
        repeat(4) { p.sounds.invitations(setOf("one", "two")) }
        advanceUntilIdle()
        p.sounds.invitations(emptySet())
        p.sounds.invitations(setOf("two"))
        advanceUntilIdle()
        assertEquals(listOf(Invitation), p.finished)
        assertEquals("sounds/verification_needed.m4a", p.played.single().path)
    }

    @Test fun unsafeAndLeavingDiscardPendingAudioAndANewCallStartsFromItsOwnBaseline() = runTest {
        val p = Playback(this)
        p.update(Limited)
        val old = p.downgrade()
        runCurrent()
        p.sounds.update(RoomSecurity.Unsafe, null, true)
        p.sounds.invitations(setOf("unsafe"))
        p.update(Limited)
        p.sounds.invitations(setOf("unsafe"))
        advanceUntilIdle()
        assertTrue(p.finished.isEmpty())
        p.key = p.key.copy(session = "next", entry = "new")
        p.update(Limited)
        p.sounds.changed(old)
        advanceUntilIdle()
        assertEquals(listOf(Joined), p.finished)
        p.update(Verified)
        p.sounds.changed(p.change(1, Verified))
        p.sounds.invitations(setOf("leaving"))
        p.sounds.silence()
        advanceUntilIdle()
        assertEquals(listOf(Joined), p.finished)
    }

    @Test fun aLateOutputAnnouncesOnlyTheCurrentInvitationAndPlaysJoinThenLeave() = runTest {
        val p = Playback(this)
        p.update(Solo, 1)
        advanceUntilIdle()
        p.output = CueResult.Unavailable
        p.update(Limited, 2, 2)
        p.sounds.invitations(setOf("gone", "current"))
        advanceTimeBy(200)
        p.sounds.routeChanged()
        p.output = null
        repeat(3) { p.sounds.invitations(setOf("current")) }
        advanceUntilIdle()
        p.update(Solo, 1, 3)
        advanceUntilIdle()
        assertEquals(listOf(Joined, Joined, Invitation, Left), p.finished)
    }

    @Test fun liveInvitationSurvivesLateTelecomWithoutAnotherDirectoryUpdate() = runTest {
        val p = Playback(this)
        p.sounds.membership(false)
        p.update(Limited)
        p.output = CueResult.Unavailable
        p.sounds.invitations(setOf("current"))
        advanceTimeBy(200)
        p.output = null
        advanceUntilIdle()
        p.sounds.invitations(setOf("current"))
        advanceUntilIdle()
        assertEquals(listOf(Invitation), p.finished)
    }

    @Test fun switchingDeviceBeforeStartDoesNotConsumeAnInvitation() = runTest {
        val p = Playback(this)
        p.sounds.membership(false)
        p.update(Limited)
        p.prepare = 200
        p.sounds.invitations(setOf("current"))
        runCurrent()
        p.sounds.routeChanged()
        advanceUntilIdle()
        p.sounds.routeChanged()
        p.sounds.invitations(setOf("current"))
        advanceUntilIdle()
        assertEquals(listOf(Invitation), p.finished)
    }

    @Test fun systemHoldDoesNotReplayAndOrdinaryChangesCoalesceAndExpire() = runTest {
        val p = Playback(this)
        p.update(Solo, 1)
        runCurrent()
        p.update(Limited, 2, 2)
        p.update(Limited, 3, 3)
        p.update(Limited, 2, 4)
        advanceUntilIdle()
        assertEquals(listOf(Joined, Joined, Left), p.finished)
        p.update(Solo, 1, 5, listen = false)
        p.update(Solo, 1)
        p.prepare = 3500
        p.update(Limited, 2, 6)
        advanceUntilIdle()
        assertEquals(listOf(Joined, Joined, Left), p.finished)
    }
}
