package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.ChirpException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class AudioPreset(val rnnoise: Boolean, val webRtcNoise: Boolean) {
    RNNoise(true, false), WebRTC(false, true), EchoOnly(false, false)
}

internal fun activationThreshold(value: Float): Float =
    if (value.isFinite()) -(-value.coerceIn(-80f, -10f)).roundToInt().toFloat() else -45f

// Both the measured input and threshold marker use the full meter scale.
// The slider stops at -10 dBFS, leaving headroom for louder input.
internal fun voiceLevelFraction(db: Float): Float =
    if (db.isFinite()) ((db + 80f) / 80f).coerceIn(0f, 1f) else 0f

internal const val DEFAULT_AUDIO_VOLUME = 100
internal const val MAX_AUDIO_VOLUME = 200

internal fun audioVolumePercent(value: Int): Int = value.coerceIn(0, MAX_AUDIO_VOLUME)

/** Room alerts never boost above 100% and never modify Android system volume. */
internal fun cueVolumeGain(playbackVolume: Int): Float =
    min(audioVolumePercent(playbackVolume), DEFAULT_AUDIO_VOLUME) / 100f

internal fun callVolumeGain(playbackVolume: Int, memberVolume: Float): Float {
    val master = audioVolumePercent(playbackVolume) / 100f
    val peer = if (memberVolume.isFinite()) memberVolume.coerceIn(0f, 2f) else 1f
    return master * peer
}

internal fun scaleCaptureBuffer(buffer: ByteBuffer, frames: Int, volumePercent: Int): Boolean {
    if (frames !in 1..buffer.limit() / Float.SIZE_BYTES) return false
    val percent = audioVolumePercent(volumePercent)
    if (percent == DEFAULT_AUDIO_VOLUME) return true
    val gain = percent / 100f
    for (i in 0 until frames) {
        val value = buffer.getFloat(i * 4)
        if (!value.isFinite()) return false
        buffer.putFloat(i * 4, (value * gain).coerceIn(-32768f, 32767f))
    }
    return true
}

internal fun scalePcm16(source: ShortArray, volumePercent: Int): ShortArray {
    val percent = audioVolumePercent(volumePercent)
    if (percent == DEFAULT_AUDIO_VOLUME) return source.copyOf()
    if (percent == 0) return ShortArray(source.size)
    val gain = percent / 100f
    return ShortArray(source.size) { index ->
        (source[index].toFloat() * gain).roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}

/** Publish a single immutable configuration so the capture thread never mixes two UI changes. */
internal class CaptureSettings {
    data class Selection(
        val preset: AudioPreset,
        val activation: Boolean,
        val threshold: Float,
        val inputGain: Int = DEFAULT_AUDIO_VOLUME,
    )
    @Volatile var selected = Selection(AudioPreset.RNNoise, false, -45f, DEFAULT_AUDIO_VOLUME)
        private set
    val preset get() = selected.preset
    val activation get() = selected.activation
    val threshold get() = selected.threshold
    val inputGain get() = selected.inputGain
    fun update(preset: AudioPreset, activation: Boolean, threshold: Float, inputGain: Int = selected.inputGain) {
        selected = Selection(preset, activation, activationThreshold(threshold), audioVolumePercent(inputGain))
    }
    fun updateInputGain(inputGain: Int) {
        val current = selected
        selected = current.copy(inputGain = audioVolumePercent(inputGain))
    }
}

/** A live preset is saved only after the running processor confirms the choice. */
internal suspend fun applyLivePreset(
    previous: CaptureSettings.Selection,
    next: CaptureSettings.Selection,
    current: () -> Boolean,
    install: (CaptureSettings.Selection) -> Unit,
    confirmed: suspend () -> Boolean,
) {
    try {
        install(next)
        if (confirmed() && current()) return
        throw ChirpException("AUDIO_PRESET_FAILED")
    } catch (failure: Exception) {
        // Muting during confirmation still needs a rollback. A retired room
        // must never reconfigure its replacement or save its provisional preset.
        if (current()) {
            try { install(previous) }
            catch (_: Exception) { throw ChirpException("CLIENT_AUDIO_PRESET_RECOVERY_FAILED") }
        }
        if (failure is CancellationException) throw failure
        throw ChirpException("AUDIO_PRESET_FAILED")
    }
}

/** One cursor per (AudioRecord, reader). Positions count interleaved frames, not bytes.
 * Only the read thread advances it. A head timestamp says nothing about a queued buffer's start. */
internal class CaptureCursor {
    var consumed = 0L
        private set
    var head = 0L
        private set
    var stamp = 0L
        private set
    val reachedHead get() = head > 0 && consumed >= head

    fun read(frames: Int): Long {
        require(frames > 0 && consumed <= Long.MAX_VALUE - frames)
        val first = consumed
        consumed += frames
        return first
    }

    fun fence(cut: Long, time: Long, now: Long, position: Long): Boolean {
        if (time !in cut..now || time < stamp || position <= 0 || position < head) return false
        head = position
        stamp = time
        return true
    }

    // The verified decision is the earliest eligible sample. The device
    // must have continued reading on this cursor under uninterrupted grants.
    // No previous callback or partially consumed block can be resubmitted.
    fun acceptsRotation(decision: Long, installed: Long, timestamp: Long, now: Long, first: Long, drained: Long): Boolean =
        stamp in decision..installed && head in 1..drained && first >= drained &&
            now - installed in 0 until 500_000_000L &&
            accepts(decision, timestamp, now, first) && timestamp >= installed

    private var nextTime = 0L
    // The ADM supplies the latest hardware head for a whole batch of reads.
    // Derive the timestamp of this buffer from the actual frame position.
    // Never use this interpolation to grant capture or to validate a boundary.
    fun bufferTime(rate: Int, frames: Int, timestamp: Long): Long {
        if (rate !in 8000..192000 || frames <= 0 || stamp <= 0 || timestamp <= 0) return timestamp
        val delta = consumed - frames - head
        if (delta !in -rate.toLong()..rate * 120L) return timestamp
        val estimate = stamp + delta * 1_000_000_000L / rate
        val time = if (nextTime - estimate in -10_000_000L..10_000_000L) nextTime else estimate
        if (time !in (timestamp - 150_000_000L)..timestamp) {
            nextTime = 0L
            return timestamp
        }
        nextTime = time + frames * 1_000_000_000L / rate
        return time
    }

    fun accepts(cut: Long, timestamp: Long, now: Long, first: Long) =
        stamp >= cut && first < consumed && captureAfterHandoff(cut, timestamp, now, first, head)
}

/** One deadline for the install, not a fresh delay on every recording callback.
 * Completion only permits the reader to inspect the new gate. */
internal class CaptureCommit(private val installed: Long) {
    private val finished = CountDownLatch(1)
    fun finish() = finished.countDown()

    fun await(now: Long): Boolean {
        if (finished.count == 0L) return true
        val age = now - installed
        if (age !in 0 until 12_000_000L) return false
        return try {
            finished.await(12_000_000L - age, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}

/** One owner and one stop per post-read callback. No callback waits for the UI.
 * Revocation and timeout retire an unclaimed stop before the next read. */
internal class ReadPause<T> {
    private var pending = true
    private val result = CompletableDeferred<T>()
    @Synchronized fun afterRead(stop: () -> T) {
        if (!pending) return
        pending = false
        try { result.complete(stop()) }
        catch (e: Exception) { result.completeExceptionally(e) }
    }

    suspend fun await(timeout: Long) = withTimeoutOrNull(timeout) { result.await() }
    @Synchronized fun retire() {
        if (pending) {
            pending = false
            result.cancel()
        }
    }
}

/**
 * An unmute can suspend while WebRTC publishes its track and while the capture
 * fence drains. Only the same uninterrupted request for the same round may
 * enable transmission. Meter, volume and permit refreshes keep that request.
 */
internal class MicrophoneRequest {
    class Attempt internal constructor(val round: String)
    @Volatile var current: Attempt? = null
        private set
    private var granted = false
    var confirmed = false
        private set
    // This carries the actual switch only. It never satisfies the capture or Tx gate.
    var handingOff = false
        private set

    fun update(enabled: Boolean, round: String?, permitted: Boolean, continuousFrom: String? = null) {
        granted = permitted
        if (!enabled || !permitted || round == null) {
            current = null
            confirmed = false
            handingOff = false
        } else if (current?.round != round) {
            handingOff = confirmed && continuousFrom != null && continuousFrom == current?.round
            current = Attempt(round)
            confirmed = false
        }
    }

    fun preparing() { confirmed = false }

    fun rebuilding(attempt: Attempt): Boolean {
        if (current !== attempt || !handingOff) return false
        handingOff = false
        return true
    }

    fun confirm(attempt: Attempt): Boolean {
        if (!granted || current !== attempt) return false
        confirmed = true
        handingOff = false
        return true
    }

    fun reject(attempt: Attempt): Boolean {
        if (current !== attempt) return false
        current = null
        confirmed = false
        handingOff = false
        return true
    }
}

internal data class CaptureReading(val db: Float = -96f, val open: Boolean = false, val processing: Boolean = false,
    val failed: Boolean = false, val preset: AudioPreset? = null) {
    val level get() = if (processing) voiceLevelFraction(db) else 0f
}

internal data class PresetObservation(val echoSoftware: Boolean, val noiseSoftware: Boolean?, val gainSoftware: Boolean) {
    fun confirms(preset: AudioPreset, reading: CaptureReading) = echoSoftware && gainSoftware &&
        noiseSoftware == preset.webRtcNoise && reading.processing && !reading.failed && reading.preset == preset
}

/** One word per frame, with a monotonic millisecond timestamp, tenths of dB, gate and preset. */
internal class CaptureMeter {
    @Volatile private var value = 0L
    fun reset() { value = 0L }
    fun publish(now: Long, db: Float, open: Boolean, preset: AudioPreset?) {
        val level = if (db.isFinite()) ((db.coerceIn(-96f, 0f) + 96f) * 10).roundToInt() else 0
        val index = (preset?.ordinal ?: -1) + 1
        value = (now shl 16) or (index.toLong() shl 12) or (if (open) 2048L else 0L) or 1024L or level.toLong()
    }
    fun speechAt(now: Long, activation: Boolean): Long? {
        val stamp = value
        val input = read(now, stamp)
        return (stamp shr 16).takeIf { input.processing && (if (activation) input.open else input.db >= -45f) }
    }
    fun read(now: Long) = read(now, value)
    private fun read(now: Long, stamp: Long): CaptureReading {
        if (stamp == 0L || !fresh(stamp shr 16, now)) return CaptureReading()
        val index = ((stamp shr 12) and 15L).toInt() - 1
        return CaptureReading((stamp and 1023L) / 10f - 96f, stamp and 2048L != 0L, processing = true,
            preset = AudioPreset.entries.getOrNull(index))
    }
    companion object {
        fun fresh(sample: Long, now: Long) = now - sample in 0L until 500L
    }
}

/** Serialized with capture. Uses Float-S16 and the same gate before calls and local playback. */
internal class VoiceGate {
    var db = -96f; private set
    var open = false; private set
    private var quiet = 0
    private var gain = 0f
    private var enabledBefore = false
    fun reset() { open = false; quiet = 0; gain = 0f; enabledBefore = false; db = -96f }
    fun process(buffer: ByteBuffer, frames: Int, rate: Int, enabled: Boolean, threshold: Float): Boolean {
        if (frames !in 1..buffer.limit() / Float.SIZE_BYTES || rate <= 0 || !threshold.isFinite()) return false
        var energy = 0.0
        for (i in 0 until frames) {
            val value = buffer.getFloat(i * 4)
            if (!value.isFinite()) return false
            val normalized = value / 32768.0
            energy += normalized * normalized
        }
        db = (10 * log10(max(energy / frames, 1e-12))).toFloat().coerceIn(-96f, 0f)
        if (!enabled) { open = false; quiet = 0; gain = 0f; enabledBefore = false; return true }
        if (!enabledBefore) { open = false; quiet = 0; gain = 0f; enabledBefore = true }
        val limit = threshold.coerceIn(-80f, -10f)
        if (db >= limit || open && db >= limit - 5) { open = true; quiet = 0 }
        else if (open) { quiet += frames; if (quiet >= rate / 4) { open = false; quiet = 0 } }
        val target = if (open) 1f else 0f
        val step = 1f / max(1, rate / 200)
        for (i in 0 until frames) {
            gain = if (target > gain) min(target, gain + step) else max(target, gain - step)
            buffer.putFloat(i * 4, buffer.getFloat(i * 4) * gain)
        }
        return true
    }
}

/** Bounded three-second mono PCM ring. Never writes a recording to disk. */
internal class MicrophoneSample(rate: Int) {
    private val samples = ShortArray(if (rate in 8_000..192_000) rate * 3 else 0)
    private var position = 0
    private var count = 0
    private var closed = false
    fun append(buffer: ByteBuffer, frames: Int) {
        if (closed || samples.isEmpty() || frames !in 1..8192 || frames > buffer.limit() / Float.SIZE_BYTES) return
        for (i in 0 until frames) {
            val sample = buffer.getFloat(i * 4)
            samples[position] = if (sample.isFinite()) sample.coerceIn(-32768f, 32767f).toInt().toShort() else 0
            position = (position + 1) % samples.size
            count = min(samples.size, count + 1)
        }
    }
    fun copy(): ShortArray = ShortArray(count) { samples[(position - count + it + samples.size) % samples.size] }
    fun clear() { closed = true; samples.fill(0); count = 0; position = 0 }
}
