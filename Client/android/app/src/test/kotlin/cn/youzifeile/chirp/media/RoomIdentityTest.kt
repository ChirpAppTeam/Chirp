package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RoomIdentityTest {
    @Test fun threeUnverifiedNamesGiveEachViewerTwoDistinctRemoteSenders() {
        for ((owner, ref) in trio) {
            val roster = formalRoom(owner = owner)
            val chat = roster.chat()
            for ((entry, sender) in trio) {
                val id = hexId(entry)
                if (entry == owner) {
                    chat.edit("hello", roster.audience)
                    chat.finish(chat.start(roster.audience), true)
                } else chat.receive(id, "hello")
                val row = chat.state.messages.last()
                assertEquals(owner == entry, row.own)
                assertEquals(if (row.own) RoomIdentity.Self else RoomIdentity.Unverified, row.author.identity)
                assertEquals(sender.account, row.author.account)
                assertEquals(sender.id, row.author.device)
                assertEquals(id, row.author.entry)
                assertEquals(sender.fingerprint, row.author.fingerprint)
                assertEquals("雨", row.author.nickname)
                assertNull(row.author.label)
                assertEquals(roster.audience, row.audience)
                assertEquals(trio.filter { it.first != entry }.map { hexId(it.first) }, row.scope.recipients.map { it.entry })
                if (!row.own) assertEquals(ref.id, row.scope.recipients.single { it.own }.device)
            }
            assertEquals(2, chat.state.unread)
            assertEquals(chat.state.messages.first { !it.own }.id, chat.state.firstUnreadID)
            chat.markRead(chat.state.messages.last().id)
            assertEquals(0, chat.state.unread)
        }
    }

    @Test fun noDeviceCanBorrowAnotherIdentityOrItsLabel() {
        val saved = Friend(bob, "Private")
        val replacement = bob.copy(id = hexId(41), fingerprint = hexId(42, 48))
        val old = TrustBook().verified(bob, saved.label, "windows")
        val room = formalRoom(listOf(4 to alice, 19 to replacement), verified = listOf(saved),
            book = old.pin(listOf(replacement)))
        val peer = room.authors.last()
        assertEquals(RoomIdentity.NewDevice, peer.identity)
        assertNull(peer.label)
        assertFalse(peer.own)
        for (wrong in listOf(bob.copy(root = alice.root), bob.copy(fingerprint = alice.fingerprint),
            bob.copy(account = carol.account), replacement)) {
            val other = formalRoom(verified = listOf(Friend(wrong, "hidden"))).authors[1]
            assertNull(other.label)
            assertFalse(other.own)
        }
        val me = RoomMember(hexId(4), alice.account, alice.id, true, null)
        val unavailable = RoomAuthor.unavailable(me)
        assertFalse(unavailable.own || unavailable.remote || unavailable.confirmed)
        assertNull(unavailable.fingerprint)
        val forged = alice.copy(fingerprint = bob.fingerprint)
        rejects("IDENTITY_CHANGED") {
            RoomAuthor.resolve(me, forged, room.place, alice, null, FriendList(), false)
        }
        rejects("GROUP_STATE_CHANGED") { formalRoom(listOf(4 to alice, 19 to alice), book = TrustBook()) }
        rejects("GROUP_STATE_CHANGED") { formalRoom(trio.reversed()) }
    }

    @Test fun onlyCompleteEstablishedRostersAreProjectable() {
        val live = formalRoom()
        val members = trio.map { (id, ref) -> RoomMember(hexId(id), ref.account, ref.id, true, null) }
        val original = trio.associate { (id, ref) ->
            hexId(id) to Authorized(ref, DeviceBundle(ref.account, ref.root, listOf(byteArrayOf(1))))
        }
        var clock = 0L
        val directory = Directory(original.values.associateBy { it.ref.id }, 6000)
        fun trust(d: Directory) = RoomTrust(fixture, d, FriendList(), { clock },
            book = TrustBook().pin(original.values.map { it.ref }))
        val signed = trust(directory)
        fun read(t: RoomTrust) = t.roster(hexId(1), live.place, alice, members, original)
        assertEquals(live.audience, read(signed).audience)
        assertEquals(2, read(signed).authors.count { it.remote })
        rejects("IDENTITY_CHANGED") { read(trust(directory.copy(allowed = directory.allowed - bob.id))) }
        val swapped = Authorized(bob, DeviceBundle(bob.account, bob.root, listOf(byteArrayOf(2))))
        rejects("IDENTITY_CHANGED") { read(trust(directory.copy(allowed = directory.allowed + (bob.id to swapped)))) }
        rejects("IDENTITY_CHANGED") { signed.roster(hexId(1), live.place, alice, members, original - hexId(18)) }
        clock = 6000
        rejects("IDENTITY_CHANGED") { read(signed) }
    }

    @Test fun notesAvatarsPlatformsAndVerificationNeverRebindTextOrPhotos() = runTest {
        var live = formalRoom()
        val chat = RoomChat(live.place, alice, { live }) {}
        val audience = live.audience
        val peer = hexId(18)
        chat.receive(peer, "before")
        chat.edit("draft", audience)
        live = formalRoom(names = listOf("A", "B", "C"), verified = listOf(Friend(bob, "first")),
            platform = "windows", avatar = hexId(71, 48))
        assertEquals(audience, live.audience)
        chat.audienceChanged(live.audience)
        val mine = chat.start(audience)
        chat.finish(mine, true)
        val photo = AttachmentInfo(audience, hexId(7, 16), live.place.room, peer, "image.png", "image/png",
            16, hexId(9, 48), true)
        assertTrue(chat.receiveAttachment(photo) { true })
        live = formalRoom(verified = listOf(Friend(bob, "next")))
        chat.receive(peer, "after")
        val (before, sent, received, after) = chat.state.messages
        assertNull(before.author.label)
        assertEquals("雨", before.author.nickname)
        assertEquals("first", sent.scope.recipients.first().label)
        assertEquals("first", received.author.label)
        assertEquals("B", received.author.nickname)
        assertEquals("windows", received.author.platform)
        assertEquals(hexId(71, 48), received.author.avatarRevision)
        assertEquals("next", after.author.label)
        assertEquals(3, chat.state.unread)
        assertEquals(4, chat.state.messages.count { it.audience == audience })
        assertEquals(1, chat.state.messages.count { it.attachment?.isImage == true })
    }

    @Test fun soloDraftRequiresReviewAndNeitherAReentryNorALateCompletionRestoresHistory() {
        var live = formalRoom(trio.take(1))
        val chat = RoomChat(live.place, alice, { live }) {}
        val solo = live.audience
        chat.edit("alone", solo)
        val first = chat.start(solo)
        chat.finish(first, true)
        assertTrue(first.scope.recipients.isEmpty())
        chat.edit("still private", solo)
        live = formalRoom()
        chat.audienceChanged(live.audience)
        rejects("RECIPIENTS_CHANGED") { chat.start(live.audience) }
        rejects("RECIPIENTS_CHANGED") { chat.start(solo, reviewed = true) }
        val attempted = chat.start(live.audience, reviewed = true)
        chat.finish(attempted, false)
        assertTrue(chat.state.draft.isEmpty())
        chat.restore(attempted.id)
        val old = live
        live = formalRoom(listOf(4 to alice, 19 to bob, 24 to carol))
        assertNotEquals(old.audience, live.audience)
        chat.audienceChanged(live.audience)
        rejects("RECIPIENTS_CHANGED") { chat.start(live.audience) }
        rejects("INVALID_CHAT_TEXT") { chat.receive(hexId(18), "late") }
        assertTrue(live.chat().state.messages.isEmpty())
        assertTrue(first.scope.recipients.isEmpty())
        chat.audienceChanged(old.audience)
        assertNull(chat.state.draftFor)
        chat.clear()
        chat.edit("late input", solo)
        chat.finish(attempted, true)
        assertEquals(ChatState(), chat.state)
    }
}
