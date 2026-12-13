package cn.youzifeile.chirp.media

import java.nio.ByteBuffer

/** Each remote microphone gets a new meter. Never retain PCM or change the shared WebRTC buffer. */
internal class VoiceActivity(private val started: Long) {
    @Volatile private var audible = -1L

    fun render(data: ByteBuffer, bits: Int, channels: Int, frames: Int, now: Long) {
        if (bits != 16 || channels !in 1..2 || frames !in 1..5760 || frames * channels * 2 > data.remaining()) return
        val end = data.position() + frames * channels * 2
        for (channel in 0 until channels) {
            var position = data.position() + channel * 2
            var energy = 0L
            while (position < end) {
                // Android's two supported ABIs deliver interleaved native-endian signed PCM.
                val value = (data[position].toInt() and 255) or (data[position + 1].toInt() shl 8)
                energy += value * value
                position += 2 * channels
            }
            if (energy > frames * POWER) {
                audible = now
                return
            }
        }
    }

    fun active(authenticated: Long?, now: Long, after: Long = -1L): Boolean {
        val signal = audible
        return authenticated != null && authenticated in started..now && signal in started..now &&
            minOf(authenticated, signal) > after && now - minOf(authenticated, signal) < HOLD_MS
    }

    private companion object {
        const val POWER = 32768.0 * 32768.0 * 0.00003162 // -45 dBFS
        const val HOLD_MS = 350
    }
}
