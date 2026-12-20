package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RoomChatTest {
    private var roster = formalRoom(verified = listOf(Friend(bob, "小满")))
    private val audience = roster.audience
    private val peer = hexId(18)
    private val chat = RoomChat(roster.place, alice, { roster }) {}

    @Test fun removingTrustKeepsTheOriginalPeerAndNeverReusesThePreviousNote() {
        chat.receive(peer, "before")
        roster = formalRoom()
        chat.receive(peer, "after")
        val rows = chat.state.messages
        assertEquals("小满", rows.first().author.label)
        assertEquals(bob.fingerprint, rows.last().author.fingerprint)
        assertNull(rows.last().author.label)
        assertFalse(rows.last().own)
        assertFalse(rows.last().continues(rows.first()))
        rejects("INVALID_CHAT_TEXT") { chat.receive(alice.id, "wrong") }
    }

    @Test fun clearingAnUploadDoesNotPermanentlyBlockTheRoomChat() = runTest {
        val info = AttachmentInfo(audience, hexId(4, 16), roster.place.room, roster.place.entry, "file", "text/plain", 0, hexId(6, 48), false)
        chat.edit("still editing", audience)
        val receipt = CompletableDeferred<Unit>()
        val upload = launch(start = CoroutineStart.UNDISPATCHED) {
            chat.submitAttachment(info) { withContext(NonCancellable) { receipt.await() } }
        }
        upload.cancel()
        assertTrue(chat.state.pending)
        receipt.complete(Unit)
        upload.join()
        assertTrue(chat.state.canSend)
        assertEquals(Delivery.Sent, chat.state.messages.single().delivery)
        assertEquals("still editing", chat.state.draft)
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            chat.submitAttachment(info) { awaitCancellation() }
        }
        cancelled.cancelAndJoin()
        assertEquals(Delivery.Failed, chat.state.messages.last().delivery)
        assertTrue(chat.state.canSend)
        val leaving = launch(start = CoroutineStart.UNDISPATCHED) {
            chat.submitAttachment(info) { awaitCancellation() }
        }
        chat.clear()
        leaving.cancelAndJoin()
        assertEquals(ChatState(), chat.state)
    }

    @Test fun groupOnlyTheSameVerifiedSenderInTheSameAdmission() {
        val first = ChatMessage(roster.message(peer), "one", Delivery.Received, time = 1000)
        val next = first.copy(text = "two", time = 120999)
        assertTrue(next.continues(first))
        assertFalse(next.copy(time = 121000).continues(first))
        assertFalse(next.copy(time = 999).continues(first))
        val returned = formalRoom(listOf(4 to alice, 19 to bob, 24 to carol))
        assertFalse(next.copy(scope = returned.message(hexId(19))).continues(first))
        assertFalse(next.copy(scope = formalRoom(verified = listOf(Friend(bob, "小鸟"))).message(peer)).continues(first))
        rejects("INVALID_CHAT_TEXT") { chat.receive(roster.place.entry, "mismatch") }
    }

    @Test fun aVerifiedPeerCannotReuseTheLocalEntryOrRetargetAnAttachment() = runTest {
        val local = roster.place.entry
        val info = AttachmentInfo(audience, hexId(4, 16), "room_A", local, "file", "text/plain", 0, hexId(6, 48), false)
        rejects("INVALID_CHAT_TEXT") { chat.receive("", "missing entry") }
        rejects("INVALID_CHAT_TEXT") { chat.receive(local, "same entry") }
        rejects("ATTACHMENT_INVALID") { chat.receiveAttachment(info) { true } }
        rejects("ATTACHMENT_INVALID") { chat.receiveAttachment(info.copy(sender = peer, room = "other")) { true } }
        rejects("ATTACHMENT_INVALID") { chat.submitAttachment(info.copy(room = "other")) {} }
        rejects("RECIPIENTS_CHANGED") { chat.submitAttachment(info.copy(audience = audience.copy(session = hexId(7)))) {} }
        assertEquals(ChatState(), chat.state)
        chat.receive(peer, "ok")
        assertEquals(1, chat.state.unread)
    }

    @Test fun staleCompletionsCannotFinishLaterEditsOrResetUnread() {
        chat.edit("one", audience)
        val one = chat.start(audience)
        chat.finish(one, true)
        chat.edit("two", audience)
        val two = chat.start(audience)
        chat.finish(one, false)
        assertTrue(chat.state.pending)
        assertEquals(Delivery.Sent, chat.state.messages.first().delivery)
        chat.receive(peer, "unread")
        chat.finish(two, false)
        assertFalse(chat.state.pending)
        assertEquals(1, chat.state.unread)
        repeat(997) { chat.receive(peer, it.toString()) }
        assertFalse(chat.state.trimmed)
        repeat(3) { chat.receive(peer, it.toString()) }
        assertTrue(chat.state.trimmed)
        assertEquals(1000, chat.state.messages.size)
        assertEquals(1000, chat.state.unread)
        assertEquals(chat.state.messages.first().id, chat.state.firstUnreadID)
        chat.edit("last", audience)
        chat.finish(chat.start(audience), true)
        assertEquals(999, chat.state.unread)
        assertEquals(chat.state.messages.first().id, chat.state.firstUnreadID)
        chat.markRead(chat.state.messages.last().id)
        assertEquals(0, chat.state.unread)
    }

    @Test fun unreadBoundaryFollowsPeerMessagesAcrossInterleavedSendsAndReadReceipts() {
        fun send() {
            chat.edit("test", audience)
            chat.finish(chat.start(audience), true)
        }
        chat.receive(peer, "read")
        val old = chat.state.messages.last().id
        chat.markRead(old)
        send()
        chat.receive(peer, "first")
        val first = chat.state.messages.last().id
        send()
        chat.receive(peer, "second")
        chat.markRead(first)
        assertEquals(2, chat.state.unread)
        assertEquals(first, chat.state.firstUnreadID)
        chat.markRead(chat.state.messages.last().id)
        assertNull(chat.state.firstUnreadID)
        chat.clear()
        rejects("CHAT_NOT_READY") { chat.receive(peer, "late") }
        val next = formalRoom().chat()
        next.receive(peer, "next admission")
        next.markRead(old)
        assertEquals(next.state.messages.single().id, next.state.firstUnreadID)
    }

    @Test fun zoomKeepsTheImageInBoundsAndCentersLetterboxedAxes() {
        val fit = PreviewTransform()
        val zoom = fit.move(500, 500, 1000, 200, 2f, focusX = 45f, focusY = 125f)
        assertEquals(PreviewTransform(2f, -45f, 0f), zoom)
        assertEquals(PreviewTransform(2f, 250f, 0f), zoom.move(500, 500, 1000, 200, 1f, 1000f, -1000f))
        assertEquals(PreviewTransform(6f, -1250f, 50f), zoom.move(500, 500, 1000, 200, 5f, -2000f, 100f))
        assertEquals(fit, zoom.move(500, 500, 1000, 200, .25f))
        assertSame(zoom, zoom.move(500, 500, 1000, 200, Float.NaN))
    }

    @Test fun editsAndRetriesKeepTheirOriginalAudienceAndNeverAutoReplay() {
        chat.edit("你好", audience)
        chat.edit("你好！", audience.copy(roster = hexId(22, 48)))
        assertEquals(audience, chat.state.draftFor)
        val first = chat.start(audience = audience)
        assertEquals("", chat.state.draft)
        chat.edit("another draft", audience)
        rejects("CHAT_NOT_READY") { chat.start(audience) }
        chat.finish(first, false)
        chat.restore(first.id)
        assertEquals("another draft", chat.state.draft)
        chat.edit("", null)
        chat.restore(first.id)
        assertEquals(first.text, chat.state.draft)
        assertEquals(audience, chat.state.draftFor)
        assertEquals(Delivery.Failed, chat.state.messages.single().delivery)
    }

    @Test fun enforcesUtf8BudgetAndPreservesADraftAfterInvalidPaste() {
        val limit = "🐦".repeat(1024)
        chat.edit(limit, audience)
        assertTrue(chat.state.canSend)
        chat.edit(limit + "!", audience)
        assertTrue(chat.state.rejected)
        assertFalse(chat.state.canSend)
        assertEquals(limit, chat.state.draft)
        chat.edit("换行\n制表\t", audience)
        assertTrue(chat.state.canSend)
        for (bad in listOf(" ", "\ud800", "bad\u0000", limit + "x")) {
            rejects("INVALID_CHAT_TEXT") { chat.receive(peer, bad) }
        }
    }

    @Test fun nicknameIsCapturedAndOnlyTheNewestVisibleRowClearsUnread() {
        chat.receive(peer, "one")
        val first = chat.state.messages.single()
        roster = formalRoom(verified = listOf(Friend(bob, "云")))
        chat.receive(peer, "two")
        chat.markRead(first.id)
        assertEquals(2, chat.state.unread)
        assertEquals("小满", first.author.label)
        chat.markRead(chat.state.messages.last().id)
        assertEquals(0, chat.state.unread)
        chat.clear()
        assertEquals(ChatState(), chat.state)
    }
}
