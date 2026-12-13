package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.NativeCore
import cn.youzifeile.chirp.data.unhex
import cn.youzifeile.chirp.data.verify
import java.io.Closeable

/** One strong reference to an admission. Only opaque WebRTC interface pointers cross this boundary. */
internal class NativeVoice(core: NativeCore) : Closeable {
    private var pointer = core.voiceHandle()
    private external fun setIntent(voice: Long, mic: Boolean, listen: Boolean): Boolean
    private external fun create(voice: Long, entry: ByteArray, round: ByteArray?): Long
    private external fun inspect(frame: Long, tx: Boolean, stats: LongArray)
    private external fun take(frame: Long, tx: Boolean, generation: Long, stats: LongArray)
    private external fun detach(frame: Long, tx: Boolean)
    private external fun release(voice: Long)
    private external fun drain(voice: Long, enable: Boolean): Long

    @Synchronized fun intent(mic: Boolean, listen: Boolean) {
        verify(pointer != 0L && setIntent(pointer, mic, listen), "AUDIO_ENCRYPTION_FAILED")
    }
    @Synchronized fun switchDrops(enable: Boolean): Long = if (pointer == 0L) 0 else drain(pointer, enable)

    data class Sample(val first: Long?, val last: Long?, private val error: Int, val failed: Boolean, val errorAt: Long) {
        val authenticationFailed get() = error == 3 // CHIRP_FRAME_AUTH
        val exhausted get() = error == 5 // CHIRP_FRAME_TX_EXHAUSTED
    }

    data class Timing(val frames: Long, val totalNS: Long, val maximumNS: Long, val oversize: Long)

    inner class Frame internal constructor(private var handle: Long, private val tx: Boolean) : Closeable {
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
    @Synchronized fun bind(entry: String, captureRound: String?, install: (Long) -> Unit): Frame {
        verify(pointer != 0L, "AUDIO_ENCRYPTION_FAILED")
        val handle = create(pointer, entry.unhex(), captureRound?.unhex())
        verify(handle != 0L, "AUDIO_ENCRYPTION_FAILED")
        val frame = Frame(handle, captureRound != null)
        try { install(handle) } catch (e: Throwable) { frame.close(); throw e }
        return frame
    }
    @Synchronized override fun close() {
        if (pointer != 0L) release(pointer)
        pointer = 0
    }
}
