package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.R
import org.junit.Assert.*
import org.junit.Test

class CallLabelsTest {
    private val call = CallState(phase = CallPhase.Connected, entryID = "local", chatVisible = true)

    @Test fun limitedReturnAndLocalEncryptionUseDifferentEvidenceAndNeverChangeNotifications() {
        val ready = call.copy(admitted = true, permitUntil = 501, security = RoomSecurity(SecurityLevel.Limited),
            audience = formalRoom().audience)
        assertTrue(ready.highlightReturn)
        assertFalse(ready.copy(admitted = false).highlightReturn)
        assertTrue(ready.encryptedHere(500))
        assertFalse(ready.encryptedHere(501))
        for (bad in listOf(ready.copy(audience = null), ready.copy(permitUntil = null), ready.interrupted(),
            ready.copy(phase = CallPhase.Securing), ready.copy(security = RoomSecurity.Unsafe),
            ready.copy(connectingMedia = true), ready.copy(recoveringVoice = true))) assertFalse(bad.encryptedHere(500))
        for (level in SecurityLevel.entries) {
            val sample = ready.copy(security = RoomSecurity(level))
            assertEquals(level == SecurityLevel.Limited, sample.highlightReturn)
            assertEquals(call.notification(), sample.notification())
        }
    }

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
