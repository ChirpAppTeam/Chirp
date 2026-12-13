package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.util.UUID

internal const val MAX_CHAT_TEXT = 4096
internal const val MAX_CHAT_ITEMS = 1000
internal enum class Delivery { Sending, Sent, Failed, Received }
internal data class ChatMessage(
    val author: RoomAuthor, val text: String, val delivery: Delivery, val attachment: AttachmentInfo? = null,
    val audience: RoomAudience? = null,
    val time: Long = System.currentTimeMillis(), val id: String = UUID.randomUUID().toString(),
) {
    val own get() = author.own
    fun continues(previous: ChatMessage?) = previous != null && author == previous.author &&
        time >= previous.time && time - previous.time < 120_000
}
internal fun validChatText(text: String) = text.utf8Length(MAX_CHAT_TEXT) > 0 && text.isNotBlank() &&
    text.none { it.isISOControl() && it != '\n' && it != '\t' }

internal data class ChatState(
    val messages: List<ChatMessage> = emptyList(), val unread: Int = 0, val draft: String = "",
    val draftFor: RoomAudience? = null, val rejected: Boolean = false, val pending: Boolean = false,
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
    private val own: RoomAuthor, private val room: String? = null, private val changed: (ChatState) -> Unit,
) {
    private var pendingID: String? = null
    var state = ChatState()
        private set(value) { field = value; changed(value) }
    fun edit(text: String, audience: RoomAudience?) {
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
        state = state.copy(messages = rows, unread = unread)
    }
    fun receive(author: RoomAuthor, text: String = "", info: AttachmentInfo? = null) {
        verify(!author.own && author.account != own.account && author.friend?.ref?.account == author.account &&
            (own.entry == null || author.entry != null && author.entry != own.entry) &&
            (if (info == null) validChatText(text) else text.isEmpty() && author.entry == info.sender &&
                (room == null || info.room == room)), "INVALID_CHAT_TEXT")
        append(ChatMessage(author, text, Delivery.Received, info))
    }
    fun start(info: AttachmentInfo? = null, audience: RoomAudience? = info?.audience): ChatMessage {
        verify(!state.pending && (info != null || state.canSend), "CHAT_NOT_READY")
        if (info != null) verify((own.entry == null || info.sender == own.entry) &&
            (room == null || info.room == room) && info.audience == audience, "ATTACHMENT_INVALID")
        val message = ChatMessage(own, if (info == null) state.draft else "", Delivery.Sending, info, audience)
        pendingID = message.id
        state = state.copy(draft = if (info == null) "" else state.draft, draftFor = if (info == null) null else state.draftFor, pending = true)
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
    suspend fun submitAttachment(info: AttachmentInfo, publish: suspend () -> Unit) {
        val message = start(info)
        var confirmed = false
        try {
            publish()
            confirmed = true
        } finally {
            finish(message, confirmed)
        }
    }
    fun clear() { pendingID = null; state = ChatState() }
}
