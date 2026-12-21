package cn.youzifeile.chirp.media

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.os.SystemClock
import cn.youzifeile.chirp.data.verify
import io.livekit.android.e2ee.rotateChirpEncoder
import io.livekit.android.room.track.LocalAudioTrack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

internal class MediaGate(private val elapsed: () -> Long = SystemClock::elapsedRealtime) {
    @Volatile var micAllowed = false
    @Volatile var systemMuted = false
    @Volatile var inputReady = true
    @Volatile var until = 0L
    fun remaining() = (until - elapsed()).coerceAtLeast(0)
    fun revoke() { micAllowed = false; until = 0L }
}

/** Optional observations for the isolated recording fixture. Never pass PCM to a probe. */
internal interface CaptureObserver {
    fun read(frames: Int, accepted: Boolean, cursor: Long, head: Long, decisionStamp: Long, stamp: Long)
    fun inputLevel(db: Float)
    fun level(db: Float)
    fun reset()
    fun discard()
    fun fence()
    fun armed()
    fun crossed()
    fun missed()
    fun pause()
    fun drained()
    fun lastEncrypted(at: Long)
    fun release(drained: Long, consumed: Long)
    fun dispatched()
    fun checked()
    fun rebound()
    fun resume()
}

internal class CaptureHandoff {
    @Volatile var observer: CaptureObserver? = null
    private class Boundary(val time: Long, val owner: CaptureCursor? = null,
                           val drain: CompletableDeferred<Boolean>? = null) {
        @Volatile var pause = owner?.let { ReadPause<Boolean>() }
        var switch: (() -> Unit)? = null
        var decision: Decision? = null
    }
    @Volatile var module: JavaAudioDeviceModule? = null
    @Volatile private var boundary: Boundary? = null
    @Volatile private var warning: Boundary? = null
    @Volatile private var recorder: AudioRecord? = null
    val hasRecorder get() = recorder != null
    val sessionId get() = recorder?.audioSessionId?.takeIf { it > 0 }
    private var reader: Thread? = null
    @Volatile private var cursor = CaptureCursor()
    private var fenced: Boundary? = null
    @Volatile private var fresh: Boundary? = null
    @Volatile private var lastRead = 0L
    val receivingFreshAudio get() = fresh?.let { it === boundary } == true &&
        System.nanoTime() - lastRead in 0 until 500_000_000L
    private val stamp = AudioTimestamp()
    internal class Decision(val owner: CaptureCursor, val time: Long, val hasListener: Boolean) {
        val ready = CompletableDeferred<Boolean>()
        var stamp = 0L
        var position = 0L
        var drained = 0L
        var drainedAt = 0L
    }
    @Volatile private var preparing: Decision? = null
    private class Installation(val decision: Decision, cut: Long) {
        val commit = CaptureCommit(cut)
    }
    @Volatile private var installing: Installation? = null

    // 76 has retired the old sender. Hold only the read already in the ADM
    // while the actor validates the result and arms the new boundary. No
    // waits for UI, I/O, another read, codec drain or an actual packet.
    fun installed(mark: Decision, cut: Long) {
        installing = Installation(mark, cut)
    }

    fun finish(mark: Decision) {
        val current = installing ?: return
        if (current.decision !== mark) return
        installing = null
        current.commit.finish()
    }

    /** The old sender keeps running while the ordered, validated decision
     * reaches the read cursor. No raw samples are queued or replayed. */
    suspend fun prepare(hasListener: Boolean): Decision? {
        if (!receivingFreshAudio) return null
        val mark = Decision(cursor, System.nanoTime(), hasListener)
        observer?.fence()
        preparing = mark
        try {
            val reached = withTimeoutOrNull(80) { mark.ready.await() } == true
            return mark.takeIf { reached && mark.owner === cursor && receivingFreshAudio }
        } finally {
            preparing = null
        }
    }

    fun bufferTime(rate: Int, channels: Int, bytesRead: Int, timestamp: Long): Long =
        if (channels !in 1..2 || bytesRead <= 0 || !hasRecorder) timestamp
        else cursor.bufferTime(rate, bytesRead / (2 * channels), timestamp)

    fun observed(channels: Int, bytesRead: Int, accepted: Boolean, timestamp: Long) {
        observer?.let {
            val frames = if (channels in 1..2 && bytesRead > 0) bytesRead / (2 * channels) else 0
            it.read(frames, accepted, cursor.consumed - frames, cursor.head, cursor.stamp, timestamp)
        }
    }

    suspend fun block(recording: Boolean, leaseMillis: Long) {
        val drained = CompletableDeferred<Boolean>()
        val next = Boundary(System.nanoTime(), drain = drained)
        observer?.fence()
        boundary = next
        // The read thread calls nativeDataIsRecorded synchronously. Its next callback proves all
        // preceding reads reached WebRTC before we stop and drain the old sender's encoder queue.
        val crossed = !recording || withTimeoutOrNull(leaseMillis) { drained.await() } == true
        verify(crossed && boundary === next, "GROUP_LEASE_LOST")
    }

    fun owns(owner: CaptureCursor) = owner === cursor && owner === boundary?.owner &&
        recorder != null && recorder === module?.let(ChirpAudioDeviceRoutes::recordingSource)

    fun stillRecording(owner: CaptureCursor, input: Int, devices: AudioState): Boolean {
        val source = recorder ?: return false
        return owns(owner) && source.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
            devices.acceptsInput(source.routedDevice?.id, input)
    }

    /** M150 clears the native buffer address on StopSend. A retained recorder
     * may stop the encoder only after nativeDataIsRecorded has returned, on
     * that very same reader. No JNI delivery can overlap the stop. */
    suspend fun withRecorder(
        track: LocalAudioTrack, decision: Decision, cut: Long, leaseMillis: Long, current: () -> Boolean,
        rebind: (CaptureCursor, RtpSender) -> Unit,
    ): CaptureCursor? {
        val adm = checkNotNull(module)
        val end = SystemClock.elapsedRealtime() + minOf(leaseMillis, 2000L)
        if (!receivingFreshAudio || end <= SystemClock.elapsedRealtime()) return null
        val owner = cursor
        if (decision.owner !== owner) return null
        val next = Boundary(cut, owner)
        next.decision = decision
        val pause = checkNotNull(next.pause)
        // The buffer callback runs on the same reader, after the previous
        // nativeDataIsRecorded and before submitting the current buffer.
        next.switch = {
            pause.afterRead {
                verify(owns(owner), "MICROPHONE_UNAVAILABLE")
                observer?.pause()
                track.rotateChirpEncoder { sender ->
                    observer?.drained()
                    verify(owns(owner) && SystemClock.elapsedRealtime() < end, "MICROPHONE_UNAVAILABLE")
                    rebind(owner, sender)
                }
                observer?.rebound()
                verify(owns(owner), "MICROPHONE_UNAVAILABLE")
                next.pause = null
                observer?.resume()
                true
            }
        }
        try {
            verify(adm.requestStartRecording(), "MICROPHONE_UNAVAILABLE")
            boundary = next
            observer?.armed()
            finish(decision)
            val switched = pause.await(end - SystemClock.elapsedRealtime()).also { observer?.dispatched() }
            if (switched != true) {
                observer?.missed()
                return null
            }
            verify(current() && owns(owner), "MICROPHONE_UNAVAILABLE")
            observer?.checked()
            return owner
        } finally {
            pause.retire()
            adm.requestStopRecording()
        }
    }

    fun resume() {
        observer?.resume()
        boundary = Boundary(System.nanoTime())
    }
    fun stop() {
        preparing?.ready?.complete(false)
        installing?.decision?.let(::finish)
        val old = boundary
        boundary = null
        old?.drain?.complete(false)
        old?.pause?.retire()
    }

    // This cut is independent of an encoder handoff and never waits on the
    // reader. Keep draining AudioRecord, then discard any delayed pre-cut PCM.
    fun warningUntil(until: Long) {
        val remaining = (until - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        val cut = System.nanoTime() + remaining * 1_000_000
        if (until != 0L || cut < (warning?.time ?: 0L)) warning = Boundary(cut)
    }

    @Synchronized fun accept(format: Int, channels: Int, bytesRead: Int, timestamp: Long): Boolean {
        val source = module?.let(ChirpAudioDeviceRoutes::recordingSource)
        val thread = Thread.currentThread()
        if (source !== recorder || thread !== reader) {
            recorder = source
            reader = thread
            cursor = CaptureCursor()
            fenced = null
            fresh = null
        }
        val realRead = source != null && format == AudioFormat.ENCODING_PCM_16BIT && channels in 1..2 &&
            bytesRead > 0 && bytesRead % (2 * channels) == 0
        val first = if (realRead) cursor.read(bytesRead / (2 * channels)) else 0L
        val installingNow = installing
        if (installingNow != null && installingNow.decision.owner === cursor &&
            !installingNow.commit.await(System.nanoTime())) return false
        val encoder = boundary ?: return false
        val mark = preparing
        if (mark != null && !mark.ready.isCompleted) {
            if (!realRead || mark.owner !== cursor) mark.ready.complete(false)
            else {
                if (mark.stamp == 0L && timestamp >= mark.time &&
                    source.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS &&
                    stamp.nanoTime in mark.time..System.nanoTime() && stamp.framePosition > 0) {
                    mark.stamp = stamp.nanoTime
                    mark.position = stamp.framePosition
                }
                if (mark.stamp > 0L && cursor.readyForRotation(mark.position, System.nanoTime() - mark.time, mark.hasListener)) {
                    mark.drained = cursor.consumed
                    mark.drainedAt = SystemClock.elapsedRealtime()
                    mark.ready.complete(true)
                }
            }
        }
        val drain = encoder.drain
        if (drain != null) {
            drain.complete(true)
            return false
        }
        if (encoder.owner != null && (encoder.owner !== cursor || !realRead)) {
            encoder.pause?.retire()
            return false
        }
        val alert = warning
        val cut = if (alert != null && alert.time > encoder.time) alert else encoder
        if (timestamp < cut.time) return false
        if (!realRead || timestamp <= 0) return false
        val proof = encoder.decision?.takeIf { cut === encoder }
        if (fenced !== cut) {
            // The authenticated decision fixes the capture floor. A fresh
            // timestamp obtained after install may already describe the end
            // of several queued reads. Never advance the floor to that end.
            if (proof != null) {
                if (proof.owner !== cursor || !cursor.fence(proof.time, proof.stamp, System.nanoTime(), proof.position))
                    return false
            } else if (source.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS ||
                !cursor.fence(cut.time, stamp.nanoTime, System.nanoTime(), stamp.framePosition)) return false
            fenced = cut
        }
        val now = System.nanoTime()
        val valid = if (proof != null && encoder.pause != null)
            cursor.acceptsRotation(proof.time, encoder.time, timestamp, now, first, proof.drained)
        else cursor.accepts(proof?.time ?: cut.time, timestamp, now, first)
        if (!valid || boundary !== encoder || warning !== alert) return false
        if (encoder.pause != null) {
            observer?.crossed()
            encoder.switch?.invoke()
            encoder.switch = null
            if (encoder.pause != null || boundary !== encoder || warning !== alert) return false
        }
        lastRead = System.nanoTime()
        fresh = encoder
        return true
    }
}
