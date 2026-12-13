package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.ChirpException
import java.nio.ByteBuffer
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException

internal enum class AudioPreset(val rnnoise: Boolean, val webRtcNoise: Boolean) {
    RNNoise(true, false), WebRTC(false, true), EchoOnly(false, false)
}

internal fun activationThreshold(value: Float): Float =
    if (value.isFinite()) -(-value.coerceIn(-80f, -10f)).roundToInt().toFloat() else -45f

// Both the measured input and threshold marker use the full meter scale.
// The slider stops at -10 dBFS, leaving headroom for louder input.
internal fun voiceLevelFraction(db: Float): Float =
    if (db.isFinite()) ((db + 80f) / 80f).coerceIn(0f, 1f) else 0f

/** Publish a single immutable configuration so the capture thread never mixes two UI changes. */
internal class CaptureSettings {
    data class Selection(val preset: AudioPreset, val activation: Boolean, val threshold: Float)
    @Volatile var selected = Selection(AudioPreset.RNNoise, false, -45f)
        private set
    val preset get() = selected.preset
    val activation get() = selected.activation
    val threshold get() = selected.threshold
    fun update(preset: AudioPreset, activation: Boolean, threshold: Float) {
        selected = Selection(preset, activation, activationThreshold(threshold))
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

    fun update(enabled: Boolean, round: String?, permitted: Boolean) {
        granted = permitted
        if (!enabled || round == null) {
            current = null
            confirmed = false
        } else if (current?.round != round) {
            current = Attempt(round)
            confirmed = false
        } else if (!permitted) confirmed = false
    }

    fun preparing() { confirmed = false }

    fun confirm(attempt: Attempt): Boolean {
        if (!granted || current !== attempt) return false
        confirmed = true
        return true
    }

    fun reject(attempt: Attempt): Boolean {
        if (current !== attempt) return false
        current = null
        confirmed = false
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
    fun read(now: Long): CaptureReading {
        val stamp = value
        if (stamp == 0L || now - (stamp shr 16) !in 0L until 500L) return CaptureReading()
        val index = ((stamp shr 12) and 15L).toInt() - 1
        return CaptureReading((stamp and 1023L) / 10f - 96f, stamp and 2048L != 0L, processing = true,
            preset = AudioPreset.entries.getOrNull(index))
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
internal class MicrophoneSample(val rate: Int) {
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
