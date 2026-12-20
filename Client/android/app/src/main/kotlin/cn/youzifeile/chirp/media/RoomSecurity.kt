package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.verify

internal enum class SecurityLevel { Connecting, Solo, Pending, Limited, Verified, Unsafe }
internal enum class PairStatus { CheckDevice, WaitingForPeer, Pending, Complete, Incomplete }

/** For my pairs the local entry always comes first, irrespective of wire order. */
internal data class SecurityPair(val first: String, val second: String, val status: PairStatus)

internal data class SecurityScope(val room: String, val session: String, val entry: String, val rosterRevision: Long)

internal data class SecurityChange(
    val scope: SecurityScope, val eventId: Long, val from: SecurityLevel, val to: SecurityLevel,
    val done: Int, val total: Int,
)

/** A display snapshot has no raw masks, permit or candidate. */
internal data class RoomSecurity(
    val level: SecurityLevel, val scope: SecurityScope? = null, val rosterChanged: Boolean = false,
    val memberCount: Int = 0,
    val mine: List<SecurityPair> = emptyList(), val others: List<SecurityPair> = emptyList(),
) {
    val total = mine.size + others.size
    val done = mine.count { it.status == PairStatus.Complete } + others.count { it.status == PairStatus.Complete }
    val allMine = memberCount > 1 && mine.size == memberCount - 1 &&
        mine.all { it.status == PairStatus.Complete }
    val othersIncomplete = others.count { it.status == PairStatus.Incomplete }
    val othersPending = others.count { it.status == PairStatus.Pending }

    companion object {
        val Connecting = RoomSecurity(SecurityLevel.Connecting)
        val Pending = RoomSecurity(SecurityLevel.Pending)
        val Unsafe = RoomSecurity(SecurityLevel.Unsafe)
    }
}

/** Confined to the room actor. Rust alone tracks packet freshness and cross-round floors.
 * Count down the sampled lifetimes even if the next permit request never returns. */
internal class RoomSecurityTracker {
    private var scope: SecurityScope? = null
    private var baseline: Long? = null
    private var stable: SecurityLevel? = null
    private var sequence = 0L
    private var entries = emptyList<String>()
    private var rows = emptyList<TrustRow>()
    private var sampled = 0L
    private var bound = Long.MAX_VALUE
    private var snapshot = RoomSecurity.Connecting
    var expires: Long? = null
        private set

    /** Drop evidence immediately. A rebuild or a suspended sender still belongs to the same call. */
    fun retire() {
        rows = emptyList()
        entries = emptyList()
        expires = null
        snapshot = if (scope == null) RoomSecurity.Connecting else RoomSecurity.Pending
    }

    fun reset() {
        scope = null
        baseline = null
        stable = null
        sequence = 0
        retire()
    }

    fun sample(input: RoundInputs, verified: List<TrustRow>, started: Long, now: Long,
               deadline: Long = Long.MAX_VALUE): SecurityChange? {
        val next = SecurityScope(input.place.room, input.session, input.place.entry, input.revision)
        val previous = scope
        if (previous != null && (previous.room != next.room || previous.session != next.session ||
                previous.entry != next.entry)) reset()
        verify(verified.size == input.members.size && started in 0..now && started <= Long.MAX_VALUE - 5000 &&
            next.rosterRevision >= (scope?.rosterRevision ?: 0), "TRUST_REPORT_INVALID")
        scope = next
        entries = input.members.map { it.entry }
        rows = verified
        sampled = started
        bound = deadline
        snapshot = project(next, now)
        val level = snapshot.level
        if (baseline == null || level == SecurityLevel.Solo || level == SecurityLevel.Verified ||
            level == SecurityLevel.Limited) baseline = next.rosterRevision
        if (level == SecurityLevel.Solo) stable = null
        if (level != SecurityLevel.Verified && level != SecurityLevel.Limited) return null
        val from = stable
        stable = level
        if (from == null || from == level) return null
        verify(sequence < Long.MAX_VALUE, "TRUST_REPORT_INVALID")
        return SecurityChange(next, ++sequence, from, level, snapshot.done, snapshot.total)
    }

    fun view(now: Long): RoomSecurity {
        // Losing a direction can only remove evidence. It cannot establish a new stable grade.
        if (expires?.let { it <= now } == true) snapshot = project(checkNotNull(scope), now)
        return snapshot
    }

    private fun project(current: SecurityScope, now: Long): RoomSecurity {
        expires = null
        if (entries.size == 1) return RoomSecurity(SecurityLevel.Solo, current, memberCount = 1)
        val masks = rows.map { row ->
            val end = minOf(bound, sampled + row.remainingMs)
            when {
                row.status == "local" -> row.mask
                row.status == "fresh" && now < end -> {
                    expires = minOf(expires ?: end, end)
                    row.mask
                }
                else -> null
            }
        }
        fun bit(i: Int, j: Int) = masks[i]?.let { it and (1 shl j) != 0 }
        val mine = mutableListOf<SecurityPair>()
        val others = mutableListOf<SecurityPair>()
        var incomplete = false
        var pending = false
        for (i in entries.indices) for (j in i + 1 until entries.size) {
            val (a, b) = if (entries[j] == current.entry) j to i else i to j
            val own = entries[a] == current.entry
            val left = bit(a, b)
            val right = bit(b, a)
            val status = when {
                left == false || right == false -> {
                    incomplete = true
                    when {
                        !own -> PairStatus.Incomplete
                        left == false -> PairStatus.CheckDevice
                        else -> PairStatus.WaitingForPeer
                    }
                }
                left == true && right == true -> PairStatus.Complete
                else -> {
                    pending = true
                    PairStatus.Pending
                }
            }
            (if (own) mine else others).add(SecurityPair(entries[a], entries[b], status))
        }
        val level = when {
            rows.any { it.status == "conflict" } -> SecurityLevel.Unsafe
            incomplete -> SecurityLevel.Limited
            pending -> SecurityLevel.Pending
            else -> SecurityLevel.Verified
        }
        val changed = level == SecurityLevel.Pending && baseline != null && baseline != current.rosterRevision
        return RoomSecurity(level, current, changed, entries.size, mine, others)
    }
}
