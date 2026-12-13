package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal enum class TrustResult { trusted, missing, unavailable }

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
) {
    // Re-evaluate absolute expiry when a friend edit republishes the same directory.
    // Wall-clock adjustments can only shorten the original monotonic deadline.
    private val expiry = directory.wallUntil.coerceAtMost(253402300799) * 1000
    private fun deadline(): Long {
        val remaining = expiry - wall()
        if (remaining <= 0) return 0L
        return minOf(directory.until, elapsed() + remaining.coerceAtMost(60_000))
    }
    private var earliest = deadline()
    // A later clock correction cannot revive a directory already observed as expired.
    @get:Synchronized val until: Long get() {
        earliest = minOf(earliest, deadline())
        return earliest
    }
    private fun valid() = elapsed() < until
    fun requireValid(expected: Site, ref: DeviceRef, now: Long) {
        verify(site == expected && directory.match(ref) != null, "IDENTITY_CHANGED")
        verify(until > now && valid(), "AUTHORIZATION_STALE")
    }
    fun authorized(member: RoomMember): Authorized? =
        directory.allowed[member.device]?.takeIf { valid() && it.ref.account == member.account && it.ref.id == member.device }
    fun friend(member: RoomMember) = authorized(member)?.let { friends.known(it.ref) }
    fun trusted(member: RoomMember) = authorized(member)?.takeIf { friends.known(it.ref) != null }
    fun result(member: RoomMember, now: Long): TrustResult = when {
        until <= now || authorized(member) == null -> TrustResult.unavailable
        friend(member) == null -> TrustResult.missing
        else -> TrustResult.trusted
    }
}
