package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RoomChatTest {
    private val audience = RoomAudience(fixture.sid, hexId(20), hexId(21, 48))
    private val own = RoomAuthor(alice.account)
    private val peer = RoomAuthor(bob.account, Friend(bob, "小满"))
    private val chat = RoomChat(own) {}

    @Test fun clearingAnUploadDoesNotPermanentlyBlockTheRoomChat() = runTest {
        val info = AttachmentInfo(audience, hexId(4, 16), "room", hexId(5), "file", "text/plain", 0, hexId(6, 48), false)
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
        val first = ChatMessage(peer.copy(entry = hexId(3)), "one", Delivery.Received, time = 1000)
        val next = first.copy(text = "two", time = 120999)
        assertTrue(next.continues(first))
        assertFalse(next.copy(time = 121000).continues(first))
        assertFalse(next.copy(time = 999).continues(first))
        assertFalse(next.copy(author = peer.copy(entry = hexId(4))).continues(first))
        assertFalse(next.copy(author = peer.copy(friend = Friend(bob, "小鸟"))).continues(first))
        rejects("INVALID_CHAT_TEXT") { chat.receive(peer.copy(account = alice.account), "mismatch") }
    }

    @Test fun aVerifiedPeerCannotReuseTheLocalEntryOrRetargetAnAttachment() {
        val local = hexId(5)
        val transcript = RoomChat(own.copy(entry = local), "room") {}
        val info = AttachmentInfo(audience, hexId(4, 16), "room", local, "file", "text/plain", 0, hexId(6, 48), false)
        rejects("INVALID_CHAT_TEXT") { transcript.receive(peer, "missing entry") }
        rejects("INVALID_CHAT_TEXT") { transcript.receive(peer.copy(entry = local), "same entry") }
        rejects("INVALID_CHAT_TEXT") { transcript.receive(peer.copy(entry = local), info = info) }
        rejects("INVALID_CHAT_TEXT") {
            transcript.receive(peer.copy(entry = hexId(8)), info = info.copy(sender = hexId(8), room = "other"))
        }
        rejects("ATTACHMENT_INVALID") { transcript.start(info.copy(room = "other")) }
        rejects("ATTACHMENT_INVALID") { transcript.start(info, audience.copy(session = hexId(7))) }
        assertEquals(ChatState(), transcript.state)
        transcript.receive(peer.copy(entry = hexId(8)), "ok")
        assertEquals(1, transcript.state.unread)
    }

    @Test fun staleCompletionsCannotFinishLaterEditsOrResetUnread() {
        chat.edit("one", audience)
        val one = chat.start()
        chat.finish(one, true)
        chat.edit("two", audience)
        val two = chat.start()
        chat.finish(one, false)
        assertTrue(chat.state.pending)
        assertEquals(Delivery.Sent, chat.state.messages.first().delivery)
        chat.receive(peer, "unread")
        chat.finish(two, false)
        assertFalse(chat.state.pending)
        assertEquals(1, chat.state.unread)
        repeat(1000) { chat.receive(peer, it.toString()) }
        assertEquals(1000, chat.state.messages.size)
        assertEquals(1000, chat.state.unread)
        assertEquals(chat.state.messages.first().id, chat.state.firstUnreadID)
        chat.edit("last", audience)
        chat.finish(chat.start(), true)
        assertEquals(999, chat.state.unread)
        assertEquals(chat.state.messages.first().id, chat.state.firstUnreadID)
        chat.markRead(chat.state.messages.last().id)
        assertEquals(0, chat.state.unread)
    }

    @Test fun unreadBoundaryFollowsPeerMessagesAcrossInterleavedSendsAndReadReceipts() {
        fun send() {
            chat.edit("test", audience)
            chat.finish(chat.start(), true)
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
        chat.receive(peer, "next admission")
        chat.markRead(old)
        assertEquals(chat.state.messages.single().id, chat.state.firstUnreadID)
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
        rejects("CHAT_NOT_READY") { chat.start() }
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
        chat.receive(peer.copy(friend = Friend(bob, "云")), "two")
        chat.markRead(first.id)
        assertEquals(2, chat.state.unread)
        assertEquals("小满", first.author.friend?.label)
        chat.markRead(chat.state.messages.last().id)
        assertEquals(0, chat.state.unread)
        chat.clear()
        assertEquals(ChatState(), chat.state)
    }
}
