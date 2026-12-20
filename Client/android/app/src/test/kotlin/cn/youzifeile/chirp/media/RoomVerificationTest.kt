package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class RoomVerificationTest {
    private val login = VerificationLogin()
    private val roster = formalRoom(verified = listOf(Friend(bob, "Old note", "windows")))
    private val target = RoomVerification(fixture, roster.place.room, roster.audience.session, roster.place.entry,
        hexId(18), alice, bob, login)
    private val offer = Invitation(hexId(33), bob.account, bob.id, bob.fingerprint, target.incoming)
    private val local = Profile(alice.account, "Self", 1, null)
    private val room = LobbyRoom(target.room, "Room", "", false, true,
        roster.authors.map { RoomPerson(it.entry, it.account, it.nickname) }, 0, true)
    private val lobby = Lobby(local, listOf(room), listOf(offer), Maintenance.Off)
    private val signed = SignedIn(alice, false, lobby, mapOf(bob.account to Profile(bob.account, "Guest", 1, null)),
        trio.associate { it.second.id to it.second }, FriendList(), null, verificationLogin = login)

    @Test fun eitherStreamCanArriveFirstAndRechecksAreActionable() {
        assertTrue(signed.verificationChoices(emptyList(), roster.authors).isEmpty())
        val first = signed.copy(lobby = lobby.copy(invitations = emptyList()))
        assertNull(first.verificationChoices(listOf(target), roster.authors).single().invitation)
        val third = target.copy(peerEntry = hexId(24), peer = carol)
        val actions = signed.verificationChoices(listOf(third, target), roster.authors)
        assertEquals(offer, actions.first().invitation)
        assertEquals(RoomIdentity.Verified, actions.first().author.identity)
        assertNull(actions.last().invitation)
        assertEquals("Guest", signed.verificationLabel(bob))
        val other = bob.copy(id = hexId(44), fingerprint = hexId(45, 48))
        assertEquals("Old note", signed.copy(friends = FriendList(1, listOf(Friend(other, "Old note", "windows"))))
            .verificationLabel(bob))
    }

    @Test fun staleLoginRootCertificateAndEntryNeverRebind() {
        for (bad in listOf(target.copy(login = VerificationLogin()), target.copy(localEntry = hexId(90)),
            target.copy(peerEntry = hexId(91)), target.copy(peer = bob.copy(root = carol.root)),
            target.copy(local = alice.copy(root = carol.root)), target.copy(peer = bob.copy(fingerprint = carol.fingerprint)))) {
            assertTrue(signed.verificationChoices(listOf(bad), roster.authors).isEmpty())
        }
        assertTrue(signed.copy(allowed = signed.allowed - bob.id).verificationChoices(listOf(target), roster.authors).isEmpty())
        assertTrue(signed.verificationChoices(listOf(target), roster.authors.drop(1)).isEmpty())
        assertNull(lobby.copy(rooms = listOf(room.copy(members = room.members.drop(1)))).incoming(target))
        assertNull(lobby.copy(rooms = listOf(room.copy(members = room.members.take(1)))).incoming(target))
        assertNull(lobby.copy(invitations = listOf(offer, offer.copy(id = hexId(34)))).incoming(target))
        assertNull(lobby.incoming(target.copy(session = hexId(35))))
        assertNull(lobby.copy(invitations = listOf(offer.copy(context = target.incoming.copy(toHash = carol.fingerprint))))
            .incoming(target))
    }

    @Test fun noEmptyMissingOrShortTagCanReachFinish() {
        val packet = fields("kind" to "tag")
        for (v in listOf(null, "wire", ByteArray(0), ByteArray(47), ByteArray(49))) {
            rejects("SAS_TAG_INVALID") { (packet + ("wire" to v)).confirmationTag() }
        }
        rejects("SAS_TAG_INVALID") { packet.confirmationTag() }
        rejects("SAS_TAG_INVALID") { fields("kind" to "flight", "wire" to ByteArray(48)).confirmationTag() }
        assertEquals(48, (packet + ("wire" to ByteArray(48))).confirmationTag().size)
    }

    @Test fun waitsOnlyForTheOriginalPairAndChecksDeadlineAndIdAgain() = runTest {
        var state = VerificationState.Rebuilding
        var live = true
        val attempt = VerificationStart(target, { state }, { true }) {}
        attempt.bind(offer.id)
        rejects("VERIFICATION_ENDED") { attempt.bind(offer.id) }
        rejects("VERIFICATION_ENDED") { attempt.checkId(hexId(55)) }
        val waiting = async { attempt.awaitReady { verify(live, "VERIFICATION_ENDED") } }
        yield()
        assertFalse(waiting.isCompleted)
        state = VerificationState.Ready
        waiting.await()
        state = VerificationState.Rebuilding
        val timeout = async { rejects("VERIFICATION_ENDED") { attempt.awaitReady { verify(live, "VERIFICATION_ENDED") } } }
        yield()
        live = false
        timeout.await()
        state = VerificationState.Ended
        rejects("VERIFICATION_ENDED") { attempt.awaitReady {} }
        attempt.close()
        state = VerificationState.Ready
        rejects("VERIFICATION_ENDED") { attempt.requireCurrent() }
    }
}
