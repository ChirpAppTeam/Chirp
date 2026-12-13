package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CallStateTest {
    @Test fun aSystemHangupOrReentryEndsBothPreviewsBeforeReleasingTheSource() {
        val source = Admission("friends", hexId(1))
        val room = LobbyRoom("studio", "Studio", "", true, false, emptyList(), 0, false)
        val pending = RoomSwitch(source, room, "demo-password")
        val original = CallState(room.copy(id = source.room), CallPhase.Connected, source.entry, chatVisible = true)
        assertTrue(pending.stillInSource(original))
        assertTrue(pending.stillInSource(original.copy(phase = CallPhase.Securing)))
        for (other in listOf(original.leaving(), original.copy(room = room), original.copy(entryID = hexId(2)), CallState())) {
            assertFalse(pending.stillInSource(other))
        }
    }

    @Test fun anApplicantCanReopenThePreviewButAnEstablishedCallClearsItsHistory() {
        val room = LobbyRoom("studio", "Studio", "", true, false, emptyList(), 0, true)
        val waiting = CallState(room, CallPhase.Securing, hexId(1))
        val target = RoomVerification(hexId(2), 4, hexId(1), hexId(3), bob)
        assertFalse(waiting.copy(targets = listOf(target)).verificationEnded(target))
        assertTrue(waiting.verificationEnded(target))
        assertFalse(waiting.copy(entryID = hexId(4)).verificationEnded(target))
        val leaving = waiting.copy(targets = listOf(target)).leaving()
        assertEquals(room.id, leaving.leftRoom)
        assertEquals(waiting.entryID, leaving.entryID)
        assertEquals(CallPhase.Leaving, leaving.phase)
        assertFalse(leaving.verificationEnded(target))
        assertFalse(CallState().verificationEnded(target))
        for (phase in listOf(CallPhase.Connected, CallPhase.Securing)) {
            val joined = waiting.copy(phase = phase, chatVisible = true, micRequested = true,
                chat = ChatState(unread = 5), targets = listOf(target))
            val exiting = joined.leaving()
            assertNull(exiting.leftRoom)
            assertFalse(exiting.chatVisible || exiting.wantsMic || exiting.canSwitchRooms)
            assertTrue(exiting.targets.isEmpty())
            assertEquals(0, exiting.chat.unread)
        }
    }

    @Test fun changingTheListeningPreferenceDuringAHoldCannotPlayOrUnmuteAnything() {
        val call = CallState(phase = CallPhase.Connected, entryID = "mine", micOn = true, micRequested = true)
        for (listen in listOf(false, true)) {
            val held = call.copy(listening = !listen).interrupted()
            assertTrue(held.canChangePreset)
            assertFalse(held.canChangeOutput)
            val paused = held.chooseListening(listen)
            assertEquals(listen, paused.listening)
            assertTrue(paused.held)
            assertFalse(paused.wantsMic)
            assertEquals(RoomAudioStatus(false, false), paused.reportedAudio(capturing = true))
            assertEquals(RoomAudioStatus(false, listen), paused.copy(held = false).reportedAudio(capturing = true))
            val leaving = paused.copy(phase = CallPhase.Leaving)
            assertSame(leaving, leaving.chooseListening(!listen))
            assertFalse(leaving.canChangePreset)
        }
        assertFalse(call.copy(phase = CallPhase.Securing).canChangePreset)
        assertFalse(call.copy(micChanging = true).canChangePreset)
        assertFalse(call.copy(routeChanging = true).canChangePreset)
        assertFalse(call.copy(resumingAudio = true).canChangePreset)
    }

    @Test fun onlyAStillRelevantFailedRetryCanInterruptCurrentAudio() = runTest {
        var failed = 0
        var current = true
        val stale = launch(start = CoroutineStart.UNDISPATCHED) {
            retryPlayout({ awaitCancellation() }, { failed++ }) { current }
        }
        current = false
        stale.join()
        retryPlayout({ error("No longer subscribed") }, { failed++ }) { current }
        current = true
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            retryPlayout({ awaitCancellation() }, { failed++ }) { current }
        }
        cancelled.cancelAndJoin()
        retryPlayout({ delay(20) }, { failed++ }) { current }
        assertEquals(0, failed)
        retryPlayout({ awaitCancellation() }, { failed++ }) { current }
        retryPlayout({ error("Player stopped") }, { failed++ }) { current }
        assertEquals(2, failed)
    }

    @Test fun capturePolicyDistinguishesSilenceFromAFullCallInterruption() {
        fun access(vararg sessions: MicrophoneSession, active: Int? = 12, last: Int? = 12, call: Boolean = false) =
            captureAccess(sessions.toList(), active, last, call)
        val self = MicrophoneSession(12, false)
        val other = MicrophoneSession(18, false)
        val muted = self.copy(silenced = true)
        assertEquals(CaptureAccess.Silenced, access(muted))
        assertEquals(CaptureAccess.TakenOver, access(muted, other))
        assertEquals(CaptureAccess.Available, access(other.copy(silenced = true)))
        assertEquals(CaptureAccess.Available, access(self, other))
        assertEquals(CaptureAccess.Available, access())
        assertEquals(CaptureAccess.Available, access(muted, active = null))
        assertEquals(CaptureAccess.Available, access(self, active = null))
        assertEquals(CaptureAccess.Available, access(muted, active = 14))
        assertEquals(CaptureAccess.TakenOver, access(self, active = 14))
        assertEquals(CaptureAccess.TakenOver, access(other, active = null))
        assertEquals(CaptureAccess.TakenOver, access(self, call = true))
        assertEquals(CaptureAccess.TakenOver, access(call = true))
        assertEquals(CaptureAccess.TakenOver, access(MicrophoneSession(0, false), active = 0, last = 0))
    }

    @Test fun losingOnlyCaptureClearsCurrentAndPendingMicIntentWithoutChangingPlayback() {
        for (play in listOf(true, false)) for (on in listOf(true, false)) {
            val initial = CallState(phase = CallPhase.Connected, micRequested = true,
                micOn = on, micChanging = !on, chatVisible = true, listening = play)
            val stopped = initial.captureSilenced()
            assertEquals(CAPTURE_SILENCED, stopped.failure?.code)
            assertTrue(stopped.live && stopped.chatVisible)
            assertEquals(play, stopped.listening)
            assertFalse(stopped.wantsMic || stopped.canToggleMic || stopped.systemMuted)
            assertSame(stopped, stopped.captureSilenced())
            val idle = stopped.copy(micChanging = false)
            assertEquals(RoomAudioStatus(false, play), idle.reportedAudio(capturing = true))
            assertFalse(idle.canOpenMicrophone(initial.microphoneRevision))
            assertTrue(idle.canOpenMicrophone(idle.microphoneRevision))
        }
    }

    @Test fun transportFailureDistinguishesAnUnfinishedConnectionFromAnInterruptedCall() {
        val disconnected = ClientFailure("MEDIA_DISCONNECTED")
        assertEquals("MEDIA_CONNECT_FAILED", disconnected.forMediaEntry(false).code)
        assertSame(disconnected, disconnected.forMediaEntry(true))
        val wrongAlias = ClientFailure("INVALID_MEDIA_IDENTITY")
        assertSame(wrongAlias, wrongAlias.forMediaEntry(false))
    }

    @Test fun failedReservationDoesNotAssumeWhyAWaitingUserWasRemoved() {
        for (code in listOf("DENIED", "GROUP_STATE_CHANGED", "GROUP_UNAVAILABLE")) {
            val failure = ClientFailure(code)
            assertEquals("JOIN_ENDED", failure.forRoomEntry(false).code)
            assertSame(failure, failure.forRoomEntry(true))
        }
        val malformed = ClientFailure("INVALID_MEDIA_LEASE")
        assertSame(malformed, malformed.forRoomEntry(false))
    }

    @Test fun aSystemInterruptionRequiresManualResumeAndNeverReopensTheMicrophone() {
        val original = CallState(phase = CallPhase.Connected, micOn = true, micRequested = true, micChanging = true,
            chatVisible = true, listening = false, speaking = setOf("me"), resumingAudio = true)
        val held = original.interrupted()
        assertTrue(held.held)
        assertTrue(held.chatVisible)
        assertFalse(held.live || held.micChanging || held.resumingAudio || held.wantsMic || held.canToggleMic)
        assertTrue(held.speaking.isEmpty())
        val resumed = held.copy(held = false)
        assertTrue(resumed.live)
        assertFalse(resumed.listening || resumed.micOn || resumed.wantsMic)
        assertFalse(held.copy(phase = CallPhase.Securing, held = false).live)
    }

    @Test fun aLatePermissionGrantCannotOutliveASystemMuteOrInterruption() {
        val call = CallState(phase = CallPhase.Connected, chatVisible = true, preparingAllowed = true)
        val pending = call.microphoneRevision
        assertTrue(call.canOpenMicrophone(pending))
        val muted = call.withSystemMute(true)
        assertFalse(muted.canOpenMicrophone(muted.microphoneRevision))
        for (resumed in listOf(muted.withSystemMute(false), call.interrupted().copy(held = false))) {
            assertFalse(resumed.canOpenMicrophone(pending))
            assertTrue(resumed.canOpenMicrophone(resumed.microphoneRevision))
        }
        assertSame(call, call.withSystemMute(false))
    }

    @Test fun anOutputChangeCannotOverlapOpeningTheMicOrConfirmingAPreset() {
        val call = CallState(entryID = hexId(1), phase = CallPhase.Connected, chatVisible = true)
        assertTrue(call.canChangeOutput(false))
        assertFalse(call.canChangeOutput(true))
        for (state in listOf(call.copy(micChanging = true), call.copy(routeChanging = true),
            call.interrupted(), call.copy(phase = CallPhase.Leaving), call.copy(entryID = null))) {
            assertFalse(state.canChangeOutput(false))
        }
        assertFalse(call.copy(routeChanging = true).canToggleMic)
        assertTrue(call.copy(routeChanging = true, micRequested = true).canToggleMic)
    }

    @Test fun aTemporarilyUnavailableAuthorizationStillCountsButCannotBeUsedToVerify() {
        val owner = RoomMember(hexId(1), alice.account, alice.id, false, null)
        val first = RoomMember(hexId(2), bob.account, bob.id, true, null)
        val second = RoomMember(hexId(3), hexId(30), hexId(31), true, null)
        val done = RoomMember(hexId(4), hexId(40), hexId(41), true, null)
        val request = WaitingRequest(owner, WaitingStatus.verification, listOf(
            WaitingPair(first, TrustResult.trusted, TrustResult.missing),
            WaitingPair(second, TrustResult.missing, TrustResult.unavailable),
            WaitingPair(done, TrustResult.trusted, TrustResult.trusted),
        ), 1_000, false)
        val target = RoomVerification(hexId(7), 1, owner.entry, first.entry, bob)
        val applicant = CallState(entryID = owner.entry, waiting = listOf(request), targets = listOf(target))
        assertEquals(2, applicant.verificationCount)
        assertEquals(listOf(target), applicant.targets)
        val member = CallState(entryID = done.entry, waiting = listOf(request.copy(pairs = request.pairs.takeLast(1))))
        assertEquals(0, member.verificationCount)
        assertEquals(WaitingStatus.verification, member.waiting.single().status)
    }

    @Test fun audioReportsDescribeActualCaptureAndListeningNotPendingUserChoices() {
        val call = CallState(phase = CallPhase.Connected, micRequested = true, micOn = true, listening = true)
        assertEquals(RoomAudioStatus(true, true), call.reportedAudio(true))
        assertEquals(RoomAudioStatus(false, true), call.reportedAudio(false))
        assertEquals(RoomAudioStatus(false, true), call.copy(micChanging = true).reportedAudio(true))
        assertEquals(RoomAudioStatus(false, true), call.copy(systemMuted = true).reportedAudio(true))
        assertEquals(RoomAudioStatus(true, false), call.copy(listening = false).reportedAudio(true))
        val held = call.interrupted()
        assertTrue(held.listening)
        assertEquals(RoomAudioStatus(false, false), held.reportedAudio(true))
        assertEquals(RoomAudioStatus(false, true), held.copy(held = false).reportedAudio(true))
        assertNull(call.copy(phase = CallPhase.Securing).reportedAudio(true))
    }

    @Test fun warningsOnlyOfferRetryForConfirmedAudibleMembers() {
        val peer = RoomMember(hexId(2), bob.account, bob.id, true, hexId(44))
        val member = MemberView(peer, RoomAuthor(bob.account, Friend(bob, "B"), peer.entry), null)
        val sample = ReceptionSample("r", 1234, setOf(peer.entry), emptyList(), setOf(peer.entry, "gone"))
        val state = CallState(phase = CallPhase.Connected, members = listOf(member), reception = sample)
        assertEquals(setOf(peer.entry), state.delayedAudio)
        val starting = state.copy(phase = CallPhase.Securing)
        assertEquals(setOf(peer.entry), starting.copy(audioStartDelayed = true).delayedAudio)
        for (quiet in listOf(starting, state.copy(held = true), state.copy(listening = false),
            state.copy(members = listOf(member.copy(author = null))), state.withMemberVolume(peer.entry, 0f))) {
            assertTrue(quiet.delayedAudio.isEmpty())
        }
    }

    @Test fun keepingAKeyTimelineDoesNotEnableSending() {
        val sample = Rotation(1, "initial_connection", 1, 1, 60_000, 1200, 2,
            null, null, 2, false, 0, 0, 1000, 4000)
        val gap = CallState(phase = CallPhase.Securing, keys = KeySchedule(sample, ScheduleMode.Previous),
            chatVisible = true, entryID = hexId(1), audience = RoomAudience(fixture.sid, hexId(3), hexId(4, 48)),
            chat = ChatState(draft = "编辑中"), micRequested = true)
        assertTrue(gap.switchingKeys)
        assertFalse(gap.showWarning)
        assertTrue(gap.canToggleMic)
        assertFalse(gap.live)
        assertFalse(gap.canSendChat)
        assertTrue(gap.canSelectFile && gap.canQueueTransfer)
        assertFalse(gap.canSendFile)
        for (blocked in listOf(gap.copy(audience = null), gap.copy(entryID = null), gap.copy(chatVisible = false),
            gap.copy(phase = CallPhase.Leaving))) {
            assertFalse(blocked.canSelectFile || blocked.canQueueTransfer || blocked.canSendFile)
        }
        assertEquals(AttachmentPolicy.Paused, gap.attachmentPolicy)
        for (interrupted in listOf(gap.copy(recoveringVoice = true), gap.copy(held = true),
            gap.copy(chatVisible = false), gap.copy(connectingMedia = true), gap.copy(keys = null))) {
            assertFalse(interrupted.switchingKeys)
            assertTrue(interrupted.showWarning)
            assertTrue(interrupted.canToggleMic)
        }
        assertTrue(gap.copy(phase = CallPhase.Connected, keys = null).canSendChat)
    }

    @Test fun volumeRestoresTheLastAudibleLevelAndRejectsInvalidSamples() {
        val original = CallState().withMemberVolume("a", 1.64f).withMemberVolume("b", 1.15f)
        val muted = original.withMemberVolume("a", original.toggledVolume("a"))
        assertEquals(0f, muted.volumes["a"])
        assertEquals(1.65f, muted.toggledVolume("a"))
        assertEquals(1.15f, muted.volumes["b"])
        assertSame(muted, muted.withMemberVolume("b", Float.NaN))
        assertEquals(2f, muted.withMemberVolume("a", 10f).volumes["a"])
        assertEquals(0.05f, muted.withMemberVolume("a", 0.025f).volumes["a"])
        assertEquals(1.05f, muted.withMemberVolume("a", 1.025f).volumes["a"])
    }

    @Test fun selectingDocumentsSurvivesAnOrdinaryCutoverButNeverMovesToANewRoster() {
        val audience = RoomAudience(fixture.sid, hexId(1), hexId(2, 48))
        val selection = AttachmentSelection(java.util.UUID.randomUUID(), audience)
        val choosing = CallState(selecting = selection, audience = audience)
        assertSame(choosing, choosing.reconcileSelection())
        assertSame(selection, choosing.copy(audience = null).reconcileSelection().selecting)
        val changed = choosing.copy(audience = audience.copy(roster = hexId(3, 48))).reconcileSelection()
        assertNull(changed.selecting)
        assertEquals("RECIPIENTS_CHANGED", changed.failure?.code)
        assertNull(changed.copy(audience = audience).reconcileSelection().selecting)
    }

    @Test fun selectionCanWaitForAPeerButPublicationRequiresACurrentAudience() {
        val me = MemberView(RoomMember(hexId(1), alice.account, alice.id, true, null), RoomAuthor(alice.account), null)
        val solo = CallState(phase = CallPhase.Connected, members = listOf(me),
            audience = RoomAudience(fixture.sid, hexId(10), hexId(22, 48)))
        assertTrue(solo.canSelectFile)
        assertFalse(solo.canSendFile)
        val pair = solo.copy(members = listOf(me, MemberView(RoomMember(hexId(2), bob.account, bob.id, true, null), null, null)))
        assertTrue(pair.canSendFile)
        val preparing = pair.copy(files = FilePanel(senderBusy = true))
        assertTrue(preparing.canSelectFile)
        assertFalse(preparing.canSendFile)
        val reviewed = preparing.copy(selecting = AttachmentSelection(java.util.UUID.randomUUID(), checkNotNull(pair.audience)))
        assertFalse(reviewed.canSelectFile || reviewed.canSendFile)
        assertTrue(reviewed.copy(files = FilePanel()).canSendFile)
        assertFalse(reviewed.copy(files = FilePanel(), chat = ChatState(pending = true)).canSendFile)
        for (blocked in listOf(pair.copy(maintenance = true), pair.copy(audience = null),
                pair.copy(chat = ChatState(pending = true)), pair.copy(phase = CallPhase.Securing))) {
            assertFalse(blocked.canSendFile)
        }
    }

    @Test fun holdingAudioPreservesPermittedDataButNeverBridgesACutover() {
        val local = MemberView(RoomMember(hexId(1), alice.account, alice.id, true, null), RoomAuthor(alice.account), null)
        val peer = MemberView(RoomMember(hexId(2), bob.account, bob.id, true, null), RoomAuthor(bob.account, Friend(bob, "B")), null)
        val connection = CallState(phase = CallPhase.Connected, entryID = local.person.entry, chatVisible = true,
            members = listOf(local, peer), audience = RoomAudience(fixture.sid, hexId(10), hexId(22, 48)),
            chat = ChatState(draft = "message"), micRequested = true, micOn = true)
        val held = connection.interrupted()
        assertTrue(held.canSwitchRooms && held.dataReady && held.canSendChat && held.canSelectFile && held.canSendFile)
        assertEquals(AttachmentPolicy.Normal, held.attachmentPolicy)
        assertFalse(held.live || held.canToggleMic || held.wantsMic)
        assertEquals(RoomAudioStatus(false, false), held.reportedAudio(capturing = true))
        val maintenance = held.copy(maintenance = true)
        assertTrue(maintenance.canSendChat)
        assertFalse(maintenance.canSendFile || maintenance.canSelectFile)
        val waiting = held.copy(phase = CallPhase.Securing)
        assertTrue(waiting.canSwitchRooms)
        assertFalse(waiting.copy(chatVisible = false).canSwitchRooms)
        assertFalse(waiting.copy(entryID = null).canSwitchRooms)
        assertFalse(held.copy(phase = CallPhase.Leaving).canSwitchRooms)
        for (pause in listOf(waiting, waiting.copy(held = false))) {
            assertTrue(pause.canSelectFile && pause.canQueueTransfer)
            assertFalse(pause.canSendFile || pause.dataReady || pause.canSendChat)
            assertEquals(AttachmentPolicy.Paused, pause.attachmentPolicy)
        }
        for (blocked in listOf(held.copy(audience = null), held.copy(phase = CallPhase.Leaving))) {
            assertFalse(blocked.dataReady || blocked.canSendChat || blocked.canSelectFile || blocked.canSendFile)
            assertEquals(AttachmentPolicy.Paused, blocked.attachmentPolicy)
        }
        val renewed = waiting.copy(phase = CallPhase.Connected)
        assertTrue(renewed.dataReady && renewed.canSendChat && renewed.canSendFile)
        assertFalse(renewed.live || renewed.wantsMic)
    }
}
