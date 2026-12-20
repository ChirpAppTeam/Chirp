package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal enum class TrustResult { eligible, unavailable, blocked }

internal fun Authorized.frozen() = Authorized(ref,
    DeviceBundle(bundle.account, bundle.root, bundle.chain.map { it.copyOf() }))

/** An established room link is bound to the complete verified certificate chain. */
internal fun Authorized.sameCredential(other: Authorized?): Boolean {
    if (this === other) return true
    if (other == null || ref != other.ref || bundle.account != other.bundle.account || bundle.root != other.bundle.root) return false
    val chain = bundle.chain
    val next = other.bundle.chain
    return chain.size == next.size && chain.indices.all { chain[it].contentEquals(next[it]) }
}

internal class RoomTrust(
    val site: Site, private val directory: Directory, private val friends: FriendList,
    private val elapsed: () -> Long, private val wall: () -> Long = System::currentTimeMillis,
    private val book: TrustBook = TrustBook(),
    private val deniedAccounts: Set<String> = emptySet(),
    private val deniedDevices: Set<String> = emptySet(),
    private val profiles: () -> Map<String, Profile> = { emptyMap() },
    val refreshDirectory: (suspend () -> Unit)? = null,
    private val pin: (suspend (PinBatch, () -> PinBatch?) -> Long)? = null,
    val login: (Gateway) -> Boolean = { it.site == site },
    val verificationLogin: VerificationLogin = VerificationLogin(),
    private val live: () -> Boolean = { true },
) {
    /** Called outside media locks after local BUILD, before Welcome/ready.
     * currentBuilt must return null for an expired, withdrawn or replaced candidate. */
    suspend fun pinBuilt(batch: PinBatch, currentBuilt: () -> PinBatch?): Long =
        (pin ?: invalid("GROUP_STATE_CHANGED"))(batch, currentBuilt)

    // Both inputs are immutable for this publication. Avoid rehashing roots on
    // every audio frame. A directory or book change builds a new RoomTrust.
    private val continuity = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun pinned(member: RoomMember) = eligible(member)?.takeIf { it.ref.id in book.owners }

    val version get() = friends.version

    // A missing pin is not a zero bit. Only a persisted device can be reported,
    // and a local removal suppresses even an otherwise verified device.
    fun reportMask(input: RoundInputs, original: Map<String, Authorized>): Int {
        verify(site == input.batch.site && (input.peers == 0 || version > 0), "GROUP_STATE_CHANGED")
        var mask = 0
        for ((i, member) in input.members.withIndex()) {
            if (i == input.self) continue
            val peer = pinned(member) ?: invalid("IDENTITY_CHANGED")
            verify(peer.sameCredential(original[member.entry]) &&
                peer.ref == input.batch.peers[if (i < input.self) i else i - 1].ref, "IDENTITY_CHANGED")
            if (friends.known(peer.ref) != null) {
                verify(book.accounts[member.account]?.devices?.get(member.device)?.state == TrustState.Verified, "IDENTITY_CHANGED")
                mask = mask or (1 shl i)
            }
        }
        return mask
    }

    // A local removal changes the verification bit, not an established link. A saved
    // digest alone can never admit a new member or replace the original credential.
    fun established(member: RoomMember, original: Authorized?): Authorized? =
        pinned(member)?.takeIf { member.admitted && it.sameCredential(original) }

    fun roster(session: String, place: Admission, local: DeviceRef, members: List<RoomMember>,
               original: Map<String, Authorized>): RoomRoster =
        RoomRoster(site.sid, session, place, local, members, profiles(), friends, book.accounts) { member ->
            if (member.entry == place.entry) authorized(member)?.ref
            else established(member, original[member.entry])?.ref
        }

    // Re-evaluate absolute expiry when a friend edit republishes the same directory.
    // Wall-clock adjustments can only shorten the original monotonic deadline.
    private fun deadline(): Long {
        val remaining = directory.wallUntilMs - wall()
        if (remaining <= 0) return 0L
        return minOf(directory.until, elapsed() + remaining.coerceAtMost(60_000))
    }
    private var earliest = deadline()
    // A later clock correction cannot revive a directory already observed as expired.
    @get:Synchronized val until: Long get() {
        earliest = minOf(earliest, deadline())
        return earliest
    }
    private fun valid() = live() && elapsed() < until
    fun owns(local: Authorized) = valid() && local.sameCredential(directory.match(local.ref)) &&
        local.ref.account !in deniedAccounts && local.ref.id !in deniedDevices &&
        local.ref.id !in directory.blocked && local.ref.id !in directory.conflicts

    fun requireValid(expected: Site, ref: DeviceRef, now: Long) {
        verify(site == expected && directory.match(ref) != null, "IDENTITY_CHANGED")
        verify(until > now && valid(), "AUTHORIZATION_STALE")
    }
    fun authorized(member: RoomMember): Authorized? =
        directory.allowed[member.device]?.takeIf { valid() && it.ref.account == member.account && it.ref.id == member.device }
    fun friend(member: RoomMember) = authorized(member)?.let { friends.known(it.ref) }

    // A signed directory has already checked the chain. A note or a local SAS
    // removal cannot create, replace or revoke an authorization.
    fun result(member: RoomMember, now: Long): TrustResult {
        val id = member.device
        if (id in deniedDevices || member.account in deniedAccounts || id in directory.blocked || id in directory.conflicts ||
            book.owners[id]?.let { it != member.account } == true) return TrustResult.blocked
        val peer = directory.allowed[id] ?: return TrustResult.unavailable
        val ref = peer.ref
        if (ref.account != member.account || ref.id != id || peer.bundle.account != ref.account ||
            peer.bundle.root != ref.root || peer.bundle.chain.isEmpty()) return TrustResult.blocked
        if (!continuity.getOrPut(id) { book.matches(ref) }) return TrustResult.blocked
        return if (now < until && valid()) TrustResult.eligible else TrustResult.unavailable
    }

    fun eligible(member: RoomMember): Authorized? =
        if (result(member, elapsed()) == TrustResult.eligible) directory.allowed[member.device] else null
}
