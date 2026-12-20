package cn.youzifeile.chirp.media

internal fun trackMilliseconds(seconds: Double?): Double? =
    seconds?.takeIf { it >= 0 }?.times(1_000)?.takeIf { it.isFinite() }

internal data class TrackDiagnostic(val identity: String, val subscribed: Boolean, val muted: Boolean,
    val quality: String, val jitterMS: Double?, val roundTripMS: Double?, val lost: Long?, val received: Long?,
    val lastDecryptedAt: Long?, val encrypted: Boolean, val trackID: String = identity,
    val decryptionFailed: Boolean = false, val measuredAt: Long = 0,
    val subscriptionFailed: Boolean = false, val averageJitterBufferMS: Double? = null,
    val playable: Boolean = subscribed, val receiver: Any? = null) {
    fun authenticatedAgeMS(now: Long): Long? {
        val last = lastDecryptedAt ?: return null
        if (!encrypted || last !in 0..measuredAt || now < measuredAt) return null
        return now - last
    }
    val lastDecryptionMS get() = authenticatedAgeMS(measuredAt)
    val awaitingAudio get() = !muted && (!subscribed || !playable)
}

internal enum class MemberAudioStatus {
    NoTransport, NoTrack, Muted, NetworkLost, SubscriptionFailed, Unsubscribed, NotPlayable, DecryptionFailed, Verified, Waiting
}

internal fun memberAudioStatus(present: Boolean, tracks: List<TrackDiagnostic>): MemberAudioStatus {
    if (!present) return MemberAudioStatus.NoTransport
    if (tracks.isEmpty()) return MemberAudioStatus.NoTrack
    val audible = tracks.filterNot { it.muted }
    return when {
        audible.isEmpty() -> MemberAudioStatus.Muted
        audible.any { it.quality == "LOST" } -> MemberAudioStatus.NetworkLost
        audible.any { it.subscriptionFailed } -> MemberAudioStatus.SubscriptionFailed
        audible.any { !it.subscribed } -> MemberAudioStatus.Unsubscribed
        audible.any { it.decryptionFailed } -> MemberAudioStatus.DecryptionFailed
        audible.any { !it.playable } -> MemberAudioStatus.NotPlayable
        audible.all { it.lastDecryptionMS != null } -> MemberAudioStatus.Verified
        else -> MemberAudioStatus.Waiting
    }
}

/** The first usable media path admits the call screen. A later short gap must not dismiss it. */
internal data class EntryReadiness(
    val entered: Boolean, val permitted: Boolean, val connected: Boolean, val held: Boolean,
    val listening: Boolean, val playable: Boolean,
) {
    val awaitingAudio get() = !entered && permitted && connected && !held && listening && !playable
    val ready get() = permitted && connected && (entered || !held && (!listening || playable))
}

internal data class ReceptionSample(
    val round: String, val at: Long, val participants: Set<String>, val tracks: List<TrackDiagnostic>,
    val delayed: Set<String> = emptySet(),
) {
    fun fresh(now: Long) = now >= at && now - at < LIFETIME
    fun current(active: String?, now: Long) = active == round && fresh(now)
    companion object { const val LIFETIME = 3_000L }
}

/** Monitor ticks can be interrupted by a hold, a key switch or suspension of the process. */
internal class CallReception {
    private var sample: ReceptionSample? = null
    private var displayedIn: String? = null
    private val since = mutableMapOf<String, Long>()

    // Keep the measurement's real round and timestamp. Only its display may
    // cross one adjacent switch, and only for unchanged authenticated tracks.
    fun carry(previous: String, next: String, now: Long, matches: (TrackDiagnostic) -> Boolean) {
        val old = current(previous, now)?.takeIf { it.round == previous } ?: return
        val tracks = old.tracks.filter { it.receiver != null && it.lastDecryptionMS != null &&
            it.playable && it.subscribed && !it.muted && !it.decryptionFailed && matches(it) }
        if (tracks.isEmpty()) return
        val participants = tracks.mapTo(mutableSetOf()) { it.identity }
        sample = old.copy(participants = participants, tracks = tracks, delayed = emptySet())
        displayedIn = next
        since.clear()
    }

    fun current(round: String?, now: Long): ReceptionSample? {
        val value = sample ?: return null
        if (displayedIn == round && value.fresh(now)) return value
        displayedIn = null
        since.clear()
        sample = null
        return null
    }

    fun record(next: ReceptionSample, round: String?, now: Long): ReceptionSample? {
        val previous = current(round, now)
        if (!next.current(round, now) || previous != null && next.at < previous.at) return previous
        val pending = next.tracks.filter { it.awaitingAudio && it.identity in next.participants }
            .mapTo(mutableSetOf()) { it.identity }
        since.keys.retainAll(pending)
        val delayed = pending.filterTo(mutableSetOf()) { next.at - since.getOrPut(it) { next.at } >= 3_000 }
        displayedIn = round
        return next.copy(delayed = delayed).also { sample = it }
    }

    fun retrying(entries: Set<String>) {
        since.keys.removeAll(entries)
        sample = sample?.let { it.copy(delayed = it.delayed - entries) }
    }
}

internal class DecryptionRecovery {
    sealed interface Action {
        data class Recover(val entry: String) : Action
        data object Stop : Action
    }
    private data class Issue(val entry: String, val since: Long, val packets: Long)
    private data class Attempt(val time: Long, val count: Int)
    private val issues = mutableMapOf<String, Issue>()
    private val attempts = mutableMapOf<String, Attempt>()

    fun observe(tracks: List<TrackDiagnostic>, now: Long): Action? {
        attempts.entries.removeAll { now - it.value.time >= 60_000 }
        val failing = tracks.filter { it.subscribed && !it.muted && it.encrypted && it.decryptionFailed }
        issues.keys.retainAll(failing.map { it.trackID }.toSet())
        for (track in failing) {
            val packets = track.received ?: continue
            if (packets <= 0) continue
            val first = issues.getOrPut(track.trackID) { Issue(track.identity, now, packets) }
            if (track.identity != first.entry || packets < first.packets || track.lastDecryptedAt?.let { it > first.since } == true) {
                issues[track.trackID] = Issue(track.identity, now, packets)
                continue
            }
            if (packets == first.packets || now - first.since < 5_000) continue
            val count = attempts[track.identity]?.count ?: 0
            if (count >= 2) return Action.Stop
            attempts[track.identity] = Attempt(now, count + 1)
            resetTracks(track.identity)
            return Action.Recover(track.identity)
        }
        return null
    }

    fun resetTracks(entry: String) { issues.entries.removeAll { it.value.entry == entry } }
}
