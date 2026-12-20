package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.NativeCore
import cn.youzifeile.chirp.data.unhex
import cn.youzifeile.chirp.data.verify
import java.io.Closeable

/** One strong reference to an admission. Only opaque WebRTC interface pointers cross this boundary. */
internal class NativeVoice(core: NativeCore) : Closeable {
    private var pointer = core.voiceHandle()
    private var sender: Frame? = null
    private var warningUntil = 0L
    private external fun setIntent(voice: Long, mic: Boolean, listen: Boolean): Boolean
    private external fun setWarning(frame: Long, until: Long)
    private external fun create(voice: Long, entry: ByteArray, round: ByteArray?, pending: Boolean): Long
    private external fun captureReady(frame: Long)
    private external fun inspect(frame: Long, tx: Boolean, stats: LongArray)
    private external fun take(frame: Long, tx: Boolean, generation: Long, stats: LongArray)
    private external fun detach(frame: Long, tx: Boolean)
    private external fun release(voice: Long)
    private external fun drain(voice: Long, enable: Boolean): Long

    // The sender deadline only subtracts from the real intent. Reasserting intent
    // invalidates Rust receipts already in flight, even on a same-round downgrade.
    @Synchronized fun intent(mic: Boolean, listen: Boolean) = intent(mic, listen, warningUntil)
    @Synchronized fun intent(mic: Boolean, listen: Boolean, until: Long) {
        verify(pointer != 0L, "AUDIO_ENCRYPTION_FAILED")
        if (until != 0L && until != warningUntil) sender?.warning(until)
        verify(setIntent(pointer, mic, listen), "AUDIO_ENCRYPTION_FAILED")
        if (until == 0L && warningUntil != 0L) sender?.warning(0)
        warningUntil = until
    }
    @Synchronized fun switchDrops(enable: Boolean): Long = if (pointer == 0L) 0 else drain(pointer, enable)

    data class Sample(val first: Long?, val last: Long?, private val error: Int, val failed: Boolean, val errorAt: Long) {
        val authenticationFailed get() = error == 3 // CHIRP_FRAME_AUTH
        val exhausted get() = error == 5 // CHIRP_FRAME_TX_EXHAUSTED
    }

    data class Timing(val frames: Long, val totalNS: Long, val maximumNS: Long, val oversize: Long)

    inner class Frame internal constructor(private var handle: Long, private val tx: Boolean) : Closeable {
        @Synchronized fun confirmCapture(): Boolean {
            if (!tx || handle == 0L) return false
            captureReady(handle)
            return true
        }
        @Synchronized internal fun warning(until: Long) {
            if (tx && handle != 0L) setWarning(handle, until)
        }
        @Synchronized fun sample(): Sample? {
            if (handle == 0L) return null
            val stats = LongArray(5)
            inspect(handle, tx, stats)
            return Sample(stats[0].takeIf { it > 0 }, stats[1].takeIf { it > 0 }, stats[2].toInt(), stats[3] != 0L, stats[4])
        }
        @Synchronized fun timing(generation: Long): Timing? {
            if (handle == 0L) return null
            val values = LongArray(4)
            take(handle, tx, generation, values)
            if (values[0] == 0L && values[3] == 0L) return null
            return Timing(values[0], values[1], values[2], values[3])
        }
        @Synchronized override fun close() {
            if (handle != 0L) detach(handle, tx)
            handle = 0
        }
    }
    // For Tx the capture round is immutable. Reinstall only after the capture boundary
    // and WebRTC encoder queue have both drained. Rx never receives a host-supplied round.
    @Synchronized fun bind(entry: String, captureRound: String?, pending: Boolean = false, install: (Long) -> Unit): Frame {
        verify(pointer != 0L, "AUDIO_ENCRYPTION_FAILED")
        val handle = create(pointer, entry.unhex(), captureRound?.unhex(), pending)
        verify(handle != 0L, "AUDIO_ENCRYPTION_FAILED")
        val frame = Frame(handle, captureRound != null)
        if (captureRound != null) {
            sender = frame
            if (warningUntil != 0L) frame.warning(warningUntil)
        }
        try { install(handle) } catch (e: Throwable) { frame.close(); throw e }
        return frame
    }
    @Synchronized override fun close() {
        if (pointer != 0L) release(pointer)
        pointer = 0
    }
}
