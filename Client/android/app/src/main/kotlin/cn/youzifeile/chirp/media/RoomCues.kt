package cn.youzifeile.chirp.media

import kotlinx.coroutines.*

internal enum class PresenceSound { Joined, Left, Verification }
internal class RoomPresenceTracker {
    private var peers: Set<String>? = null
    private var baseline = false
    fun confirm(identities: Set<String>, local: String): List<PresenceSound> {
        if (local !in identities) return emptyList()
        val next = identities - local
        val previous = peers
        peers = next
        if (previous == null) return listOf(PresenceSound.Joined)
        if (baseline) { baseline = false; return emptyList() }
        return buildList { if ((previous - next).isNotEmpty()) add(PresenceSound.Left); if ((next - previous).isNotEmpty()) add(PresenceSound.Joined) }
    }
    fun resynchronize() { baseline = peers != null }
}

internal interface CuePlayer {
    val verificationFinished: Boolean get() = false
    suspend fun play(sound: PresenceSound, valid: () -> Boolean)
    fun releaseVerification()
}

/** A single serial player per admission. The five second repeat starts at the end of the cue. */
internal class RoomCues(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val player: CuePlayer,
) {
    private data class Pending(val sound: PresenceSound, val deadline: Long)
    private val queue = ArrayDeque<Pending>()
    private val presence = RoomPresenceTracker()
    private var announced = emptySet<String>()
    private var once = emptyMap<String, Long>()
    private var repeating = emptyMap<String, Long>()
    private var worker: Job? = null
    private var pause: Job? = null
    private var playing: PresenceSound? = null
    private var audible = true

    fun update(local: String, roster: Set<String>?, started: Boolean, listening: Boolean,
               reservations: Set<String>, requests: List<WaitingRequest>, muted: Set<String>) {
        if (!audible && listening) presence.resynchronize()
        audible = listening
        val changes = roster?.let { presence.confirm(it, local) }.orEmpty()
        announced = announced.intersect(reservations)
        // Count requests received while silent. On resume, only unfinished local work may repeat.
        if (audible && !started) return
        val current = requests.filter { it.id != local && it.status == WaitingStatus.verification &&
            it.id in reservations && it.expires > now() }
        val first = current.map { it.id }.toSet() - announced
        announced = announced + first
        if (!audible) {
            silence()
            return
        }
        // MediaPlayer can finish before its completion callback reaches the
        // main looper. Do not fold a new one-shot request into an ended cue.
        if (playing == PresenceSound.Verification && player.verificationFinished) {
            cancelCurrent()
            finishVerification()
        }
        val active = current.filter { it.id !in muted }
        val next = active.filter { request -> request.pairs.any { it.needsVerification } }.associate { it.id to it.expires }
        once = active.filter { it.id !in next && (it.id in first || it.id in once) }.associate { it.id to it.expires }
        if (next.isEmpty() || next.keys.any { it !in repeating }) cancelPause()
        repeating = next
        if (once.isEmpty() && repeating.isEmpty()) {
            if (playing == PresenceSound.Verification) cancelCurrent()
            player.releaseVerification()
        }
        for (sound in changes) enqueue(sound)
        schedule()
    }

    private fun enqueue(sound: PresenceSound) {
        val instant = now()
        queue.removeAll { it.deadline < instant }
        if (queue.lastOrNull()?.sound == sound) queue.removeLast()
        if (queue.size == 4) queue.removeFirst()
        queue.addLast(Pending(sound, instant + 3_000))
    }

    private fun next(): Pending? {
        val instant = now()
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            if (item.deadline >= instant) return item
        }
        once = once.filterValues { it > instant }
        repeating = repeating.filterValues { it > instant }
        if (once.isEmpty() && repeating.isEmpty()) player.releaseVerification()
        if (once.isEmpty() && (repeating.isEmpty() || pause != null)) return null
        cancelPause()
        return Pending(PresenceSound.Verification, Long.MAX_VALUE)
    }

    private fun schedule() {
        if (worker != null || (queue.isEmpty() && once.isEmpty() && (repeating.isEmpty() || pause != null))) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (isActive) {
                    val item = next() ?: break
                    playing = item.sound
                    val verification = item.sound == PresenceSound.Verification
                    try {
                        withTimeoutOrNull(3_000) {
                            player.play(item.sound) {
                                val instant = now()
                                isActive && if (verification) once.values.any { it > instant } || repeating.values.any { it > instant }
                                    else item.deadline >= instant
                            }
                        }
                    } catch (e: Exception) {
                        // Cue failure must not terminate the worker or turn a repeat into a busy loop.
                        ensureActive()
                    }
                    ensureActive()
                    playing = null
                    if (verification) finishVerification()
                }
            } finally {
                if (worker === coroutineContext[Job]) {
                    playing = null
                    worker = null
                }
            }
        }
        worker = job
        job.start()
    }

    private fun finishVerification() {
        once = emptyMap()
        if (repeating.isEmpty()) {
            player.releaseVerification()
            return
        }
        cancelPause()
        pause = scope.launch {
            delay(5_000)
            pause = null
            schedule()
        }
    }

    fun outputChanged() {
        if (playing == PresenceSound.Verification) finishVerification()
        cancelCurrent()
        queue.clear()
        player.releaseVerification()
        schedule()
    }
    private fun cancelPause() {
        pause?.cancel()
        pause = null
    }
    private fun cancelCurrent() {
        val previous = worker
        worker = null
        playing = null
        previous?.cancel()
    }
    fun silence() {
        cancelCurrent()
        cancelPause()
        queue.clear()
        once = emptyMap()
        repeating = emptyMap()
        player.releaseVerification()
    }
}
