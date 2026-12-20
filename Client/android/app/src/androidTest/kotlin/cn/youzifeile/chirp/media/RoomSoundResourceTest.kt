package cn.youzifeile.chirp.media

import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.ui.FeaturePreviewActivity
import org.junit.Assert.*
import org.junit.Test

class RoomSoundResourceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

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
