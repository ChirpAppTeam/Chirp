package cn.youzifeile.chirp.media

import org.junit.Assert.*
import org.junit.Test

class RoomPresenceTrackerTest {
    @Test fun announcesOnlyConfirmedMembershipAndDoesNotReplayAfterResuming() {
        val tracker = RoomPresenceTracker()
        assertEquals(emptyList<RoomSound>(), tracker.confirm(setOf("other"), "self"))
        assertEquals(listOf(RoomSound.Joined), tracker.confirm(setOf("self", "a", "b"), "self"))
        assertEquals(emptyList<RoomSound>(), tracker.confirm(setOf("self", "a", "b"), "self"))
        assertEquals(listOf(RoomSound.Left, RoomSound.Joined), tracker.confirm(setOf("self", "a", "c"), "self"))
        tracker.resynchronize()
        assertEquals(emptyList<RoomSound>(), tracker.confirm(setOf("self", "d"), "self"))
        assertEquals(listOf(RoomSound.Left), tracker.confirm(setOf("self"), "self"))
    }
}
