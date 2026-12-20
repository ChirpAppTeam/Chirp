package cn.youzifeile.chirp.data

internal enum class FileState {
    reserved, uploading, paused, completed, delivered, cancelled, expired;
    val uploaded get() = this == completed || this == delivered
    val ended get() = this == delivered || this == cancelled || this == expired
}
internal data class DeliveryCount(val pending: Int, val received: Int, val skipped: Int) {
    val total get() = pending + received + skipped
}
internal data class RemoteFile(
    val id: String, val room: String, val transfer: String, val size: Long, val digest: String, val uploaded: Int,
    val state: FileState, val revision: Long, val updated: Long, val completed: Long, val expires: Long,
    val hashes: List<String>, val delivery: DeliveryCount?,
) {
    fun check(info: AttachmentInfo): RemoteFile {
        verify(info.id == id && room == info.room && size == info.ciphertextSize && digest == info.digest,
            "ATTACHMENT_INVALID")
        if (!state.ended && expires <= nowSeconds()) invalid("ATTACHMENT_EXPIRED")
        return this
    }
    fun requireActive() {
        if (state == FileState.cancelled) invalid("ATTACHMENT_CANCELLED")
        if (state == FileState.expired || !state.ended && expires <= nowSeconds()) invalid("ATTACHMENT_EXPIRED")
    }
    companion object {
        fun parse(raw: Any?, hashes: List<String>? = null): RemoteFile = raw.obj().run {
            val state = FileState.entries.find { it.name == text("state") } ?: invalid("ATTACHMENT_INVALID")
            val delivery = if ("delivery" in this) get("delivery").obj().run {
                DeliveryCount(int("pending"), int("received"), int("skipped")).also {
                    verify(it.pending <= 9 && it.received <= 9 && it.skipped <= 9 && it.total <= 9 &&
                        (!state.ended || it.pending == 0), "ATTACHMENT_INVALID")
                }
            } else null
            val value = RemoteFile(text("id"), text("room_id"), id("transfer_id"), long("ciphertext_size"),
                text("ciphertext_sha384"), int("uploaded_chunks"), state, long("revision"), long("updated_at"),
                long("completed_at"), long("expires_at"), hashes.orEmpty(), delivery)
            with(value) {
                val chunks = (size + NETWORK_CHUNK - 1) / NETWORK_CHUNK
                verify(fileIDPattern.matches(id) && roomIDPattern.matches(room) && digestPattern.matches(digest) &&
                    size in 16L..104864000L && uploaded <= chunks && revision > 0 && updated > 0 && completed >= 0 &&
                    expires in 1..253402300799L && (state != FileState.reserved || uploaded == 0) &&
                    (!state.uploaded || uploaded.toLong() == chunks && completed > 0) &&
                    (completed == 0L || state.uploaded || state == FileState.expired), "ATTACHMENT_INVALID")
                if (hashes != null) verify(hashes.size == uploaded && hashes.all(digestPattern::matches), "ATTACHMENT_INTEGRITY")
            }
            value
        }
    }
}
internal data class FileCatalog(val revision: Long, val files: List<RemoteFile>)

/** Per-file ordering. Catalog/detail reads can overlap a write or lose visibility without a new file revision. */
internal class FileReports(private val info: AttachmentInfo, private val recipientCount: Int?) {
    private val outgoing get() = recipientCount != null
    data class Read(val order: Long, val known: Long?)
    private var sequence = 0L
    private var appliedRead = 0L
    var latest: RemoteFile? = null
        private set
    var delivery: DeliveryCount? = null
        private set
    var expires: Long? = null
        private set

    fun begin() = Read(++sequence, latest?.revision)

    /** A sender may still be reserving. A received descriptor follows a committed
     * reservation, so its absence from a subsequent full catalog is authoritative
     * even when this admission was skipped before it saw its first file report. */
    fun hide(read: Read? = null): Boolean {
        if (read != null && (read.order <= appliedRead || read.known != latest?.revision ||
                outgoing && read.known == null)) return false
        appliedRead = ++sequence
        delivery = null
        expires = null
        return true
    }

    fun accept(next: RemoteFile, read: Read? = null): Boolean {
        if (read != null && read.order <= appliedRead) return false
        val old = latest
        if (old != null) {
            if (next.revision < old.revision || old.state.ended && old.state != next.state ||
                old.state.uploaded && !next.state.uploaded && next.state != FileState.expired) return false
            verify(old.transfer == next.transfer && old.expires == next.expires && next.uploaded >= old.uploaded,
                "ATTACHMENT_INVALID")
            // The gateway projects expiry at its deadline before the sweeper writes the
            // next revision. Other state or chunk changes always advance the revision.
            if (next.revision == old.revision) verify(
                (old.state == next.state || next.state == FileState.expired) &&
                    next.uploaded == old.uploaded && next.completed == old.completed, "ATTACHMENT_INVALID")
            if (old.completed > 0) verify(next.completed == old.completed, "ATTACHMENT_INVALID")
        }
        next.check(info)
        // Only the original sender can see aggregate receipts. The current roster
        // may have changed since publication, including an entry for the same account.
        if (next.delivery != null) verify(outgoing && next.delivery.total == recipientCount, "ATTACHMENT_INVALID")
        else verify(read == null || !outgoing, "ATTACHMENT_INVALID")
        if (read != null) {
            appliedRead = read.order
            delivery = if (outgoing) next.delivery else null
            expires = next.expires
        } else if (old == null || next.revision > old.revision) {
            // Writes omit the sender summary. A late write at the same revision cannot erase a read.
            delivery = null
            expires = next.expires
        }
        latest = next
        return true
    }
}
