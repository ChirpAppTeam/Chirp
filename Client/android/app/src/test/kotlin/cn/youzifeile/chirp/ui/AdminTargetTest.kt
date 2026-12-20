package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import org.junit.Assert.*
import org.junit.Test

class AdminTargetTest {
    private val profile = Profile(alice.account, "A", 1, null)
    private val peer = RoomPerson(hexId(91), bob.account, "B")
    private val room = LobbyRoom("friends", "Study", "", false, false, listOf(peer), 0, true)
    private val lobby = Lobby(profile, listOf(room), emptyList(), Maintenance.Off)
    private val account = SignedIn(alice, true, lobby, mapOf(profile.id to profile), emptyMap(), FriendList(), null)
    private val state = MainState(signed = account)
    private val call = CallState(room = room, phase = CallPhase.Connected, entryID = hexId(90))

    @Test fun expiredNetworkSamplesDoNotBlockSignedInActionsOrOverrideTheirOwnGuards() {
        for (status in ClockStatus.entries) {
            val idle = state.copy(busy = null, clock = ClockReading(status))
            assertTrue(idle.canJoin)
            assertTrue(idle.canManage)
            assertFalse(idle.copy(signed = null).canJoin)
            assertFalse(idle.copy(signed = null).canManage)
            assertFalse(idle.copy(signed = account.copy(admin = false)).canManage)
            assertFalse(idle.copy(adminNeedsRefresh = true).canManage)
            val window = Maintenance(1, true, 1, 2)
            val maintenance = idle.copy(signed = account.copy(lobby = lobby.copy(maintenance = window)))
            assertFalse(maintenance.canJoin)
            assertTrue(maintenance.canManage)
            val verifying = idle.copy(comparison = Comparison(hexId(94), ComparisonKind.Authorize, 100))
            for (blocked in listOf(verifying, idle.copy(checkingOnWake = true), idle.copy(busy = Operation.Saving))) {
                assertFalse(blocked.canJoin)
                assertFalse(blocked.canManage)
            }
        }
    }

    @Test fun onlyPersonalDeviceComparisonsRequireNetworkTime() {
        assertEquals(setOf(ComparisonKind.Request, ComparisonKind.Authorize),
            ComparisonKind.entries.filter { it.needsNetworkClock }.toSet())
    }

    @Test fun liveMemberActionsDoNotDependOnOpeningAdministrationFirst() {
        val action = AdminAction.Kick(room.id, peer.entry, peer)
        assertTrue(state.currentTarget(action, call))
        assertFalse(state.copy(signed = account.copy(admin = false)).currentTarget(action, call))
        assertFalse(state.currentTarget(AdminAction.Kick(room.id, peer.entry, peer.copy(account = alice.account)), call))
        assertFalse(state.currentTarget(AdminAction.Kick(room.id, peer.entry), call))
        val replaced = room.copy(members = listOf(peer.copy(entry = hexId(92))))
        assertFalse(state.copy(signed = account.copy(lobby = lobby.copy(rooms = listOf(replaced)))).currentTarget(action, call))
        assertFalse(state.currentTarget(AdminAction.Registration(false), call))
    }

    @Test fun waitingChallengeStopsWhenApplicantEntersOrCallChanges() {
        val pending = room.copy(members = emptyList(), waiting = 1)
        val snapshot = state.copy(signed = account.copy(lobby = lobby.copy(rooms = listOf(pending))))
        val applicant = RoomMember(peer.entry, peer.account, bob.id, false, null)
        val row = WaitingRequest(applicant, WaitingStatus.checking, emptyList(), 1_000, false)
        val now = call.copy(room = pending, admitted = true, waiting = listOf(row))
        val action = AdminAction.Kick(room.id, peer.entry, peer, AdminAction.Kick.WaitingTarget(now.entryID!!, bob.id))
        assertTrue(snapshot.currentTarget(action, now, 999))
        assertFalse(snapshot.currentTarget(action, now, 1_000))
        assertFalse(snapshot.currentTarget(action, now.copy(admitted = false)))
        assertFalse(snapshot.currentTarget(action, now.copy(room = pending.copy(id = "sameName"))))
        assertFalse(snapshot.currentTarget(action, now.copy(waiting = listOf(row.copy(applicant = applicant.copy(admitted = true))))))
        assertFalse(snapshot.currentTarget(action, now.copy(waiting = listOf(row.copy(applicant = applicant.copy(account = hexId(12)))))))
        assertFalse(state.currentTarget(action, now))
        val emptied = lobby.copy(rooms = listOf(pending.copy(waiting = 0)))
        assertFalse(snapshot.copy(signed = account.copy(lobby = emptied)).currentTarget(action, now))
        assertFalse(snapshot.currentTarget(action, now.copy(waiting = emptyList())))
        assertFalse(snapshot.currentTarget(action, now.copy(entryID = hexId(93))))
        assertFalse(snapshot.currentTarget(action, now.copy(phase = CallPhase.Leaving)))
        assertFalse(snapshot.currentTarget(action, now.copy(waiting = listOf(row.copy(applicant = applicant.copy(device = hexId(77)))))))
        assertEquals(fields("room" to room.id, "entry_id" to peer.entry), action.body())
    }
}
