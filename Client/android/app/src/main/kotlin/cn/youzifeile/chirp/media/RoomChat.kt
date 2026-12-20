package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.util.UUID

internal const val MAX_CHAT_TEXT = 4096
internal const val MAX_CHAT_ITEMS = 1000
internal enum class Delivery { Sending, Sent, Failed, Received }
internal data class ChatMessage(
    val scope: MessageScope, val text: String, val delivery: Delivery, val attachment: AttachmentInfo? = null,
    val time: Long = System.currentTimeMillis(), val id: String = UUID.randomUUID().toString(),
) {
    val author get() = scope.author
    val audience get() = scope.audience
    val own get() = author.own
    fun continues(previous: ChatMessage?) = previous != null && scope == previous.scope &&
        time >= previous.time && time - previous.time < 120_000
}
internal fun validChatText(text: String) = text.utf8Length(MAX_CHAT_TEXT) > 0 && text.isNotBlank() &&
    text.none { it.isISOControl() && it != '\n' && it != '\t' }

internal data class ChatState(
    val messages: List<ChatMessage> = emptyList(), val unread: Int = 0, val draft: String = "",
    val draftFor: RoomAudience? = null, val rejected: Boolean = false, val pending: Boolean = false, val trimmed: Boolean = false,
) {
    val canSend get() = !pending && !rejected && validChatText(draft)
    val firstUnreadID: String? get() {
        var remaining = unread
        if (remaining <= 0) return null
        for (row in messages.asReversed()) if (!row.own && --remaining == 0) return row.id
        return null
    }
}

/** Lives for exactly one admission. Never persist drafts, filenames or message text. */
internal class RoomChat(
    private val place: Admission, private val local: DeviceRef, private val roster: () -> RoomRoster?,
    private val changed: (ChatState) -> Unit,
) {
    private var closed = false
    private var pendingID: String? = null
    var state = ChatState()
        private set(value) { field = value; changed(value) }
    // Keep the need for review even if an added member subsequently leaves.
    fun audienceChanged(audience: RoomAudience?) {
        if (audience != null && state.draftFor != null && state.draftFor != audience)
            state = state.copy(draftFor = null)
    }
    fun edit(text: String, audience: RoomAudience?) {
        if (closed) return
        if (state.draft.isEmpty() && text.isNotEmpty()) LogEvent.compose.record()
        if (state.draft.isNotEmpty() && text.isEmpty()) LogEvent.discardDraft.record()
        state = if (text.utf8Length(MAX_CHAT_TEXT) < 0) state.copy(rejected = true)
            else state.copy(draft = text, rejected = false, draftFor = when {
                text.isEmpty() -> null
                state.draft.isEmpty() -> audience
                else -> state.draftFor
            })
    }
    fun restore(id: String) {
        if (state.draft.isNotEmpty()) return
        val row = state.messages.find { it.id == id && it.own && it.delivery == Delivery.Failed && it.attachment == null } ?: return
        if (!validChatText(row.text)) return
        LogEvent.restoreDraft.record()
        state = state.copy(draft = row.text, draftFor = row.audience, rejected = false)
    }
    fun markRead(last: String) {
        if (state.messages.lastOrNull()?.id == last && state.unread != 0) state = state.copy(unread = 0)
    }
    private fun append(message: ChatMessage) {
        val rows = (state.messages + message).takeLast(MAX_CHAT_ITEMS)
        val unread = minOf(state.unread + (if (message.own) 0 else 1), rows.count { !it.own })
        state = state.copy(messages = rows, unread = unread, trimmed = state.trimmed || state.messages.size >= MAX_CHAT_ITEMS)
    }
    private fun current(): RoomRoster {
        verify(!closed, "CHAT_NOT_READY")
        return roster()?.takeIf { it.place == place && it.local == local } ?: invalid("GROUP_STATE_CHANGED")
    }
    fun receive(sender: String, text: String) {
        verify(sender != place.entry && validChatText(text), "INVALID_CHAT_TEXT")
        append(ChatMessage(current().message(sender), text, Delivery.Received))
    }
    fun receiveAttachment(info: AttachmentInfo, accept: (MessageScope) -> Boolean): Boolean {
        val scope = current().message(info.sender)
        verify(scope.author.remote && scope.matches(info) && info.room == place.room, "ATTACHMENT_INVALID")
        if (!accept(scope)) return false
        append(ChatMessage(scope, "", Delivery.Received, info))
        return true
    }
    fun outgoing(audience: RoomAudience): MessageScope {
        val live = current()
        verify(audience == live.audience, "RECIPIENTS_CHANGED")
        return live.message(place.entry)
    }
    fun start(audience: RoomAudience, reviewed: Boolean = false): ChatMessage {
        verify(state.canSend, "CHAT_NOT_READY")
        verify(reviewed || state.draftFor == audience, "RECIPIENTS_CHANGED")
        return begin(ChatMessage(outgoing(audience), state.draft, Delivery.Sending))
    }
    private fun begin(message: ChatMessage): ChatMessage {
        verify(!state.pending, "CHAT_NOT_READY")
        pendingID = message.id
        state = if (message.attachment == null) state.copy(draft = "", draftFor = null, pending = true)
            else state.copy(pending = true)
        append(message)
        return message
    }
    fun finish(message: ChatMessage, sent: Boolean) {
        if (message.id != pendingID) return
        pendingID = null
        state = state.copy(pending = false, messages = state.messages.map {
            if (it.id != message.id) it else it.copy(delivery = if (sent) Delivery.Sent else Delivery.Failed)
        })
    }
    /** The transcript outlives a cache clear. The pending slot belongs to this message, not the upload job. */
    suspend fun submitAttachment(info: AttachmentInfo, publish: suspend (MessageScope) -> Unit) {
        val scope = outgoing(info.audience)
        verify(scope.matches(info) && info.room == place.room, "ATTACHMENT_INVALID")
        val message = begin(ChatMessage(scope, "", Delivery.Sending, info))
        var confirmed = false
        try {
            publish(scope)
            confirmed = true
        } finally {
            finish(message, confirmed)
        }
    }
    fun clear() { closed = true; pendingID = null; state = ChatState() }
}
