package cn.youzifeile.chirp.media

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.os.SystemClock
import cn.youzifeile.chirp.data.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

internal class MediaGate(private val elapsed: () -> Long = SystemClock::elapsedRealtime) {
    @Volatile var micAllowed = false
    @Volatile var systemMuted = false
    @Volatile var until = 0L
    fun remaining() = (until - elapsed()).coerceAtLeast(0)
    fun revoke() { micAllowed = false; until = 0L }
}
internal class CaptureHandoff {
    private class Boundary(val time: Long, val drained: CompletableDeferred<Unit>? = null)
    @Volatile var module: JavaAudioDeviceModule? = null
    @Volatile private var boundary: Boundary? = null
    private var recorder: AudioRecord? = null
    private var reader: Thread? = null
    private var consumed = 0L
    private var fenced: Boundary? = null
    @Volatile private var fresh: Boundary? = null
    val receivingFreshAudio get() = fresh?.let { it === boundary } == true
    private var firstSafeFrame = 0L
    private val stamp = AudioTimestamp()

    suspend fun block(recording: Boolean, leaseMillis: Long) {
        val drained = CompletableDeferred<Unit>()
        boundary = Boundary(Long.MAX_VALUE, drained)
        // The read thread calls nativeDataIsRecorded synchronously. Its next callback proves all
        // preceding reads reached WebRTC before we stop and drain the old sender's encoder queue.
        if (recording) verify(withTimeoutOrNull(leaseMillis) { drained.await(); true } == true, "GROUP_LEASE_LOST")
    }

    fun resume() { boundary = Boundary(System.nanoTime()) }

    @Synchronized fun accept(format: Int, channels: Int, bytesRead: Int, timestamp: Long): Boolean {
        val source = module?.let(ChirpAudioDeviceRoutes::recordingSource)
        val thread = Thread.currentThread()
        if (source !== recorder || thread !== reader) {
            recorder = source
            reader = thread
            consumed = 0
            fenced = null
            fresh = null
        }
        val first = consumed
        val realRead = source != null && format == AudioFormat.ENCODING_PCM_16BIT && channels in 1..2 &&
            bytesRead > 0 && bytesRead % (2 * channels) == 0
        if (realRead) consumed += bytesRead / (2 * channels)
        val cut = boundary ?: return true
        cut.drained?.let { it.complete(Unit); return false }
        if (!realRead || timestamp <= 0) return false
        if (fenced !== cut) {
            // getTimestamp describes the capture head, which can be ahead of the PCM just read.
            // Discard whole buffers until the read cursor reaches a verified post-cutover frame.
            if (source.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS ||
                stamp.nanoTime !in cut.time..System.nanoTime() || stamp.framePosition <= 0) return false
            firstSafeFrame = stamp.framePosition
            fenced = cut
        }
        val valid = captureAfterHandoff(cut.time, timestamp, System.nanoTime(), first, firstSafeFrame)
        if (valid) fresh = cut
        return valid && boundary === cut
    }
}
