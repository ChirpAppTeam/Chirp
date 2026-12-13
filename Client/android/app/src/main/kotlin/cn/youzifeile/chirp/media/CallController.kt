package cn.youzifeile.chirp.media

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.telecom.CallEndpointCompat
import cn.youzifeile.chirp.data.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class CallPhase { Idle, Joining, Securing, Connected, Leaving }
internal data class MemberView(val person: RoomMember, val author: RoomAuthor?, val audio: RoomAudioStatus?)
internal data class CallState(
    val room: LobbyRoom? = null, val phase: CallPhase = CallPhase.Idle, val entryID: String? = null,
    val members: List<MemberView> = emptyList(), val waiting: List<WaitingRequest> = emptyList(),
    val targets: List<RoomVerification> = emptyList(), val mutedRequests: Set<String> = emptySet(),
    val retrying: String? = null, val keys: KeySchedule? = null, val audience: RoomAudience? = null,
    val recoveringVoice: Boolean = false, val preparingAllowed: Boolean = false,
    val speaking: Set<String> = emptySet(), val micOn: Boolean = false, val micRequested: Boolean = false,
    val micChanging: Boolean = false, val systemMuted: Boolean = false, val listening: Boolean = true, val held: Boolean = false,
    val microphoneRevision: Long = 0,
    val resumingAudio: Boolean = false,
    val routeChanging: Boolean = false, val endpoints: List<CallEndpointCompat> = emptyList(), val endpoint: CallEndpointCompat? = null,
    val admitted: Boolean = false, val chatVisible: Boolean = false, val connectingMedia: Boolean = false,
    val audioStartDelayed: Boolean = false,
    val chat: ChatState = ChatState(),
    val selectedFiles: List<Uri> = emptyList(), val selecting: AttachmentSelection? = null,
    val exportTarget: DocumentExport? = null, val exporting: Boolean = false,
    val files: FilePanel = FilePanel(), val cacheRevision: Long = 0, val maintenance: Boolean = false,
    val volumes: Map<String, Float> = emptyMap(), val lastAudibleVolumes: Map<String, Float> = emptyMap(),
    val reception: ReceptionSample? = null, val failure: ClientFailure? = null, val leftRoom: String? = null,
) {
    val canChangeOutput get() = entryID != null && phase != CallPhase.Leaving && !held && !routeChanging && !micChanging
    val canChangePreset get() = (phase == CallPhase.Idle || phase == CallPhase.Connected) &&
        !routeChanging && !micChanging && !resumingAudio
    val canChooseListening get() = entryID != null && phase != CallPhase.Leaving
    fun chooseListening(enabled: Boolean) =
        if (canChooseListening && listening != enabled) copy(listening = enabled) else this
    fun canChangeOutput(changingPreset: Boolean) = canChangeOutput && !changingPreset
    // AudioManager and Telecom can deliver their route callbacks in either order.
    // A known external device rules out a built-in shortcut. It can never be
    // converted to a Telecom endpoint by guessing its name or identifier.
    fun reportedEndpoint(observed: AudioDevice?): CallEndpointCompat? = endpoint?.takeUnless {
        observed?.builtInOutput == false &&
            (it.type == CallEndpointCompat.TYPE_SPEAKER || it.type == CallEndpointCompat.TYPE_EARPIECE)
    }

    fun alternateBuiltInOutput(observed: AudioDevice? = null): CallEndpointCompat? {
        val current = reportedEndpoint(observed) ?: return null
        if (endpoints.singleOrNull { it.identifier == current.identifier }?.type != current.type) return null
        val alternate = when (current.type) {
            CallEndpointCompat.TYPE_SPEAKER -> CallEndpointCompat.TYPE_EARPIECE
            CallEndpointCompat.TYPE_EARPIECE -> CallEndpointCompat.TYPE_SPEAKER
            else -> return null
        }
        return endpoints.singleOrNull { it.type == alternate && it.identifier != current.identifier }
            ?.takeIf { candidate -> endpoints.count { it.identifier == candidate.identifier } == 1 }
    }

    // An earlier gesture must not route a newly connected headset to the loudspeaker.
    // Only an explicit choice in the device picker may switch from an external route.
    fun resolveOutput(target: CallEndpointCompat, quickFrom: CallEndpointCompat?, observed: AudioDevice? = null): CallEndpointCompat? {
        if (quickFrom != null) {
            if (endpoint?.identifier != quickFrom.identifier || endpoint.type != quickFrom.type) return null
            val alternate = alternateBuiltInOutput(observed) ?: return null
            if (target.identifier != alternate.identifier || target.type != alternate.type) return null
        }
        return endpoints.singleOrNull { it.identifier == target.identifier }?.takeIf { it.type == target.type }
    }

    // Telecom may suspend both audio directions without revoking the current
    // group permit. A real cutover moves to Securing and suspends data too.
    val dataReady get() = phase == CallPhase.Connected && audience != null
    val live get() = phase == CallPhase.Connected && !held
    val canSwitchRooms get() = entryID != null &&
        (phase == CallPhase.Connected || phase == CallPhase.Securing && chatVisible)
    fun verificationEnded(target: RoomVerification) = entryID == target.localEntry &&
        phase != CallPhase.Idle && phase != CallPhase.Leaving && target !in targets

    // Drop the conversation immediately. Only an applicant who never reached
    // the live stage can return to that room's preview after withdrawal.
    fun leaving() = CallState(room = room, phase = CallPhase.Leaving, entryID = entryID, admitted = admitted,
        leftRoom = room?.id?.takeUnless { chatVisible })
    // A temporarily unavailable device still needs verification. Only targets
    // with a current authorization may be used to start or accept an exchange.
    val verificationCount get() = waiting.sumOf { request -> request.pairs.count { it.needsVerification } }
    val switchingKeys get() = chatVisible && phase == CallPhase.Securing && !connectingMedia &&
        !held && !recoveringVoice && keys?.previous == true
    val showWarning get() = !live && !switchingKeys
    val wantsMic get() = micRequested || micOn
    val canToggleMic get() = wantsMic ||
        (!held && !systemMuted && !micChanging && !routeChanging && (live || chatVisible && preparingAllowed))
    fun canOpenMicrophone(revision: Long) = revision == microphoneRevision && !wantsMic && canToggleMic
    val canSendChat get() = dataReady && chat.canSend
    val canExport get() = !exporting && exportTarget == null
    // An established conversation retains its audience during a same-roster
    // rekey. Local review and queuing can continue. Publication needs a permit.
    val canQueueTransfer get() = dataReady ||
        (chatVisible && entryID != null && phase == CallPhase.Securing && audience != null)
    val canSelectFile get() = canQueueTransfer && !maintenance && selecting == null
    val canSendFile get() = dataReady && !maintenance && !files.senderBusy && members.size > 1 && !chat.pending
    // During a key change there may briefly be no usable roster. Only a confirmed
    // different audience invalidates an in-flight picker or its reviewed files.
    fun reconcileSelection(): CallState {
        if (selecting == null || audience == null || audience == selecting.audience) return this
        return copy(selecting = null, selectedFiles = emptyList(), failure = failure ?: ClientFailure("RECIPIENTS_CHANGED"))
    }
    val diagnostics get() = reception?.tracks.orEmpty()
    fun interrupted() = copy(held = true, resumingAudio = false, micRequested = false, micOn = false,
        micChanging = false, microphoneRevision = microphoneRevision + 1,
        audioStartDelayed = false, speaking = emptySet(), reception = null)
    fun withSystemMute(muted: Boolean) = if (muted == systemMuted) this else copy(
        systemMuted = muted, micRequested = micRequested && !muted, micOn = micOn && !muted,
        microphoneRevision = if (muted) microphoneRevision + 1 else microphoneRevision)
    fun captureSilenced() = if (!wantsMic || held || systemMuted) this else copy(
        micRequested = false, micOn = false, micChanging = true, microphoneRevision = microphoneRevision + 1,
        failure = failure ?: ClientFailure(CAPTURE_SILENCED))
    fun reportedAudio(capturing: Boolean): RoomAudioStatus? {
        if (phase != CallPhase.Connected) return null
        return RoomAudioStatus(capturing && micOn && micRequested && !micChanging && !systemMuted && !held,
            listening && !held)
    }
    val delayedAudio get() = if (held || !listening || !live && !audioStartDelayed) emptySet() else
        reception?.delayed.orEmpty().filterTo(mutableSetOf()) { entry ->
            volumes[entry] != 0f && members.any { it.person.entry == entry && it.author?.friend != null }
        }
    val attachmentPolicy get() = when {
        !dataReady -> AttachmentPolicy.Paused
        diagnostics.any { it.subscribed && !it.muted && it.quality == "LOST" } -> AttachmentPolicy.Paused
        diagnostics.any { it.subscribed && !it.muted && (it.quality == "POOR" || (it.jitterMS ?: 0.0) >= 40) } -> AttachmentPolicy.Constrained
        else -> AttachmentPolicy.Normal
    }
}

internal fun RoomSwitch.stillInSource(call: CallState) =
    call.canSwitchRooms && call.entryID == source.entry && call.room?.id == source.room

internal fun CallState.withMemberVolume(identity: String, volume: Float): CallState {
    if (!volume.isFinite()) return this
    val level = (volume.coerceIn(0f, 2f) * 20).roundToInt() / 20f
    return copy(volumes = volumes + (identity to level), lastAudibleVolumes =
        if (level > 0f) lastAudibleVolumes + (identity to level) else lastAudibleVolumes)
}
internal fun CallState.toggledVolume(identity: String) =
    if ((volumes[identity] ?: 1f) == 0f) lastAudibleVolumes[identity] ?: 1f else 0f

// Loss of a waiting reservation does not identify the reason or imply a live call was interrupted.
internal fun ClientFailure.forRoomEntry(admitted: Boolean): ClientFailure =
    if (!admitted && code in setOf("GROUP_UNAVAILABLE", "GROUP_STATE_CHANGED", "DENIED")) ClientFailure("JOIN_ENDED") else this

internal fun ClientFailure.forMediaEntry(entered: Boolean): ClientFailure =
    if (!entered && code == "MEDIA_DISCONNECTED") ClientFailure("MEDIA_CONNECT_FAILED") else this

internal class JoinRequest(val group: GroupSession, val room: LobbyRoom) {
    val admission get() = group.place
    // Opaque, process-local identifier for explicit service and notification intents.
    val actionId = randomBytes(16).hex()
    var releasing = false
    var forSwitch = false
    var release: Deferred<Result<ReleasedPlace>>? = null
    var error: ClientFailure? = null
    var finished = false
    var recoveryNotice: Job? = null
    var audioNotice: Job? = null
    var resumeAudio: Job? = null
    var initialOutputPending = true
    val reception = CallReception()
    var expireSample: Job? = null
    val admitted = CompletableDeferred<Unit>()
    val completed = CompletableDeferred<Boolean>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
}

/** Main-dispatcher owner for one Telecom call. An entry stays claimed until media and withdrawal have both drained. */
internal class CallController(private val context: Context) {
    private val mutable = MutableStateFlow(CallState())
    val state = mutable.asStateFlow()
    private val current get() = state.value
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var reserving = false
    val audio = AudioControl(context, { reserving || request != null },
        changingAudio = { current.routeChanging || current.micChanging || current.held },
        presetBlocked = { reserving || !current.canChangePreset }) { code ->
        request?.let { fail(it, ClientFailure(code)) }
    }
    val cache = AttachmentCache(context.cacheDir)
    private var cues: RoomCues? = null
    private val diagnostics = CallDiagnostics()
    private var request: JoinRequest? = null
    private var presentationOwner: Gateway? = null
    private var service: CallService? = null
    private var work: Job? = null
    private var media: RoomMedia? = null
    private var chat: RoomChat? = null
    private var files: RoomAttachments? = null
    private var lastRound: String? = null
    val admission get() = request?.admission
    fun exiting(reservation: Job?) = RoomExit(reservation, request?.completed)
    val group get() = request?.takeUnless { it.releasing }?.group

    private fun stage(event: CallStage, failure: String? = null) =
        diagnostics.lifecycle(event, current, audio.settings.preset, failure)

    suspend fun join(api: Gateway, local: LocalDevice, check: Preflight,
                     destination: () -> LobbyRoom, trust: () -> RoomTrust): Admission? {
        verify(request == null && !reserving, "GROUP_STATE_CHANGED")
        reserving = true
        try {
            return reserveAndStart(api, local, check, destination, trust)
        } finally {
            reserving = false
            if (request == null) audio.resumeSettingsIfIdle()
        }
    }

    private suspend fun reserveAndStart(api: Gateway, local: LocalDevice, check: Preflight,
                                        destination: () -> LobbyRoom, trust: () -> RoomTrust): Admission? {
        audio.prepareForCall()
        val room = destination()
        verify(request == null && api.isOpen && check.room == room.id, "GROUP_STATE_CHANGED")
        val place = api.reserve(check)
        val next = try {
            verify(request == null && api.isOpen, "GROUP_STATE_CHANGED")
            JoinRequest(GroupSession(api, place, local, trust(), SystemClock::elapsedRealtime, lifetime), room)
        } catch (e: Throwable) {
            api.releaseReservation(place)
            throw e
        }
        presentationOwner = api
        request = next
        try {
            start(next, local)
        } catch (e: Exception) {
            // Once a request is owned here, finish() publishes the single
            // failure after cleanup, just as for an asynchronous service error.
            fail(next, e.clientFailure("CALL_SERVICE_UNAVAILABLE"))
            return null
        }
        return place.takeUnless { next.releasing }
    }
    private fun start(next: JoinRequest, local: LocalDevice) {
        val group = next.group
        val place = next.admission
        cues = RoomCues(next.scope, SystemClock::elapsedRealtime, RoomPresenceSounds(context))
        lastRound = null
        mutable.value = CallState(room = next.room, entryID = place.entry, phase = CallPhase.Joining)
        diagnostics.resetTransport()
        stage(CallStage.admissionAccepted)
        val transcript = RoomChat(RoomAuthor(local.account, entry = place.entry), place.room) { value ->
            if (request === next && !next.releasing) mutable.update { it.copy(chat = value) }
        }
        chat = transcript
        files = attachments(next, transcript)
        group.localAudio = {
            // Renewal can begin before the UI learns about a cutover. Do not
            // attach the previous round's capture state to the first permit.
            if (media?.connected != true || !group.permitted) null
            else current.reportedAudio(media?.micOn == true)
        }
        group.failed = { e -> fail(next, e.clientFailure("GROUP_UNAVAILABLE").forRoomEntry(next.admitted.isCompleted)) }
        group.changed = { synchronize(next) }
        group.received = { peer, file, bytes ->
            val sender = group.author(peer)
            if (file) {
                AttachmentDescriptor.open(bytes, group.audience ?: invalid(), place.room, peer.entry).use { descriptor ->
                    if (files?.receive(descriptor) == true) transcript.receive(sender, info = descriptor.info)
                }
            } else transcript.receive(sender, bytes.textUtf8())
            (if (file) LogEvent.receiveAttachment else LogEvent.receiveMessage).record()
        }
        group.start()
        stage(CallStage.groupStarted)
        verify(!next.releasing, "GROUP_UNAVAILABLE")
        context.startService(Intent(context, CallService::class.java).setIdentifier(next.actionId))
            ?: invalid("CALL_SERVICE_UNAVAILABLE")
        next.scope.launch {
            delay(12_000)
            if (request === next && service == null) fail(next, ClientFailure("CALL_SERVICE_UNAVAILABLE"))
        }
    }
    private fun attachments(call: JoinRequest, transcript: RoomChat) = RoomAttachments(
        cache, call.group, call.scope, transcript,
        policy = { current.attachmentPolicy }, publish = { panel ->
            if (request === call && !call.releasing) mutable.update { it.copy(files = panel) }
        }, failure = ::showError,
    )
    private fun synchronize(call: JoinRequest) {
        if (request !== call || call.releasing) return
        val g = call.group
        val active = g.activeMembers
        val permitted = g.permitted
        val connected = media?.connected == true
        val entered = current.chatVisible
        // Admission is sticky. The active key can disappear temporarily during
        // a rebuild, and the first playback permit may arrive after admission.
        val admitted = call.admitted.isCompleted || g.active != null
        val playback = EntryReadiness(entered, permitted, connected, current.held, current.listening,
            entered || !current.listening || (connected && permitted && media?.readyToListen() == true))
        val ready = playback.ready
        if (!playback.awaitingAudio) {
            call.audioNotice?.cancel()
            call.audioNotice = null
        } else if (call.audioNotice == null) {
            call.audioNotice = call.scope.launch {
                delay(8_000)
                if (request === call && !call.releasing && !current.chatVisible && current.listening &&
                    !current.held && g.permitted && media?.connected == true) {
                    if (media?.readyToListen() == true) synchronize(call)
                    else mutable.update { it.copy(audioStartDelayed = true) }
                }
            }
        }
        val reports = g.memberAudio
        val members = g.members.map { m -> MemberView(m, if (m in active) g.author(m) else null, reports[m.entry]) }
        val ids = members.map { it.person.entry }.toSet()
        val requests = g.requests
        val muted = current.mutedRequests.intersect(g.reservations)
        val changedRound = lastRound != g.active
        if (changedRound) {
            lastRound = g.active
            if (lastRound != null) { diagnostics.keyRevision++; stage(CallStage.keysInstalled) }
        }
        // A removal forces a fresh manual mic decision. Keep the request for a routine rotation or an addition.
        val preparingAllowed = connected && g.canPrepareMic
        val clear = current.micRequested && !preparingAllowed
        if (clear) service?.demoteMicrophone()
        val sample = call.reception.current(g.active?.takeIf { permitted && !g.awaitingSwitch && current.listening && !current.held },
            SystemClock.elapsedRealtime())
        val waiting = current.chatVisible && connected && !current.held && g.waitingForPermit
        if (!waiting) {
            call.recoveryNotice?.cancel()
            call.recoveryNotice = null
        } else if (call.recoveryNotice == null) {
            call.recoveryNotice = call.scope.launch {
                // A single missing permit sample is expected at an ordinary cutover.
                delay(1_000)
                if (request === call && !call.releasing && !current.held && g.waitingForPermit) {
                    mutable.update { it.copy(recoveringVoice = true, keys = null) }
                }
            }
        }
        val recovering = waiting && current.recoveringVoice
        val keys = g.keySchedule(ready || waiting && !recovering)
        mutable.update { s ->
            s.copy(phase = if (ready) CallPhase.Connected else CallPhase.Securing, members = members,
                targets = g.targets, waiting = requests, mutedRequests = muted, retrying = g.retryingRequest,
                keys = keys, recoveringVoice = recovering, preparingAllowed = preparingAllowed,
                microphoneRevision = if (s.preparingAllowed && !preparingAllowed) s.microphoneRevision + 1 else s.microphoneRevision,
                audience = g.audience, micRequested = s.micRequested && !clear,
                micOn = s.micOn && permitted && !clear, micChanging = s.micChanging && !clear,
                volumes = s.volumes.filterKeys { it in ids }, lastAudibleVolumes = s.lastAudibleVolumes.filterKeys { it in ids },
                admitted = admitted, chatVisible = entered || ready,
                connectingMedia = admitted && (!connected || !entered && !ready),
                audioStartDelayed = playback.awaitingAudio && s.audioStartDelayed, reception = sample,
                speaking = if (ready && !changedRound && !s.held) s.speaking.intersect(ids) else emptySet()).reconcileSelection()
        }
        if (ready && !entered) stage(CallStage.activated)
        // The ordered admission can start signaling in parallel with the first permit.
        // EntryReadiness and the native voice gate still require a current grant.
        if (g.active != null && call.admitted.complete(Unit)) LogEvent.join.record()
        cues?.update(g.place.entry, if (ready) active.mapTo(mutableSetOf()) { it.entry } else null,
            current.chatVisible, current.listening && !current.held, g.reservations, requests, muted)
        updateMedia()
    }
    private fun updateMedia() {
        val call = request ?: return
        if (call.releasing) return
        val s = current
        try {
            media?.update(s.micRequested, s.listening, s.held, s.systemMuted, s.volumes)
            files?.update(s.maintenance)
        } catch (e: Exception) { fail(call, e.clientFailure("AUDIO_ENCRYPTION_FAILED")) }
    }

    fun entryForAction(id: String?): String? = request?.takeIf { !it.releasing && it.actionId == id }?.admission?.entry

    fun claim(owner: CallService, actionId: String?): JoinRequest? {
        val call = request ?: return null
        if (service != null || entryForAction(actionId) == null) return null
        service = owner
        return call
    }
    fun bind(job: Job) { work = job }

    suspend fun run(join: JoinRequest, audioMonitor: RoomAudioMonitor): Nothing {
        join.admitted.await()
        currentCoroutineContext().ensureActive()
        verify(join === request && !join.releasing)
        try {
            runMedia(join, audioMonitor)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = if (e is TimeoutCancellationException) ClientFailure("MEDIA_CONNECT_FAILED")
                else e.clientFailure("MEDIA_CONNECT_FAILED").forMediaEntry(current.chatVisible)
            throw ChirpException(failure.code)
        }
    }

    private suspend fun runMedia(join: JoinRequest, audioMonitor: RoomAudioMonitor): Nothing {
        stage(CallStage.mediaConnectStarted)
        diagnostics.transport++
        val active = RoomMedia(context, join.group, join.scope, audio, audioMonitor,
            fault = { code -> fail(join, ClientFailure(code).forMediaEntry(current.chatVisible)) },
            microphoneChanged = { on, error ->
                // A hold or system mute clears the UI synchronously, before the capture stop callback.
                if (request === join && !on) service?.demoteMicrophone()
                if (request === join && !join.releasing &&
                    (current.micChanging || current.micOn != on || current.micRequested != on || error != null)) {
                    mutable.update { it.copy(micOn = on, micChanging = false, micRequested = on && it.micRequested,
                        failure = error?.let(::ClientFailure) ?: it.failure) }
                    if (on || error != null) stage(CallStage.microphoneChanged, error)
                }
            },
            speakers = { active ->
                if (request === join && !join.releasing && current.speaking != active) mutable.update { it.copy(speaking = active) }
            },
            audioReady = { if (!current.chatVisible) synchronize(join) },
            diagnostics = { sample, epoch -> receiveSample(join, sample, epoch) })
        media = active
        try {
            withTimeout(30_000) { active.connect() }
            stage(CallStage.mediaConnected)
            synchronize(join)
            awaitCancellation()
        } finally {
            active.retire()
            if (media === active) media = null
            active.close()
        }
    }

    private fun receiveSample(call: JoinRequest, sample: ReceptionSample, epoch: Long) {
        if (request !== call || call.releasing || !current.listening || current.held ||
            !call.group.permitted || call.group.awaitingSwitch) return
        val now = SystemClock.elapsedRealtime()
        val received = call.reception.record(sample, call.group.active, now) ?: return
        if (!current.chatVisible && received.tracks.any { it.awaitingAudio && it.subscriptionFailed }) {
            fail(call, ClientFailure("MEDIA_CONNECT_FAILED"))
            return
        }
        mutable.update { it.copy(reception = received) }
        val remaining = call.group.lease?.let { (it - now).coerceAtLeast(0) }
        diagnostics.sample(current, audio.settings.preset, remaining, received.tracks, epoch)
        files?.update(current.maintenance)
        if (call.expireSample?.isActive == true) return
        call.expireSample = call.scope.launch {
            while (request === call && !call.releasing) {
                val latest = current.reception ?: return@launch
                val left = latest.at + ReceptionSample.LIFETIME - SystemClock.elapsedRealtime()
                if (left > 0) delay(left)
                if (call.reception.current(call.group.active, SystemClock.elapsedRealtime()) == null) {
                    mutable.update { it.copy(reception = null) }
                    files?.update(current.maintenance)
                    return@launch
                }
            }
        }
    }

    private fun beginRelease(call: JoinRequest) {
        if (call.releasing) return
        call.releasing = true
        stage(CallStage.leaving)
        LogEvent.leave.record()
        mutable.value = current.leaving()
        cues?.silence()
        cues = null
        media?.retire()
        service?.retireNotification(call.admission.entry)
        files?.close()
        files = null
        chat?.clear()
        chat = null
        call.scope.cancel()
        call.release = lifetime.async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { call.group.withdraw() }
        }
    }
    private fun fail(call: JoinRequest, error: ClientFailure) {
        if (request !== call || call.releasing) return
        call.error = error
        leave()
    }

    fun leave() {
        val call = request ?: return
        if (call.releasing) return
        beginRelease(call)
        work?.cancel() ?: finish(call, null)
    }
    fun leaveEntry(id: String?) { if (id != null && admission?.entry == id) leave() }

    fun endSession(api: Gateway) {
        if (presentationOwner !== api) return
        presentationOwner = null
        leave()
        // Do not project an old room, its release error or a pending return
        // into the next sign-in. The release itself must still complete.
        mutable.value = if (request == null) CallState() else CallState(phase = CallPhase.Leaving)
    }

    suspend fun leaveAndWait(expected: Admission? = null): Boolean {
        val call = request
        if (expected != null) verify(call?.admission == expected && !call.releasing, "GROUP_STATE_CHANGED")
        if (call == null) return true
        if (expected != null) call.forSwitch = true
        leave()
        return call.completed.await()
    }
    fun finish(join: JoinRequest, error: ClientFailure?) {
        if (request !== join || join.finished) return
        join.finished = true
        beginRelease(join)
        lifetime.launch {
            val receipt = checkNotNull(join.release).await()
            val failure = join.error ?: error ?: when {
                receipt.isSuccess -> null
                join.forSwitch -> ClientFailure("LEAVE_FAILED")
                !join.admitted.isCompleted -> ClientFailure("RESERVATION_RELEASE_UNKNOWN")
                else -> ClientFailure("ROOM_RELEASE_UNKNOWN")
            }
            stage(if (failure == null) CallStage.cleanedUp else CallStage.failed, failure?.code)
            request = null
            service = null
            work = null
            mutable.value = if (presentationOwner === join.group.api)
                CallState(failure = failure, leftRoom = current.leftRoom) else CallState()
            join.completed.complete(failure == null)
            audio.resumeSettingsIfIdle()
        }
    }

    fun showError(code: String) { mutable.update { it.copy(failure = ClientFailure(code)) } }
    fun clearError() { mutable.update { it.copy(failure = null) } }

    fun microphone(entry: String, enabled: Boolean, revision: Long = current.microphoneRevision) {
        if (entry != current.entryID || group == null) return
        if (enabled) {
            if (!current.canOpenMicrophone(revision) || audio.state.value.changingPreset || media?.connected != true ||
                group?.canPrepareMic != true) return
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                return showError("MICROPHONE_PERMISSION")
            try { (service ?: invalid("CALL_SERVICE_UNAVAILABLE")).promoteMicrophone() }
            catch (_: Exception) { return showError("MICROPHONE_UNAVAILABLE") }
        } else if (!current.micRequested && !current.micOn) return
        mutable.update { it.copy(micRequested = enabled, micOn = false, micChanging = true, microphoneRevision = it.microphoneRevision + 1) }
        stage(CallStage.microphoneRequested)
        updateMedia()
    }
    fun setSystemMute(value: Boolean) {
        if (group == null || current.systemMuted == value) return
        mutable.update { it.withSystemMute(value) }
        updateMedia()
        stage(CallStage.microphoneChanged)
    }
    fun captureSilenced(call: JoinRequest) {
        if (request !== call || call.releasing) return
        val next = current.captureSilenced()
        if (next === current) return
        mutable.value = next
        // Close the native transmit gate before releasing microphone foreground
        // status. Playback still follows the user's separate listening choice.
        updateMedia()
        service?.demoteMicrophone()
        stage(CallStage.microphoneChanged, CAPTURE_SILENCED)
    }
    fun listen(value: Boolean) {
        val call = request ?: return
        if (call.releasing || group == null) return
        // A hold silences the actual track, not the preference for manual resume.
        val next = current.chooseListening(value)
        if (next === current) return
        mutable.value = next
        synchronize(call)
        stage(CallStage.listeningChanged)
    }
    fun interruptAudio(call: JoinRequest, cause: String? = null) {
        if (request !== call || call.releasing || current.held && !current.resumingAudio) return
        call.resumeAudio?.cancel()
        call.resumeAudio = null
        mutable.update { it.interrupted() }
        synchronize(call)
        service?.demoteMicrophone()
        stage(CallStage.audioInterrupted, cause)
    }
    fun resume() {
        val call = request ?: return
        val owner = service ?: return
        if (!current.held || call.releasing || current.resumingAudio) return
        mutable.update { it.copy(resumingAudio = true) }
        val entry = call.admission.entry
        val job = call.scope.launch(start = CoroutineStart.LAZY) {
            val accepted = try {
                withTimeoutOrNull(6_000) {
                    if (!owner.acquireAudio(entry)) return@withTimeoutOrNull false
                    media?.restoreOutput()
                    owner.audioAvailable(entry)
                } == true
            } catch (e: Exception) {
                ensureActive()
                false
            }
            ensureActive()
            if (request !== call || call.releasing || owner !== service) return@launch
            mutable.update { it.copy(held = !accepted, resumingAudio = false) }
            if (!accepted) return@launch showError("AUDIO_RESUME_DECLINED")
            // Re-read the current roster, lease, round and user listening preference after the system await.
            synchronize(call)
            stage(CallStage.audioResumed)
        }
        call.resumeAudio = job
        job.start()
    }
    fun setVolume(entry: String, value: Float) {
        if (current.members.none { it.person.entry == entry && it.author?.own == false }) return
        mutable.update { it.withMemberVolume(entry, value) }
        updateMedia()
        stage(CallStage.memberVolumeChanged)
    }
    fun route(endpoint: CallEndpointCompat, quickFrom: CallEndpointCompat? = null) {
        val state = current
        if (!state.canChangeOutput(audio.state.value.changingPreset)) return
        val observed = if (quickFrom != null) audio.currentCallOutput() else null
        val destination = state.resolveOutput(endpoint, quickFrom, observed) ?: return
        request?.initialOutputPending = false
        service?.route(destination)
    }
    private fun applyInitialOutput() {
        val call = request?.takeIf { it.initialOutputPending && !it.releasing } ?: return
        val selected = current.endpoint ?: return
        val available = current.endpoints
        if (available.none { it.identifier == selected.identifier }) return
        call.initialOutputPending = false
        if (!current.canChangeOutput(audio.state.value.changingPreset)) return
        val type = audio.state.value.initialEndpoint(selected.type, available.map { it.type }) ?: return
        if (current.reportedEndpoint(audio.currentCallOutput()) == null) return
        available.singleOrNull { it.type == type }?.let(::route)
    }
    fun setEndpoints(values: List<CallEndpointCompat>) {
        if (group == null) return
        mutable.update { it.copy(endpoints = values) }
        applyInitialOutput()
    }
    fun setEndpoint(value: CallEndpointCompat) {
        if (group == null) return
        if (current.endpoint != null && current.endpoint?.identifier != value.identifier) cues?.outputChanged()
        mutable.update { it.copy(endpoint = value) }
        applyInitialOutput()
        stage(CallStage.audioRouteChanged)
    }
    fun setRouteChanging(entryID: String, changing: Boolean) {
        if (current.entryID == entryID && group != null) mutable.update { it.copy(routeChanging = changing) }
    }
    fun retryReception(member: String? = null) {
        val call = request ?: return
        val g = group ?: return
        if (!g.permitted || call.reception.current(g.active, SystemClock.elapsedRealtime()) == null) return
        val targets = current.delayedAudio.filterTo(mutableSetOf()) { id ->
            (member == null || member == id) && g.activeMembers.any { it.entry == id }
        }
        if (targets.isEmpty()) return
        call.reception.retrying(targets)
        mutable.update { it.copy(reception = call.reception.current(g.active, SystemClock.elapsedRealtime())) }
        stage(CallStage.decryptionRecovery)
        try { targets.forEach { media?.retryReception(it) } }
        catch (e: Exception) { fail(call, e.clientFailure("AUDIO_ENCRYPTION_FAILED")) }
    }
    fun setRoomInfo(rooms: List<LobbyRoom>, maintenance: Boolean) {
        if (group == null) return
        if (maintenance && current.selecting != null) {
            discardSelection()
            showError("MAINTENANCE")
        }
        mutable.update { s -> s.copy(room = rooms.firstOrNull { it.id == s.room?.id } ?: s.room, maintenance = maintenance) }
        files?.update(maintenance)
    }
    fun muteRequest(id: String, muted: Boolean) {
        if (current.entryID == id || current.waiting.none { it.id == id && it.status == WaitingStatus.verification }) return
        mutable.update { it.copy(mutedRequests = if (muted) it.mutedRequests + id else it.mutedRequests - id) }
        request?.let(::synchronize)
    }
    fun edit(entry: String, text: String) {
        if (entry == current.entryID && current.chatVisible) chat?.edit(text, current.audience)
    }
    fun restore(id: String) { chat?.restore(id) }
    fun markRead(last: String) { chat?.markRead(last) }
    fun sendDraft(entry: String, to: RoomAudience, text: String, reviewed: Boolean = false) {
        val call = request ?: return
        val transcript = chat ?: return
        if (entry != call.admission.entry || !current.canSendChat || !call.group.permitted || text != current.chat.draft) return
        if (to != current.audience || current.chat.draftFor != to && !reviewed)
            return showError("RECIPIENTS_CHANGED")
        val message = transcript.start(audience = to)
        call.scope.launch {
            var sent = false
            try {
                message.text.utf8().using { bytes -> LogEvent.sendMessage.measure { call.group.send(to, bytes) } }
                sent = true
            } catch (e: Exception) {
                ensureActive()
                showError(e.clientFailure("CHAT_FAILED").code)
            } finally { transcript.finish(message, sent) }
        }
    }
    fun selectFiles(): AttachmentSelection {
        verify(current.canSelectFile, "CHAT_NOT_READY")
        val choice = files?.selection() ?: invalid("CHAT_NOT_READY")
        mutable.update { it.copy(selecting = choice, selectedFiles = emptyList()) }
        return choice
    }
    private inline fun transfer(action: (RoomAttachments) -> Unit) {
        try { action(files ?: invalid("ATTACHMENT_CLEARED")) }
        catch (e: Exception) { showError(e.clientFailure("ATTACHMENT_FAILED").code) }
    }
    fun discardSelection() { mutable.update { it.copy(selecting = null, selectedFiles = emptyList()) } }
    fun picked(id: String?, uris: List<Uri>) {
        val selection = current.selecting ?: return
        if (selection.id != id || current.selectedFiles.isNotEmpty()) return
        if (uris.isEmpty()) return discardSelection()
        if (current.maintenance || uris.size > 16 ||
            uris.any { it.scheme != "content" }) {
            discardSelection()
            return showError(if (current.maintenance) "MAINTENANCE" else "ATTACHMENT_LIMIT")
        }
        mutable.update { it.copy(selectedFiles = uris.distinct()).reconcileSelection() }
    }
    fun sendFiles(selection: AttachmentSelection, reviewed: List<SelectedDocument>) = transfer {
        val uris = current.selectedFiles
        verify(current.selecting == selection && uris.isNotEmpty() && reviewed.map { it.uri } == uris, "RECIPIENTS_CHANGED")
        verify(current.canSendFile, "CHAT_NOT_READY")
        verify(current.files.canFit(reviewed.map { doc -> doc.size }), "ATTACHMENT_CACHE_FULL")
        it.send(reviewed.map(context.contentResolver::attachment), selection)
        discardSelection()
    }
    fun cancelUpload(id: String) = transfer { it.cancelUpload(id) }
    fun cancelPreparation() = transfer { it.cancelPreparation() }
    fun pause(id: String) = transfer { it.pause(id) }
    fun retry(id: String) = transfer {
        verify(current.canQueueTransfer && (current.dataReady || current.files.items[id]?.pendingReceipt == false), "CHAT_NOT_READY")
        it.retry(id)
    }
    suspend fun inspectDelivery(info: AttachmentInfo) { files?.inspectDelivery(info) }
    suspend fun ensureDownloaded(info: AttachmentInfo): Boolean {
        if (!current.canQueueTransfer) return false
        val holder = files ?: return false
        return try {
            holder.ensureDownloaded(info) && files === holder && current.dataReady && group?.permitted == true &&
                current.files.items[info.id]?.let { it.info == info && it.cached } == true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (files === holder) showError(e.clientFailure("ATTACHMENT_TRANSFER_FAILED").code)
            false
        }
    }
    suspend fun image(info: AttachmentInfo, thumbnail: Boolean): Bitmap {
        val holder = files ?: invalid("ATTACHMENT_CLEARED")
        return if (thumbnail) holder.image(info, true)
        else LogEvent.previewAttachment.measure { holder.image(info, false) }
    }
    fun prepareExport(info: AttachmentInfo) {
        if (current.canExport) files?.clearSavedCopyNotice(info)
    }
    fun beginExport(info: AttachmentInfo): String {
        verify(current.canExport, "ATTACHMENT_CLEARED")
        val target = DocumentExport(info)
        (files ?: invalid("ATTACHMENT_CLEARED")).beginExport(info, target.id)
        mutable.update { it.copy(exportTarget = target) }
        return target.id
    }
    fun export(id: String?, destination: Uri?, saved: () -> Unit) {
        val target = current.exportTarget?.takeIf { it.id == id } ?: return
        val holder = files ?: return
        val call = request ?: return
        mutable.update { it.copy(exportTarget = null, exporting = destination != null) }
        if (destination == null) {
            holder.finishExport(target.info, target.id, succeeded = false)
            return
        }
        call.scope.launch {
            var succeeded = false
            try {
                LogEvent.exportAttachment.measure { holder.export(context.contentResolver, target.info, destination) }
                ensureActive()
                succeeded = true
            } catch (e: CancellationException) {
                // The attachment lease can be retired while the call itself continues.
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (files === holder) showError(e.clientFailure("ATTACHMENT_CACHE_FAILED").code)
            } finally {
                if (files === holder) {
                    val completed = holder.finishExport(target.info, target.id, succeeded)
                    mutable.update { it.copy(exporting = false) }
                    if (completed) saved()
                }
            }
        }
    }
    suspend fun clearCache() = LogEvent.clearAttachmentCache.measure {
        val call = request
        val transcript = chat
        if (call == null || transcript == null) {
            return@measure cache.clearIdle()
        }
        files?.release(cancelTransfers = true)
        mutable.update { it.copy(files = FilePanel(), selecting = null, selectedFiles = emptyList(),
            exportTarget = null, exporting = false, cacheRevision = it.cacheRevision + 1) }
        files = attachments(call, transcript)
        files?.update(current.maintenance)
        cache.clearIdle()
    }
}
