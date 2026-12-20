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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update

internal enum class CallPhase { Idle, Joining, Securing, Connected, Leaving }
internal data class MemberView(val person: RoomMember, val author: RoomAuthor, val audio: RoomAudioStatus?) {
    init {
        require(author.entry == person.entry && author.account == person.account && author.device == person.device &&
            (if (author.confirmed) person.admitted else audio == null))
    }
}
internal data class CallState(
    val room: LobbyRoom? = null, val phase: CallPhase = CallPhase.Idle, val entryID: String? = null,
    val members: List<MemberView> = emptyList(), val waiting: List<WaitingRequest> = emptyList(),
    val retrying: String? = null, val keys: KeySchedule? = null, val audience: RoomAudience? = null,
    val recoveringVoice: Boolean = false,
    val speaking: Set<String> = emptySet(), val micOn: Boolean = false, val micRequested: Boolean = false,
    val micChanging: Boolean = false, val systemMuted: Boolean = false, val listening: Boolean = true, val held: Boolean = false,
    val microphoneRevision: Long = 0,
    val permission: CallMicrophone.Permission? = null,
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
    val security: RoomSecurity = RoomSecurity.Connecting,
    val verificationTargets: List<RoomVerification> = emptyList(),
    // Display expiry only. All send and receive paths still check the group itself.
    val permitUntil: Long? = null,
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
    // group permit. A gap in permission moves to Securing and suspends data too.
    val dataReady get() = phase == CallPhase.Connected && audience != null
    val live get() = phase == CallPhase.Connected && !held
    val canSwitchRooms get() = entryID != null &&
        (phase == CallPhase.Connected || phase == CallPhase.Securing && chatVisible)
    // Drop the conversation immediately. Only an applicant who never reached
    // the live stage can return to that room's preview after withdrawal.
    fun leaving() = CallState(room = room, phase = CallPhase.Leaving, entryID = entryID, admitted = admitted,
        leftRoom = room?.id?.takeUnless { chatVisible })
    val switchingKeys get() = chatVisible && phase == CallPhase.Securing && !connectingMedia &&
        !held && !recoveringVoice && keys?.previous == true
    val showWarning get() = !live && !switchingKeys
    val highlightReturn get() = admitted && security.level == SecurityLevel.Limited
    fun encryptedHere(now: Long) = admitted && live && dataReady && !recoveringVoice && !connectingMedia &&
        security.level != SecurityLevel.Unsafe && now < (permitUntil ?: 0L)
    val wantsMic get() = micRequested || micOn
    val canToggleMic get() = wantsMic ||
        (live && !systemMuted && !micChanging && !routeChanging)
    fun canOpenMicrophone(revision: Long) = revision == microphoneRevision && !wantsMic && canToggleMic
    // Never present a partial review as a smaller audience or a solo room.
    val recipients: List<RoomAuthor>? get() {
        if (audience == null || entryID == null || members.any { !it.author.confirmed } ||
            members.singleOrNull { it.author.own }?.person?.entry != entryID) return null
        return members.filter { it.author.remote }.map { it.author }
    }
    fun currentRemote(owner: String?, author: RoomAuthor) = owner != null && owner == entryID && author.remote &&
        members.any { it.author.remote && it.author.sameDevice(author) }
    val canSendChat get() = dataReady && recipients != null && chat.canSend
    val canExport get() = !exporting && exportTarget == null
    // An established conversation retains its audience during a same-roster
    // rekey. Local review and queuing can continue. Publication needs a permit.
    val canQueueTransfer get() = dataReady ||
        (chatVisible && entryID != null && phase == CallPhase.Securing && audience != null)
    val canSelectFile get() = canQueueTransfer && recipients != null && !maintenance && selecting == null
    val canSendFile get() = dataReady && !maintenance && !files.senderBusy && !recipients.isNullOrEmpty() &&
        !chat.pending && (selecting == null || selecting.entry == entryID && selecting.audience == audience)
    // During a key change there may briefly be no usable roster. Only a confirmed
    // different audience invalidates an in-flight picker or its reviewed files.
    fun reconcileSelection(): CallState {
        if (selecting == null || !maintenance && entryID == selecting.entry &&
            (audience == null || audience == selecting.audience)) return this
        return discardSelection(selecting.id, if (maintenance) "MAINTENANCE" else "RECIPIENTS_CHANGED")
    }
    fun discardSelection(id: String?, error: String? = null): CallState {
        if (id == null || selecting?.id != id) return this
        return copy(selecting = null, selectedFiles = emptyList(), failure = failure ?: error?.let(::ClientFailure))
    }
    fun picked(id: String?, uris: List<Uri>, live: RoomAudience?): CallState {
        if (selecting == null || selecting.id != id || selectedFiles.isNotEmpty()) return this
        if (uris.isEmpty()) return discardSelection(id)
        if (maintenance) return discardSelection(id, "MAINTENANCE")
        if (!canQueueTransfer || entryID != selecting.entry || audience != selecting.audience || live != audience)
            return discardSelection(id, "RECIPIENTS_CHANGED")
        if (uris.size > 16 || uris.any { it.scheme != "content" || it.authority.isNullOrBlank() })
            return discardSelection(id, "ATTACHMENT_LIMIT")
        return copy(selectedFiles = uris.distinct())
    }
    val diagnostics get() = reception?.tracks.orEmpty()
    fun interrupted() = copy(held = true, resumingAudio = false, micRequested = false, micOn = false,
        micChanging = false, microphoneRevision = microphoneRevision + 1, permission = null,
        audioStartDelayed = false, speaking = emptySet(), reception = null)
    fun withSystemMute(muted: Boolean) = if (muted == systemMuted) this else copy(
        systemMuted = muted, micRequested = micRequested && !muted, micOn = micOn && !muted,
        permission = permission.takeUnless { muted }, micChanging = micChanging && !muted,
        microphoneRevision = if (muted) microphoneRevision + 1 else microphoneRevision)
    fun captureSilenced() = if (!wantsMic || held || systemMuted) this else copy(
        micRequested = false, micOn = false, micChanging = true, microphoneRevision = microphoneRevision + 1, permission = null,
        failure = failure ?: ClientFailure(CAPTURE_SILENCED))
    fun reportedAudio(capturing: Boolean, handingOff: Boolean = false): RoomAudioStatus? {
        if (phase != CallPhase.Connected) return null
        return RoomAudioStatus.confirmed(listening && !held, off = held || systemMuted || !micRequested,
            on = micOn && !micChanging && !routeChanging, capturing = capturing, handingOff = handingOff)
    }
    val delayedAudio get() = if (held || !listening || !live && !audioStartDelayed) emptySet() else
        reception?.delayed.orEmpty().filterTo(mutableSetOf()) { entry ->
            volumes[entry] != 0f && members.any { it.person.entry == entry && it.author.remote }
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
    if (!volume.isFinite() || members.none { it.author.remote && it.author.entry == identity }) return this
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

internal class JoinRequest(val group: GroupSession, val room: LobbyRoom, val previous: Admission?,
                           val microphone: CallMicrophone) {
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
    var muteKnown = false
    val reception = CallReception()
    var expireSample: Job? = null
    val admitted = CompletableDeferred<Unit>()
    val completed = CompletableDeferred<Boolean>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
}

/** Main-dispatcher owner for one Telecom call. An entry stays claimed until media and withdrawal have both drained. */
internal class CallController(private val context: Context, settings: LocalSettings) {
    private val mutable = MutableStateFlow(CallState())
    val state = mutable.asStateFlow()
    private val current get() = state.value
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var reserving = false
    private var foreground = false
    private var pending: CallMicrophone? = null
    private var permissionDenied = false
    private val protection = MicrophoneProtection(context, ::protect)
    val audio = AudioControl(context, { reserving || request != null },
        inputChanged = ::protect,
        changingAudio = { current.routeChanging || current.micChanging || current.held },
        presetBlocked = { reserving || !current.canChangePreset }) { code ->
        request?.let { fail(it, ClientFailure(code)) }
    }
    val cache = AttachmentCache(context.cacheDir)
    private val sounds = RoomPresenceSounds(context) { audio.state.value.playbackVolume }
    private val prepared = lifetime.async { sounds.prepare() }
    private val membership = MutableStateFlow(true)
    val membershipSounds = membership.asStateFlow()
    private val inputVolumeSaves = Channel<Int>(Channel.CONFLATED)
    private val playbackVolumeSaves = Channel<Int>(Channel.CONFLATED)
    private var inputVolumeEdited = false
    private var playbackVolumeEdited = false
    private var cues: RoomCues? = null
    init {
        lifetime.launch {
            settings.membershipSounds.catch { audio.reportError("SETTINGS_FAILED") }.collect {
                membership.value = it
                cues?.membership(it)
            }
        }
        lifetime.launch {
            try {
                val (input, playback) = settings.audioVolumes()
                if (!inputVolumeEdited) audio.setInputVolume(input)
                if (!playbackVolumeEdited) {
                    audio.setPlaybackVolume(playback)
                    if (playback == 0) cues?.silence(CueResult.Muted)
                    updateMedia()
                }
            } catch (e: Exception) {
                ensureActive()
                audio.reportError("SETTINGS_FAILED")
            }
            launch {
                for (value in inputVolumeSaves) {
                    try { settings.saveInputVolume(value) }
                    catch (e: Exception) { ensureActive(); audio.reportError("SETTINGS_FAILED") }
                }
            }
            launch {
                for (value in playbackVolumeSaves) {
                    try { settings.savePlaybackVolume(value) }
                    catch (e: Exception) { ensureActive(); audio.reportError("SETTINGS_FAILED") }
                }
            }
        }
    }

    fun setInputVolume(value: Int) {
        val next = audioVolumePercent(value)
        inputVolumeEdited = true
        audio.setInputVolume(next)
        inputVolumeSaves.trySend(next)
    }

    fun setPlaybackVolume(value: Int) {
        val next = audioVolumePercent(value)
        playbackVolumeEdited = true
        audio.setPlaybackVolume(next)
        if (next == 0) cues?.silence(CueResult.Muted)
        updateMedia()
        playbackVolumeSaves.trySend(next)
    }
    private val diagnostics = CallDiagnostics()
    private var request: JoinRequest? = null
    private var presentationOwner: Gateway? = null
    private var service: CallService? = null
    private var work: Job? = null
    private var media: RoomMedia? = null
    private var chat: RoomChat? = null
    private var files: RoomAttachments? = null
    private var lastRound: String? = null
    private var lastReport: RoomAudioStatus? = null
    val admission get() = request?.admission
    fun exiting(reservation: Job?) = RoomExit(reservation, request?.completed)
    val group get() = request?.takeUnless { it.releasing }?.group

    private fun stage(event: CallStage, failure: String? = null) =
        diagnostics.lifecycle(event, current, audio.settings.preset, failure)

    private fun granted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    fun expect(choice: CallMicrophone) {
        pending?.stop()
        pending = choice
        choice.checkAccess(granted())
        if (!foreground || !protection.safe || current.held || current.systemMuted) choice.stop()
    }

    fun forget(choice: CallMicrophone) {
        if (pending !== choice) return
        pending = null
        choice.stop()
    }

    suspend fun join(api: Gateway, local: LocalDevice, check: Preflight,
                     destination: () -> LobbyRoom, choice: CallMicrophone, trust: () -> RoomTrust): Admission? {
        verify(request == null && !reserving && pending === choice, "GROUP_STATE_CHANGED")
        reserving = true
        try {
            return reserveAndStart(api, local, check, destination, choice, trust)
        } finally {
            forget(choice)
            reserving = false
            if (request == null) audio.resumeSettingsIfIdle()
        }
    }

    private suspend fun reserveAndStart(api: Gateway, local: LocalDevice, check: Preflight,
                                        destination: () -> LobbyRoom, choice: CallMicrophone, trust: () -> RoomTrust): Admission? {
        audio.prepareForCall()
        prepared.await()
        val room = destination()
        verify(request == null && pending === choice && api.isOpen && check.room == room.id, "GROUP_STATE_CHANGED")
        val place = api.reserve(check)
        val next = try {
            val latest = destination()
            verify(request == null && pending === choice && api.isOpen && latest.id == place.room, "GROUP_STATE_CHANGED")
            choice.bind(api, place)
            JoinRequest(GroupSession(api, place, local, trust(), SystemClock::elapsedRealtime, lifetime,
                elapsedNanos = SystemClock::elapsedRealtimeNanos), latest, check.previous, choice)
        } catch (e: Throwable) {
            api.releaseReservation(place)
            throw e
        }
        pending = null
        presentationOwner = api
        request = next
        try {
            start(next)
        } catch (e: Exception) {
            // Once a request is owned here, finish() publishes the single
            // failure after cleanup, just as for an asynchronous service error.
            fail(next, e.clientFailure("CALL_SERVICE_UNAVAILABLE"))
            return null
        }
        return place.takeUnless { next.releasing }
    }
    private fun start(next: JoinRequest) {
        val group = next.group
        val place = next.admission
        val warning = WarningGate(next.scope, SystemClock::elapsedRealtime, { group.security.scope }) { until ->
            if (request === next && !next.releasing) {
                try { media?.warningChanged(until) }
                catch (e: Exception) { fail(next, e.clientFailure("AUDIO_ENCRYPTION_FAILED")) }
            }
        }
        val local = RoomCues(next.scope, SystemClock::elapsedRealtime, sounds, warning, sounds::chinese) {
            if (request !== next || next.releasing || media?.available != true || current.routeChanging)
                CueResult.Unavailable else sounds.outputFailure()
        }
        cues = local
        local.membership(membership.value)
        group.beforeDowngrade = warning::arm
        next.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            group.securityEvents.collect { event ->
                if (!next.releasing && request === next && group.security.scope == event.scope) local.changed(event)
            }
        }
        lastRound = null
        lastReport = null
        mutable.value = CallState(room = next.room, entryID = place.entry, phase = CallPhase.Joining)
        diagnostics.resetTransport()
        stage(CallStage.admissionAccepted)
        val transcript = group.transcript { value ->
            if (request === next && !next.releasing) mutable.update { it.copy(chat = value) }
        }
        chat = transcript
        files = attachments(next, transcript)
        group.localAudio = {
            val transport = media
            if (request !== next || next.releasing || transport?.available != true || !group.permitted) null
            else current.reportedAudio(transport.micOn && allowed(next), transport.handingOff)
        }
        group.failed = { e -> fail(next, e.clientFailure("GROUP_UNAVAILABLE").forRoomEntry(next.admitted.isCompleted)) }
        group.changed = { synchronize(next) }
        group.received = { peer, file, bytes ->
            verify(request === next && !next.releasing, "GROUP_STATE_CHANGED")
            if (file) {
                AttachmentDescriptor.open(bytes, group.audience ?: invalid(), place.room, peer.entry).use { descriptor ->
                    files?.receive(descriptor)
                }
            } else transcript.receive(peer.entry, bytes.textUtf8())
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
    private fun GroupSession.views(roster: RoomRoster?): List<MemberView> {
        val reports = memberAudio
        return members.mapIndexed { index, m ->
            val author = roster?.authors?.get(index) ?: RoomAuthor.unavailable(m)
            MemberView(m, author, reports[m.entry]?.takeIf { author.remote })
        }
    }
    private fun synchronize(call: JoinRequest) {
        if (request !== call || call.releasing) return
        val g = call.group
        val active = g.activeMembers
        val permitted = g.permitted
        // The local signaling connection and a current permit are sufficient
        // in a quiet room. Playback checks concern published, unmuted tracks only.
        val connected = media?.available == true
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
                    !current.held && g.permitted && media?.available == true) {
                    if (media?.readyToListen() == true) synchronize(call)
                    else mutable.update { it.copy(audioStartDelayed = true) }
                }
            }
        }
        val roster = g.roster()
        val members = if (admitted) g.views(roster) else emptyList()
        chat?.audienceChanged(roster?.audience)
        val ids = members.map { it.person.entry }.toSet()
        val requests = g.displayRequests
        val changedRound = lastRound != g.active
        val continuous = changedRound && lastRound != null && lastRound == g.continuousFrom && ready && permitted
        val carryMic = continuous && call.microphone.established &&
            media?.let { it.handingOff || it.micOn && it.capturingCurrentRound } == true
        if (changedRound) {
            call.microphone.roundChanged()
            lastRound = g.active
            if (lastRound != null) { diagnostics.keyRevision++; stage(CallStage.keysInstalled) }
        }
        if (admitted) call.microphone.observe(g.api, g.place, g.formalSession)
        val listenRound = g.active?.takeIf { permitted && !g.awaitingSwitch && current.listening && !current.held }
        val now = SystemClock.elapsedRealtime()
        if (continuous && listenRound != null) {
            call.reception.carry(checkNotNull(g.continuousFrom), listenRound, now) { media?.matchesReceiver(it) == true }
        }
        val sample = call.reception.current(listenRound, now)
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
                waiting = requests, retrying = g.retryingRequest, security = g.security,
                verificationTargets = active.mapNotNull { g.verification(it.entry) },
                permitUntil = g.lease.takeIf { ready && permitted && connected },
                keys = keys, recoveringVoice = recovering, audience = roster?.audience,
                micOn = s.micOn && permitted && (!changedRound || carryMic),
                volumes = s.volumes.filterKeys { it in ids }, lastAudibleVolumes = s.lastAudibleVolumes.filterKeys { it in ids },
                admitted = admitted, chatVisible = entered || ready,
                connectingMedia = admitted && (!connected || !entered && !ready),
                audioStartDelayed = playback.awaitingAudio && s.audioStartDelayed, reception = sample,
                speaking = if (ready && (!changedRound || continuous) && !s.held) s.speaking.intersect(ids)
                    else emptySet()).reconcileSelection()
        }
        if (ready && !entered) stage(CallStage.activated)
        // The ordered admission can start signaling in parallel with the first permit.
        // EntryReadiness and the native voice gate still require a current grant.
        if (g.active != null && call.admitted.complete(Unit)) LogEvent.join.record()
        // A hold may cancel a pending warning and synchronously end its wait.
        // Install the latest mic/listening choices before that can happen.
        updateMedia()
        cues?.update(current.security, if (ready) active.mapTo(mutableSetOf()) { it.entry } else null,
            current.listening && !current.held)
    }
    private fun bound(call: JoinRequest): Boolean {
        val g = call.group
        val s = current
        return request === call && !call.releasing && presentationOwner === g.api &&
            s.entryID == g.place.entry && s.room?.id == g.place.room && s.admitted && s.live &&
            call.microphone.observe(g.api, g.place, g.formalSession) && g.permitted &&
            media?.available == true && !s.systemMuted && !s.routeChanging && call.muteKnown &&
            !call.initialOutputPending && s.endpoint?.let { s.resolveOutput(it, null) } != null
    }

    private fun allowed(call: JoinRequest): Boolean {
        val mic = call.microphone
        return mic.wanted && (foreground || mic.established) && mic.permission == null &&
            granted() && protection.safe && bound(call) && routeAvailable() && service?.microphoneActive(call) == true
    }

    private fun routeAvailable(): Boolean {
        val devices = audio.state.value
        val output = devices.actualOutput ?: return false
        return !devices.cleanupFailed && devices.inputs.any { devices.input == 0 || devices.input == it.id } &&
            current.reportedEndpoint(output) != null &&
            (current.endpoint?.type != CallEndpointCompat.TYPE_BLUETOOTH || output.isBluetooth())
    }

    private fun prepareCapture(call: JoinRequest): Boolean {
        val mic = call.microphone
        if (!mic.wanted) return false
        if (!protection.safe || current.held || current.systemMuted) {
            mic.stop()
            return false
        }
        val round = call.group.active?.takeIf { bound(call) }
        val owner = service
        if (round != null && (owner == null || !owner.audioAvailable(call.admission.entry) || !routeAvailable())) {
            mic.stop()
            showError("MICROPHONE_UNAVAILABLE")
            return false
        }
        val granted = granted()
        if (granted) permissionDenied = false
        if (!mic.ready(round, foreground, granted)) {
            if (permissionDenied && mic.permission?.automatic == true) mic.stop()
            return false
        }
        if (owner == null || !foreground && !owner.microphoneActive(call)) {
            mic.stop()
            return false
        }
        try {
            owner.promoteMicrophone(call)
            if (allowed(call) && round == call.group.active) return true
        } catch (_: Exception) {
            showError("MICROPHONE_UNAVAILABLE")
        }
        mic.stop()
        return false
    }

    // Only coalesce wakeups here. Every 64/75 samples the live controls again.
    private fun reportAudio(call: JoinRequest) {
        val status = call.group.localAudio()
        if (status != lastReport) {
            lastReport = status
            call.group.audioChanged()
        }
    }

    private fun updateMedia() {
        val call = request ?: return
        if (call.releasing) return
        try {
            val mic = call.microphone
            val capture = prepareCapture(call)
            val s = current
            // Until admission the only action is withdrawing the reservation.
            val on = capture && s.micOn
            mutable.value = s.copy(micRequested = s.admitted && mic.wanted, micOn = on,
                micChanging = capture && !on, permission = mic.permission, microphoneRevision = mic.revision)
            val bridge = mic.established && call.group.active != null &&
                (call.group.awaitingSwitch || call.group.waitingForPermit)
            media?.update(capture, s.listening, s.held, s.systemMuted, s.volumes, audio.state.value.playbackVolume, bridge)
            reportAudio(call)
            // Keep an existing service type across a short adjacent cutover.
            // No recorder or sender is enabled by that service type alone.
            if (!capture && !bridge) service?.demoteMicrophone()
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
        val warning = checkNotNull(cues).warning
        val active = RoomMedia(context, join.group, join.scope, audio, audioMonitor, warning,
            fault = { code -> fail(join, ClientFailure(code).forMediaEntry(current.chatVisible)) },
            captureAllowed = { allowed(join) },
            deviceSafe = { protection.safe },
            rebuilding = {
                if (request === join && !join.releasing && join.microphone.wanted) {
                    mutable.update { it.copy(micOn = false, micChanging = true) }
                    reportAudio(join)
                }
            },
            microphoneChanged = { on, error ->
                if (request === join && !join.releasing) {
                    if (on && allowed(join)) {
                        join.microphone.captured()
                        mutable.update { it.copy(micOn = true, micChanging = false) }
                        reportAudio(join)
                    } else {
                        join.microphone.stop()
                        if (error != null) showError(error)
                        updateMedia()
                    }
                    stage(CallStage.microphoneChanged, error)
                }
            },
            speakers = { active ->
                if (request === join && !join.releasing && current.speaking != active) mutable.update { it.copy(speaking = active) }
            },
            audioReady = { if (!current.chatVisible) synchronize(join) },
            diagnostics = { sample, epoch -> receiveSample(join, sample, epoch) })
        media = active
        join.group.prepareCapture = active::prepareRotation
        try {
            if (warning.until != 0L) active.warningChanged(warning.until)
            withTimeout(30_000) { active.connect() }
            stage(CallStage.mediaConnected)
            synchronize(join)
            awaitCancellation()
        } finally {
            join.group.prepareCapture = null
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
        call.microphone.stop()
        stage(CallStage.leaving)
        LogEvent.leave.record()
        mutable.value = current.leaving()
        media?.retire()
        cues?.silence()
        cues = null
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
            val failure = when {
                receipt.isSuccess -> join.error ?: error
                join.forSwitch -> ClientFailure("LEAVE_FAILED")
                !join.admitted.isCompleted -> ClientFailure("RESERVATION_RELEASE_UNKNOWN")
                else -> ClientFailure("ROOM_RELEASE_UNKNOWN")
            }
            stage(if (failure == null) CallStage.cleanedUp else CallStage.failed, failure?.code)
            request = null
            service = null
            work = null
            mutable.value = if (presentationOwner === join.group.api)
                CallState(failure = failure?.copy(leftRoom = join.previous?.room?.takeIf { current.leftRoom != null }),
                    leftRoom = current.leftRoom) else CallState()
            join.completed.complete(failure == null)
            audio.resumeSettingsIfIdle()
        }
    }

    fun showError(code: String) { mutable.update { it.copy(failure = ClientFailure(code)) } }
    fun clearError() { mutable.update { it.copy(failure = null) } }

    fun foreground(value: Boolean, stopped: Boolean = false) {
        foreground = value
        if (!value) {
            pending?.background(stopped)
            request?.microphone?.background(stopped)
        }
        updateMedia()
    }

    private fun protect() {
        pending?.stop()
        val call = request?.takeUnless { it.releasing } ?: return
        call.microphone.stop()
        updateMedia()
    }

    fun mute(entry: String) {
        val call = request ?: return
        if (entry != current.entryID || call.releasing || !current.wantsMic) return
        call.microphone.stop()
        updateMedia()
        stage(CallStage.microphoneChanged)
    }

    fun openMicrophone(entry: String, revision: Long) {
        val call = request ?: return
        if (entry != current.entryID || !foreground || !current.canOpenMicrophone(revision) ||
            audio.state.value.changingPreset || !bound(call) || !call.microphone.manual(revision)) return
        stage(CallStage.microphoneRequested)
        updateMedia()
    }

    fun mayAsk(ticket: CallMicrophone.Permission): Boolean {
        val call = request ?: return false
        return foreground && protection.safe && call.microphone.permission === ticket &&
            call.group.active == ticket.round && bound(call) && routeAvailable()
    }

    fun permissionResult(ticket: CallMicrophone.Permission, result: MicrophoneAccess) {
        val call = request ?: return
        if (call.releasing || call.microphone.permission !== ticket) return
        if (result == MicrophoneAccess.Denied || result == MicrophoneAccess.Settings) permissionDenied = true
        call.microphone.result(ticket, result == MicrophoneAccess.Granted && mayAsk(ticket) && granted())
        updateMedia()
        if (!ticket.automatic && result == MicrophoneAccess.Settings) showError("MICROPHONE_PERMISSION")
    }

    fun setSystemMute(call: JoinRequest, value: Boolean) {
        if (request !== call || call.releasing) return
        call.muteKnown = true
        if (value) {
            pending?.stop()
            call.microphone.stop()
        }
        mutable.update { it.withSystemMute(value) }
        updateMedia()
        stage(CallStage.microphoneChanged)
    }
    fun captureSilenced(call: JoinRequest) {
        if (request !== call || call.releasing) return
        pending?.stop()
        call.microphone.stop()
        val next = current.captureSilenced()
        if (next === current) return
        mutable.value = next
        // Close the native transmit gate before releasing microphone foreground
        // status. Playback still follows the user's separate listening choice.
        updateMedia()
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
        pending?.stop()
        call.microphone.stop()
        mutable.update { it.interrupted() }
        synchronize(call)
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
    fun setVolume(owner: String?, author: RoomAuthor, value: Float) {
        if (!current.currentRemote(owner, author) || group?.activeMembers?.any { it.entry == author.entry } != true) return
        mutable.update { it.withMemberVolume(author.entry, value) }
        updateMedia()
        stage(CallStage.memberVolumeChanged)
    }
    fun route(endpoint: CallEndpointCompat, quickFrom: CallEndpointCompat? = null) {
        val state = current
        if (!state.canChangeOutput(audio.state.value.changingPreset)) return
        val observed = if (quickFrom != null) audio.currentCallOutput() else null
        val destination = state.resolveOutput(endpoint, quickFrom, observed) ?: return
        protect()
        request?.initialOutputPending = false
        service?.route(destination)
    }
    fun outputChanged(call: JoinRequest) {
        if (request !== call || call.releasing || current.routeChanging) return
        protect()
        cues?.silence()
    }
    fun routeFailed(entry: String) {
        if (current.entryID != entry || group == null) return
        protect()
        showError("AUDIO_ROUTE_UNAVAILABLE")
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
        available.singleOrNull { it.type == type }?.let { service?.route(it) }
    }
    fun setEndpoints(call: JoinRequest, values: List<CallEndpointCompat>) {
        if (request !== call || call.releasing) return
        val previous = current.endpoint
        if (!call.initialOutputPending && previous != null &&
            values.singleOrNull { it.identifier == previous.identifier }?.type != previous.type) protect()
        mutable.update { it.copy(endpoints = values) }
        applyInitialOutput()
        updateMedia()
    }
    fun setEndpoint(call: JoinRequest, value: CallEndpointCompat) {
        if (request !== call || call.releasing) return
        if (current.endpoint?.let { it.identifier != value.identifier || it.type != value.type } == true) {
            if (!current.routeChanging) protect()
            cues?.silence()
        }
        mutable.update { it.copy(endpoint = value) }
        applyInitialOutput()
        updateMedia()
        stage(CallStage.audioRouteChanged)
    }
    fun setRouteChanging(entryID: String, changing: Boolean) {
        if (current.entryID == entryID && group != null) {
            if (changing) cues?.silence()
            mutable.update { it.copy(routeChanging = changing) }
            updateMedia()
        }
    }
    fun retryReception(owner: String?, members: List<RoomAuthor>) {
        val call = request ?: return
        val g = group ?: return
        if (!g.permitted || call.reception.current(g.active, SystemClock.elapsedRealtime()) == null) return
        val targets = current.delayedAudio.filterTo(mutableSetOf()) { id ->
            members.any { it.entry == id && current.currentRemote(owner, it) } && g.activeMembers.any { it.entry == id }
        }
        if (targets.isEmpty()) return
        call.reception.retrying(targets)
        mutable.update { it.copy(reception = call.reception.current(g.active, SystemClock.elapsedRealtime())) }
        stage(CallStage.decryptionRecovery)
        try { targets.forEach { media?.retryReception(it) } }
        catch (e: Exception) { fail(call, e.clientFailure("AUDIO_ENCRYPTION_FAILED")) }
    }
    fun invitations(call: CallState, choices: List<VerificationChoice>) {
        val g = group ?: return
        if (call.entryID != g.place.entry) return
        cues?.invitations(choices.mapNotNullTo(mutableSetOf()) { choice ->
            choice.invitation?.takeIf { choice.target.matches(it) &&
                g.verificationState(choice.target) == VerificationState.Ready }?.id
        })
    }

    fun setRoomInfo(rooms: List<LobbyRoom>, maintenance: Boolean) {
        val g = group ?: return
        // A profile refresh may have no matching group event.
        val roster = g.roster()
        val views = g.views(roster)
        mutable.update { s -> s.copy(room = rooms.firstOrNull { it.id == s.room?.id } ?: s.room, maintenance = maintenance,
            members = views, audience = roster?.audience).reconcileSelection() }
        files?.update(maintenance)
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
        val message = try { transcript.start(to, reviewed) }
        catch (e: ChirpException) { return showError(e.code) }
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
    fun selectFiles(entry: String?, audience: RoomAudience?, revision: Long): AttachmentSelection {
        verify(entry == current.entryID && audience == current.audience && revision == current.cacheRevision,
            "RECIPIENTS_CHANGED")
        verify(current.canSelectFile, "CHAT_NOT_READY")
        val choice = files?.selection() ?: invalid("CHAT_NOT_READY")
        verify(choice.audience == audience, "RECIPIENTS_CHANGED")
        mutable.update { it.copy(selecting = choice, selectedFiles = emptyList()) }
        return choice
    }
    private inline fun transfer(action: (RoomAttachments) -> Unit) {
        try { action(files ?: invalid("ATTACHMENT_CLEARED")) }
        catch (e: Exception) { showError(e.clientFailure("ATTACHMENT_FAILED").code) }
    }
    fun discardSelection(id: String?) { mutable.update { it.discardSelection(id) } }
    fun picked(id: String?, uris: List<Uri>) { mutable.update { it.picked(id, uris, group?.audience) } }
    fun sendFiles(selection: AttachmentSelection, reviewed: List<SelectedDocument>) = transfer {
        val uris = current.selectedFiles
        verify(current.selecting == selection && uris.isNotEmpty() && reviewed.map { it.uri } == uris, "RECIPIENTS_CHANGED")
        verify(current.canSendFile, "CHAT_NOT_READY")
        verify(current.files.canFit(reviewed.map { doc -> doc.size }), "ATTACHMENT_CACHE_FULL")
        it.send(reviewed.map(context.contentResolver::attachment), selection)
        discardSelection(selection.id)
    }
    private inline fun transfer(row: TransferState, action: (RoomAttachments, String) -> Unit) {
        val id = row.info.id
        if (current.files.items[id]?.info !== row.info) return
        transfer { action(it, id) }
    }
    fun cancelUpload(row: TransferState) = transfer(row) { files, id -> files.cancelUpload(id) }
    fun cancelPreparation(panel: FilePanel) {
        if (current.files === panel) transfer { it.cancelPreparation() }
    }
    fun pause(row: TransferState) = transfer(row) { files, id -> files.pause(id) }
    fun retry(row: TransferState) = transfer(row) { files, id ->
        verify(current.canQueueTransfer && (current.dataReady || current.files.items[id]?.pendingReceipt == false), "CHAT_NOT_READY")
        files.retry(id)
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
