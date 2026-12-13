package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MediaPermitTest {
    private val values by lazy { samples("switch") }
    private val request get() = values.getValue("permit_request")
    private val place get() = Admission(request.text("room"), request.id("entry_id"))

    private val key = Rotation(3, "scheduled_rotation", 1, 2, 60_000, 2_001,
        3, hexId(4), RoundKind.rotate, 3, false, 2, 0, 1_000, 4_000)

    @Test fun countdownConsumesTransitAndSleepAndNeverActivatesANewKey() {
        assertNull(key.remainingSeconds(999, 3))
        assertNull(key.remainingSeconds(1000, 4))
        assertEquals(2L, key.remainingSeconds(1000, 3))
        assertEquals(1L, key.remainingSeconds(1001, 3))
        assertEquals(1L, key.remainingSeconds(2000, 3))
        assertEquals(0L, key.remainingSeconds(2001, 3))
        assertEquals(0L, key.remainingSeconds(3999, 3))
        assertNull(key.remainingSeconds(4000, 3))
        assertEquals(3L, key.number)
    }

    @Test fun neverMixesReportsAcrossCandidatesOrMembershipChanges() {
        fun Rotation.display(kind: RoundKind?, id: String? = null, checking: Boolean = false) =
            schedule(1100, 3, id, kind, checking, permitted = true, switching = false)
        val before = key.copy(kind = null, candidate = null, ready = 0)
        assertEquals(KeyProgress.Preparing, key.display(RoundKind.rotate, key.candidate)?.progress)
        assertEquals(KeyProgress.Ready, key.copy(ready = 3).display(RoundKind.rotate, key.candidate)?.progress)
        val checking = key.copy(ready = 3, verifying = true)
        assertEquals(KeyProgress.Confirming, checking.display(RoundKind.rotate, key.candidate, true)?.progress)
        assertEquals(KeyProgress.Waiting, checking.copy(accepted = 3).display(RoundKind.rotate, key.candidate, true)?.progress)
        for (stale in listOf(key.display(null), before.display(RoundKind.rotate, key.candidate),
            key.display(RoundKind.rotate, hexId(5)), checking.display(RoundKind.rotate, key.candidate))) {
            assertEquals(ScheduleMode.UpdatingReports, stale?.mode)
            assertNull(stale?.progress)
            assertEquals(1L, stale?.countdown(1100))
        }
        assertNull(before.display(RoundKind.add, key.candidate))
        assertNull(key.copy(kind = RoundKind.add).display(null))
        assertNull(key.display(RoundKind.rebuild, key.candidate))
        assertNull(key.schedule(1200, 2, null, null, false, true, false))
    }

    @Test fun permitGapShowsOnlyUnexpiredHistoryDuringTheSameRosterSwitch() {
        fun Rotation.gap(now: Long, allow: Boolean) = schedule(now, 3, null, null, false, false, allow)
        val previous = key.gap(3800, true)
        assertEquals(ScheduleMode.Previous, previous?.mode)
        assertNull(previous?.countdown(3800))
        assertNull(previous?.progress)
        assertNull(key.gap(3800, false))
        assertNull(key.gap(4000, true))
        assertNull(key.copy(kind = RoundKind.add).gap(1100, true))
    }

    @Test fun permitIsBoundToTheRoundAndIncludesTransitTime() = runTest {
        val gateway = TestGateway { path, bytes, _ ->
            assertEquals("/room/group/permit", path)
            assertArrayEquals(Cbor.encode(request), bytes)
            Reply(200, values.getValue("permit_before"))
        }
        val before = GroupSnapshot.parse(values.getValue("member_state"), 0)
        val permit = gateway.permit(place, before.session, checkNotNull(before.active), request.items("audio_boxes"), 1000) { 1200 }
        assertEquals(4000L, permit.deadline)
        assertTrue(permit.rotation.current(before, 1250))
        assertFalse(permit.rotation.current(before, 4000))
        assertEquals(4, permit.rotation.count)
        assertEquals(3, permit.rotation.accepted)
        assertTrue(permit.rotation.verifying)
        assertEquals(2, permit.boxes.size)
        assertEquals(1, permit.boxes.count { it != null })
        rejects("GROUP_LEASE_EXPIRED") { gateway.permit(place, before.session, before.active, request.items("audio_boxes"), 1000) { 4000 } }
        val after = values.getValue("member_permit")
        rejects("INVALID_MEDIA_LEASE") { MediaPermit.parse(after, before.active, 3, 0, 0) }
        rejects("INVALID_MEDIA_LEASE") { MediaPermit.parse(after, after.id("round"), 2, 0, 0) }
        rejects("INVALID_MEDIA_LEASE") { MediaPermit.parse(after + ("ttl_ms" to 3001L), after.id("round"), 3, 0, 0) }
        rejects("GROUP_LEASE_EXPIRED") { MediaPermit.parse(after, after.id("round"), 3, 0, 3000) }
    }

    @Test fun onlyTransportFailuresAllowPermitRetries() {
        for (failure in listOf(java.io.IOException(), java.net.SocketTimeoutException(), ChirpException("BUSY", 429))) {
            assertTrue(failure.transientRoom)
            assertTrue(failure.retryPermit)
        }
        for (failure in listOf(javax.net.ssl.SSLException("handshake"), java.net.ProtocolException(),
            java.nio.charset.CharacterCodingException(), ChirpException("DENIED", 403),
            ChirpException("INVALID_MEDIA_LEASE"), ChirpException("INTERNAL", 500))) {
            assertFalse(failure.transientRoom)
            assertFalse(failure.retryPermit)
        }
        assertTrue(ChirpException("MAINTENANCE", 503).transientRoom)
        assertFalse(ChirpException("MAINTENANCE", 503).retryPermit)
    }

    @Test fun malformedGrantAndSwitchHintAreLeaseErrorsWithoutHidingServerDenials() = runTest {
        val response = values.getValue("permit_before")
        val round = request.id("round")
        val session = response.bin("session").hex()
        val boxes = request.items("audio_boxes")
        val rotation = response["rotation"].obj()
        for (invalid in listOf(response - "ttl_ms", response - "rotation", response - "audio_boxes",
            response + ("rotation" to (rotation + ("members" to 0L))))) {
            rejects("INVALID_MEDIA_LEASE") { MediaPermit.parse(invalid, round, boxes.size, 100, 100) }
        }
        for (reply in listOf(Reply(200, response - "entry_id"), Reply(200, response + ("session" to byteArrayOf())),
            Reply(409, values.getValue("replaced") - "hash"),
            Reply(409, values.getValue("replaced") + ("replacement" to "other")))) {
            val api = TestGateway { _, _, _ -> reply }
            rejects("INVALID_MEDIA_LEASE") { api.permit(place, session, round, boxes, 0) { 1 } }
        }
        val denied = TestGateway { _, _, _ -> Reply(403, "DENIED") }
        rejects("DENIED") { denied.permit(place, session, round, boxes, 0) { 1 } }
    }

    @Test fun replacementIsAHintOnlyForTheExactRequest() = runTest {
        val message = values.getValue("replaced")
        val api = TestGateway { _, _, _ -> Reply(409, message) }
        val session = message.bin("session").hex()
        val round = request.id("round")
        try {
            api.permit(place, session, round, emptyList<Any>(), 0) { 1 }
            fail("replacement not signalled")
        } catch (e: RoundReplacement) {
            assertEquals(message.id("replacement"), e.round)
            assertEquals(message.bin("hash").hex(), e.hash)
        }
        rejects("INVALID_MEDIA_LEASE") { api.permit(place, hexId(42), round, emptyList<Any>(), 0) { 1 } }
        rejects("INVALID_MEDIA_LEASE") { api.permit(place.copy(entry = hexId(9)), session, round, emptyList<Any>(), 0) { 1 } }
    }

    @Test fun microphoneAndListeningAreIndependent() {
        for (i in 1L..4L) assertEquals(i.toInt(), RoomAudioStatus.parse(i).code)
        rejects { RoomAudioStatus.parse(0) }
        rejects { RoomAudioStatus.parse(5) }
        assertTrue(captureAfterHandoff(100, 101, 110, 500, 500))
        assertFalse(captureAfterHandoff(100, 99, 110, 600, 500))
        assertFalse(captureAfterHandoff(100, 101, 110, 499, 500))
        assertFalse(captureAfterHandoff(100, 111, 110, 500, 500))
    }
}
