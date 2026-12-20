package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal data class RoomMember(
    val entry: String, val account: String, val device: String, val admitted: Boolean, val alias: String?,
    val platform: String = "",
) {
    fun same(other: RoomMember) = entry == other.entry && account == other.account && device == other.device
    companion object {
        fun parse(raw: Fields, admitted: Boolean) = raw.run {
            val alias = if ("alias" in this) id("alias") else null
            verify(flag("admitted") == admitted && (admitted || alias == null && "platform" !in this))
            RoomMember(id("entry_id"), id("account"), bin("device", 32).hex(), admitted, alias,
                devicePlatform(optionalText("platform").orEmpty()))
        }
    }
}

internal fun List<RoomMember>.sameDevices(other: List<RoomMember>) =
    size == other.size && indices.all { this[it].same(other[it]) }

internal enum class RoomIdentity { Self, Verified, Unverified, NewDevice, Unavailable }

/** Public profile and local verification as observed in this admission. No live lookups in history. */
@ConsistentCopyVisibility
internal data class RoomAuthor private constructor(
    val entry: String, val account: String, val device: String, val fingerprint: String?,
    val nickname: String, val avatarRevision: String?, val platform: String,
    val identity: RoomIdentity, val label: String?,
) {
    val own get() = identity == RoomIdentity.Self
    val confirmed get() = identity != RoomIdentity.Unavailable
    val remote get() = confirmed && !own

    fun matches(entryId: String, ref: DeviceRef) = confirmed && entry == entryId &&
        account == ref.account && device == ref.id && fingerprint == ref.fingerprint

    fun sameDevice(other: RoomAuthor) = confirmed && other.confirmed && entry == other.entry &&
        account == other.account && device == other.device && fingerprint == other.fingerprint

    companion object {
        fun unavailable(member: RoomMember) = RoomAuthor(member.entry, member.account, member.device,
            null, "", null, "", RoomIdentity.Unavailable, null)

        fun resolve(member: RoomMember, ref: DeviceRef, place: Admission, local: DeviceRef,
                    profile: Profile?, friends: FriendList, otherDevice: Boolean): RoomAuthor {
            val self = member.entry == place.entry
            verify(member.admitted && member.account == ref.account && member.device == ref.id &&
                (if (self) ref == local else ref.account != local.account && ref.id != local.id), "IDENTITY_CHANGED")
            val label = if (self) null else friends.known(ref)?.label
            val state = when {
                self -> RoomIdentity.Self
                label != null -> RoomIdentity.Verified
                otherDevice -> RoomIdentity.NewDevice
                else -> RoomIdentity.Unverified
            }
            val visible = profile?.takeIf { it.id == ref.account }
            return RoomAuthor(member.entry, ref.account, ref.id, ref.fingerprint,
                visible?.name.orEmpty(), visible?.avatarRevision, devicePlatform(member.platform), state, label)
        }
    }
}

/** Only the local user's actionable pairs. A verified device remains eligible for rechecking. */
internal data class VerificationChoice(
    val target: RoomVerification, val author: RoomAuthor, val invitation: Invitation?,
)

internal fun SignedIn.verificationChoices(
    targets: List<RoomVerification>, authors: List<RoomAuthor>,
): List<VerificationChoice> = targets.mapNotNull { target ->
    if (target.login !== verificationLogin || ref != target.local || allowed[ref.id] != ref ||
        allowed[target.peer.id] != target.peer ||
        authors.singleOrNull { it.own }?.matches(target.localEntry, ref) != true) return@mapNotNull null
    val author = authors.singleOrNull { it.remote && it.matches(target.peerEntry, target.peer) } ?: return@mapNotNull null
    VerificationChoice(target, author, lobby.incoming(target))
}.sortedBy { it.invitation == null }

internal data class MessageScope(val author: RoomAuthor, val recipients: List<RoomAuthor>, val audience: RoomAudience) {
    fun matches(info: AttachmentInfo) = author.entry == info.sender && audience == info.audience && recipients.isNotEmpty()
}

/** Constructed as a whole from the installed formal roster. A missing credential blocks the entire scope. */
internal class RoomRoster(
    sid: String, session: String, val place: Admission, val local: DeviceRef,
    members: List<RoomMember>, profiles: Map<String, Profile>, friends: FriendList,
    known: Map<String, TrustAccount>, credential: (RoomMember) -> DeviceRef?,
) {
    init {
        verify(members.size in 1..10 && members.zipWithNext().all { (a, b) -> a.entry < b.entry } &&
            members.distinctBy { it.device }.size == members.size && members.distinctBy { it.account }.size == members.size &&
            members.any { it.entry == place.entry }, "GROUP_STATE_CHANGED")
    }
    val authors = members.map { m ->
        val ref = credential(m) ?: invalid("IDENTITY_CHANGED")
        val other = known[ref.account]?.devices?.keys?.any { it != ref.id } == true
        RoomAuthor.resolve(m, ref, place, local, profiles[m.account], friends, other)
    }
    val audience = RoomAudience(sid, session, members)

    fun message(sender: String): MessageScope {
        val author = authors.singleOrNull { it.entry == sender } ?: invalid("INVALID_CHAT_TEXT")
        return MessageScope(author, authors.filter { it.entry != sender }, audience)
    }
}

// The attachment protocol hashes the full ordered triples, including the sender.
// Report RH includes different fields and must never be used for this comparison.
internal data class RoomAudience(val sid: String, val session: String, val roster: String) {
    constructor(sid: String, session: String, members: List<RoomMember>) : this(sid, session,
        sha384(Cbor.encode(members.map { listOf(it.entry.unhex(), it.account.unhex(), it.device.unhex()) })).hex())
}
