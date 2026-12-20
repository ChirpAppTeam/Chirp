package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.EventRecorder
import cn.youzifeile.chirp.data.LogEvent
import kotlinx.coroutines.*

internal enum class CueResult { Started, Muted, Unavailable, Failed }

internal fun SecurityScope.sameCall(other: SecurityScope) =
    room == other.room && session == other.session && entry == other.entry

/** Main actor, one admission. The local deadline is also enforced by the native sender
 * if the actor, a decoder or the playback dispatcher stops making progress. */
internal class WarningGate(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val current: () -> SecurityScope?,
    private val apply: (until: Long) -> Unit,
) {
    private var latest: SecurityChange? = null
    private var timer: Job? = null
    private var issued = 0L
    private var generation = 0L
    private var firstRecorded = false
    private var started = false
    var until = 0L
        private set

    fun arm(event: SecurityChange) {
        if (event.from != SecurityLevel.Verified || event.to != SecurityLevel.Limited ||
            event.eventId <= 0 || event.scope != current()) return
        latest?.let { if (it.scope.sameCall(event.scope) && event.eventId <= it.eventId) return }
        timer?.cancel()
        latest = event
        issued = now()
        firstRecorded = false
        started = false
        until = issued + 300
        apply(until)
        generation = EventRecorder.current?.generation ?: 0
        record(LogEvent.warningIssued, issued)
        timer = scope.launch {
            while (until > now()) delay((until - now()).coerceAtLeast(1))
            if (latest === event && until != 0L) finish(LogEvent.warningTimeout, until)
        }
    }

    fun acknowledge(event: SecurityChange, result: CueResult, at: Long = now()): Boolean {
        val expected = latest ?: return false
        if (event.scope != expected.scope || event.eventId != expected.eventId ||
            event.scope != current() || at < issued) return false
        // A late first write is still measurable, but cannot release another wait.
        if (result == CueResult.Started && !started) {
            started = true
            record(LogEvent.warningStarted, at)
        }
        if (until == 0L) return false
        if (now() >= until) {
            finish(LogEvent.warningTimeout, until)
            return false
        }
        finish(when (result) {
            CueResult.Started -> LogEvent.warningReleased
            CueResult.Muted -> LogEvent.warningMuted
            CueResult.Unavailable -> LogEvent.warningUnavailable
            CueResult.Failed -> LogEvent.warningFailed
        }, now())
        return true
    }

    private fun finish(reason: LogEvent, at: Long) {
        timer?.cancel()
        timer = null
        until = 0L
        apply(0L)
        record(reason, at)
    }

    fun firstFrame(at: Long) {
        if (!firstRecorded && generation != 0L && at >= issued) {
            record(LogEvent.warningFirstFrame, at)
            firstRecorded = true
        }
    }

    private fun record(event: LogEvent, at: Long) {
        if (generation != 0L) EventRecorder.current?.recordEvent(event, null, null,
            duration = (at - issued) * 1000, expected = generation)
    }
}
