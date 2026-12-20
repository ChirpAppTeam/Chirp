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

    @Test fun onlyExactFormalPositionsAndBothFingerprintsCanJoin() {
        val target = RoomVerification(fixture, source.room, hexId(31), source.entry, hexId(32), alice, bob, VerificationLogin())
        val invitation = Invitation(hexId(33), bob.account, bob.id, bob.fingerprint, target.incoming)
        val open = target.openBody()
        assertEquals(setOf("target", "target_device", "room_context"), open.keys)
        assertEquals(bob.account, open.bin("target").hex())
        assertEquals(bob.id, open.bin("target_device").hex())
        assertEquals(target.outgoing, SasRoomContext.parse(open["room_context"]))
        val accepted = target.join(invitation)
        assertEquals(target.incoming, SasRoomContext.parse(accepted.body()["room_context"]))
        assertEquals(invitation.id, accepted.id.hex())
        for (stale in listOf(target.copy(room = "other"), target.copy(localEntry = hexId(39)),
            target.copy(peerEntry = hexId(40)), target.copy(session = hexId(41)),
            target.copy(peer = bob.copy(fingerprint = hexId(42, 48))),
            target.copy(local = alice.copy(fingerprint = hexId(43, 48))))) {
            rejects("VERIFICATION_ENDED") { stale.join(invitation) }
        }
        rejects("VERIFICATION_ENDED") { target.join(invitation.copy(device = hexId(35))) }
        rejects("VERIFICATION_ENDED") { target.join(invitation.copy(account = hexId(36))) }
        rejects { invitation.copy(fingerprint = hexId(37, 48)) }
    }

    @Test fun invitationsCannotOmitContextOrSilentlyPickBetweenOffers() {
        val target = RoomVerification(fixture, source.room, hexId(45), source.entry, hexId(46), alice, bob, VerificationLogin())
        val context = target.incoming.wire()
        val row = fields("room_context" to context, "id" to hexId(47).unhex(), "account" to bob.account.unhex(),
            "device" to bob.id.unhex(), "fingerprint" to bob.fingerprint.unhex(48))
        val one = Invitation.parse(row)
        val both = listOf(one, one.copy(id = hexId(48)))
        assertNull(both.singleOrNull(target::matches))
        assertNotEquals(target.join(one).id.hex(), target.join(both.last()).id.hex())
        for (key in row.keys) rejects { Invitation.parse(row - key) }
        for (key in context.keys) rejects { Invitation.parse(row + ("room_context" to (context - key))) }
        for (bad in listOf(null, context + ("extra" to true), context + ("session" to ByteArray(31)),
            context + ("from_entry" to source.entry), context + ("to_entry" to "bad"), context + ("room" to " "),
            context + ("from_hash" to ByteArray(48)), context + ("to_hash" to ByteArray(47)))) {
            rejects { Invitation.parse(row + ("room_context" to bad)) }
        }
        rejects { Invitation.parse(row + ("hash" to ByteArray(48))) }
    }

    @Test fun validatesTheSameSourceAndDestinationAtConfirmation() {
        val pending = RoomSwitch(source, room)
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
        val request = RoomSwitch(source, room)
        assertNull(request.invalidReason(source, lobby))
        assertEquals("GROUP_STATE_CHANGED", request.invalidReason(source, seats))
        assertEquals("GROUP_STATE_CHANGED", request.invalidReason(null, lobby))
        assertEquals("ROOM_FULL", request.invalidReason(source, lobby.copy(rooms = listOf(held.copy(hasPlace = false)))))
        assertEquals("MAINTENANCE", request.invalidReason(source, lobby.copy(maintenance = Maintenance(3, true, 5, 60))))
    }

    @Test fun destinationIsRecheckedAfterReleasingTheSource() {
        val picked = RoomSwitch(source, room)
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
                if (path == step) Reply(403, "DENIED") else Reply(200, fields())
            }
            rejects("CLIENT_ROOM_ENTRY_DENIED") { api.reserve(api.preflight(room.id, "demo-room")) }
            rejects("DENIED") { api.reserve(api.preflight(room.id, "")) }
        }
        val full = TestGateway { path, _, _ ->
            if (path == "/room/reserve") Reply(409, "ROOM_FULL") else Reply(200, fields())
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
                    Reply(200, if (path == "/room/reserve") hexId(3) else fields())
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
                "/room/preflight" -> Reply(200, fields())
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

    @Test fun filtersCountReservationsKeepHeldSeatsAndMatchDuplicateNamesById() {
        val full = room.copy(id = "Day-1", waiting = 10)
        val held = full.copy(id = "Day-2", hasPlace = true)
        val open = room.copy(id = "Day-3", passwordRequired = false)
        val busy = open.copy(id = "Day-4", members = listOf(RoomPerson(hexId(8), bob.account, "Sky")))
        val rooms = listOf(full, open, held, busy)
        fun results(filter: RoomFilter, query: String = "") = DirectorySearch(query).rooms(rooms, "", filter)
        assertEquals(rooms, results(RoomFilter.All, room.name))
        assertEquals(listOf(full, held, busy), results(RoomFilter.Occupied))
        assertEquals(listOf(open, held, busy), results(RoomFilter.Available))
        assertEquals(listOf(open, busy), results(RoomFilter.Open))
        assertEquals(listOf(held), results(RoomFilter.Available, "day-2"))
        assertEquals(listOf(busy), results(RoomFilter.Occupied, "sky"))
        assertTrue(results(RoomFilter.Open, "day-2").isEmpty())
        rejects("GROUP_STATE_CHANGED") { full.reservationIn(lobby.copy(rooms = listOf(held))) }
    }

    @Test fun firstEntryChecksOnceAndConsumesOnlyThisLoginsPreflight() = runTest {
        val log = mutableListOf<String>()
        val api = TestGateway { path, wire, _ ->
            log += path
            assertEquals(room.id, Cbor.decode(wire).obj().text("room"))
            Reply(200, if (path == "/room/reserve") hexId(7) else fields())
        }
        val plan = RoomAttempt(api, room, null, "isolated", { 0 }, { lobby }, { null })
        val place = plan.enter(null, { error("no source") }) { check, destination ->
            assertEquals(room, destination())
            rejects("GROUP_STATE_CHANGED") { TestGateway().reserve(check) }
            val result = api.reserve(check)
            rejects("GROUP_STATE_CHANGED") { api.reserve(check) }
            result
        }
        assertEquals(Admission(room.id, hexId(7)), place)
        assertEquals(listOf("/room/preflight", "/room/reserve"), log)
        rejects("GROUP_STATE_CHANGED") { plan.enter(null, { error("release") }) { _, _ -> error("reserve") } }
    }

    @Test fun oneSwitchChoiceSpansBothChecksReleaseAndReservation() = runTest {
        for (interrupt in listOf("none", "first", "second", "release", "reserve")) {
            var current: Admission? = source
            val order = mutableListOf<String>()
            lateinit var plan: RoomAttempt
            fun stage(name: String) {
                order += name
                if (interrupt == name) plan.microphone.stop()
                assertFalse(plan.microphone.ready(null, true, true))
                assertNull(plan.microphone.permission)
            }
            val api = TestGateway { path, _, _ ->
                if (path == "/room/preflight") {
                    stage(if (order.isEmpty()) "first" else "second")
                    Reply(200, fields())
                } else {
                    assertEquals("/room/reserve", path)
                    stage("reserve")
                    Reply(200, hexId(8))
                }
            }
            plan = RoomAttempt(api, room, source, "isolated", { 0 }, { lobby }, { current })
            val mic = plan.microphone
            val preview = plan.inspect()
            val place = plan.enter(preview, {
                assertEquals(source, it)
                stage("release")
                current = null
                true
            }) { check, destination ->
                assertEquals(room, destination())
                api.reserve(check).also { mic.bind(api, it) }
            }
            assertEquals(listOf("first", "second", "release", "reserve"), order)
            assertTrue(mic.observe(api, checkNotNull(place), "target"))
            assertEquals(interrupt == "none", mic.ready("a", true, true))
        }
    }

    @Test fun previewRecheckOrSelectionFailureCannotReleaseTheOriginalCall() = runTest {
        for (fault in listOf("denied", "full", "replaced", "login", "renamed", "maintenance", "expired", "cancelled")) {
            var now = 100L
            var current: Admission? = source
            var rooms = lobby
            var loggedIn = true
            var count = 0
            lateinit var plan: RoomAttempt
            val api = TestGateway { path, _, _ ->
                assertEquals("/room/preflight", path)
                if (++count == 2) when (fault) {
                    "denied" -> return@TestGateway Reply(403, "DENIED")
                    "full" -> rooms = lobby.copy(rooms = listOf(room.copy(waiting = 10)))
                    "replaced" -> rooms = lobby.copy(rooms = listOf(room.copy(id = "same-name")))
                    "login" -> loggedIn = false
                    "renamed" -> rooms = lobby.copy(rooms = listOf(room.copy(name = "same-id")))
                    "maintenance" -> rooms = lobby.copy(maintenance = Maintenance(8, true, 15, 90))
                    "expired" -> now += 60_000
                    "cancelled" -> plan.close()
                }
                Reply(200, fields())
            }
            plan = RoomAttempt(api, room, source, "isolated", { now }, {
                verify(loggedIn, "SESSION_ENDED")
                rooms
            }, { current })
            val preview = plan.inspect()
            assertEquals(1, count)
            rejects("GROUP_STATE_CHANGED") {
                plan.enter(RoomSwitch(source, room), { error("release") }) { _, _ -> error("reserve") }
            }
            val reason = when (fault) {
                "denied" -> "CLIENT_ROOM_ENTRY_DENIED"
                "full" -> "ROOM_FULL"
                "expired" -> "CONFIRMATION_EXPIRED"
                "maintenance" -> "MAINTENANCE"
                "login" -> "SESSION_ENDED"
                else -> "GROUP_STATE_CHANGED"
            }
            rejects(reason) {
                plan.enter(preview, { current = null; true }) { _, _ -> error("reserve") }
            }
            assertEquals(2, count)
            assertEquals(source, current)
            assertFalse(plan.releasing || plan.released)
        }
    }

    @Test fun previewExpiresAtSixtySecondsAndCannotSurviveAReentryOrCancellation() = runTest {
        for (end in listOf("clock", "cancel", "reentry")) {
            var time = 90L
            var current = source
            var checks = 0
            val api = TestGateway { path, _, _ ->
                assertEquals("/room/preflight", path)
                checks++
                Reply(200, fields())
            }
            val plan = RoomAttempt(api, room, source, "isolated", { time }, { lobby }, { current })
            val preview = plan.inspect()
            time += 59_999L
            assertNull(plan.invalidReason(lobby))
            when (end) {
                "clock" -> time++
                "cancel" -> plan.close()
                else -> current = source.copy(entry = hexId(88))
            }
            rejects(if (end == "clock") "CONFIRMATION_EXPIRED" else "GROUP_STATE_CHANGED") {
                plan.enter(preview, { error("stale release") }) { _, _ -> error("reserve") }
            }
            assertEquals(1, checks)
        }
    }

    @Test fun cancelDuringRecheckDoesNotWithdrawEvenIfTheCheckArrivesLate() = runTest {
        val sent = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var checks = 0
        val api = TestGateway { path, _, _ ->
            assertEquals("/room/preflight", path)
            if (++checks == 2) {
                sent.complete(Unit)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
            }
            Reply(200, fields())
        }
        val plan = RoomAttempt(api, room, source, "isolated", { 0 }, { lobby }, { source })
        val preview = plan.inspect()
        val task = launch {
            plan.enter(preview, { error("release") }) { _, _ -> error("reserve") }
        }
        sent.await()
        task.cancel()
        gate.complete(Unit)
        task.join()
        assertTrue(task.isCancelled)
        assertFalse(plan.releasing)
    }

    @Test fun switchWaitsForExactReleaseAndNeverReservesAfterCancellationOrAnUnknownReceipt() = runTest {
        for (outcome in listOf("absent", "reservation", "admission", "wrong", "unknown", "cancel", "changed", "full")) {
            val sent = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var current: Admission? = source
            var rooms = lobby
            val order = mutableListOf<String>()
            val api = TestGateway { path, wire, _ ->
                val body = Cbor.decode(wire).obj()
                order += path
                if (path != "/room/leave") {
                    assertEquals(room.id, body.text("room"))
                    assertEquals("isolated", body.text("password"))
                }
                when (path) {
                    "/room/preflight" -> Reply(200, fields())
                    "/room/leave" -> {
                        assertEquals(source.fields, body)
                        sent.complete(Unit)
                        gate.await()
                        if (outcome == "changed") rooms = lobby.copy(rooms = listOf(room.copy(id = "duplicate")))
                        val released = when (outcome) {
                            "unknown" -> "other"
                            "reservation", "absent" -> outcome
                            else -> "admission"
                        }
                        Reply(200, fields("entry_id" to if (outcome == "wrong") hexId(2) else source.entry,
                            "released" to released))
                    }
                    "/room/reserve" -> if (outcome == "full") Reply(409, "ROOM_FULL") else Reply(200, hexId(6))
                    else -> error(path)
                }
            }
            val plan = RoomAttempt(api, room, source, "isolated", { 0 }, { rooms }, { current })
            val preview = plan.inspect()
            var result: Admission? = null
            val task = launch {
                suspend fun perform() {
                    result = plan.enter(preview, { from ->
                        current = null
                        runCatching { api.leaveRoom(from) }.isSuccess
                    }) { check, destination ->
                        destination()
                        api.reserve(check)
                    }
                }
                when (outcome) {
                    "changed" -> rejects("GROUP_STATE_CHANGED") { perform() }
                    "full" -> rejects("ROOM_FULL") { perform() }
                    else -> perform()
                }
            }
            sent.await()
            assertNull(current)
            assertFalse(plan.released)
            val expected = listOf("/room/preflight", "/room/preflight", "/room/leave")
            assertEquals(expected, order)
            if (outcome == "cancel") task.cancel()
            gate.complete(Unit)
            task.join()
            val confirmed = outcome !in setOf("wrong", "unknown")
            assertEquals(confirmed, plan.released)
            val reserved = confirmed && outcome !in setOf("cancel", "changed")
            assertEquals(if (reserved) expected + "/room/reserve" else expected, order)
            assertEquals(if (reserved && outcome != "full") Admission(room.id, hexId(6)) else null, result)
        }
    }
}
