package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SmoothJoinTest {
    private val source = Admission("friends", hexId(1))
    private val room = LobbyRoom("day", "晨光", "露台", true, false, emptyList(), 0, false)
    private val lobby = Lobby(Profile(alice.account, "Alice", 1, null), listOf(room), emptyList(), Maintenance.Off)

    @Test fun directoryKeepsSiteOrderAndFoldsDisplayNamesButNeverIdentityText() {
        val tea = room.copy(name = "Tea", description = "Reading", members = listOf(RoomPerson(hexId(2), alice.account, "Élodie")))
        val book = room.copy(id = "novel", name = "Book café", description = "Reading",
            members = listOf(RoomPerson(hexId(3), bob.account, "小雨")))
        val space = room.copy(id = "space", name = "公开大厅", isDefault = true)
        val rooms = listOf(tea, book, space)
        fun search(q: String) = DirectorySearch(q).rooms(rooms, "Public lobby")
        assertEquals(listOf(tea), search("  elodie　"))
        assertEquals(listOf(book), search("小雨"))
        assertEquals(listOf(book), search("CAFE\u0301"))
        assertEquals(listOf(tea, book), search("readING"))
        assertEquals(listOf(space), search("lobby"))
        assertSame(rooms, search(" "))
        assertTrue(search("\u0301").isEmpty())
        assertFalse(DirectorySearch("a").identifier("á"))
        assertTrue(DirectorySearch("a").identifier("A"))
    }

    @Test fun directoryAndQrReuseOnlyTheExactRoomDeviceAndInvitation() {
        val target = RoomVerification(hexId(31), 7, source.entry, hexId(32), bob)
        val invitation = Invitation(hexId(33), bob.account, bob.id, bob.fingerprint)
        val another = invitation.copy(id = hexId(34), device = hexId(35))
        val changed = invitation.copy(id = hexId(36), fingerprint = hexId(37, 48))
        val rooms = listOf(target)
        val directory = VerificationRequest.bind(PeerTarget(bob.account), null, rooms)
        assertEquals(target.target, directory.target)
        assertEquals(target, directory.room)
        assertNull(directory.accepting(another))
        assertNull(directory.accepting(changed))
        assertNull(VerificationRequest.bind(PeerTarget.from(another), null, rooms).room)
        rejects("IDENTITY_CHANGED") { VerificationRequest.bind(PeerTarget.from(another), target, rooms) }
        val accepted = checkNotNull(directory.accepting(invitation))
        assertEquals(accepted, accepted.accepting(invitation))
        assertNull(accepted.accepting(invitation.copy(id = hexId(38))))
        for (stale in listOf(target.copy(revision = 8), target.copy(localEntry = hexId(39)),
            target.copy(peerEntry = hexId(40)), target.copy(session = hexId(41)))) {
            rejects("GROUP_STATE_CHANGED") { accepted.requireCurrent(listOf(stale)) }
        }
    }

    @Test fun roomShowsEveryIncomingOfferAndDoesNotChooseBetweenMatches() {
        val room = RoomVerification(hexId(45), 7, source.entry, hexId(46), bob)
        val one = Invitation(hexId(47), bob.account, bob.id, bob.fingerprint)
        val both = listOf(one, one.copy(id = hexId(48)))
        val request = VerificationRequest(room.target, room)
        assertNull(InvitationConflict(request, emptyList()).continuation)
        assertNull(InvitationConflict(request, both).continuation)
        assertEquals(one, InvitationConflict(request, listOf(one)).continuation)
        val options = VerificationOptions(listOf(room), both)
        assertEquals(both, options.incoming.filter { it.second == room }.map { it.first })
        assertTrue(options.outgoing.isEmpty())
        assertEquals(listOf(room), VerificationOptions(listOf(room), listOf(one.copy(device = hexId(49)))).outgoing)
    }

    @Test fun validatesTheSameSourceAndDestinationAtConfirmation() {
        val pending = RoomSwitch(source, room, "secret phrase")
        pending.validate(source, lobby)
        rejects("GROUP_STATE_CHANGED") { pending.validate(source.copy(entry = hexId(2)), lobby) }
        rejects("GROUP_STATE_CHANGED") { pending.validate(null, lobby) }
        for (other in listOf(room.copy(name = "晚风"), room.copy(passwordRequired = false), room.copy(hasPlace = true))) {
            rejects("GROUP_STATE_CHANGED") { pending.validate(source, lobby.copy(rooms = listOf(other))) }
        }
        rejects("ROOM_FULL") { pending.validate(source, lobby.copy(rooms = listOf(room.copy(waiting = 10)))) }
        rejects("MAINTENANCE") { pending.validate(source, lobby.copy(maintenance = Maintenance(5, true, 5, 60))) }
    }

    @Test fun aKnownReservationCanBeRetriedEvenAtCapacityAndSwitchesInvalidateLive() {
        val held = room.copy(hasPlace = true, waiting = 10)
        val seats = lobby.copy(rooms = listOf(held))
        assertTrue(held.full)
        assertTrue(held.canRequestPlace)
        assertSame(held, held.destinationIn(seats))
        val request = RoomSwitch(source, room, "password")
        assertNull(request.invalidReason(source, lobby))
        assertEquals("GROUP_STATE_CHANGED", request.invalidReason(source, seats))
        assertEquals("GROUP_STATE_CHANGED", request.invalidReason(null, lobby))
        assertEquals("ROOM_FULL", request.invalidReason(source, lobby.copy(rooms = listOf(held.copy(hasPlace = false)))))
        assertEquals("MAINTENANCE", request.invalidReason(source, lobby.copy(maintenance = Maintenance(3, true, 5, 60))))
    }

    @Test fun destinationIsRecheckedAfterReleasingTheSource() {
        val picked = RoomSwitch(source, room, "secret phrase")
        picked.validate(source, lobby)
        val latest = room.copy(waiting = 2)
        assertSame(latest, picked.target.reservationIn(lobby.copy(rooms = listOf(latest))))
        for (list in listOf(emptyList(), listOf(room.copy(name = "晚风")), listOf(room.copy(passwordRequired = false)),
                listOf(room, room))) {
            rejects("GROUP_STATE_CHANGED") { picked.target.reservationIn(lobby.copy(rooms = list)) }
        }
        rejects("MAINTENANCE") { picked.target.reservationIn(lobby.copy(maintenance = Maintenance(6, true, 5, 60))) }
    }

    @Test fun afterPreflightTheServerCanReuseTheLastSeatDespiteLobbyLag() {
        for (hasPlace in listOf(false, true)) {
            val latest = room.copy(waiting = 10, hasPlace = hasPlace)
            val seats = lobby.copy(rooms = listOf(latest))
            assertTrue(latest.full)
            assertSame(latest, room.reservationIn(seats))
            rejects(if (hasPlace) "GROUP_STATE_CHANGED" else "ROOM_FULL") { room.destinationIn(seats) }
        }
    }

    @Test fun denialHasTheSamePasswordHintBeforeAndAfterPreflight() = runTest {
        for (step in listOf("/room/preflight", "/room/reserve")) {
            val api = TestGateway { path, _, _ ->
                if (path == step) Reply(403, "DENIED") else Reply(200, true)
            }
            rejects("CLIENT_ROOM_ENTRY_DENIED") { api.reserve(api.preflight(room.id, "demo-room")) }
            rejects("DENIED") { api.reserve(api.preflight(room.id, "")) }
        }
        val full = TestGateway { path, _, _ ->
            if (path == "/room/reserve") Reply(409, "ROOM_FULL") else Reply(200, true)
        }
        rejects("ROOM_FULL") { full.reserve(full.preflight(room.id, "demo-room")) }
    }

    @Test fun cancellationDuringReserveStillReleasesTheExactPlace() = runTest {
        val posted = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()
        val api = TestGateway { path, wire, _ ->
            val body = Cbor.decode(wire).obj()
            log.add(path)
            when (path) {
                "/room/preflight", "/room/reserve" -> {
                    assertEquals(fields("room" to room.id, "password" to "private", "voice_profile" to VOICE_PROFILE), body)
                    if (path == "/room/reserve") { posted.complete(Unit); reply.await() }
                    Reply(200, hexId(3))
                }
                "/room/leave" -> {
                    assertEquals(Admission(room.id, hexId(3)).fields, body)
                    Reply(200, fields("entry_id" to hexId(3), "released" to "reservation"))
                }
                else -> error(path)
            }
        }
        val request = api.preflight(room.id, "private")
        rejects("GROUP_STATE_CHANGED") { TestGateway().reserve(request) }
        val work = launch { api.reserve(request); fail("cancelled reservation returned") }
        posted.await()
        val exit = RoomExit(work, null)
        work.cancel()
        val draining = launch { exit.awaitRelease() }
        yield()
        assertFalse(draining.isCompleted)
        reply.complete(Unit)
        draining.join()
        assertTrue(work.isCompleted)
        assertEquals(listOf("/room/preflight", "/room/reserve", "/room/leave"), log)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun taskExitWaitsForOnlyItsOwnJobsWithinASingleDeadline() = runTest {
        val reservation = launch { delay(2_500) }
        val withdrawal = launch { delay(6_000) }
        val next = launch { delay(5_000) }
        RoomExit(reservation, withdrawal).awaitRelease()
        assertEquals(3_000L, testScheduler.currentTime)
        assertTrue(reservation.isCompleted)
        assertTrue(withdrawal.isActive)
        assertTrue(next.isActive)
        withdrawal.cancel()
        next.cancel()
    }

    @Test fun cancelledReservationRequiresAMatchingReleaseReceipt() = runTest {
        val posted = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val api = TestGateway { path, _, _ ->
            when (path) {
                "/room/preflight" -> Reply(200, true)
                "/room/reserve" -> { posted.complete(Unit); reply.await(); Reply(200, hexId(9)) }
                "/room/leave" -> Reply(200, fields("entry_id" to hexId(10), "released" to "reservation"))
                else -> error(path)
            }
        }
        val request = api.preflight(room.id, "private")
        var failure: String? = null
        val work = launch {
            try { api.reserve(request) } catch (e: ChirpException) { failure = e.code }
        }
        posted.await()
        work.cancel()
        reply.complete(Unit)
        RoomExit(work, null).awaitRelease()
        assertEquals("RESERVATION_RELEASE_UNKNOWN", failure)
    }

    @Test fun releaseRetriesOnlyUncertainTransportAndRequiresMatchingReceipt() = runTest {
        var count = 0
        val gateway = TestGateway { _, _, _ ->
            if (++count == 1) throw IOException()
            Reply(200, fields("entry_id" to source.entry, "released" to "absent"))
        }
        assertEquals(ReleasedPlace.absent, gateway.leaveRoom(source))
        assertEquals(2, count)
        rejects { gateway.leaveRoom(source.copy(entry = hexId(10))) }
        var denied = 0
        rejects("DENIED") { TestGateway { _, _, _ -> denied++; Reply(403, "DENIED") }.leaveRoom(source) }
        assertEquals(1, denied)
    }
}
