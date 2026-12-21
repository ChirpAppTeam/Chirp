package cn.youzifeile.chirp.media

import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.ui.FeaturePreviewActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class RoomSoundResourceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun speakerAndPrivateOutputsUseTheirOwnVolumeGroups() {
        val speaker = RoomOutput.forDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(AudioManager.STREAM_MUSIC, speaker.stream)
        assertEquals(AudioAttributes.USAGE_MEDIA, speaker.attributes().usage)
        for (type in listOf(null, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET)) {
            val route = RoomOutput.forDevice(type)
            assertEquals(AudioManager.STREAM_VOICE_CALL, route.stream)
            assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, route.attributes().usage)
        }
    }

    @Test fun emulatorSpeakerDrainsEachPromptInOrder() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val manager = context.getSystemService(AudioManager::class.java)
        assumeTrue(manager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assumeTrue(manager.getStreamVolume(AudioManager.STREAM_MUSIC) > 0)
        val sounds = RoomPresenceSounds(context)
        runBlocking {
            sounds.prepare()
            for (sound in listOf(RoomSound.Joined, RoomSound.Left, RoomSound.Invitation, RoomSound.Restored)) {
                var starts = 0
                val start = SystemClock.elapsedRealtime()
                val result = sounds.play(RoomClip(sound, true), start + 3000) { starts++ }
                assertEquals(sound.name, CueResult.Started, result)
                assertEquals(1, starts)
                assertTrue(sound.name, SystemClock.elapsedRealtime() - start > 1000)
            }
        }
    }

    @Test fun ninePackagedTracksDecodeIntoDistinctNonSilentMonoPcm() {
        val sounds = RoomPresenceSounds(context)
        val hashes = mutableSetOf<Int>()
        val clips = RoomSound.entries.flatMap { sound -> listOf(RoomClip(sound, true), RoomClip(sound, false)) }
        for (path in clips.map { it.path }.distinct()) {
            val pcm = sounds.decode(path)
            assertTrue(path, pcm.size in CUE_RATE / 4..CUE_RATE * 10)
            assertNotEquals(path, 0, pcm.first().toInt())
            assertTrue(path, pcm.any { it.toInt() !in -1000..1000 })
            assertTrue(path, hashes.add(pcm.contentHashCode()))
        }
        assertEquals(9, hashes.size)
    }

    @Test fun languageUsesTheSameResourcesAsTheRoomEvenWithSystemFallback() {
        for (tag in listOf("zh-CN", "en-GB", "fr-FR", "zh-Hans-SG", "en-US", "zh-CN")) {
            val resources = context.createConfigurationContext(Configuration().apply {
                setLocales(LocaleList.forLanguageTags(tag))
            }).resources
            val chinese = resources.getBoolean(R.bool.chinese_room_sounds)
            assertEquals(tag, resources.getString(R.string.membership_sounds) == "成员进出提示", chinese)
            if (tag == "zh-CN") assertTrue(chinese)
            if (tag.startsWith("en") || tag == "fr-FR") assertFalse(chinese)
        }
        // The instrumentation target context can still carry the system locale.
        // Compare the application audio service with the actual settings screen.
        ActivityScenario.launch(FeaturePreviewActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.membership_sounds) == "成员进出提示",
                    RoomPresenceSounds(context).chinese())
            }
        }
    }
}
