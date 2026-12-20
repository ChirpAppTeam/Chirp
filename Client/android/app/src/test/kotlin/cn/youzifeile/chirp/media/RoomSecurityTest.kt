package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import org.junit.Assert.*
import org.junit.Test

class RoomSecurityTest {
    private fun round(n: Int, me: Int = 0, revision: Long = 14, id: Int = 70, session: Int = 51,
                      room: String = "lab"): RoundInputs {
        val refs = List(n) { DeviceRef(hexId(20 + it), alice.root, hexId(30 + it), hexId(40 + it, 48)) }
        val members = refs.mapIndexed { i, p -> RoomMember(hexId(1 + i), p.account, p.id, true, null) }
        return RoundInputs(fixture, Admission(room, members[me].entry), hexId(session), hexId(id),
            RoundKind.rebuild, null, revision, members, refs)
    }

    private fun RoomSecurityTracker.report(input: RoundInputs, vararg masks: Int?, at: Long = 0,
                                           now: Long = at, remaining: List<Int> = List(masks.size) { 3000 },
                                           conflict: Int? = null, rev: Long = 1): SecurityChange? {
        val rows = masks.mapIndexed { i, mask ->
            when {
                i == input.self -> listOf(rev, mask, 0, "local")
                i == conflict -> listOf(rev, null, 0, "conflict")
                mask == null -> listOf(rev, null, 0, "pending")
                else -> listOf(rev, mask, remaining[i], "fresh")
            }
        }
        val wire = Cbor.encode(listOf(input.revision, input.rosterHash, rows))
        return sample(input, parseTrustView(wire, input, checkNotNull(masks[input.self])), at, now)
    }

    @Test fun initialEvidenceExpiresAtTheOriginalBoundEvenAfterDelayedProjection() {
        val tracker = RoomSecurityTracker()
        val input = round(2)
        assertNull(tracker.report(input, 2, 1))
        val next = round(2, id = 71)
        val rows = listOf(TrustRow(1uL, 2, 0, "local"), TrustRow(1uL, 1, 990, "fresh"))
        assertNull(tracker.sample(next, rows, 710, 750, 1000))
        assertEquals(1000L, tracker.expires)
        assertEquals(SecurityLevel.Verified, tracker.view(999).level)
        assertEquals(SecurityLevel.Pending, tracker.view(1000).level)
        assertNull(tracker.sample(next, rows, 1010, 1020, 1000))
        assertEquals(SecurityLevel.Pending, tracker.view(1020).level)
        assertNull(tracker.report(next, 2, 1, at = 1030))
        assertEquals(SecurityLevel.Verified, tracker.view(1030).level)
    }

    @Test fun everySeatCountsEachUnorderedFormalPairOnce() {
        for ((n, total) in listOf(1 to 0, 2 to 1, 3 to 3, 10 to 45)) for (me in 0 until n) {
            val t = RoomSecurityTracker()
            val r = round(n, me)
            val masks = Array<Int?>(n) { ((1 shl n) - 1) xor (1 shl it) }
            assertNull(t.report(r, *masks))
            val state = t.view(0)
            assertEquals(if (n == 1) SecurityLevel.Solo else SecurityLevel.Verified, state.level)
            assertEquals(total, state.total)
            assertEquals(total, state.done)
            assertEquals(n > 1, state.allMine)
            assertEquals(n - 1, state.mine.size)
            assertTrue(state.mine.all { it.first == r.place.entry })
            val pairs = state.mine + state.others
            assertEquals(total, pairs.map { setOf(it.first, it.second) }.toSet().size)
            if (n == 10) {
                masks[(me + 1) % n] = null
                assertNull(t.report(r, *masks))
                assertEquals(36, t.view(0).done)
                assertEquals(SecurityLevel.Pending, t.view(0).level)
                assertFalse(t.view(0).allMine)
                masks[(me + 2) % n] = 0
                assertEquals(SecurityLevel.Limited, t.report(r, *masks)?.to)
                assertEquals(28, t.view(0).done)
                assertEquals(7, t.view(0).othersPending)
                assertEquals(8, t.view(0).othersIncomplete)
            }
        }
    }

    @Test fun trioProgressAndMyCompletionAreIndependentOfOtherMembers() {
        for (me in 0..2) {
            val t = RoomSecurityTracker()
            val r = round(3, me)
            assertNull(t.report(r, 2, 1, 0))
            assertEquals(1, t.view(0).done)
            assertFalse(t.view(0).allMine)
            assertNull(t.report(r, 6, 1, 1))
            val two = t.view(0)
            assertEquals(2, two.done)
            assertEquals(3, two.total)
            assertEquals(me == 0, two.allMine)
            assertEquals(SecurityLevel.Limited, two.level)
            if (me == 0) {
                assertEquals(1, two.othersIncomplete)
                assertFalse(two.copy(mine = two.mine.take(1)).allMine)
            }
            val first = checkNotNull(t.report(r, 6, 5, 3))
            assertEquals(SecurityScope("lab", r.session, r.place.entry, 14), first.scope)
            assertEquals(SecurityChange(first.scope, 1, SecurityLevel.Limited, SecurityLevel.Verified, 3, 3), first)
            assertEquals(3, t.view(0).done)
            assertTrue(t.view(0).allMine)
            assertNull(t.report(r, 6, 5, 3))
        }
    }

    @Test fun explicitZeroBeatsMissingEvidenceAndConflictTakesPrecedence() {
        val t = RoomSecurityTracker()
        val r = round(2, 1)
        assertEquals(RoomSecurity.Connecting, t.view(0))
        assertFalse(t.view(0).allMine)
        fun checkPair(other: Int?, own: Int, status: PairStatus, level: SecurityLevel) {
            t.report(r, other, own)
            val s = t.view(0)
            assertEquals(level, s.level)
            assertEquals(SecurityPair(r.place.entry, r.members[0].entry, status), s.mine.single())
            assertEquals(status == PairStatus.Complete, s.allMine)
        }
        checkPair(2, 0, PairStatus.CheckDevice, SecurityLevel.Limited)
        checkPair(null, 0, PairStatus.CheckDevice, SecurityLevel.Limited)
        checkPair(0, 1, PairStatus.WaitingForPeer, SecurityLevel.Limited)
        checkPair(null, 1, PairStatus.Pending, SecurityLevel.Pending)
        checkPair(2, 1, PairStatus.Complete, SecurityLevel.Verified)
        assertNull(t.report(r, null, 0, conflict = 0))
        assertEquals(SecurityLevel.Unsafe, t.view(0).level)
        assertFalse(t.view(0).allMine)
        assertEquals(2L, t.report(r, 2, 0)?.eventId)
    }

    @Test fun expireEachDirectionAtEqualityEvenWithoutAnotherPermit() {
        val t = RoomSecurityTracker()
        val r = round(3)
        assertNull(t.report(r, 6, 5, 3, at = 100, now = 149, remaining = listOf(0, 50, 400)))
        assertEquals(150L, t.expires)
        assertEquals(3, t.view(149).done)
        assertEquals(SecurityLevel.Pending, t.view(150).level)
        assertEquals(1, t.view(150).done)
        assertEquals(500L, t.expires)
        assertEquals(0, t.view(500).done)
        assertNull(t.expires)
        assertFalse(t.view(600).rosterChanged)
        assertNull(t.report(r, 6, 5, 3, at = 600))
        // A delayed decoder may consume the entire remaining lifetime.
        assertNull(t.report(r, 6, 0, 3, at = 700, now = 800, remaining = listOf(0, 100, 400)))
        assertEquals(SecurityLevel.Pending, t.view(800).level)
        assertEquals(1L, t.report(r, 6, 0, null, at = 900)?.eventId)
        assertNull(t.report(r, 6, 0, null, at = 901))
        assertEquals(2L, t.report(r, 6, 5, 3, at = 902)?.eventId)
    }

    @Test fun onlyAChangedActiveRevisionCanExplainPendingAndRebuildRetainsTheGrade() {
        val t = RoomSecurityTracker()
        val trio = round(3)
        assertNull(t.report(trio, 6, null, null))
        assertFalse(t.view(0).rosterChanged)
        assertNull(t.report(trio, 6, 1, 1))
        t.retire()
        assertEquals(RoomSecurity.Pending, t.view(0))
        assertFalse(t.view(0).allMine)
        val pair = round(2, revision = 15)
        repeat(3) {
            assertNull(t.report(pair, 2, null))
            assertTrue(t.view(0).rosterChanged)
        }
        assertEquals(SecurityLevel.Verified, t.report(pair, 2, 1)?.to)
        assertFalse(t.view(0).rosterChanged)
        t.retire()
        assertNull(t.report(round(2, revision = 15, id = 71), 2, null))
        assertFalse(t.view(0).rosterChanged)
        assertEquals(2L, t.report(round(3, revision = 16), 2, null, null)?.eventId)
        assertNull(t.report(round(1, revision = 17), 0))
        assertNull(t.report(round(2, revision = 18), 2, 1))
        assertEquals(3L, t.report(round(2, revision = 18), 0, 1)?.eventId)
        for (fresh in listOf(round(2, me = 1), round(2, session = 52), round(2, room = "other"))) {
            assertNull(t.report(fresh, 2, 1))
            assertEquals(1L, t.report(fresh, 0, 0)?.eventId)
        }
        t.reset()
        assertEquals(RoomSecurity.Connecting, t.view(0))
        assertNull(t.report(pair, 2, 1))
    }

    @Test fun rotationUsesOnlyTheActiveProjectionAndNeverReplaysTheUpgrade() {
        val t = RoomSecurityTracker()
        val old = round(2)
        val next = round(2, id = 71)
        // B08. The real Rust clock test covers sealing and the post-VERIFY_READY race.
        // Feed the corresponding 73 projections to Android, never a tentative row.
        for (second in 48..54) assertNull(t.report(old, 0, 0, at = second * 1000L))
        assertEquals(1L, t.report(old, 2, 1, at = 55_000, rev = 2)?.eventId)
        for (second in 56..59) assertNull(t.report(old, 2, 1, at = second * 1000L, rev = 2))
        t.retire()
        assertNull(t.report(next, 2, null, at = 60_000, rev = 2))
        assertEquals(SecurityLevel.Pending, t.view(60_000).level)
        assertFalse(t.view(60_000).rosterChanged)
        assertNull(t.report(next, 2, 1, at = 61_000, rev = 2))
        assertEquals(SecurityLevel.Verified, t.view(61_000).level)
        assertEquals(2L, t.report(next, 2, 0, at = 62_000, rev = 3)?.eventId)
    }
}
