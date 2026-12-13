package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.LogDetails
import cn.youzifeile.chirp.data.ClientLog
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LogOutcome
import androidx.annotation.Keep
import io.livekit.android.audio.AudioProcessorInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Per-room capture post processor: after WebRTC AEC, before encoding/encryption. */
@Keep
internal class RNNoiseProcessor(private val gate: MediaGate, private val settings: CaptureSettings) : AudioProcessorInterface, AutoCloseable {
    companion object { init { System.loadLibrary("chirp_audio") } }

    private var handle = 0L
    private var clearHistory = false
    private var channels = 1
    private var rate = 0
    private var closed = false
    private val voice = VoiceGate()
    private var sample: MicrophoneSample? = null
    @Volatile var testing = false
    private val meter = CaptureMeter()
    @Volatile private var failed = false
    val reading get() = if (failed) CaptureReading(failed = true) else meter.read(System.nanoTime() / 1_000_000)
    private var trial: CaptureSettings.Selection? = null
    val selected get() = trial ?: settings.selected
    val capturing get() = !testing && gate.micAllowed && !gate.systemMuted && gate.remaining() > 0

    override fun isEnabled() = true // The final microphone gate also applies when RNNoise is off.
    override fun getName() = "RNNoise 0.2"

    @Synchronized
    override fun initializeAudioProcessing(sampleRateHz: Int, numChannels: Int) {
        if (closed) return
        destroy(handle)
        handle = 0
        rate = sampleRateHz
        channels = numChannels
        voice.reset(); sample?.clear(); sample = if (testing) MicrophoneSample(sampleRateHz) else null
        meter.reset(); failed = false; clearHistory = false
        handle = create(rate, channels)
        val log = ClientLog.current
        val generation = log?.generation ?: 0L
        if (generation != 0L) log?.record(LogEvent.captureInitialized,
            details = LogDetails.Capture(rate, channels, selected.preset.rnnoise), expected = generation)
    }

    @Synchronized
    override fun resetAudioProcessing(newRate: Int) = initializeAudioProcessing(newRate, channels)

    @Synchronized
    fun resetCapture() {
        voice.reset(); meter.reset()
        clearHistory = true
    }

    @Synchronized
    fun configure(preset: AudioPreset, activation: Boolean, threshold: Float, reapply: Boolean) {
        if (settings.preset != preset || reapply) resetCapture()
        settings.update(preset, activation, threshold)
    }

    /** Keep an unconfirmed live change private to this recorder. */
    @Synchronized fun tryPreset(selection: CaptureSettings.Selection) {
        resetCapture()
        trial = selection
    }

    @Synchronized fun finishPreset(confirmed: Boolean) {
        val selection = trial ?: return
        if (confirmed) settings.update(selection.preset, selection.activation, selection.threshold)
        else resetCapture()
        trial = null
    }

    private fun captureAllowed() = !closed && !failed && (testing || gate.micAllowed && !gate.systemMuted && gate.remaining() > 0)
    private fun silence(buffer: ByteBuffer) {
        for (i in 0 until buffer.limit()) buffer.put(i, 0)
    }

    @Synchronized
    override fun processAudio(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
        if (!captureAllowed()) {
            resetCapture()
            silence(buffer)
            return
        }
        val valid = !closed && numBands in 1..3 && numFrames == rate / 100 && channels == 1 &&
            buffer.isDirect && buffer.limit() >= numFrames * Float.SIZE_BYTES
        buffer.order(ByteOrder.nativeOrder())
        val selection = selected
        val preset = selection.preset
        // The external capture callback can observe a mute or expired permit before the main thread.
        // Drop delayed samples on the first allowed frame, even if the recorder was never restarted.
        val processed = valid && (!preset.rnnoise ||
            (!clearHistory || reset(handle)) && process(handle, buffer, numFrames)) &&
            voice.process(buffer, numFrames, rate, selection.activation, selection.threshold)
        if (processed) {
            clearHistory = !preset.rnnoise
            if (captureAllowed()) {
                meter.publish(System.nanoTime() / 1_000_000, voice.db, voice.open, preset)
                if (testing) sample?.append(buffer, numFrames)
            } else resetCapture()
        } else if (!failed) {
            failed = true
            LogEvent.captureFailed.record(LogOutcome.failed, "MICROPHONE_UNAVAILABLE")
        }
        // RNNoise keeps a frame of history. Gate after processing as well so a
        // muted or expired capture cannot release that history into an encoder.
        if (!processed || !captureAllowed()) {
            resetCapture()
            silence(buffer)
        }
    }

    @Synchronized fun finishSample(play: Boolean): Pair<Int, ShortArray>? {
        if (!testing) return null
        testing = false
        val result = if (play) rate to (sample?.copy() ?: shortArrayOf()) else null
        sample?.clear()
        sample = null
        meter.reset()
        return result
    }

    @Synchronized
    override fun close() {
        closed = true
        sample?.clear(); sample = null; meter.reset()
        destroy(handle)
        handle = 0
    }

    private external fun create(rate: Int, channels: Int): Long
    private external fun reset(handle: Long): Boolean
    private external fun process(handle: Long, buffer: ByteBuffer, frames: Int): Boolean
    private external fun destroy(handle: Long)
}
