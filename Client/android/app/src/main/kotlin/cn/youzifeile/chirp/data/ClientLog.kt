package cn.youzifeile.chirp.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import cn.youzifeile.chirp.R
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal class ClientLog(
    private val store: ChirpLogStore,
    private val prefs: SharedPreferences,
    private val knownErrors: Set<String>,
    private val clock: () -> Long = System::currentTimeMillis,
) : RequestTrace, EventRecorder {
    companion object {
        val current: ClientLog? get() = EventRecorder.current as? ClientLog

        fun install(context: Context) = create(context).also { EventRecorder.current = it; it.start() }

        fun create(context: Context): ClientLog {
            val errors = context.resources.getStringArray(R.array.client_error_messages).map { it.substringBefore('=') }.toSet()
            return ClientLog(ChirpLogStore(File(context.noBackupFilesDir, LocalStorage.LOG_DIRECTORY)),
                context.getSharedPreferences(LocalStorage.LOG_PREFS, Context.MODE_PRIVATE), errors)
        }
    }

    private val lock = Any()
    private val writer = ScheduledThreadPoolExecutor(1) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "chirplog-writer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val recording = MutableStateFlow(prefs.getBoolean("enabled", false))
    val enabled = recording.asStateFlow()
    @Volatile private var epoch = if (recording.value) 1L else 0L
    override val generation: Long get() = epoch.let { if (it % 2 == 0L) 0L else it }
    private var segment = UUID.randomUUID().toString()
    private var sequence = 0L
    private var clearEpoch = 0L
    private var pending = ArrayDeque<LogRow>()
    private var scheduled: ScheduledFuture<*>? = null
    private var scheduleVersion = 0L
    private var immediate = false
    private var retrying = false
    // Only the writer owns a staged export. A clear invalidates it even with the system picker open.
    private class Snapshot(val name: String, val input: FileInputStream, val span: LogSpan?)
    private var staged: Snapshot? = null

    fun start() {
        writer.execute { runCatching { store.prune(clock()) } }
        writer.scheduleWithFixedDelay({ runCatching { store.prune(clock()) } }, 60_000, 60_000, MILLISECONDS)
        record(LogEvent.launch, details = LogDetails.Version)
    }

    fun foreground() {
        writer.execute { runCatching { store.prune(clock()) } }
        record(LogEvent.active)
    }

    fun background() {
        record(LogEvent.background)
        synchronized(lock) { if (pending.isNotEmpty()) scheduleLocked(0) }
    }

    fun setEnabled(value: Boolean) = synchronized(lock) {
        if (recording.value == value) return@synchronized
        if (value) {
            newSegment()
            epoch++
            append(LogEvent.recordingEnabled, details = LogDetails.Version)
        } else {
            append(LogEvent.recordingDisabled)
            epoch++
        }
        prefs.edit { putBoolean("enabled", value) }
        recording.value = value
        scheduleLocked(0)
    }

    private fun newSegment() {
        segment = UUID.randomUUID().toString()
        sequence = 0
    }

    private fun safeError(code: String?): String? = code?.let {
        when {
            it in knownErrors -> it
            "CLIENT_$it" in knownErrors -> "CLIENT_$it"
            else -> "CLIENT_UNKNOWN_SERVER_ERROR"
        }
    }

    fun screen(event: LogEvent, visible: Boolean) {
        val gen = generation
        if (gen != 0L) record(event, details = LogDetails.Screen(visible), expected = gen)
    }

    override fun begin(operation: String): ((Throwable?, Int?) -> Unit)? {
        if (generation == 0L) return null
        val span = begin(networkEvent(operation)) ?: return null
        return span::finish
    }

    override fun recordEvent(event: LogEvent, outcome: LogOutcome?, error: String?, duration: Long?,
                             status: Int?, expected: Long) {
        record(event, outcome, error, duration, status, expected = expected)
    }

    fun record(event: LogEvent, outcome: LogOutcome? = null, error: String? = null, duration: Long? = null,
        status: Int? = null, details: LogDetails? = null, expected: Long = generation) {
        if (expected == 0L) return
        synchronized(lock) {
            if (epoch == expected) append(event, outcome, safeError(error), duration, status, details)
        }
    }

    private fun append(event: LogEvent, outcome: LogOutcome? = null, error: String? = null, duration: Long? = null,
        status: Int? = null, details: LogDetails? = null) {
        pending.addLast(LogRow(clock(), event, outcome, error, duration, status, details, segment, ++sequence))
        boundBuffer()
        scheduleLocked(if (retrying) 5_000 else if (pending.size >= 64) 0 else 400)
    }

    private fun boundBuffer() {
        while (pending.size > 2048) {
            val first = pending.first()
            var lost = 0L
            repeat(512) {
                val row = pending.removeFirst()
                // A voice drop counter is one omitted log entry, regardless of its frame count.
                lost += if (row.event == LogEvent.storageOverflow && row.details is LogDetails.Dropped)
                    row.details.count else 1L
            }
            pending.addFirst(first.copy(event = LogEvent.storageOverflow, outcome = null, error = null,
                duration = null, status = null, details = LogDetails.Dropped(lost)))
        }
    }

    private fun scheduleLocked(delay: Long) {
        if (scheduled != null && (delay > 0 || immediate)) return
        scheduled?.cancel(false)
        val token = clearEpoch
        val version = ++scheduleVersion
        immediate = delay == 0L
        scheduled = writer.schedule({
            synchronized(lock) {
                if (version != scheduleVersion || token != clearEpoch) return@schedule
                scheduled = null
                immediate = false
            }
            runCatching { flush(token) }
        }, delay, MILLISECONDS)
    }

    private fun flush(token: Long): Long {
        val now: Long
        val batch = synchronized(lock) {
            now = clock()
            if (token != clearEpoch) return now
            pending.also { pending = ArrayDeque() }
        }
        val cutoff = now - ChirpLogStore.RETENTION
        batch.removeAll { it.time < cutoff }
        try {
            while (batch.isNotEmpty()) {
                val hour = Math.floorDiv(batch.first().time, ChirpLogStore.HOUR)
                val rows = batch.takeWhile { Math.floorDiv(it.time, ChirpLogStore.HOUR) == hour }
                store.write(rows)
                repeat(rows.size) { batch.removeFirst() }
            }
            synchronized(lock) { if (token == clearEpoch) retrying = false }
            return now
        } catch (e: Exception) {
            synchronized(lock) {
                if (token == clearEpoch) {
                    batch.addAll(pending)
                    pending = batch
                    boundBuffer()
                    retrying = true
                    scheduleLocked(5_000)
                }
            }
            throw e
        }
    }

    private fun <T> submit(block: () -> T): CompletableDeferred<T> = CompletableDeferred<T>().also { result ->
        writer.execute {
            try { result.complete(block()) } catch (e: Exception) { result.completeExceptionally(e) }
        }
    }

    suspend fun clear() = synchronized(lock) {
        epoch += 2
        newSegment()
        clearEpoch++
        scheduled?.cancel(false)
        scheduled = null
        immediate = false
        retrying = false
        pending.clear()
        submit { try { discardSnapshot() } finally { store.clear() } }
    }.await()

    suspend fun prepareExport(): String? = synchronized(lock) {
        val token = clearEpoch
        val span = begin(LogEvent.exportLogs)
        submit {
            try {
                discardSnapshot()
                val now = flush(token)
                val file = store.snapshot(now) ?: return@submit null
                // The picker can stay open indefinitely. Keep a read-only descriptor,
                // unlink the snapshot now, and let the OS reclaim it on process death.
                val input = try { file.inputStream() } catch (e: IOException) {
                    runCatching { store.discardExports() }
                    throw e
                }
                try {
                    store.discardExports()
                    staged = Snapshot(file.name, input, span)
                    file.name
                } catch (e: Exception) {
                    input.close()
                    throw e
                }
            } catch (e: Exception) {
                span?.finish(e)
                throw e
            }
        }
    }.await()

    fun abandonExport(name: String, failed: Boolean = false) {
        writer.execute {
            if (staged?.name == name) runCatching {
                val snapshot = takeSnapshot(name)
                // Distinguish a missing document picker from a user cancellation.
                // Never retain an exception from another activity or its message.
                snapshot.input.use {
                    snapshot.span?.finish(if (failed) IOException() else kotlinx.coroutines.CancellationException())
                }
            }
        }
    }

    private fun takeSnapshot(name: String): Snapshot {
        val snapshot = staged?.takeIf { it.name == name } ?: throw IOException("Log export expired")
        staged = null
        return snapshot
    }

    private fun discardSnapshot() {
        val snapshot = staged ?: return
        staged = null
        snapshot.input.close()
    }

    // Once the user has chosen a destination, transfer ownership of the descriptor.
    // A cloud provider can stall. It must not block retention, clears or new records.
    suspend fun finishExport(name: String, destination: (() -> OutputStream)?) = withContext(NonCancellable + Dispatchers.IO) {
        deliver(submit { takeSnapshot(name) }.await(), destination)
    }

    private fun deliver(snapshot: Snapshot, destination: (() -> OutputStream)?) {
        try {
            if (destination != null) {
                destination().use { snapshot.input.copyTo(it) }
                snapshot.span?.finish()
            } else snapshot.span?.finish(kotlinx.coroutines.CancellationException())
        } catch (e: Exception) {
            snapshot.span?.finish(e)
            throw e
        } finally {
            snapshot.input.close()
        }
    }

    internal fun close() {
        writer.submit { try { discardSnapshot() } finally { store.close() } }.get()
        writer.shutdownNow()
    }
}
