package cn.youzifeile.chirp.data

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Main-dispatcher gate for a single recovery. Restart only unauthenticated or continuity-bound work.
 * A user-presence prompt owns focus itself and must never be replayed by this gate. */
internal class ForegroundRecovery {
    private class Paused : CancellationException()
    private val foreground = MutableStateFlow(false)
    private var attempt: Job? = null

    fun pause() {
        foreground.value = false
        attempt?.cancel(Paused())
    }
    fun resume() { foreground.value = true }

    private suspend fun <T> runAttempt(block: suspend () -> T): T = supervisorScope {
        check(attempt == null)
        val job = async(start = CoroutineStart.LAZY) { block() }
        attempt = job
        try { job.await() }
        finally { attempt = null }
    }

    suspend fun <T> runWhileActive(block: suspend () -> T): T {
        while (true) {
            foreground.first { it }
            try { return runAttempt(block) }
            catch (_: Paused) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /** Called after the original window accepted the credential. On a subsequent
     * pause, release that unlocked key and require a new, explicit sign-in. */
    suspend fun <T> runUnlocked(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        verify(foreground.value, "UNLOCK_CANCELLED")
        try { return runAttempt(block) }
        catch (_: Paused) {
            currentCoroutineContext().ensureActive()
            invalid("UNLOCK_CANCELLED")
        }
    }
}
