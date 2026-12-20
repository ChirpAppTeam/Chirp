package cn.youzifeile.chirp.ui

import android.Manifest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.rule.GrantPermissionRule
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.AudioPreset
import cn.youzifeile.chirp.media.MIC_TEST_DURATION_MS
import cn.youzifeile.chirp.media.MicrophoneTestPhase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MembershipSoundsTest {
    @get:Rule val compose = createAndroidComposeRule<FeaturePreviewActivity>()

    @Test fun onlyMembershipChangesAndPersistsAcrossRecreation() {
        val app = compose.activity.application as ChirpApplication
        val saved = runBlocking { app.settings.membershipSounds.first() }
        val audio = runBlocking { app.settings.audioSettings() }
        try {
            compose.waitUntil(3000) { app.calls.membershipSounds.value == saved }
            compose.onNodeWithText(compose.activity.getString(R.string.membership_sounds)).performScrollTo().performClick()
            compose.waitUntil(3000) { app.calls.membershipSounds.value != saved }
            compose.activityRule.scenario.recreate()
            compose.waitForIdle()
            assertEquals(!saved, runBlocking { app.settings.membershipSounds.first() })
            assertEquals(audio, runBlocking { app.settings.audioSettings() })
        } finally {
            runBlocking { app.settings.saveMembershipSounds(saved) }
        }
    }
}

class AudioSettingsTest {
    @get:Rule(order = 0) val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    @get:Rule(order = 1) val compose = createAndroidComposeRule<FeaturePreviewActivity>()

    @Test fun actualStopAndListenButtonStopsCaptureAndPlaysEachPresetsProcessedSample() {
        val audio = (compose.activity.application as ChirpApplication).calls.audio
        val manager = compose.activity.getSystemService(AudioManager::class.java)
        val devices = manager.availableCommunicationDevices
        val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?.takeIf { devices.all { device -> device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                device.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE } }
        for (preset in AudioPreset.entries) {
            compose.runOnUiThread { audio.configure(preset, false, -45f) }
            compose.onNodeWithText(compose.activity.getString(R.string.microphone_test_start)).performScrollTo().performClick()
            compose.waitUntil(6000) { audio.state.value.test == MicrophoneTestPhase.Measuring || audio.state.value.error != null }
            assertEquals(audio.state.value.toString(), MicrophoneTestPhase.Measuring, audio.state.value.test)
            Thread.sleep(1200)
            // Only the start button was scrolled into sight. Both actions must
            // become reachable automatically as the sample card grows.
            val listen = compose.onNodeWithText(compose.activity.getString(R.string.microphone_test_listen))
            val node = listen.assertIsDisplayed().fetchSemanticsNode()
            assertTrue(node.boundsInWindow.height >= node.size.height - 1)
            listen.performClick()
            compose.waitUntil(3000) { audio.state.value.test == MicrophoneTestPhase.Playing || audio.state.value.error != null }
            assertEquals(audio.state.value.toString(), MicrophoneTestPhase.Playing, audio.state.value.test)
            compose.onNodeWithText(compose.activity.getString(R.string.microphone_stop_playback)).assertIsDisplayed()
            if (speaker != null) assertEquals(speaker.id, manager.communicationDevice?.id)
            compose.waitUntil(5000) { audio.state.value.test == MicrophoneTestPhase.Idle }
            assertNull(audio.state.value.error)
        }
    }

    @Test fun recordingTimeoutDiscardsTheSampleWithoutStartingPlayback() {
        val audio = (compose.activity.application as ChirpApplication).calls.audio
        compose.onNodeWithText(compose.activity.getString(R.string.microphone_test_start)).performScrollTo().performClick()
        compose.waitUntil(6000) { audio.state.value.test == MicrophoneTestPhase.Measuring || audio.state.value.error != null }
        assertEquals(MicrophoneTestPhase.Measuring, audio.state.value.test)
        compose.waitUntil(MIC_TEST_DURATION_MS + 5000) {
            val current = audio.state.value
            check(current.test != MicrophoneTestPhase.Playing && current.test != MicrophoneTestPhase.PreparingPlayback)
            current.test == MicrophoneTestPhase.Idle
        }
        compose.runOnUiThread { audio.stopTest(play = true) }
        assertEquals(MicrophoneTestPhase.Idle, audio.state.value.test)
        assertEquals(0f, audio.state.value.progress, 0f)
        assertFalse(audio.state.value.reading.processing)
        assertFalse(audio.state.value.cleanupFailed)
        assertNull(audio.state.value.error)
    }

    @Test fun stopOnlyAndActivityRecreationDoNotKeepCapturing() {
        val audio = (compose.activity.application as ChirpApplication).calls.audio
        compose.onNodeWithText(compose.activity.getString(R.string.microphone_test_start)).performScrollTo().performClick()
        compose.waitUntil(6000) { audio.state.value.test == MicrophoneTestPhase.Measuring || audio.state.value.error != null }
        assertEquals(MicrophoneTestPhase.Measuring, audio.state.value.test)
        compose.onNodeWithText(compose.activity.getString(R.string.microphone_test_stop)).assertIsDisplayed().performClick()
        compose.waitUntil(3000) { audio.state.value.test == MicrophoneTestPhase.Idle }
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        assertEquals(MicrophoneTestPhase.Idle, audio.state.value.test)
        assertFalse(audio.state.value.reading.processing)
    }

    @Test fun audioChoicesSaveFromTheRealControlsAndSurviveRecreation() {
        val app = compose.activity.application as ChirpApplication
        val original = runBlocking { app.settings.audioSettings() }
        try {
            val label = compose.activity.getString(R.string.preset_webrtc)
            val current = app.calls.audio.state.value.preset
            compose.onNodeWithText(label).performScrollTo().performClick()
            assertEquals(current, app.calls.audio.state.value.preset)
            if (current != AudioPreset.WebRTC) {
                compose.onNodeWithText(compose.activity.getString(R.string.apply_preset)).performScrollTo().performClick()
            }
            val activation = compose.onNodeWithText(compose.activity.getString(R.string.voice_activation_enable)).performScrollTo()
            if (!app.calls.audio.state.value.activation) activation.performClick()
            compose.waitUntil(3000) { app.calls.audio.state.value.preset == AudioPreset.WebRTC && app.calls.audio.state.value.activation }
            val saved = runBlocking {
                withTimeout(3000) {
                    var saved = app.settings.audioSettings()
                    while (saved.first != AudioPreset.WebRTC || !saved.second) {
                        delay(25)
                        saved = app.settings.audioSettings()
                    }
                    saved
                }
            }
            assertEquals(AudioPreset.WebRTC, saved.first); assertTrue(saved.second)
            compose.activityRule.scenario.recreate()
            compose.waitForIdle()
            assertEquals(AudioPreset.WebRTC, app.calls.audio.state.value.preset)
            assertTrue(app.calls.audio.state.value.activation)
        } finally {
            runBlocking { app.settings.saveAudioSettings(original.first, original.second, original.third) }
            compose.runOnUiThread { app.calls.audio.configure(original.first, original.second, original.third) }
        }
    }


    @Test fun cancelWhileReleasingTheRecorderNeverStartsPlayback() {
        val audio = (compose.activity.application as ChirpApplication).calls.audio
        compose.onNodeWithText(compose.activity.getString(R.string.microphone_test_start)).performScrollTo().performClick()
        compose.waitUntil(6000) { audio.state.value.test == MicrophoneTestPhase.Measuring || audio.state.value.error != null }
        assertEquals(MicrophoneTestPhase.Measuring, audio.state.value.test)
        Thread.sleep(800)
        // Both gestures execute on main before the recorder can return from its I/O cleanup.
        compose.runOnUiThread {
            audio.stopTest(play = true)
            assertEquals(MicrophoneTestPhase.PreparingPlayback, audio.state.value.test)
            audio.stopTest()
            assertEquals(MicrophoneTestPhase.Stopping, audio.state.value.test)
        }
        compose.waitUntil(5000) {
            val current = audio.state.value
            check(current.test != MicrophoneTestPhase.Playing)
            current.test == MicrophoneTestPhase.Idle
        }
        assertFalse(audio.state.value.reading.processing)
        assertFalse(audio.state.value.cleanupFailed)
        assertNull(audio.state.value.error)
    }

    @Test fun inAppVolumesZeroGuidanceResetAndWindowsDifferenceRemainReachableAndPersist() {
        val app = compose.activity.application as ChirpApplication
        val original = runBlocking { app.settings.audioVolumes() }
        try {
            compose.onNodeWithText(compose.activity.getString(R.string.audio_section_devices)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_section_playback)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_section_processing)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_chain_note)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_gain_ceiling_note)).performScrollTo().assertIsDisplayed()

            compose.runOnUiThread {
                app.calls.setInputVolume(0)
                app.calls.setPlaybackVolume(0)
            }
            compose.onNodeWithText(compose.activity.getString(R.string.audio_mic_volume_zero)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_test_playback_muted)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_playback_volume_zero)).performScrollTo().assertIsDisplayed()

            compose.runOnUiThread {
                app.calls.setInputVolume(150)
                app.calls.setPlaybackVolume(160)
            }
            compose.onNodeWithText(compose.activity.getString(R.string.audio_mic_volume_boost)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.audio_playback_volume_boost)).performScrollTo().assertIsDisplayed()

            val saved = runBlocking {
                withTimeout(3000) {
                    var pair = app.settings.audioVolumes()
                    while (pair != (150 to 160)) {
                        delay(25)
                        pair = app.settings.audioVolumes()
                    }
                    pair
                }
            }
            assertEquals(150 to 160, saved)

            val resetMic = compose.activity.getString(R.string.audio_reset_volume_desc,
                compose.activity.getString(R.string.audio_mic_volume))
            compose.onNodeWithContentDescription(resetMic).performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(3000) { app.calls.audio.state.value.inputVolume == 100 }
            compose.activityRule.scenario.recreate()
            compose.waitForIdle()
            assertEquals(100, app.calls.audio.state.value.inputVolume)
            assertEquals(160, app.calls.audio.state.value.playbackVolume)
        } finally {
            runBlocking {
                app.settings.saveInputVolume(original.first)
                app.settings.savePlaybackVolume(original.second)
            }
            compose.runOnUiThread {
                app.calls.setInputVolume(original.first)
                app.calls.setPlaybackVolume(original.second)
            }
        }
    }
}
