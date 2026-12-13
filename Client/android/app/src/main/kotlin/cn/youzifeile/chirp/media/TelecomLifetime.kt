package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.ChirpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Core-Telecom 1.1 waits up to five seconds for the platform to hand over a
// CallControlScope. Leave a margin for delivering it on the main dispatcher.
private const val OPEN_TIMEOUT = 6_000L
internal const val CALL_ACTION_TIMEOUT = 6_000L

/**
 * The platform registration must outlive a cancelled join briefly: addCall
 * returns normally only after disconnect and then releases its endpoint state.
 * The application cleanup scope and the caller both run on the main dispatcher.
 * Only the caller's cancellable scope may activate the call or start media.
 */
internal suspend fun <T : Any> withTelecomCall(
    cleanup: CoroutineScope,
    register: suspend (ready: (T) -> Unit) -> Unit,
    disconnected: () -> Boolean,
    disconnect: suspend (T) -> Unit,
    use: suspend (T) -> Unit,
) {
    currentCoroutineContext().ensureActive()
    val opened = CompletableDeferred<T>()
    var ended = false
    val registration = cleanup.async(start = CoroutineStart.UNDISPATCHED) {
        try {
            register { opened.complete(it) }
            ended = true
            if (!opened.isCompleted) throw ChirpException("CALL_SERVICE_UNAVAILABLE")
        } catch (e: Throwable) {
            opened.completeExceptionally(e)
            throw e
        }
    }
    var timedOut = false
    try {
        val handle = withTimeoutOrNull(OPEN_TIMEOUT) { opened.await() } ?: run {
            timedOut = true
            throw ChirpException("CALL_SERVICE_UNAVAILABLE")
        }
        currentCoroutineContext().ensureActive()
        if (registration.isCompleted) return registration.await()
        if (ended || disconnected()) return
        coroutineScope {
            val work = async { if (!ended && !disconnected()) use(handle) }
            try {
                select<Unit> {
                    registration.onAwait { }
                    work.onAwait { }
                }
            } finally {
                work.cancel()
            }
        }
    } finally {
        withContext(NonCancellable) {
            try {
                if (!ended && !disconnected()) {
                    // If the deadline already elapsed, use only the last grace period to
                    // release a handle in flight. Never activate it after a timeout.
                    val handle = withTimeoutOrNull(if (timedOut) 1_000 else OPEN_TIMEOUT) {
                        runCatching { opened.await() }.getOrNull()
                    }
                    if (handle != null && !ended && !disconnected()) {
                        withTimeoutOrNull(2_000) { runCatching { disconnect(handle) } }
                    }
                }
                // A system hangup also needs to return through addCall normally.
                if (opened.isCompleted || disconnected()) withTimeoutOrNull(1_000) { registration.join() }
            } finally {
                registration.cancel()
            }
        }
    }
}
