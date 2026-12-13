package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal data class RoomMember(
    val entry: String, val account: String, val device: String, val admitted: Boolean, val alias: String?,
) {
    fun same(other: RoomMember) = entry == other.entry && account == other.account && device == other.device
    companion object {
        fun parse(raw: Fields, admitted: Boolean) = raw.run {
            val alias = if ("alias" in this) id("alias") else null
            verify(flag("admitted") == admitted && (admitted || alias == null))
            RoomMember(id("entry_id"), id("account"), bin("device", 32).hex(), admitted, alias)
        }
    }
}

internal fun List<RoomMember>.sameDevices(other: List<RoomMember>) =
    size == other.size && indices.all { this[it].same(other[it]) }

internal data class RoomVerification(
    val session: String, val revision: Long, val localEntry: String, val peerEntry: String, val peer: DeviceRef,
) {
    val target get() = PeerTarget(peer.account, peer.id, peer.fingerprint)
}

/** Directory, QR and waiting-room actions all converge on an exact request before opening the relay. */
internal data class VerificationRequest(val target: PeerTarget, val room: RoomVerification? = null) {
    init { verify(room == null || target.id != null && target.matches(room.peer), "IDENTITY_CHANGED") }

    fun accepting(invitation: Invitation): VerificationRequest? =
        if (target.matches(invitation)) VerificationRequest(PeerTarget.from(invitation), room) else null

    fun requireCurrent(targets: List<RoomVerification>) {
        verify(room == null || room in targets, "GROUP_STATE_CHANGED")
    }

    companion object {
        fun bind(target: PeerTarget, room: RoomVerification?, targets: List<RoomVerification>): VerificationRequest {
            val match = room ?: targets.singleOrNull { target.matches(it.peer) }
            if (match != null) verify(target.matches(match.peer), "IDENTITY_CHANGED")
            val pinned = if (match != null && target.id == null) match.target else target
            return VerificationRequest(pinned, match).also { it.requireCurrent(targets) }
        }
    }
}

internal data class InvitationConflict(val request: VerificationRequest, val matches: List<Invitation>) {
    val continuation get() = matches.singleOrNull()
}

internal class VerificationOptions(targets: List<RoomVerification>, invitations: List<Invitation>) {
    val incoming = invitations.map { invitation ->
        invitation to VerificationRequest.bind(PeerTarget.from(invitation), null, targets).room
    }
    val outgoing = targets.filter { room -> incoming.none { it.second == room } }
}

/** Retained with messages, so editing a profile or changing a roster cannot reassign an author. */
internal data class RoomAuthor(val account: String, val friend: Friend? = null, val entry: String? = null) {
    val own get() = friend == null
}

internal data class RoomAudience(val sid: String, val session: String, val roster: String) {
    constructor(sid: String, session: String, members: List<RoomMember>) : this(sid, session,
        sha384(Cbor.encode(members.map { listOf(it.entry.unhex(), it.account.unhex(), it.device.unhex()) })).hex())
}
