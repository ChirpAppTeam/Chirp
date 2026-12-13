package cn.youzifeile.chirp.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/** Shared synthetic PCM check. The lease clock is deterministic and no recording device is needed. */
internal object RNNoiseProbe {
    fun verifyCapture(rate: Int) {
        var now = 1_000L
        val gate = MediaGate { now }
        fun grant() { gate.until = now + 3000 }
        grant()
        gate.micAllowed = true
        val settings = CaptureSettings()
        val processor = RNNoiseProcessor(gate, settings)
        processor.initializeAudioProcessing(48000, 1)
        processor.resetAudioProcessing(rate)
        val frames = rate / 100
        val buffer = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        val samples = buffer.asFloatBuffer()
        val random = Random(1234)
        var inputEnergy = 0.0
        var outputEnergy = 0.0
        repeat(200) { frame ->
            grant()
            for (i in 0 until frames) {
                val value = random.nextFloat() * 6000 - 3000
                samples.put(i, value)
                if (frame > 100) inputEnergy += value * value
            }
            processor.processAudio(if (rate >= 32000) rate / 16000 else 1, frames, buffer)
            for (i in 0 until frames) {
                val value = samples.get(i)
                check(value.isFinite())
                if (frame > 100) outputEnergy += value * value
            }
        }
        check(inputEnergy > 0 && outputEnergy < inputEnergy * 0.25) { "RNNoise did not suppress synthetic noise at $rate Hz" }
        check(processor.reading.processing && processor.reading.preset == AudioPreset.RNNoise)

        fun feed(value: Float) {
            for (i in 0 until frames) samples.put(i, value)
            processor.processAudio(1, frames, buffer)
        }
        fun silent(message: String) {
            check((0 until frames).all { samples.get(it) == 0f }) { "$message at $rate Hz" }
        }
        fun resumeAfterBarrier() {
            check(!processor.reading.processing && !processor.reading.failed)
            grant()
            gate.micAllowed = true
            gate.systemMuted = false
            feed(0f)
            silent("Previous capture history survived a gate change")
            check(processor.reading.processing)
        }

        repeat(5) { feed(2000f) }
        gate.systemMuted = true
        feed(2000f)
        silent("System-muted capture")
        resumeAfterBarrier()
        repeat(5) { feed(2000f) }
        now = gate.until
        feed(2000f)
        silent("Expired lease")
        resumeAfterBarrier()
        repeat(5) { feed(2000f) }
        gate.revoke()
        feed(2000f)
        silent("Revoked lease")
        resumeAfterBarrier()
        repeat(5) { feed(2000f) }
        processor.resetCapture()
        resumeAfterBarrier()

        processor.configure(AudioPreset.EchoOnly, false, -45f, false)
        for (i in 0 until frames) samples.put(i, 1234f)
        processor.processAudio(1, frames, buffer)
        check((0 until frames).all { samples.get(it) == 1234f }) { "Disabled RNNoise changed the samples" }
        check(processor.reading.preset == AudioPreset.EchoOnly)
        processor.configure(AudioPreset.WebRTC, true, -25f, false)
        feed(100f)
        silent("Voice gate opened below the threshold")
        feed(5000f)
        check(processor.reading.open)
        processor.configure(AudioPreset.RNNoise, false, -45f, false)
        resumeAfterBarrier()

        // Check the failure latch only after all normal mute, reset and expiry checks.
        samples.put(0, Float.NaN)
        processor.processAudio(1, frames, buffer)
        silent("Invalid audio")
        check(processor.reading.failed)
        feed(2000f)
        silent("Invalid stream resumed without initialization")
        processor.resetAudioProcessing(rate)
        feed(0f)
        check(processor.reading.processing && !processor.reading.failed)
        processor.close()
        processor.close()
        feed(1234f)
        silent("Closed processor")
        check(!processor.reading.processing)
    }
}
