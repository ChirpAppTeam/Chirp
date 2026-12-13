package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.ChirpException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CaptureSettingsTest {
    @Test fun thresholdMarkerAndMeterShareTheFullInputScale() {
        for ((db, expected) in listOf(-96f to 0f, -80f to 0f, -45f to 0.4375f, -10f to 0.875f,
            0f to 1f, 2f to 1f, Float.NaN to 0f, Float.POSITIVE_INFINITY to 0f)) {
            assertEquals(expected, voiceLevelFraction(db), 0f)
            assertEquals(expected, CaptureReading(db, processing = true).level, 0f)
            assertEquals(0f, CaptureReading(db, processing = false).level, 0f)
        }
    }

    @Test fun delayedUnmuteCannotCrossAMuteOrReopenAfterCaptureFailure() {
        val request = MicrophoneRequest()
        request.update(true, "a", true)
        val opening = checkNotNull(request.current)
        request.update(true, "a", true)
        assertSame(opening, request.current)
        request.update(false, "a", true)
        request.update(true, "a", true)
        assertFalse(request.confirm(opening))
        assertFalse(request.reject(opening))
        val replacement = checkNotNull(request.current)
        assertTrue(request.confirm(replacement))
        assertTrue(request.confirmed)
        assertTrue(request.reject(replacement))
        // The next conflated mic update has no work until a new user request.
        assertNull(request.current)
        assertFalse(request.confirmed)
        assertFalse(request.confirm(replacement))
    }

    @Test fun switchingRoundsKeepsUserIntentButRequiresNewCaptureAndPermit() {
        val request = MicrophoneRequest()
        request.update(true, "a", true)
        val old = checkNotNull(request.current)
        assertTrue(request.confirm(old))
        request.update(true, "a", false)
        assertFalse(request.confirmed)
        assertFalse(request.confirm(old))
        request.update(true, "b", false)
        val next = checkNotNull(request.current)
        assertFalse(request.confirm(next))
        request.update(true, "b", true)
        assertFalse(request.reject(old))
        assertFalse(request.confirm(old))
        assertTrue(request.confirm(next))
        request.preparing()
        assertFalse(request.confirmed)
        request.update(true, null, false)
        assertNull(request.current)
        assertFalse(request.confirm(next))
    }

    @Test fun livePresetCommitsOnlyAfterConfirmationAndRestoresAfterMuteOrFailure() = runBlocking {
        val initial = CaptureSettings().selected
        val next = initial.copy(preset = AudioPreset.WebRTC)
        val attempts = mutableListOf<CaptureSettings.Selection>()
        applyLivePreset(initial, next, { true }, { attempts += it }) { true }
        assertEquals(listOf(next), attempts)
        for (scenario in listOf("mute", "refused", "retired", "recovery", "cancelled")) {
            attempts.clear()
            var current = true
            val failure = runCatching {
                applyLivePreset(initial, next, { current }, {
                    attempts += it
                    if (scenario == "refused" && it == next || scenario == "recovery" && it == initial) error("unavailable")
                }) {
                    if (scenario == "retired") current = false
                    if (scenario == "cancelled") throw CancellationException()
                    false
                }
            }.exceptionOrNull()
            if (scenario == "cancelled") assertTrue(failure is CancellationException)
            else assertEquals(if (scenario == "recovery") "CLIENT_AUDIO_PRESET_RECOVERY_FAILED" else "AUDIO_PRESET_FAILED",
                (failure as ChirpException).code)
            assertEquals(if (current) listOf(next, initial) else listOf(next), attempts)
        }
    }

    private val buffer = ByteBuffer.allocateDirect(480 * 4).order(ByteOrder.nativeOrder())
    private fun frame(amplitude: Float) { repeat(480) { buffer.putFloat(it * 4, amplitude) } }
    @Test fun gateHasHysteresisHoldAndResetAndDoesNotChangeBypassedAudio() {
        val gate = VoiceGate()
        frame(3276.8f)
        assertTrue(gate.process(buffer, 480, 48000, true, -30f)); assertTrue(gate.open)
        assertEquals(-20f, gate.db, 0.01f)
        frame(32768f * 0.025f) // about -32 dBFS: inside the 5 dB hysteresis.
        gate.process(buffer, 480, 48000, true, -30f); assertTrue(gate.open)
        repeat(24) { frame(0f); gate.process(buffer, 480, 48000, true, -30f) }
        assertTrue(gate.open)
        frame(0f); gate.process(buffer, 480, 48000, true, -30f); assertFalse(gate.open)
        gate.reset(); frame(10f); gate.process(buffer, 480, 48000, true, -30f)
        assertTrue((0 until 480).all { buffer.getFloat(it * 4) == 0f })
        frame(1234f); gate.process(buffer, 480, 48000, false, -30f)
        assertTrue((0 until 480).all { buffer.getFloat(it * 4) == 1234f })
        buffer.putFloat(0, Float.NaN); assertFalse(gate.process(buffer, 480, 48000, true, -30f))
    }
    @Test fun sampleRetainsOnlyTheMostRecentThreeSecondsAndClears() {
        val sample = MicrophoneSample(48000)
        repeat(400) { index -> frame(index.toFloat()); sample.append(buffer, 480) }
        val pcm = sample.copy()
        assertEquals(144000, pcm.size); assertEquals(100.toShort(), pcm.first()); assertEquals(399.toShort(), pcm.last())
        sample.clear(); assertEquals(0, sample.copy().size)
        sample.append(buffer, 480)
        assertTrue(sample.copy().isEmpty())
    }

    @Test fun samplesNeverCopyNonFiniteInputOrInvalidLengths() {
        val sample = MicrophoneSample(48000)
        buffer.putFloat(0, Float.NaN).putFloat(4, Float.POSITIVE_INFINITY).putFloat(8, -90000f)
        sample.append(buffer, Int.MAX_VALUE)
        sample.append(buffer, 3)
        assertArrayEquals(shortArrayOf(0, 0, -32768), sample.copy())
        val unknown = MicrophoneSample(-1)
        unknown.append(buffer, 3)
        assertTrue(unknown.copy().isEmpty())
    }

    @Test fun presetConfirmationRequiresBothObservedProcessingAndAFreshCaptureMeter() {
        val meter = CaptureMeter()
        for (preset in AudioPreset.entries) {
            val status = PresetObservation(true, preset.webRtcNoise, true)
            meter.publish(1_000, -37.55f, true, preset)
            val current = meter.read(1_499)
            assertEquals(-37.55f, current.db, .06f)
            assertTrue(current.open)
            assertTrue(status.confirms(preset, current))
            assertFalse(status.confirms(preset, current.copy(failed = true)))
            assertFalse(status.confirms(preset, current.copy(preset = null)))
            assertFalse(status.copy(noiseSoftware = null).confirms(preset, current))
            assertFalse(status.copy(noiseSoftware = !preset.webRtcNoise).confirms(preset, current))
            assertFalse(status.copy(echoSoftware = false).confirms(preset, current))
            assertFalse(status.copy(gainSoftware = false).confirms(preset, current))
            assertFalse(status.confirms(preset, meter.read(1_500)))
            meter.reset()
            assertEquals(CaptureReading(), meter.read(1_001))
        }
    }

    @Test fun activationAndThresholdChangeTogetherAndHandleNonFinitePreferences() {
        val settings = CaptureSettings()
        val before = settings.selected
        settings.update(AudioPreset.WebRTC, true, -50.5f)
        assertEquals(CaptureSettings.Selection(AudioPreset.RNNoise, false, -45f), before)
        assertEquals(CaptureSettings.Selection(AudioPreset.WebRTC, true, -51f), settings.selected)
        assertEquals(-10f, activationThreshold(100f))
        assertEquals(-80f, activationThreshold(-99f))
        assertEquals(-45f, activationThreshold(Float.NEGATIVE_INFINITY))
        assertEquals(-45f, activationThreshold(Float.NaN))
    }
}
