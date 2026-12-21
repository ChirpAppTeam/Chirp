package cn.youzifeile.chirp.media

import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val CUE_RATE = 48_000

internal fun cueOutputFailure(
    volume: Int,
    muted: Boolean,
    connected: Boolean,
): CueResult? = when {
    muted || volume <= 0 -> CueResult.Muted
    !connected -> CueResult.Unavailable
    else -> null
}

/** Signed PCM16, mono or interleaved stereo, from a bounded local decoder. */
internal fun cueSamples(source: ShortArray, rate: Int, channels: Int): ShortArray {
    require(rate in 8_000..96_000 && channels in 1..2 && source.size % channels == 0)
    val frames = source.size / channels
    require(frames in 1..rate * 10)
    fun sample(frame: Int): Int = if (channels == 1) source[frame].toInt()
        else (source[frame * 2] + source[frame * 2 + 1]) / 2
    val pcm = ShortArray((frames.toLong() * CUE_RATE / rate).toInt()) { index ->
        val position = index.toLong() * rate
        val left = (position / CUE_RATE).toInt()
        val fraction = position % CUE_RATE
        val a = sample(left)
        val b = sample(minOf(left + 1, frames - 1))
        (a + (b - a) * fraction / CUE_RATE).toShort()
    }
    require(pcm.any { it.toInt() !in -1000..1000 })
    return pcm.copyOfRange(pcm.indexOfFirst { it != 0.toShort() }, pcm.size)
}

/** Prepare once, before playback. Keep headroom for resampling and cap the boost at 6 dB. */
internal fun speakerCueSamples(pcm: ShortArray): ShortArray {
    var peak = 0
    var energy = 0.0
    for (sample in pcm) {
        peak = maxOf(peak, abs(sample.toInt()))
        energy += sample.toDouble() * sample
    }
    if (peak == 0) return pcm
    val gain = minOf(2.0, 29_000.0 / peak, 4_800.0 / sqrt(energy / pcm.size))
    if (gain <= 1.0) return pcm
    return ShortArray(pcm.size) { (pcm[it] * gain).roundToInt().toShort() }
}

internal interface CueOutput {
    fun failure(): CueResult?
    fun write(pcm: ShortArray, offset: Int, count: Int): Int
    val routed: Boolean
    val played: Int
}

/** Feed the selected room output off the realtime path. A running
 * track may accept zero or only part of a chunk, or still be acquiring its route. */
internal suspend fun streamCue(
    pcm: ShortArray, output: CueOutput, now: () -> Long, deadline: Long, started: suspend (Long) -> Unit,
): CueResult {
    if (pcm.none { it != 0.toShort() }) return CueResult.Failed
    val begin = now()
    val end = begin + (pcm.size + 47) / 48 + 750
    var sent = 0
    var reported = false
    while (now() < end) {
        currentCoroutineContext().ensureActive()
        if (!reported && now() >= deadline) return CueResult.Failed
        output.failure()?.let { return it }
        val amount = minOf(960, pcm.size - sent)
        val written = if (amount == 0) 0 else output.write(pcm, sent, amount)
        if (written !in 0..amount) return CueResult.Failed
        sent += written
        val routed = output.routed
        // An earlier write to a track without a confirmed route must not
        // turn a later empty write (or a silent tail) into a start receipt.
        if (!reported && routed && written > 0 && (sent - written until sent).any { pcm[it] != 0.toShort() }) {
            currentCoroutineContext().ensureActive()
            output.failure()?.let { return it }
            val accepted = now()
            if (accepted >= deadline) return CueResult.Failed
            started(accepted)
            reported = true
        }
        if (!routed && (reported || now() >= begin + 100)) return CueResult.Unavailable
        if (!reported && sent == pcm.size && routed) return CueResult.Failed
        if (reported && sent == pcm.size && output.played >= sent) return CueResult.Started
        if (written == 0) delay(if (reported) 10 else 2)
    }
    return CueResult.Failed
}
