package cn.youzifeile.chirp.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal enum class AttachmentPolicy { Normal, Constrained, Paused }

/** This bounds authorization waits, rate limiting, retries and IO together. A remote
 * reservation can expire earlier, and is checked independently on each request. */
internal suspend fun <T : Any> withinTransferLimit(block: suspend CoroutineScope.() -> T): T =
    withTimeoutOrNull(900_000, block) ?: invalid("CLIENT_NETWORK_TIMEOUT")

/** Shared per-direction budgets include retried network chunks. No burst credit. */
internal class AttachmentBandwidth(private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: suspend (Long) -> Unit = { delay(it) }) {
    private val queues = arrayOf(ArrayDeque<Any>(), ArrayDeque<Any>())
    private val next = LongArray(2) { clock() }
    @Volatile var policy = AttachmentPolicy.Normal
        @Synchronized set(value) {
            if (value == AttachmentPolicy.Paused && field != value) next.fill(clock() + 100)
            field = value
        }

    suspend fun acquire(bytes: Int, upload: Boolean, check: suspend () -> Unit = {}): Int {
        require(bytes in 1..NETWORK_CHUNK)
        val direction = if (upload) 0 else 1
        val queue = queues[direction]
        val entry = Any()
        synchronized(this) {
            verify(queue.size < 8, "ATTACHMENT_BUSY")
            queue.addLast(entry)
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                // All waiters recheck their own permission, including those behind a paused request.
                check()
                currentCoroutineContext().ensureActive()
                val wait = synchronized(this@AttachmentBandwidth) {
                    val now = clock()
                    val remaining = next[direction] - now
                    if (policy == AttachmentPolicy.Paused || queue.first() !== entry) return@synchronized 25L
                    if (remaining > 0) return@synchronized minOf(remaining, 25L)
                    // Choose the range at admission time. The route can change while queued.
                    val limited = policy == AttachmentPolicy.Constrained
                    val rate = if (limited) 512 * 1024 else 8 * 1024 * 1024
                    val count = if (upload) bytes else minOf(bytes, if (limited) 64 * 1024 else 128 * 1024)
                    next[direction] = now + (count * 1000L + rate - 1) / rate
                    return count
                }
                sleep(wait)
            }
        } finally { synchronized(this) { queue.remove(entry) } }
    }
}
