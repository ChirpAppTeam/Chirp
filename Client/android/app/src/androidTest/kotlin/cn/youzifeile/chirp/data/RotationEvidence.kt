package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.GroupSession
import cn.youzifeile.chirp.media.RoomSecurityTracker

/** Actor-thread observation for two-member loopbacks only. Read the same
 * absolute deadlines as the projections. No additional report or refresh. */
internal class RotationEvidence(private val room: GroupSession, private val clock: () -> Long) {
    private val tracker = room.javaClass.getDeclaredField("securityTracker")
        .apply { isAccessible = true }.get(room) as RoomSecurityTracker
    private val reports = room.javaClass.getDeclaredField("reports").apply { isAccessible = true }
    var grant = 0L
        private set
    var proof = 0L
        private set
    var echo = -1L
        private set

    fun observe(cut: Long) {
        val now = clock()
        val remote = (reports.get(room) as Map<*, *>).values.singleOrNull() as? Pair<*, *>
        val end = minOf(remote?.second as? Long ?: 0L, tracker.expires ?: 0L)
        check(room.permitted && end > now)
        if (grant == 0L) {
            grant = checkNotNull(room.lease) - cut
            proof = end - cut
            check(grant in 1001..3000 && proof in 1..1000)
        }
        // The initial proof can never supply more than one second.
        if (echo < 0 && end - now > 1000) echo = now - cut
    }

    fun verify() = check(echo in 0 until proof)
}
