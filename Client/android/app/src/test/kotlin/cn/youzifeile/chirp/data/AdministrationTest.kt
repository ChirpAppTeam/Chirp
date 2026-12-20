package cn.youzifeile.chirp.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AdministrationTest {
    @Test fun certificateNoticeIsOnlyForAdminsInTheLastThirtyDays() {
        val now = 1_800_000_000L
        val expiry = now + 30 * 86_400
        assertEquals(expiry, onlineCertificateReminder(true, expiry, now))
        assertEquals(expiry, onlineCertificateReminder(true, expiry, expiry - 1))
        assertNull(onlineCertificateReminder(false, expiry, now))
        assertNull(onlineCertificateReminder(true, expiry, now - 1))
        assertNull(onlineCertificateReminder(true, expiry, expiry))
        assertNull(onlineCertificateReminder(true, expiry, expiry + 1))
        assertNull(onlineCertificateReminder(true, null, now))
    }

    private fun challenge(path: String, wire: ByteArray) =
        Reply(428, fields("operation" to path, "digest" to sha384(wire), "challenge" to hexId(5)))

    @Test fun onlyADeniedBanSuggestsCheckingForARemainingAdministrator() = runTest {
        val row = RegisteredDevice(hexId(1), "Robin", hexId(2), "01".repeat(48), false, false)
        var failure = Reply(403, "DENIED")
        val admin = Administration(TestGateway { path, wire, intent ->
            if (intent == null) challenge(path, wire) else failure
        }) { 0 }
        suspend fun denied(operation: AdminAction.Member.Operation, expected: String) {
            val intent = admin.prepare(AdminAction.Member(row, operation))
            rejects(expected) { admin.confirm(intent) }
            assertTrue(intent.wire.all { it == 0.toByte() })
            rejects("INTENT_EXPIRED") { admin.confirm(intent) }
        }
        denied(AdminAction.Member.Operation.Ban, "CLIENT_ADMIN_BAN_DENIED")
        denied(AdminAction.Member.Operation.BanDevice, "CLIENT_ADMIN_BAN_DENIED")
        denied(AdminAction.Member.Operation.Reset, "DENIED")
        failure = Reply(404, "NOT_FOUND")
        denied(AdminAction.Member.Operation.Ban, "NOT_FOUND")
        failure = Reply(403, "SESSION_ENDED")
        denied(AdminAction.Member.Operation.Ban, "CLIENT_HTTP_FAILURE")
    }

    @Test fun secondPostReusesExactCanonicalBytesAndCannotBeRepeated() = runTest {
        val seen = mutableListOf<ByteArray>()
        val action = AdminAction.Room(null, AdminAction.Room.Operation.Create, " 密林 ")
        val result = fields("room_id" to "study", "display_name" to "密林", "description" to "",
            "is_default" to false, "password_required" to false)
        val admin = Administration(TestGateway { path, wire, intent ->
            seen.add(wire.copyOf())
            assertEquals(action.path, path)
            assertEquals(fields("name" to "密林"), Cbor.decode(wire))
            if (intent == null) challenge(path, wire) else {
                assertEquals(hexId(5), intent)
                Reply(200, result)
            }
        }) { 0 }
        val first = admin.prepare(action)
        assertEquals(1, seen.size)
        assertEquals(result, admin.confirm(first))
        assertTrue(first.wire.all { it == 0.toByte() })
        rejects("INTENT_EXPIRED") { admin.confirm(first) }
        assertEquals(2, seen.size)
        assertArrayEquals(seen.first(), seen.last())
    }

    @Test fun structuredConfirmationsMustMatchTheReviewedRoomAndMaintenanceChange() = runTest {
        val room = LobbyRoom("study", "Maple", "", false, false, emptyList(), 0, false)
        val row = fields("room_id" to room.id, "display_name" to room.name, "description" to "",
            "is_default" to false, "password_required" to false)
        val window = fields("revision" to 3L, "active" to true, "started_at" to 1L, "deadline_at" to 61L)
        var result = row
        val admin = Administration(TestGateway { path, wire, intent ->
            if (intent == null) challenge(path, wire) else Reply(200, result)
        }) { 0 }
        val password = AdminAction.Room(room, AdminAction.Room.Operation.Password, "sample password")
        val ticket = admin.prepare(password)
        rejects { admin.confirm(ticket) }
        assertTrue(ticket.wire.all { it == 0.toByte() })
        rejects("INTENT_EXPIRED") { admin.confirm(ticket) }
        val rename = AdminAction.Room(room, AdminAction.Room.Operation.Rename, "Pine")
        rejects { admin.confirm(admin.prepare(rename)) }
        result = row + fields("room_id" to "other", "display_name" to "Pine")
        rejects { admin.confirm(admin.prepare(rename)) }
        result = window
        rejects { admin.confirm(admin.prepare(AdminAction.Window(1, 1))) }
        rejects { admin.confirm(admin.prepare(AdminAction.Window(2, 0))) }
        assertEquals(window, admin.confirm(admin.prepare(AdminAction.Window(2, 1))))
    }

    @Test fun refusesMismatchesTimeoutAndLatePreparationAfterDismissal() = runTest {
        val op = AdminAction.Registration(true)
        var elapsed = 5000L
        val started = CompletableDeferred<Unit>()
        val dismissed = CompletableDeferred<Unit>()
        var next = 0
        val admin = Administration(TestGateway { path, wire, intent ->
            assertNull(intent)
            when (++next) {
                1 -> challenge(path + "/wrong", wire)
                2 -> challenge(path, wire + 1.toByte())
                3 -> { started.complete(Unit); dismissed.await(); challenge(path, wire) }
                else -> challenge(path, wire)
            }
        }) { elapsed }
        repeat(2) { rejects("INTENT_EXPIRED") { admin.prepare(op) } }
        val stale = async { rejects("INTENT_EXPIRED") { admin.prepare(op) } }
        started.await()
        admin.close()
        dismissed.complete(Unit)
        stale.await()
        val pending = admin.prepare(op)
        elapsed += 60_000
        rejects("INTENT_EXPIRED") { admin.confirm(pending) }
        assertEquals(4, next)
    }

    @Test fun staleDirectoryCannotReplaceProfileAndMaintenanceHasAnExplicitEnd() {
        val old = Profile(alice.account, "松", 2, null)
        val next = old.copy(name = "杉", revision = 3)
        assertEquals(next, mapOf(old.id to next).mergeProfiles(listOf(old))[old.id])
        val maintenance = fields("revision" to 5L, "started_at" to 1L, "deadline_at" to 10L, "active" to true)
        val active = Maintenance.parse(maintenance)
        assertTrue(active.active)
        assertFalse(active.awaitingEnd(9L))
        assertTrue(active.awaitingEnd(10L))
        assertTrue(active.awaitingEnd(11L))
        assertFalse(Maintenance.Off.awaitingEnd(11L))
        rejects { Maintenance.parse(maintenance + ("active" to false)) }
        rejects { Maintenance.parse(maintenance + ("started_at" to 10L)) }
        rejects("INVALID_DURATION") { AdminAction.Window(5, 1441).body() }
    }

    @Test fun profilesStayBoundToTheirAccountRevisionAndAvatarDigest() = runTest {
        val png = byteArrayOf(1, 2, 3)
        val digest = sha384(png).hex()
        val row = fields("account" to alice.account.unhex(), "display_name" to "松", "profile_revision" to 3L)
        val picture = row + ("avatar_revision" to digest)
        var response: Any? = listOf(picture)
        val api = TestGateway { path, wire, _ ->
            val args = Cbor.decode(wire).obj()
            when (path) {
                "/profiles", "/profile/avatar/delete" -> assertTrue(args.isEmpty())
                "/profile/name" -> assertEquals("松", args.text("name"))
                "/profile/avatar/set" -> assertArrayEquals(png, args.bin("image"))
                "/profile/avatar" -> {
                    assertArrayEquals(alice.account.unhex(), args.bin("account"))
                    assertEquals(digest, args.text("revision"))
                }
                else -> error(path)
            }
            Reply(200, response)
        }
        val profile = api.profiles(alice.account).single()
        assertEquals(digest, profile.avatarRevision)
        // Comparison keys on the site fold U+0345 to Greek iota. The directory
        // still carries the original spelling, including for this valid name.
        response = listOf(row + ("display_name" to "\u0345"))
        assertEquals("\u0345", api.profiles(alice.account).single().name)
        for (bad in listOf(emptyList(), listOf(picture, picture), listOf(row + ("account" to bob.account.unhex())),
            listOf(row + ("display_name" to "x\ny")), listOf(row + ("avatar_revision" to digest.uppercase())))) {
            response = bad
            rejects { api.profiles(alice.account) }
        }
        response = png
        assertArrayEquals(png, api.avatar(profile))
        response = byteArrayOf(2, 3, 4)
        rejects("AVATAR_INVALID") { api.avatar(profile) }
        rejects("AVATAR_TOO_LARGE") { api.updateAvatar(alice.account, ByteArray(240 * 1024 + 1)) }
        response = row
        rejects { api.updateAvatar(alice.account, png) }
        assertNull(api.updateAvatar(alice.account, null).avatarRevision)
        response = picture
        rejects { api.updateAvatar(alice.account, null) }
        assertEquals(profile, api.updateAvatar(alice.account, png))
        response = row + ("display_name" to "松 2")
        assertEquals("松 2", api.updateName(alice.account, " 松 ").name)
        response = row + ("account" to bob.account.unhex())
        rejects { api.updateName(alice.account, "松") }
    }

    @Test fun lobbyCountsPersonalPlaceAndIncomingInvitationsAreValidatedTogether() {
        val profile = fields("account" to alice.account.unhex(), "display_name" to "林", "profile_revision" to 3L)
        val member = fields("entry_id" to hexId(50), "account" to alice.account.unhex(), "display_name" to "林")
        val room = fields("room_id" to "study", "display_name" to "自习", "description" to "", "is_default" to false,
            "password_required" to false, "members" to listOf(member), "waiting_count" to 9L, "max_members" to 10L,
            "has_place" to true)
        val target = RoomVerification(fixture, "study", hexId(40), hexId(50), hexId(51), alice, bob, VerificationLogin())
        val invitation = fields("room_context" to target.incoming.wire(), "id" to hexId(3).unhex(), "account" to bob.account.unhex(), "device" to bob.id.unhex(),
            "fingerprint" to bob.fingerprint.unhex(48))
        val window = fields("revision" to 0L, "active" to false, "started_at" to 0L, "deadline_at" to 0L)
        val state = fields("profile" to profile, "rooms" to listOf(room), "maintenance" to window,
            "invitations" to listOf(invitation))
        val snapshot = Lobby.parse(state, alice.account)
        assertTrue(snapshot.rooms.single().full)
        assertTrue(snapshot.rooms.single().canRequestPlace)
        assertTrue(target.matches(snapshot.invitations.single()))
        rejects { Lobby.parse(state + ("invitations" to listOf(invitation - "room_context")), alice.account) }
        rejects { Lobby.parse(state, bob.account) }
        rejects { Lobby.parse(state + ("rooms" to listOf(room, room)), alice.account) }
        rejects { Lobby.parse(state + ("invitations" to listOf(invitation, invitation)), alice.account) }
        val self = invitation + ("account" to alice.account.unhex())
        rejects { Lobby.parse(state + ("invitations" to listOf(self)), alice.account) }
        for (bad in listOf(room + ("has_place" to false), room + ("waiting_count" to 10L),
            room + ("max_members" to 11L), room + fields("members" to listOf(member, member), "waiting_count" to 0L),
            room + fields("members" to emptyList<Any>(), "waiting_count" to 0L))) {
            rejects { Lobby.parse(state + ("rooms" to listOf(bad)), alice.account) }
        }
    }

    @Test fun aChallengeCannotFollowAKickedUserIntoANewEntryOrAChangedWindow() {
        val profile = Profile(alice.account, "A", 1, null)
        val settings = LobbyRoom("a", "Room", "Study", false, false, emptyList(), 0, false)
        val member = RoomPerson(hexId(3), bob.account, "B")
        val current = settings.copy(members = listOf(member))
        val lobby = Lobby(profile, listOf(current), emptyList(), Maintenance.Off)
        val data = AdminData(true, Maintenance.Off, emptyList(), emptyList(), listOf(settings))
        val kick = AdminAction.Kick(settings.id, member.entry, member)
        assertTrue(data.matches(kick, lobby))
        assertFalse(data.matches(kick, lobby.copy(rooms = listOf(current.copy(members = listOf(member.copy(entry = hexId(45))))))))
        assertFalse(data.matches(kick, lobby.copy(rooms = emptyList())))
        val remove = AdminAction.Room(settings, AdminAction.Room.Operation.Delete)
        assertTrue(data.matches(remove, lobby))
        assertFalse(data.matches(remove, lobby.copy(rooms = listOf(current.copy(name = "Replaced")))))
        val open = AdminAction.Window(0, 5)
        assertTrue(data.matches(open, lobby))
        assertFalse(data.matches(open, lobby.copy(maintenance = Maintenance(1, true, 100, 200))))
        assertFalse(data.matches(AdminAction.Window(0, 0), lobby))
        assertFalse(data.matches(AdminAction.Registration(true), lobby))
    }

    @Test fun roomEditsKeepUnrelatedDraftsAndMatchGatewayScalarRules() {
        assertEquals("Maple", RoomInput.name("\u0085\u00A0Maple\u3000"))
        assertNull(RoomInput.name("\u001fMaple"))
        assertNotNull(RoomInput.name("🪶".repeat(80)))
        assertNull(RoomInput.name("🪶".repeat(81)))
        assertEquals("A\nB", RoomInput.description("  A\r\nB\r\n"))
        assertEquals("", RoomInput.description("\u0085\n"))
        assertNull(RoomInput.description("A\rB"))
        assertNull(RoomInput.description("字".repeat(281)))
        assertTrue(RoomInput.password(" 🪶".repeat(4)))
        assertTrue(RoomInput.password("🪶".repeat(128)))
        assertFalse(RoomInput.password("🪶".repeat(129)))
        assertFalse(RoomInput.password("a".repeat(10) + "\ud800"))
        val draft = RoomDraft("Maple", "")
        assertEquals(RoomDraft(description = ""), draft.committed(AdminAction.Room.Operation.Rename))
        assertEquals(RoomDraft(name = "Maple"), draft.committed(AdminAction.Room.Operation.Describe))
        assertEquals(draft, draft.committed(AdminAction.Room.Operation.Password))
    }

    @Test fun expiryErasesPreparedBytesAndNeverSendsThePasswordAgain() = runTest {
        var elapsed = 1000L
        var sent = 0
        val password = " e\u0301密碼123  "
        val admin = Administration(TestGateway { path, wire, challengeId ->
            sent++
            assertNull(challengeId)
            assertEquals(password, Cbor.decode(wire).obj().text("password"))
            challenge(path, wire)
        }) { elapsed }
        val room = LobbyRoom("a", "Room", "Study", false, false, emptyList(), 0, false)
        val action = AdminAction.Room(room, AdminAction.Room.Operation.Password, password)
        val ticket = admin.prepare(action)
        rejects("INVALID_ROOM_PASSWORD") { ticket.action.body() }
        elapsed = ticket.deadline
        admin.expire()
        assertTrue(ticket.wire.all { it == 0.toByte() })
        rejects("INTENT_EXPIRED") { admin.confirm(ticket) }
        assertEquals(1, sent)
    }

    @Test fun revokedDevicesStillAllowAccountBanAndDefaultRoomCannotBeDeleted() {
        val profile = Profile(alice.account, "A", 1, null)
        val active = RegisteredDevice(bob.account, "Bob", bob.id, bob.fingerprint, banned = false, revoked = false)
        val revoked = active.copy(id = hexId(41), revoked = true)
        val banned = active.copy(id = hexId(42), banned = true)
        val defaultRoom = LobbyRoom("lobby", "Lobby", "", false, true, emptyList(), 0, false)
        val twinA = LobbyRoom("room-a", "Studio", "", false, false, emptyList(), 0, false)
        val twinB = LobbyRoom("room-b", "Studio", "", false, false, emptyList(), 0, false)
        val lobby = Lobby(profile, listOf(defaultRoom, twinA, twinB), emptyList(), Maintenance.Off)
        val data = AdminData(true, Maintenance.Off, emptyList(), listOf(active, revoked, banned), listOf(defaultRoom, twinA, twinB))

        assertTrue(data.matches(AdminAction.Member(revoked, AdminAction.Member.Operation.Reset), lobby))
        assertTrue(data.matches(AdminAction.Member(revoked, AdminAction.Member.Operation.Ban), lobby))
        assertFalse(data.matches(AdminAction.Member(revoked, AdminAction.Member.Operation.BanDevice), lobby))

        assertTrue(data.matches(AdminAction.Member(banned, AdminAction.Member.Operation.Reset), lobby))
        assertFalse(data.matches(AdminAction.Member(banned, AdminAction.Member.Operation.Ban), lobby))
        assertFalse(data.matches(AdminAction.Member(banned, AdminAction.Member.Operation.BanDevice), lobby))

        rejects { AdminAction.Room(defaultRoom, AdminAction.Room.Operation.Delete).body() }
        assertEquals(fields("room" to twinA.id), AdminAction.Room(twinA, AdminAction.Room.Operation.Delete).body())
        assertFalse(twinA.sameSettings(twinB))
        assertTrue(data.matches(AdminAction.Room(twinA, AdminAction.Room.Operation.Delete), lobby))
        assertFalse(data.matches(AdminAction.Room(twinA, AdminAction.Room.Operation.Delete),
            lobby.copy(rooms = listOf(defaultRoom, twinB))))
    }
}
