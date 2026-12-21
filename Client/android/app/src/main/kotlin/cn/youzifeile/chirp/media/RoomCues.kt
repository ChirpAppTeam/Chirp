package cn.youzifeile.chirp.media

import kotlinx.coroutines.*

internal enum class RoomSound {
    Joined, Left, Warning, Restored, Invitation;
    val ordinary get() = this == Joined || this == Left
}

private enum class Recording { CN, EN }

internal data class RoomClip(val sound: RoomSound, val chinese: Boolean) {
    val path: String get() {
        val code = if (chinese) Recording.CN else Recording.EN
        val name = when (sound) {
            RoomSound.Joined -> "Join"
            RoomSound.Left -> "Left"
            RoomSound.Warning -> "Warning"
            RoomSound.Restored -> "SecurityRestored"
            RoomSound.Invitation -> return "sounds/verification_needed.m4a"
        }
        return "sounds/$code/$name$code.mp3"
    }
}

internal class RoomPresenceTracker {
    private var peers: Set<String>? = null
    private var baseline = false
    fun confirm(identities: Set<String>, local: String): List<RoomSound> {
        if (local !in identities) return emptyList()
        val next = identities - local
        val previous = peers
        peers = next
        if (previous == null) return listOf(RoomSound.Joined)
        if (baseline) { baseline = false; return emptyList() }
        return buildList {
            if ((previous - next).isNotEmpty()) add(RoomSound.Left)
            if ((next - previous).isNotEmpty()) add(RoomSound.Joined)
        }
    }
    fun resynchronize() { baseline = peers != null }
}

internal fun interface CuePlayer {
    /** Report the first non-silent write separately from the end of playback. */
    suspend fun play(clip: RoomClip, deadline: Long, started: suspend (Long) -> Unit): CueResult
}

/** One Main-confined owner per admission. Snapshots can postpone or suppress an
 * ordinary join. Only the ordered AN09 stream may enqueue a grade announcement. */
internal class RoomCues(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val player: CuePlayer,
    val warning: WarningGate,
    private val chinese: () -> Boolean,
    private val outputFailure: () -> CueResult?,
) {
    private class Pending(
        val clip: RoomClip, val deadline: Long, val event: SecurityChange? = null, val invitation: String? = null,
    ) {
        val sound get() = clip.sound
        var started = false
        var retryUntil = deadline
    }
    private val queue = ArrayDeque<Pending>()
    private var presence = RoomPresenceTracker()
    private val invitations = mutableSetOf<String>()
    private var worker: Job? = null
    private var playing: Pending? = null
    private var playback: Job? = null
    private var audible = true
    private var membership = true
    private var active: SecurityScope? = null
    private var stable: SecurityLevel? = null
    private var lastEvent = 0L
    private var replacing = false
    private var heldJoin: Pending? = null

    fun membership(enabled: Boolean) {
        membership = enabled
        if (!enabled) {
            heldJoin = null
            cancel(CueResult.Muted) { it.sound.ordinary }
        }
    }

    fun update(view: RoomSecurity, roster: Set<String>?, listening: Boolean) {
        val enabled = listening && view.level != SecurityLevel.Unsafe
        if (!audible && enabled) presence.resynchronize()
        audible = enabled
        if (view.level == SecurityLevel.Unsafe) { silence(); return }
        if (!listening) silence(CueResult.Muted)
        val next = view.scope ?: return // A routine cutover must not interrupt a warning.
        val old = active
        if (old != null && !old.sameCall(next)) {
            silence()
            presence = RoomPresenceTracker()
            invitations.clear()
            stable = null
            lastEvent = 0
        } else if (old != null && next.rosterRevision < old.rosterRevision) return
        if (old != next) {
            heldJoin = null
            replacing = false
            cancel(CueResult.Unavailable) { !it.started && it.event != null }
        }
        active = next
        when (view.level) {
            SecurityLevel.Solo -> {
                stable = null
                heldJoin = null
                cancel(CueResult.Unavailable) { it.event != null }
            }
            SecurityLevel.Limited, SecurityLevel.Verified -> {
                if (stable == SecurityLevel.Verified && view.level == SecurityLevel.Limited) replacing = true
                stable = view.level
            }
            else -> Unit
        }
        if (roster == null) return
        val changes = presence.confirm(roster, next.entry)
        if (!audible || !membership) return
        for (sound in changes) {
            val item = Pending(clip(sound) ?: continue, now() + 3_000)
            if (sound == RoomSound.Joined) heldJoin = item else ordinary(item)
        }
        val join = heldJoin ?: return
        if (replacing || now() >= join.deadline) heldJoin = null
        else if (view.level != SecurityLevel.Pending || stable != SecurityLevel.Verified) {
            heldJoin = null
            ordinary(join)
        }
    }

    fun changed(event: SecurityChange) {
        if (event.scope != active || event.eventId <= lastEvent) return
        val sound = when (event.from to event.to) {
            SecurityLevel.Verified to SecurityLevel.Limited -> RoomSound.Warning
            SecurityLevel.Limited to SecurityLevel.Verified -> RoomSound.Restored
            else -> return
        }
        lastEvent = event.eventId
        if (sound == RoomSound.Warning) {
            heldJoin = null
            replacing = true
            cancel(CueResult.Unavailable) {
                it.sound.ordinary || it.sound == RoomSound.Restored || it === playing && it.sound == RoomSound.Invitation
            }
        }
        val clip = clip(sound)
        // The last peer can confirm while Telecom is still selecting the output.
        // A recovery can wait briefly for that route. A warning must acknowledge immediately.
        val unavailable = failure().takeUnless { sound == RoomSound.Restored && it == CueResult.Unavailable }
        if (unavailable != null || clip == null) {
            if (sound == RoomSound.Warning) warning.acknowledge(event, unavailable ?: CueResult.Failed)
            if (unavailable != null) silence(unavailable)
            return
        }
        val item = Pending(clip, Long.MAX_VALUE, event)
        val index = queue.indexOfFirst { it.event == null }
        if (index < 0) queue.addLast(item) else queue.add(index, item)
        runQueue()
    }

    fun invitations(current: Set<String>) {
        cancel(CueResult.Unavailable) { it.invitation != null && it.invitation !in current }
        for (id in current) {
            if (!invitations.add(id)) continue
            if (failure() != CueResult.Muted) queue.addLast(Pending(RoomClip(RoomSound.Invitation, false),
                Long.MAX_VALUE, invitation = id))
        }
        runQueue()
    }

    private fun clip(sound: RoomSound) = try { RoomClip(sound, chinese()) } catch (_: Exception) { null }

    private fun failure() = if (!audible) CueResult.Muted else
        try { outputFailure() } catch (_: Exception) { CueResult.Failed }

    private fun ordinary(item: Pending) {
        if (failure() == CueResult.Muted) return
        queue.removeAll { it.deadline <= now() }
        if (queue.lastOrNull()?.sound == item.sound) queue.removeLast()
        if (queue.count { it.sound.ordinary } >= 4) queue.removeAt(queue.indexOfFirst { it.sound.ordinary })
        queue.addLast(item)
        runQueue()
    }

    // Retry only before the first audible write. The downgrade gate has its own deadline.
    private suspend fun play(item: Pending): CueResult {
        // Restarting an unopened track on a new route must not extend the retry window.
        item.retryUntil = minOf(item.retryUntil, now() + 3_000)
        while (true) {
            if (now() >= item.retryUntil) return CueResult.Unavailable
            val result = failure() ?: player.play(item.clip, item.deadline) { at ->
                currentCoroutineContext().ensureActive()
                if (!item.started) {
                    item.started = true
                    item.ack(CueResult.Started, at)
                }
            }
            if (result != CueResult.Unavailable || item.started || item.sound == RoomSound.Warning)
                return result
            delay(50)
        }
    }

    private fun runQueue() {
        if (worker != null || queue.isEmpty()) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (isActive && queue.isNotEmpty()) {
                val item = queue.removeFirst()
                if (item.deadline <= now()) continue
                playing = item
                // Serialize cancellation and AudioTrack release before opening the next output.
                val child = launch(start = CoroutineStart.LAZY) {
                    val result = try {
                        play(item)
                    } catch (_: Exception) {
                        ensureActive()
                        CueResult.Failed
                    }
                    if (!item.started) item.ack(if (result == CueResult.Started) CueResult.Failed else result)
                    if (result == CueResult.Muted) silence(result)
                    else if (result == CueResult.Unavailable && !item.started) {
                        item.invitation?.let { invitations.remove(it) }
                    }
                }
                playback = child
                child.start()
                child.join()
                playing = null
                playback = null
            }
            worker = null
        }
        worker = job
        job.start()
    }

    private fun Pending.ack(result: CueResult, at: Long = now()) {
        if (sound == RoomSound.Warning && event != null) warning.acknowledge(event, result, at)
    }

    private fun cancel(reason: CueResult, discard: (Pending) -> Boolean) {
        queue.removeAll { item ->
            discard(item).also { if (it) item.ack(reason) }
        }
        playing?.takeIf(discard)?.let {
            if (!it.started) it.ack(reason)
            playback?.cancel()
        }
    }

    fun silence(reason: CueResult = CueResult.Unavailable) {
        heldJoin = null
        cancel(reason) { true }
    }

    fun routeChanged() {
        // Never continue a clip on another device. Cancel an obsolete AudioTrack
        // even if Telecom notified us before the routing change took effect.
        playing?.takeIf { !it.started && it.sound != RoomSound.Warning && playback?.isActive == true }?.let {
            playback?.cancel()
            queue.addFirst(it)
        }
        cancel(CueResult.Unavailable) { it.sound == RoomSound.Warning || it.started }
    }
}
