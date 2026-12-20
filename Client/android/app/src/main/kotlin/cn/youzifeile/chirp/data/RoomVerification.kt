package cn.youzifeile.chirp.data

/** An opaque in-process login identity. Resuming the same keys creates a new one. */
internal class VerificationLogin
internal enum class VerificationState { Ready, Rebuilding, Ended }
internal const val FRIEND_LIFETIME_MS = 600_000L

/** Always opener -> recipient, including the recipient's join. Never bind a round number. */
internal data class SasRoomContext(
    val room: String, val session: String, val fromEntry: String, val toEntry: String,
    val fromHash: String, val toHash: String,
) {
    init {
        verify(roomIDPattern.matches(room) && entryIDPattern.matches(session) &&
            entryIDPattern.matches(fromEntry) && entryIDPattern.matches(toEntry) && fromEntry != toEntry &&
            digestPattern.matches(fromHash) && digestPattern.matches(toHash))
    }

    fun wire() = fields("room" to room, "session" to session.unhex(), "from_entry" to fromEntry,
        "to_entry" to toEntry, "from_hash" to fromHash.unhex(48), "to_hash" to toHash.unhex(48))

    companion object {
        fun parse(value: Any?) = value.obj().run {
            verify(keys == setOf("room", "session", "from_entry", "to_entry", "from_hash", "to_hash"))
            SasRoomContext(text("room"), bin("session", 32).hex(), id("from_entry"), id("to_entry"),
                bin("from_hash", 48).hex(), bin("to_hash", 48).hex())
        }
    }
}

internal data class Invitation(
    val id: String, val account: String, val device: String, val fingerprint: String, val context: SasRoomContext,
) {
    init {
        verify(entryIDPattern.matches(id) && entryIDPattern.matches(account) && entryIDPattern.matches(device) &&
            fingerprint == context.fromHash)
    }

    companion object {
        fun parse(value: Any?) = value.obj().run {
            verify(keys == setOf("id", "account", "device", "fingerprint", "room_context"))
            Invitation(bin("id", 32).hex(), bin("account", 32).hex(), bin("device", 32).hex(),
                bin("fingerprint", 48).hex(), SasRoomContext.parse(get("room_context")))
        }
    }
}

/** Frozen from two formal entries and their full authenticated credentials. */
internal data class RoomVerification(
    val site: Site, val room: String, val session: String, val localEntry: String, val peerEntry: String,
    val local: DeviceRef, val peer: DeviceRef, val login: VerificationLogin,
) {
    init { verify(local.account != peer.account && local.id != peer.id, "IDENTITY_CHANGED") }
    val outgoing = SasRoomContext(room, session, localEntry, peerEntry, local.fingerprint, peer.fingerprint)
    val incoming = SasRoomContext(room, session, peerEntry, localEntry, peer.fingerprint, local.fingerprint)

    fun openBody() = fields("target" to peer.account.unhex(), "target_device" to peer.id.unhex(),
        "room_context" to outgoing.wire())

    fun matches(invitation: Invitation) = invitation.context == incoming && invitation.account == peer.account &&
        invitation.device == peer.id && invitation.fingerprint == peer.fingerprint

    fun join(invitation: Invitation) = SasJoin.Friend(this, invitation)
}

internal sealed class SasJoin(val id: ByteArray) {
    init { verify(id.size == 32) }
    abstract fun body(): Fields

    class Friend(room: RoomVerification, invitation: Invitation) : SasJoin(invitation.id.unhex()) {
        init { verify(room.matches(invitation), "VERIFICATION_ENDED") }
        private val context = invitation.context
        override fun body() = fields("id" to id, "room_context" to context.wire())
    }

    class Pairing(id: ByteArray, val hash: ByteArray) : SasJoin(id) {
        init { verify(hash.size == 48) }
        override fun body() = fields("id" to id, "hash" to hash)
    }
}
