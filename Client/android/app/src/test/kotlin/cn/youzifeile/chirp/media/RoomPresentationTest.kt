package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import org.junit.Assert.*
import org.junit.Test

class RoomPresentationTest {
    private val roster = formalRoom()
    private val me = roster.place.entry
    private val people = roster.authors
    private val login = VerificationLogin()
    private val choices = trio.drop(1).mapIndexed { index, (entry, ref) ->
        VerificationChoice(RoomVerification(fixture, roster.place.room, roster.audience.session, me,
            hexId(entry), alice, ref, login), people[index + 1], null)
    }
    private val view = RoomSecurity(SecurityLevel.Verified, memberCount = 3,
        mine = people.drop(1).map { SecurityPair(me, it.entry, PairStatus.Complete) })
    private val third = choices.last()
    private val offer = third.copy(invitation = Invitation(hexId(33), carol.account, carol.id,
        carol.fingerprint, third.target.incoming))

    @Test fun incomingAndResumableChecksStayAboveCompletedDevicesEvenWithoutReports() {
        for (security in listOf(view, RoomSecurity.Pending)) {
            val rows = security.verificationRows(people, listOf(offer, choices.first()), choices.first())
            assertEquals(listOf(CheckAction.Review, CheckAction.Resume), rows.map { it.action })
            assertTrue(rows.none { it.folded })
            assertEquals(offer, rows.first().choice)
        }
        assertTrue(view.verificationRows(people, choices, null).all { it.folded })
        val changed = third.copy(target = third.target.copy(login = VerificationLogin()))
        assertTrue(view.verificationRows(people, choices, changed).all { it.folded })
        assertTrue(RoomSecurity.Unsafe.verificationRows(people, listOf(offer), third).isEmpty())
    }

    @Test fun onlyLocalPairsHaveActionsAndMissingReportsNeverMeanRefusal() {
        val pending = view.copy(level = SecurityLevel.Limited, mine = listOf(
            view.mine[0].copy(status = PairStatus.Pending), view.mine[1].copy(status = PairStatus.CheckDevice)),
            others = listOf(SecurityPair(people[1].entry, people[2].entry, PairStatus.Incomplete)))
        val rows = pending.verificationRows(people, choices, null)
        assertEquals(listOf(CheckAction.Start, CheckAction.Repeat), rows.map { it.action })
        assertEquals(PairStatus.Pending, rows.last().status)
        assertFalse(rows.any { it.folded })
        assertEquals(1, pending.othersIncomplete)
        assertEquals(0, pending.othersPending)
        assertNull(pending.verificationRows(people, emptyList(), null).first().choice)
    }

    @Test fun ringUsesUnroundedTimeAndNeverContinuesThePreviousRound() {
        val sample = Rotation(2, "scheduled_rotation", 100, 200, 10_000, 10_500, 3,
            null, null, 3, false, 0, 0, 500, 11_000)
        val schedule = KeySchedule(sample, ScheduleMode.Confirmed)
        assertEquals(1L, schedule.countdown(10_499))
        assertEquals(.0001f, schedule.ringFraction(10_499, 3))
        assertNull(schedule.ringFraction(499, 3))
        assertNull(schedule.ringFraction(10_500, 3))
        assertNull(schedule.ringFraction(11_000, 3))
        assertNull(schedule.ringFraction(500, 2))
        assertNull(schedule.copy(mode = ScheduleMode.Previous).ringFraction(500, 3))
    }
}
