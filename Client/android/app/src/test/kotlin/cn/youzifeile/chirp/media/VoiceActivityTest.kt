package cn.youzifeile.chirp.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceActivityTest {
    private fun stereo(right: Int): ByteBuffer = ByteBuffer.allocateDirect(480 * 4 + 4).apply {
        order(ByteOrder.LITTLE_ENDIAN)
        position(4)
        repeat(480) { putShort(0); putShort(right.toShort()) }
        position(4)
        order(ByteOrder.BIG_ENDIAN)
    }

    @Test fun decodedSpeechAndAuthenticatedFrameMustBothBeFreshForThisTrack() {
        val meter = VoiceActivity(100)
        assertFalse(meter.active(150, 160))
        val buffer = stereo(-32768)
        meter.render(buffer, 16, 2, 480, 150)
        assertEquals(4, buffer.position())
        assertEquals(ByteOrder.BIG_ENDIAN, buffer.order())
        assertFalse(meter.active(null, 160))
        assertFalse(meter.active(99, 160))
        assertFalse(meter.active(155, 151))
        assertFalse(meter.active(157, 160, after = 150))
        assertFalse(meter.active(147, 160, after = 147))
        assertTrue(meter.active(157, 160, after = 149))
        assertTrue(meter.active(145, 494))
        assertFalse(meter.active(145, 495))
        assertFalse(meter.active(490, 500))
        assertFalse(VoiceActivity(300).active(490, 500))
    }

    @Test fun silenceAndInvalidSamplesNeverExtendTheActivityWindow() {
        val meter = VoiceActivity(100)
        meter.render(stereo(184), 16, 2, 480, 150)
        meter.render(stereo(256), 32, 2, 480, 150)
        meter.render(stereo(256), 16, 2, 481, 150)
        meter.render(stereo(256), 16, 2, Int.MAX_VALUE, 150)
        assertFalse(meter.active(150, 151))
        meter.render(stereo(185), 16, 2, 480, 150)
        assertTrue(meter.active(150, 151))
        meter.render(stereo(0), 16, 2, 480, 499)
        assertFalse(meter.active(499, 500))
    }
}
