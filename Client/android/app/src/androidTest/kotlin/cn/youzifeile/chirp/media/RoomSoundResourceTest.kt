package cn.youzifeile.chirp.media

import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.R
import org.junit.Assert.*
import org.junit.Test

/** Use the packaged file descriptors, without playing a cue or changing the device volume. */
class RoomSoundResourceTest {
    @Test fun everyRoomCueHasOneShortMonoTrackAndAnAndroidDecoder() {
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (id in listOf(R.raw.join_the_room, R.raw.left_the_room, R.raw.verification_needed)) {
            val name = resources.getResourceEntryName(id)
            val extractor = MediaExtractor()
            try {
                resources.openRawResourceFd(id).use {
                    extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                }
                assertEquals(name, 1, extractor.trackCount)
                val format = extractor.getTrackFormat(0)
                assertEquals(name, 1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                assertTrue(name, format.getLong(MediaFormat.KEY_DURATION) in 1_000_001L until 3_000_000L)
                assertNotNull(name, codecs.findDecoderForFormat(format))
            } finally {
                extractor.release()
            }
        }
    }
}
