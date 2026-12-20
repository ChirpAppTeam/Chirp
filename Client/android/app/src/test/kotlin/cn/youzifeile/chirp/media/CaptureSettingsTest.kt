package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.ChirpException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CaptureSettingsTest {
    @Test fun missingCaptureProofRebuildsOnlyOnceAndReportsUnknownUntilRecaptured() {
        val request = MicrophoneRequest()
        request.update(true, "base", true)
        val old = checkNotNull(request.current)
        assertTrue(request.confirm(old))
        request.update(true, "next", true, "base")
        val next = checkNotNull(request.current)
        assertFalse(request.rebuilding(old))
        assertTrue(request.rebuilding(next))
        assertFalse(request.confirmed || request.handingOff || request.rebuilding(next))
        assertNull(RoomAudioStatus.confirmed(true, false, true, request.confirmed, request.handingOff))
        assertFalse(request.confirm(old))
        assertTrue(request.confirm(next))
    }

    @Test fun installationWindowHasOneDeadlineAndCannotReleaseAnotherSwitch() {
        val first = CaptureCommit(10)
        assertFalse(first.await(9))
        assertFalse(first.await(12_000_010L))
        assertFalse(first.await(20_000_010L))
        val next = CaptureCommit(20_000_011L)
        first.finish()
        assertTrue(first.await(20_000_011L))
        assertFalse(next.await(32_000_011L))
        next.finish()
        assertTrue(next.await(32_000_012L))
    }

    @Test fun timedOutOrRetiredPostReadCannotStopAReplacementEncoder() = runBlocking {
        val expired = ReadPause<Int>()
        assertNull(expired.await(1))
        expired.retire()
        var calls = 0
        expired.afterRead { ++calls }
        assertEquals(0, calls)
        val revoked = ReadPause<Int>()
        revoked.retire()
        revoked.afterRead { ++calls }
        assertEquals(0, calls)
    }

    @Test fun onlyOnePostReadCanDrainAndAnEncoderFailureCannotBeConfirmed() = runBlocking {
        val pause = ReadPause<Any>()
        val sender = Any()
        val reader = thread { pause.afterRead { sender } }
        assertSame(sender, pause.await(1000))
        reader.join()
        var repeated = false
        pause.afterRead { repeated = true }
        assertFalse(repeated)
        val failed = ReadPause<Any>()
        failed.afterRead { throw IllegalStateException() }
        assertTrue(runCatching { failed.await(1000) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun aReadAheadTimestampCannotReclassifyQueuedOrStraddlingSamples() {
        val cursor = CaptureCursor()
        assertEquals(0L, cursor.read(480))
        assertFalse(cursor.fence(100, 99, 120, 1440))
        assertFalse(cursor.fence(100, 121, 120, 1440))
        assertFalse(cursor.fence(100, 110, 120, 0))
        assertTrue(cursor.fence(100, 110, 120, 1200))
        assertFalse(cursor.reachedHead)
        assertFalse(cursor.accepts(100, 115, 120, cursor.read(480)))
        assertFalse(cursor.reachedHead)
        assertFalse(cursor.accepts(100, 130, 140, cursor.read(480)))
        assertTrue(cursor.reachedHead)
        val first = cursor.read(480)
        assertFalse(cursor.accepts(100, 140, 141, cursor.consumed))
        assertFalse(cursor.accepts(130, 135, 140, first))
        assertTrue(cursor.accepts(100, 140, 141, first))
        assertFalse(cursor.accepts(100, 90, 141, first))
        assertFalse(cursor.accepts(100, 150, 149, first))
        assertFalse(cursor.accepts(100, 140, 500_000_140, first))
        assertFalse(cursor.fence(140, 150, 160, 1199))
        assertFalse(CaptureCursor().accepts(100, 140, 141, first))
    }

    @Test fun continuousCaptureRequiresDecisionDrainAndPostInstallReadOnTheSameCursor() {
        for (rate in listOf(8000, 16000, 44100, 48000)) {
            val cursor = CaptureCursor()
            val frames = rate / 100
            val previous = cursor.read(frames)
            val drained = cursor.consumed
            val first = cursor.read(frames)
            fun accepts(time: Long = 205, position: Long = first, start: Long = 100, until: Long = drained) =
                cursor.acceptsRotation(start, 200, time, 210, position, until)
            assertFalse(accepts())
            assertTrue(cursor.fence(100, 101, 110, first - 1))
            assertFalse(accepts(199))
            assertFalse(accepts(211))
            assertFalse(accepts(start = 102))
            assertFalse(accepts(position = previous))
            assertFalse(accepts(until = first - 2))
            assertFalse(accepts(until = first + 1))
            assertFalse(accepts(position = cursor.consumed))
            assertTrue(accepts())
            assertFalse(cursor.accepts(200, 205, 210, first))
            assertFalse(cursor.acceptsRotation(100, 200, 500_000_200, 500_000_200, first, drained))
        }
    }

    @Test fun capturePacingUsesFramePositionWithoutGrantingAccessToQueuedInput() {
        val cursor = CaptureCursor()
        val time = 2_000_000_000L
        assertEquals(time, cursor.bufferTime(8000, 80, time))
        assertTrue(cursor.fence(time, time, time, 160))
        val first = cursor.read(80)
        assertEquals(time - 20_000_000, cursor.bufferTime(8000, 80, time))
        cursor.read(80)
        assertEquals(time - 10_000_000, cursor.bufferTime(8000, 80, time))
        assertFalse(cursor.accepts(time, time, time, first))
        assertEquals(time, cursor.bufferTime(0, 80, time))
        assertEquals(0L, cursor.bufferTime(8000, 80, 0))
        assertEquals(time * 2, cursor.bufferTime(8000, 80, time * 2))
    }

    @Test fun handoffCannotRefreshSpeechOrTurnMicIntentIntoAnOpenReport() {
        val meter = CaptureMeter()
        meter.publish(500, -20f, true, null)
        val stamp = checkNotNull(meter.speechAt(890, true))
        meter.reset()
        assertTrue(CaptureMeter.fresh(stamp, 999))
        assertFalse(CaptureMeter.fresh(stamp, 1000))
        assertNull(meter.speechAt(999, true))
        assertNull(RoomAudioStatus.confirmed(true, off = false, on = false, capturing = false, handingOff = true))
        assertNull(RoomAudioStatus.confirmed(true, off = false, on = true, capturing = false, handingOff = false))
        assertEquals(4, RoomAudioStatus.confirmed(true, off = false, on = true, capturing = false, handingOff = true)?.code)
        assertEquals(1, RoomAudioStatus.confirmed(false, off = true, on = true, capturing = true, handingOff = true)?.code)
    }

    @Test fun adjacentCaptureCarriesTheSwitchButDoesNotConfirmAnyNewFrames() {
        for (opened in listOf(false, true)) {
            val request = MicrophoneRequest()
            request.update(true, "a", true)
            val old = checkNotNull(request.current)
            if (opened) assertTrue(request.confirm(old))
            request.update(true, "b", true, continuousFrom = "a")
            request.preparing()
            assertEquals(opened, request.handingOff)
            assertFalse(request.confirmed || request.confirm(old))
            val next = checkNotNull(request.current)
            request.update(false, "b", true)
            assertFalse(request.handingOff || request.confirm(next))
            request.update(true, "b", true, continuousFrom = "a")
            assertFalse(request.handingOff)
            assertTrue(request.confirm(checkNotNull(request.current)))
            request.update(true, "c", true, continuousFrom = "a")
            assertFalse(request.handingOff || request.confirmed)
        }
    }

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
        assertNull(request.current)
        request.update(true, "b", true)
        val next = checkNotNull(request.current)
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

    @Test fun inAppInputAndPlaybackVolumesClampAndKeepRoomAlertsAtOriginalMaximum() {
        assertEquals(0, audioVolumePercent(-50))
        assertEquals(0, audioVolumePercent(0))
        assertEquals(100, audioVolumePercent(100))
        assertEquals(200, audioVolumePercent(200))
        assertEquals(200, audioVolumePercent(400))

        assertEquals(0f, cueVolumeGain(0), 0f)
        assertEquals(0.5f, cueVolumeGain(50), 0.001f)
        assertEquals(1f, cueVolumeGain(100), 0f)
        assertEquals(1f, cueVolumeGain(150), 0f)
        assertEquals(1f, cueVolumeGain(200), 0f)

        assertEquals(0f, callVolumeGain(0, 2f), 0f)
        assertEquals(1.5f, callVolumeGain(100, 1.5f), 0.001f)
        assertEquals(4f, callVolumeGain(200, 2f), 0.001f)
        assertEquals(1.5f, callVolumeGain(150, Float.NaN), 0.001f)

        val settings = CaptureSettings()
        settings.updateInputGain(155)
        assertEquals(155, settings.inputGain)
        settings.update(AudioPreset.WebRTC, true, -40f)
        assertEquals(155, settings.inputGain)
        assertEquals(AudioPreset.WebRTC, settings.preset)
    }

    @Test fun captureScalingZeroesAtZeroPercentClampsBoostAndFeedsVoiceGate() {
        val gate = VoiceGate()
        frame(1000f)
        assertTrue(scaleCaptureBuffer(buffer, 480, 0))
        assertTrue((0 until 480).all { buffer.getFloat(it * 4) == 0f })
        assertTrue(gate.process(buffer, 480, 48000, true, -45f))
        assertFalse(gate.open)
        assertEquals(-96f, gate.db, 0.01f)

        frame(20000f)
        assertTrue(scaleCaptureBuffer(buffer, 480, 200))
        assertTrue((0 until 480).all { buffer.getFloat(it * 4) == 32767f })
        frame(-20000f)
        assertTrue(scaleCaptureBuffer(buffer, 480, 200))
        assertTrue((0 until 480).all { buffer.getFloat(it * 4) == -32768f })

        buffer.putFloat(0, Float.NaN)
        assertFalse(scaleCaptureBuffer(buffer, 480, 150))

        val original = shortArrayOf(-20000, -100, 0, 100, 20000)
        assertArrayEquals(shortArrayOf(0, 0, 0, 0, 0), scalePcm16(original, 0))
        assertArrayEquals(original, scalePcm16(original, 100))
        assertArrayEquals(shortArrayOf(-32768, -200, 0, 200, 32767), scalePcm16(original, 200))
        assertArrayEquals(shortArrayOf(-20000, -100, 0, 100, 20000), original)
    }
}
