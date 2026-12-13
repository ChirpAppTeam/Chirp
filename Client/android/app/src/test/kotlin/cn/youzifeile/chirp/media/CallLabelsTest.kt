package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.R
import org.junit.Assert.*
import org.junit.Test

class CallLabelsTest {
    private val call = CallState(phase = CallPhase.Connected, entryID = "local", chatVisible = true)

    @Test fun notificationCannotOfferAnUnmuteAndDistinguishesAPendingRequestFromLiveCapture() {
        val paused = call.copy(listening = false)
        val pending = paused.copy(micRequested = true, micChanging = true)
        val live = pending.copy(micOn = true, micChanging = false)
        assertEquals(CallNotice(R.string.microphone_off, false), call.notification())
        assertEquals(CallNotice(R.string.listening_paused, false), paused.notification())
        assertEquals(CallNotice(R.string.mic_starting_paused, true), pending.notification())
        assertEquals(CallNotice(R.string.mic_still_on, true), live.notification())
        assertEquals(CallNotice(R.string.microphone_on, true), live.copy(listening = true).notification())
        assertEquals(CallNotice(R.string.mic_return_notice, true), live.copy(phase = CallPhase.Securing, micOn = false).notification())
        assertEquals(CallNotice(R.string.held_paused, false), live.interrupted().notification())
        assertEquals(CallNotice(R.string.leaving_room, false), live.copy(phase = CallPhase.Leaving).notification())
        assertEquals(CallNotice(R.string.cancelling_join, false),
            live.copy(phase = CallPhase.Leaving, leftRoom = "studio").notification())
        assertEquals(CallNotice(R.string.leaving_room, false),
            live.copy(admitted = true, phase = CallPhase.Leaving, leftRoom = "studio").notification())
        assertFalse(live.withSystemMute(true).notification().canMute)
        assertFalse(live.captureSilenced().notification().canMute)
    }
}
