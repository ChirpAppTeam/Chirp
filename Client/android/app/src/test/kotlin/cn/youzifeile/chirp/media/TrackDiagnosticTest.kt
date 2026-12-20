package cn.youzifeile.chirp.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackDiagnosticTest {
    private val broken = TrackDiagnostic("first", true, false, "GOOD", null, null, 0, 1, null, true,
        trackID = "track", decryptionFailed = true)

    @Test fun adjacentDisplayKeepsOnlyTheSameReceiverAndOriginalDeadlines() {
        val token = Any()
        val live = broken.copy(receiver = token, measuredAt = 1000, lastDecryptedAt = 995, decryptionFailed = false)
        val old = ReceptionSample("a", 1000, setOf("first", "replaced"), listOf(
            live, live.copy(identity = "replaced", receiver = Any()), live.copy(lastDecryptedAt = null),
            live.copy(muted = true), live.copy(playable = false), live.copy(decryptionFailed = true)))
        val monitor = CallReception()
        monitor.record(old, "a", 1000)
        monitor.carry("a", "b", 1100) { it.receiver === token }
        val kept = checkNotNull(monitor.current("b", 1100))
        assertEquals(old.copy(participants = setOf("first"), tracks = listOf(live)), kept)
        assertEquals(105L, kept.tracks.single().authenticatedAgeMS(1100))
        assertEquals(kept, monitor.record(old.copy(at = 1200), "b", 1200))
        assertNull(monitor.current("b", 4000))
        monitor.record(old, "a", 1000)
        monitor.carry("a", "b", 1200) { false }
        assertNull(monitor.current("b", 1200))
        monitor.record(old, "a", 1000)
        monitor.carry("a", "b", 1200) { true }
        monitor.carry("b", "c", 1300) { true }
        assertNull(monitor.current("c", 1300))
    }

    @Test fun invalidOrOverflowedClockValuesStayUnknown() {
        assertEquals(25.0, trackMilliseconds(0.025)!!, 0.00001)
        assertEquals(0.0, trackMilliseconds(0.0)!!, 0.0)
        for (invalid in listOf(null, -0.01, Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE))
            assertNull(trackMilliseconds(invalid))
        assertNull(broken.copy(lastDecryptedAt = 101, measuredAt = 100).lastDecryptionMS)
        assertEquals(1L, broken.copy(lastDecryptedAt = 99, measuredAt = 100).lastDecryptionMS)
    }

    @Test fun failuresNeedNewPacketsAndNoInterveningSuccess() {
        val retry = DecryptionRecovery()
        assertNull(retry.observe(listOf(broken), 0))
        assertNull(retry.observe(listOf(broken), 5_000))
        assertNull(retry.observe(listOf(broken.copy(received = 2, lastDecryptedAt = 2_000)), 6_000))
        assertNull(retry.observe(listOf(broken.copy(received = 3)), 10_999))
        assertEquals(DecryptionRecovery.Action.Recover("first"), retry.observe(listOf(broken.copy(received = 4)), 11_000))
        assertNull(retry.observe(listOf(broken), 12_000))
        assertNull(retry.observe(listOf(broken.copy(received = 4, muted = true)), 18_000))
        assertNull(retry.observe(listOf(broken.copy(received = 5)), 19_000))
    }

    @Test fun repairsArePerMemberAndBounded() {
        val retry = DecryptionRecovery()
        fun sample(index: Int, name: String): DecryptionRecovery.Action? {
            val at = index * 6000L
            val track = broken.copy(identity = name, trackID = "track-$index")
            assertNull(retry.observe(listOf(track), at))
            return retry.observe(listOf(track.copy(received = 8)), at + 5000)
        }
        assertEquals(DecryptionRecovery.Action.Recover("first"), sample(0, "first"))
        assertEquals(DecryptionRecovery.Action.Recover("first"), sample(1, "first"))
        assertEquals(DecryptionRecovery.Action.Recover("second"), sample(2, "second"))
        assertEquals(DecryptionRecovery.Action.Stop, sample(3, "first"))
        assertEquals(DecryptionRecovery.Action.Recover("first"), sample(12, "first"))
    }

    @Test fun subscriptionAndTransportAreNotProofOfDecryption() {
        val pending = broken.copy(decryptionFailed = false)
        assertEquals(MemberAudioStatus.NoTransport, memberAudioStatus(false, listOf(pending)))
        assertEquals(MemberAudioStatus.NoTrack, memberAudioStatus(true, emptyList()))
        assertEquals(MemberAudioStatus.Waiting, memberAudioStatus(true, listOf(pending)))
        assertEquals(MemberAudioStatus.Muted, memberAudioStatus(true, listOf(broken.copy(muted = true))))
        assertEquals(MemberAudioStatus.SubscriptionFailed, memberAudioStatus(true, listOf(broken.copy(subscriptionFailed = true))))
        assertEquals(MemberAudioStatus.DecryptionFailed, memberAudioStatus(true, listOf(broken)))
        assertEquals(MemberAudioStatus.Verified, memberAudioStatus(true, listOf(pending.copy(lastDecryptedAt = 9, measuredAt = 10))))
        assertEquals(MemberAudioStatus.NotPlayable, memberAudioStatus(true, listOf(pending.copy(playable = false))))
        assertFalse(pending.awaitingAudio) // DTX and normal silence do not block entry.
    }

    @Test fun displayedAuthenticationRequiresAnEncryptedFrameWithinTheMeasurementWindow() {
        val track = broken.copy(decryptionFailed = false, lastDecryptedAt = 900, measuredAt = 1_000)
        assertEquals(230L, track.authenticatedAgeMS(1_130))
        assertNull(track.authenticatedAgeMS(999))
        for (invalid in listOf(track.copy(encrypted = false), track.copy(lastDecryptedAt = -1),
            track.copy(lastDecryptedAt = 1_001), track.copy(lastDecryptedAt = null))) {
            assertNull(invalid.authenticatedAgeMS(1_130))
            assertEquals(MemberAudioStatus.Waiting, memberAudioStatus(true, listOf(track, invalid)))
        }
        assertEquals(MemberAudioStatus.Unsubscribed, memberAudioStatus(true, listOf(track.copy(subscribed = false))))
        assertEquals(MemberAudioStatus.NetworkLost, memberAudioStatus(true, listOf(track.copy(quality = "LOST"))))
    }

    @Test fun initialPlaybackIsRequiredOnlyBeforeEntryAndOnlyWhenListening() {
        val opening = EntryReadiness(false, true, true, false, true, false)
        assertFalse(opening.ready)
        assertTrue(opening.awaitingAudio)
        assertTrue(opening.copy(playable = true).ready)
        assertTrue(opening.copy(listening = false).ready)
        assertTrue(opening.copy(entered = true).ready)
        // The system holds audio only. The already admitted data session
        // still depends on both the connection and a current permit.
        val held = opening.copy(entered = true, held = true)
        assertTrue(held.ready)
        assertFalse(held.copy(permitted = false).ready)
        assertFalse(held.copy(connected = false).ready)
        for (blocked in listOf(opening.copy(held = true, playable = true),
            opening.copy(connected = false, listening = false), opening.copy(entered = true, permitted = false))) {
            assertFalse(blocked.ready)
            assertFalse(blocked.awaitingAudio)
        }
    }

    @Test fun onlyContinuousUnplayableAudioIsDelayedAndRetryIsPerMember() {
        val monitor = CallReception()
        val a = broken.copy(playable = false, decryptionFailed = false)
        val b = a.copy(identity = "second", subscribed = false)
        val both = setOf("first", "second")
        fun record(time: Long, first: TrackDiagnostic = a) =
            monitor.record(ReceptionSample("r", time, both, listOf(first, b)), "r", time)!!.delayed
        assertTrue(record(0).isEmpty())
        assertTrue(record(2_999).isEmpty())
        assertEquals(both, record(3_000))
        monitor.retrying(setOf("second"))
        assertEquals(setOf("first"), record(3_100))
        assertTrue(record(3_200, a.copy(muted = true)).isEmpty())
        assertTrue(record(5_000, a.copy(playable = true)).isEmpty())
        assertEquals(setOf("second"), record(6_100))
        assertTrue(record(9_100).isEmpty())
    }

    @Test fun aMuteWithinTheSameClockTickCancelsTheDelayedWarning() {
        val monitor = CallReception()
        fun record(time: Long, muted: Boolean = false) = monitor.record(ReceptionSample("r", time,
            setOf("first"), listOf(broken.copy(playable = false, muted = muted))), "r", time)!!.delayed
        assertTrue(record(0).isEmpty())
        assertTrue(record(2_000).isEmpty())
        assertEquals(setOf("first"), record(3_000))
        assertTrue(record(3_000, muted = true).isEmpty())
        assertTrue(record(3_000).isEmpty())
        assertTrue(record(3_001).isEmpty())
    }

    @Test fun expiredOutOfOrderAndCrossRoundSamplesCannotAuthorizeARetry() {
        val monitor = CallReception()
        val sample = ReceptionSample("a", 1000, setOf("first"), listOf(broken.copy(subscribed = false)))
        assertNull(monitor.record(sample, "a", 999))
        assertNull(monitor.record(sample, "b", 1000))
        assertEquals(sample, monitor.record(sample, "a", 1001))
        assertEquals(sample, monitor.record(sample.copy(at = 999), "a", 1002))
        assertEquals(sample, monitor.current("a", 3999))
        assertNull(monitor.current("a", 4000))
        val next = sample.copy(at = 4001)
        assertEquals(next, monitor.record(next, "a", 4001))
        assertNull(monitor.current(null, 4002))
        assertNull(monitor.current("a", 4003))
    }
}
