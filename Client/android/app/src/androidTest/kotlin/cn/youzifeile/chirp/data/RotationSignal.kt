package cn.youzifeile.chirp.data

import android.media.AudioFormat
import kotlin.math.PI
import kotlin.math.sin
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/**
 * Only in the disposable emulator test APK. Replace the input before the
 * application's real capture checks. Never inspect or persist recorded PCM.
 */
internal class RotationSignal(module: JavaAudioDeviceModule, private val vowels: Boolean) {
    @Volatile var frames = 0
        private set
    @Volatile var minimumRms = Int.MAX_VALUE
        private set
    private var phase = 0.0
    private var time = 0.0

    // A voiced source with a smoothly moving pitch and three formants.
    // Unlike a sustained tone it has a changing spectrum even at constant gain.
    private val harmonics = DoubleArray(18)
    private val target = DoubleArray(harmonics.size)
    private val first = intArrayOf(750, 350, 500, 310, 570)
    private val second = intArrayOf(1180, 2200, 1600, 900, 1020)
    private val third = intArrayOf(2500, 2950, 2600, 2320, 2400)

    private fun prepareVowel(): Double {
        val syllable = time * 4
        val index = syllable.toInt() % first.size
        val next = (index + 1) % first.size
        val blend = (syllable % 1.0 - 0.5).coerceAtLeast(0.0) * 2
        fun formant(row: IntArray) = row[index] * (1 - blend) + row[next] * blend
        val pitch = 162 + 32 * sin(2 * PI * 1.6 * time) + 14 * sin(2 * PI * 4 * time)
        for (i in target.indices) {
            fun peak(row: IntArray, width: Double): Double {
                val d = ((i + 1) * pitch - formant(row)) / width
                return 1 / (1 + d * d)
            }
            target[i] = 0.45 / (i + 1) + peak(first, 96.0) + 0.68 * peak(second, 125.0) + 0.4 * peak(third, 155.0)
        }
        return pitch
    }

    private fun vowel(pitch: Double, hz: Int, left: Int): Int {
        phase += pitch * 2 * PI / hz
        if (phase > 2 * PI) phase -= 2 * PI
        var sample = 0.0
        for (i in target.indices) {
            harmonics[i] += (target[i] - harmonics[i]) / left
            sample += harmonics[i] * sin(phase * (i + 1))
        }
        return (sample * (4700 + 1700 * sin(2 * PI * 4 * time))).toInt().coerceIn(-32000, 32000)
    }

    private fun tone(hz: Int): Int {
        phase += (152 + 13 * sin(2 * PI * 1.1 * time) + 6 * sin(2 * PI * 3.2 * time)) * 2 * PI / hz
        if (phase > 2 * PI) phase -= 2 * PI
        val sample = sin(phase) + .6 * sin(phase * 2) + .3 * sin(phase * 3) + .9 * sin(phase * 4) +
            .8 * sin(phase * 5) + .36 * sin(phase * 7) + .5 * sin(phase * 8) + .35 * sin(phase * 14)
        return (sample * (4300.0 + 400 * sin(2 * PI * 2.7 * time))).toInt()
    }

    init {
        // M150 has no public setter on an existing module. Fail the test if the
        // pinned callback changes or the running recorder doesn't use our wrapper.
        val source = module.javaClass.getField("audioInput").get(module)
        val field = source.javaClass.getDeclaredField("audioBufferCallback").apply { isAccessible = true }
        val original = field.get(source) as JavaAudioDeviceModule.AudioBufferCallback
        field.set(source, JavaAudioDeviceModule.AudioBufferCallback { buffer, format, channels, hz, bytes, stamp ->
            if (bytes > 0 && format == AudioFormat.ENCODING_PCM_16BIT && channels == 1 && hz in 8000..48000) {
                val pitch = if (vowels) prepareVowel() else 0.0
                var energy = 0L
                repeat(bytes / 2) { i ->
                    val v = if (vowels) vowel(pitch, hz, bytes / 2 - i) else tone(hz)
                    energy += v * v
                    buffer.put(i * 2, v.toByte())
                    buffer.put(i * 2 + 1, (v shr 8).toByte())
                    time += 1.0 / hz
                }
                minimumRms = minOf(minimumRms, kotlin.math.sqrt(energy.toDouble() / (bytes / 2)).toInt())
                frames += bytes / 2
            }
            original.onBuffer(buffer, format, channels, hz, bytes, stamp)
        })
    }
}
