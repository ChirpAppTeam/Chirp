package cn.youzifeile.chirp.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import cn.youzifeile.chirp.data.*
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.e2ee.installChirpReceiver
import io.livekit.android.e2ee.withFreshAudioEncoder
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.ChirpTransport
import io.livekit.android.room.ProtocolVersion
import io.livekit.android.room.Room
import io.livekit.android.room.restartChirpPlayout
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import livekit.LivekitModels.Encryption
import livekit.org.webrtc.AudioTrackSink
import livekit.org.webrtc.FrameDecryptor
import livekit.org.webrtc.FrameEncryptor
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/** Only the original, still audible subscriber may turn a retry timeout into an interruption. */
internal suspend fun retryPlayout(restore: suspend () -> Unit, failed: () -> Unit, needed: () -> Boolean) {
    if (!needed()) return
    val started = try { withTimeoutOrNull(3_000) { restore(); true } == true }
        catch (_: Exception) { currentCoroutineContext().ensureActive(); false }
    currentCoroutineContext().ensureActive()
    if (!started && needed()) failed()
}

/** WebRTC identities are aliases only. The ordered active roster supplies the alias-to-entry mapping. */
internal class RoomMedia(
    private val context: Context, private val group: GroupSession, parent: CoroutineScope, private val audio: AudioControl,
    private val audioMonitor: RoomAudioMonitor, private val warning: WarningGate, private val fault: (String) -> Unit,
    captureAllowed: (() -> Boolean)?,
    private val microphoneChanged: (Boolean, String?) -> Unit, private val speakers: (Set<String>) -> Unit,
    private val audioReady: () -> Unit, private val diagnostics: (ReceptionSample, Long) -> Unit,
    playbackObserver: ((silent: Boolean) -> Unit)? = null,
    private val rebuilding: () -> Unit = {},
    private val deviceSafe: () -> Boolean = { false },
) : ChirpTransport {
    private val place = group.place
    // A null policy is a permanently receive-only endpoint. A temporary mute
    // on a normal call keeps its external capture processor and all its gates.
    private val receiveOnly = captureAllowed == null
    private val captureAllowed = captureAllowed ?: { false }
    private val gate = MediaGate()
    private val capture = CaptureHandoff()
    private val denoiser = RNNoiseProcessor(gate, audio.settings)
    private val voice = NativeVoice(group.core)
    fun observeCapture(observer: CaptureObserver?) {
        capture.observer = observer
        denoiser.observer = observer
    }
    private val room: Room
    private val jobs = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(jobs + Dispatchers.Main.immediate)
    private val micUpdates = Channel<Unit>(Channel.CONFLATED)
    private var rotationJob: Job? = null
    private val failures = mutableMapOf<String, RemoteTrackPublication>()
    private val recovery = DecryptionRecovery()
    private class Receiver(
        val entry: String, val alias: String, val publication: RemoteTrackPublication, val track: RemoteAudioTrack,
        val frame: NativeVoice.Frame,
    ) {
        val token = Any()
        private var audible = false
        var since = 0L
            private set
        val meter = VoiceActivity(SystemClock.elapsedRealtime())
        private val sink = AudioTrackSink { data, bits, _, channels, frames, _ ->
            meter.render(data, bits, channels, frames, SystemClock.elapsedRealtime())
        }
        private var gain: Double? = null
        init {
            try { track.addSink(sink) } catch (e: Throwable) { frame.close(); throw e }
        }

        fun play(enabled: Boolean, volume: Float) {
            val next = enabled && !publication.muted
            if (audible != next) {
                audible = next
                since = SystemClock.elapsedRealtime()
            }
            val target = if (enabled) volume.toDouble() else 0.0
            if (gain != target) {
                track.setVolume(target)
                gain = target
            }
            if (track.enabled != enabled) track.enabled = enabled
        }

        fun close() {
            frame.close()
            runCatching { track.removeSink(sink) }
        }
    }
    private val receivers = mutableMapOf<String, Receiver>()
    private val txLock = Any()
    private var tx: NativeVoice.Frame? = null
    private var txRound: String? = null
    private var exhaustedRound: String? = null
    @Volatile private var publishing: MicrophoneRequest.Attempt? = null
    @Volatile private var localAlias: String? = null
    @Volatile private var retired = false
    @Volatile private var transportClosed = false
    private val request = MicrophoneRequest()
    private var output = RoomOutput.forDevice(audio.state.value.actualOutput?.type)
    private var switchingOutput = false
    private var routing = false
    private var held = false
    private var volumes: Map<String, Float> = emptyMap()
    private class ReceptionWindow(val round: String, val since: Long = SystemClock.elapsedRealtime()) {
        var outputRetry: Job? = null
    }
    private var reception: ReceptionWindow? = null
    private var lastSpeech: Long? = null
    private var awaitingPlayback = false
    private var playoutRunning = false
    private var outputFailed = false
    private var appliedIntent: RoomAudioStatus? = null
    private var warningUntil = 0L
    private var recording = false
    private var keepPublication = false
    private var inputId: Int? = null
    private val module: JavaAudioDeviceModule
    var connected = false
        private set
    val available get() = connected && !retired && !transportClosed && room.state == Room.State.CONNECTED
    val micOn get() = !transportClosed && request.confirmed && gate.micAllowed && !gate.systemMuted && gate.remaining() > 0 &&
        capture.receivingFreshAudio && denoiser.reading.processing
    val handingOff get() = request.handingOff && request.current?.round == group.active &&
        recording && available && !held && !gate.systemMuted && gate.remaining() > 0 &&
        microphonePermitted && captureAllowed() && inputMatches()
    val capturingCurrentRound get() = request.current?.round == group.active && publishing === request.current
    private fun canCarryMicrophone() = capturingCurrentRound &&
        recording && micOn && available && !held && microphonePermitted && captureAllowed() && inputMatches() &&
        !audio.state.value.changingPreset && audio.state.value.applied && denoiser.reading.preset == audio.settings.preset &&
        synchronized(txLock) { tx != null && txRound == group.active }
    private val microphonePermitted get() =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    init {
        var allocated: Room? = null
        try {
            LiveKit.init(context)
            room = LiveKit.create(
                context,
                RoomOptions(audioTrackCaptureDefaults = audio.settings.preset.options()),
                LiveKitOverrides(
                    // All signaling is supplied by ChirpTransport. Also refuse auxiliary HTTP calls.
                    okHttpClient = group.api.outer.newBuilder().addInterceptor { throw ChirpException("INVALID_MEDIA_ORIGIN") }.build(),
                    audioOptions = AudioOptions(
                        audioHandler = NoAudioHandler(),
                        disableAudioPrewarming = true,
                        disableCommunicationModeWorkaround = true,
                        audioProcessorOptions = if (receiveOnly) AudioProcessorOptions(isolatedPlayback = true)
                            else AudioProcessorOptions(capturePostProcessor = denoiser),
                        javaAudioDeviceModuleCustomizer = { builder ->
                            builder.setAudioAttributes(output.attributes())
                            builder.setUseLowLatency(true)
                            builder.setUseHardwareNoiseSuppressor(false)
                            builder.setUseHardwareAcousticEchoCanceler(false)
                            builder.setUseStereoInput(false)
                            builder.setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                                override fun onWebRtcAudioRecordInitError(message: String?) = recordingFailed()
                                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                                    message: String?) = recordingFailed()
                                override fun onWebRtcAudioRecordError(message: String?) = recordingFailed()
                            })
                            builder.setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                                override fun onWebRtcAudioTrackStart() = playoutChanged(true)
                                override fun onWebRtcAudioTrackStop() = playoutChanged(false)
                            })
                            builder.setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                                override fun onWebRtcAudioTrackInitError(message: String?) = playoutFailed()
                                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
                                    message: String?) = playoutFailed()
                                override fun onWebRtcAudioTrackError(message: String?) = playoutFailed()
                            })
                            if (playbackObserver != null) builder.setPlaybackSamplesReadyCallback { samples ->
                                playbackObserver(samples.data.all { it == 0.toByte() })
                            }
                            builder.setAudioBufferCallback { buffer, format, channels, rate, bytesRead, time ->
                                val fresh = capture.accept(format, channels, bytesRead, time) &&
                                    gate.micAllowed && !gate.systemMuted && gate.remaining() > 0
                                gate.inputReady = fresh
                                if (!fresh) {
                                    for (i in 0 until buffer.limit()) buffer.put(i, 0)
                                }
                                capture.observed(channels, bytesRead, fresh, time)
                                // Disabled WebRTC input produces empty 10 ms buffers without
                                // blocking on AudioRecord.read. Pace only those callbacks.
                                if (!capture.hasRecorder) SystemClock.sleep(10)
                                capture.bufferTime(rate, channels, bytesRead, time)
                            }
                        },
                    ),
                ),
            )
            allocated = room
            module = room.lkObjects.audioDeviceModule as JavaAudioDeviceModule
            // Publish with WebRTC's empty input. Even a late SDK publish cannot
            // start AudioRecord until the main owner rechecks the entire action.
            module.setAudioRecordEnabled(false)
            capture.module = module
            audio.attach(denoiser, module, room.localParticipant) { preset ->
                // A held capture may still be unpublishing. Leave that track
                // alone. applyMic checks the saved defaults before the next Tx.
                if (!held) microphone()?.applyOptions(preset.options())?.getOrThrow()
                room.audioTrackCaptureDefaults = preset.options()
            }
            audioMonitor.captureModule = module
        } catch (failure: Exception) {
            audio.detach(denoiser)
            jobs.cancel()
            voice.close()
            runCatching { allocated?.release() }
            denoiser.close()
            throw failure
        }
    }
    private fun recordingFailed() {
        val attempt = publishing ?: return
        guarded { revokeMicrophone(attempt, "MICROPHONE_UNAVAILABLE") }
    }
    private fun revokeMicrophone(attempt: MicrophoneRequest.Attempt, reason: String? = null) {
        if (retired || !request.reject(attempt)) return
        stopRecording()
        intent()
        // Clear both owners before a conflated update can retry a failed open.
        microphoneChanged(false, reason)
        micUpdates.trySend(Unit)
    }
    private fun playoutChanged(running: Boolean) {
        guarded {
            if (retired) return@guarded
            playoutRunning = running
            if (running) {
                outputFailed = false
                ChirpAudioDeviceRoutes.playoutTarget(module)?.let(audio::followSpeaker)
            }
            if (connected) refreshTracks()
        }
    }
    private fun playoutFailed() {
        scope.launch {
            if (retired) return@launch
            playoutRunning = false
            outputFailed = true
            audioMonitor.playoutFailed()
        }
    }
    suspend fun restoreOutput() {
        if (!connected || retired || playoutRunning && !outputFailed) return
        val needed = receivers.values.any { !it.publication.muted && it.publication.subscribed }
        if (!outputFailed && !needed) return
        room.restartChirpPlayout(output.attributes())
        while (!retired && !playoutRunning && receivers.values.any { !it.publication.muted && it.publication.subscribed }) delay(25)
        currentCoroutineContext().ensureActive()
        verify(!retired, "MEDIA_DISCONNECTED")
    }
    private fun guarded(start: CoroutineStart = CoroutineStart.DEFAULT, action: suspend CoroutineScope.() -> Unit) =
        scope.launch(start = start) {
            try { action() } catch (e: Exception) {
                if (isActive && !retired) fault(e.clientFailure("MEDIA_DISCONNECTED").code)
            }
        }

    override suspend fun signal(offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>, receive: (ByteArray) -> Unit) {
        verify(!retired && !transportClosed, "MEDIA_DISCONNECTED")
        group.api.signal(place.room, place.entry, offer, outgoing, receive)
    }
    override fun disconnected() {
        if (!retired) {
            // The network callback may precede its main-dispatcher teardown.
            // A queued permit refresh must not revive either direction.
            transportClosed = true
            gate.revoke()
            module.setAudioRecordEnabled(false)
            runCatching { voice.intent(false, false) }
            scope.launch { if (!retired) fault("MEDIA_DISCONNECTED") }
        }
    }
    override fun installSender(sender: RtpSender, identity: String) = bindSender(sender, identity, replacing = false)

    private fun bindSender(sender: RtpSender, identity: String, replacing: Boolean,
                           pending: MicrophoneRequest.Attempt? = null) = synchronized(txLock) {
        if (receiveOnly) return@synchronized false
        // ADD_TRACK may be in flight. Finish the negotiation disabled instead
        // of abandoning the server's pending publication for this track ID.
        val attempt = publishing ?: return@synchronized false
        if (retired || transportClosed || request.current !== attempt || !replacing && tx != null ||
            pending != null && attempt !== pending)
            return@synchronized false
        verify(identity == localAlias, "INVALID_MEDIA_IDENTITY")
        val round = attempt.round
        capture.observer?.lastEncrypted(tx?.sample()?.last ?: 0)
        tx?.close()
        tx = voice.bind(place.entry, round, pending != null) { handle -> sender.setFrameEncryptor(FrameEncryptor { handle }) }
        txRound = round
        request.current === attempt && publishing === attempt
    }

    suspend fun connect() {
        guarded {
            room.events.events.collect { event ->
                if (retired) return@collect
                when (event) {
                    is RoomEvent.Disconnected, is RoomEvent.Reconnecting, is RoomEvent.Reconnected,
                    is RoomEvent.FailedToConnect -> disconnected()
                    is RoomEvent.ActiveSpeakersChanged -> return@collect // never use SFU levels
                    is RoomEvent.TrackMuted -> {
                        if (event.participant === room.localParticipant && event.publication.muted &&
                            event.publication === room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)) {
                            publishing?.let { revokeMicrophone(it, "MICROPHONE_UNAVAILABLE") }
                        }
                    }
                    is RoomEvent.TrackUnpublished -> {
                        if (event.participant === room.localParticipant && event.publication.source == Track.Source.MICROPHONE &&
                            request.confirmed && microphone() == null) {
                            request.current?.let { revokeMicrophone(it, "MICROPHONE_UNAVAILABLE") }
                        }
                    }
                    is RoomEvent.TrackSubscriptionFailed -> {
                        val publication = event.participant.trackPublications[event.sid] as? RemoteTrackPublication
                        if (reception != null && publication != null && !publication.subscribed && !publication.muted &&
                            publication.kind == Track.Kind.AUDIO && publication.source == Track.Source.MICROPHONE) {
                            failures[event.sid] = publication
                        }
                    }
                    is RoomEvent.TrackSubscriptionPermissionChanged -> {
                        if (event.subscriptionAllowed) failures.remove(event.trackPublication.sid)
                        else failures[event.trackPublication.sid] = event.trackPublication
                    }
                    is RoomEvent.TrackSubscribed -> failures.remove(event.publication.sid)
                    else -> Unit
                }
                if (connected && !retired) refreshTracks()
            }
        }
        // The patched SDK uses this local identity only to satisfy its Room API. Neither value is dialled.
        room.connect("wss://chirp.invalid", "", ConnectOptions(autoSubscribe = false, singlePeerConnection = true,
            protocolVersion = ProtocolVersion.v16, chirp = this))
        val alias = room.localParticipant.identity?.value ?: invalid("INVALID_MEDIA_IDENTITY")
        verify(entryIDPattern.matches(alias) && room.name == place.room, "INVALID_MEDIA_IDENTITY")
        // The ordered event that publishes our alias may race the JOIN response.
        withTimeout(10_000) {
            while (true) {
                verify(!retired && !transportClosed && !group.stopped, "MEDIA_DISCONNECTED")
                val own = group.activeMembers.firstOrNull { it.entry == place.entry }?.alias
                if (own != null && room.state == Room.State.CONNECTED) {
                    verify(own == alias, "INVALID_MEDIA_IDENTITY")
                    break
                }
                delay(25)
            }
        }
        localAlias = alias
        connected = true
        guarded {
            // A Telecom route can also change without a tap (headset, system picker).
            // Serialize restarts and keep the old output quiet during the handoff.
            audio.state.map { RoomOutput.forDevice(it.actualOutput?.type) }.distinctUntilChanged().collect { next ->
                if (next == output || retired) return@collect
                switchingOutput = true
                room.setSpeakerMute(true)
                output = next
                try {
                    room.restartChirpPlayout(next.attributes())
                } catch (e: Exception) {
                    ensureActive()
                    outputFailed = true
                    audioMonitor.playoutFailed()
                } finally {
                    switchingOutput = false
                    if (!retired) room.setSpeakerMute(held || routing || outputFailed)
                }
            }
        }
        guarded { for (update in micUpdates) { rotationJob?.join(); applyMic() } }
        guarded {
            while (isActive) {
                request.current?.let {
                    if (!microphonePermitted) revokeMicrophone(it, "MICROPHONE_PERMISSION")
                    else if (!captureAllowed()) revokeMicrophone(it)
                    else if (request.confirmed && (!inputMatches() ||
                            !audio.state.value.changingPreset && !micOn))
                        revokeMicrophone(it, "MICROPHONE_UNAVAILABLE")
                }
                // A live preset change temporarily clears the meter. Restore
                // the native intent as soon as fresh processing resumes.
                if (request.confirmed) intent()
                publishSpeakers()
                delay(100)
            }
        }
        guarded {
            var generation = 0L
            while (isActive) {
                val expected = ClientLog.current?.generation ?: 0L
                if (expected != 0L || generation != 0L) recordVoice(expected, generation)
                generation = expected
                val sender = synchronized(txLock) { tx?.sample() to txRound }
                sender.first?.first?.let(warning::firstFrame)
                if (sender.first?.failed == true) invalid("AUDIO_ENCRYPTION_FAILED")
                if (sender.first?.exhausted == true && sender.second == group.active) {
                    exhaustedRound = sender.second
                    request.current?.let { revokeMicrophone(it, "AUDIO_ROUND_EXHAUSTED") }
                }
                refreshTracks()
                val window = reception
                val sample = window?.let { collectStats(it) }
                if (!retired && window === reception && sample != null && group.permitted && !group.awaitingSwitch &&
                    sample.round == group.active) {
                    diagnostics(sample, expected)
                    if (retired) break
                    when (val action = recovery.observe(sample.tracks, SystemClock.elapsedRealtime())) {
                        is DecryptionRecovery.Action.Recover -> retryReception(action.entry, repairDecryption = true)
                        DecryptionRecovery.Action.Stop -> invalid("AUDIO_ENCRYPTION_FAILED")
                        null -> Unit
                    }
                }
                delay(1000)
            }
        }
    }
    private fun recordVoice(epoch: Long, previous: Long) {
        val log = ClientLog.current ?: return
        val drops = voice.switchDrops(epoch != 0L)
        val large = synchronized(txLock) { tx?.timing(epoch)?.oversize ?: 0L }
        var count = 0L
        var total = 0L
        var longest = 0L
        for (rx in receivers.values) {
            val timing = rx.frame.timing(epoch) ?: continue
            count += timing.frames
            total += timing.totalNS
            longest = maxOf(longest, timing.maximumNS)
        }
        if (epoch == 0L || epoch != previous) return
        if (drops > 0) log.record(LogEvent.voiceDropsWhileStaged, details = LogDetails.Dropped(drops), expected = epoch)
        if (large > 0) log.record(LogEvent.voicePayloadTooLarge, details = LogDetails.Dropped(large), expected = epoch)
        if (count > 0) log.record(LogEvent.voiceDecrypt, details = LogDetails.Voice(count, total, longest), expected = epoch)
    }

    fun update(mic: Boolean, onHold: Boolean, systemMute: Boolean, volume: Map<String, Float>,
               keepTrack: Boolean = false, routeChanging: Boolean = false) {
        if (retired || transportClosed) return
        val outputChanged = routing != routeChanging || held != onHold
        routing = routeChanging
        held = onHold
        volumes = volume
        gate.systemMuted = systemMute
        val round = group.active
        val valid = available && group.permitted
        val previous = request.current
        val kept = keepPublication
        keepPublication = keepTrack && !onHold && !systemMute
        request.update(!receiveOnly && mic && !onHold && !systemMute, round, valid)
        val changed = previous !== request.current
        if (changed && previous != null) stopRecording()
        gate.until = if (valid && !onHold) group.lease ?: 0 else 0
        val listeningRound = round?.takeIf { valid && !group.awaitingSwitch && !onHold }
        if (listeningRound != reception?.round) {
            val old = reception
            old?.outputRetry?.cancel()
            if (listeningRound != null && old != null && old.round == group.continuousFrom) {
                reception = ReceptionWindow(listeningRound, old.since)
            } else {
                reception = listeningRound?.let { ReceptionWindow(it) }
                recovery.observe(emptyList(), SystemClock.elapsedRealtime())
                failures.clear()
            }
        }
        if (outputChanged) room.setSpeakerMute(onHold || routing || switchingOutput)
        if (connected) {
            val me = group.activeMembers.firstOrNull { it.entry == place.entry }
            if (me != null) verify(me.alias == localAlias, "INVALID_MEDIA_IDENTITY")
            // Rust alone decides if a previously granted receive grace is still alive.
            intent()
            refreshTracks()
            if (changed || kept && !keepPublication) micUpdates.trySend(Unit)
        }
    }
    fun warningChanged(until: Long) {
        if (retired || transportClosed) return
        capture.warningUntil(until)
        intent(until)
    }

    private fun intent(until: Long = warningUntil) {
        // A warning never consumes the user's opening attempt or the receive grant.
        // Carry only an existing intent. The old binding cannot send for the new
        // round, and the new binding is born closed until the first safe read.
        val carry = request.handingOff && appliedIntent?.microphone == true && handingOff
        val transmit = (micOn || carry) && available && !held && request.current?.round == group.active &&
            publishing === request.current && group.permitted && microphonePermitted && captureAllowed() && inputMatches()
        val value = RoomAudioStatus(transmit, !transportClosed && !held && group.active != null)
        if (appliedIntent != value || warningUntil != until) {
            voice.intent(value.microphone, value.listening, until)
            warningUntil = until
            appliedIntent = value
        }
    }

    private fun microphone() = room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
    private fun stopRecording() {
        gate.micAllowed = false
        publishing = null
        module.setAudioRecordEnabled(false)
        audioMonitor.stopObservingInput()
        inputId = null
        capture.stop()
        if (recording) denoiser.resetCapture()
        recording = false
    }

    private fun stopMic() {
        stopRecording()
        if (!retired) intent()
        synchronized(txLock) { tx?.close(); tx = null; txRound = null }
        if (!keepPublication) microphone()?.let { track ->
            room.localParticipant.unpublishTrack(track)
            track.dispose()
        }
    }

    private suspend fun publishMicrophone() {
        // Each new publication gets its own RTC track ID. A delayed ADD_TRACK
        // acknowledgement must never resolve the next unmute's waiter.
        val participant = room.localParticipant
        val track = participant.createAudioTrack()
        try {
            track.start()
            withTimeout(10_000) {
                verify(participant.publishAudioTrack(track), "MICROPHONE_UNAVAILABLE")
            }
        } finally {
            // The room owns published tracks through unpublish or release.
            if (microphone() !== track) track.dispose()
        }
    }

    private fun inputMatches(): Boolean {
        val input = audioMonitor.recordingInput() ?: return false
        val devices = audio.state.value
        if (!devices.acceptsInput(input, inputId)) return false
        inputId = input
        return true
    }

    private class RotationPlan(
        val decision: CaptureHandoff.Decision, val track: LocalAudioTrack, val alias: String,
        val input: Int, val session: Int, val route: Int, val selection: CaptureSettings.Selection,
    )

    suspend fun prepareRotation(): GroupSession.PreparedCapture? {
        val previous = request.current ?: return null
        if (warningUntil != 0L || appliedIntent?.microphone != true ||
            !canCarryMicrophone() || rotationJob?.isActive == true) return null
        val route = audio.currentCallOutput()?.id ?: return null
        val settings = audio.settings.selected
        val track = microphone() ?: return null
        if (!audioMonitor.checkCapture()) return null
        val sender = synchronized(txLock) { tx } ?: return null
        val input = inputId ?: return null
        val session = capture.sessionId ?: return null
        val alias = localAlias ?: return null
        // Only current reports affect pacing. They never grant access to audio.
        val hasListener = group.memberAudio.values.any { it.listening && !it.microphone }
        val proof = capture.prepare(hasListener) ?: return null
        // The notification precedes native delivery of the last old read.
        // Let its encoder callback finish before 68 retires its receipt.
        // No waiting on the reader and no dependency on a packet during DTX.
        val until = proof.drainedAt + 8
        while (request.current === previous && SystemClock.elapsedRealtime() < until) {
            val last = sender.sample()?.last ?: break
            if (last >= proof.drainedAt || proof.drainedAt - last > 60) break
            delay(1)
        }
        val plan = RotationPlan(proof, track, alias, input, session, route, settings)
        return GroupSession.PreparedCapture(installed = { capture.installed(proof, it) }) { cut ->
            try {
                if (request.current === previous && synchronized(txLock) { tx === sender } &&
                    group.continuousFrom == previous.round && micOn && warningUntil == 0L && available && !held &&
                    inputId == input && !audio.state.value.changingPreset && settings == audio.settings.selected &&
                    microphone() === track && captureAllowed()) rotateCapture(plan, cut)
            } finally {
                capture.finish(proof)
            }
        }
    }

    private fun rotateCapture(plan: RotationPlan, cut: Long) {
        val round = group.active ?: return
        request.update(true, round, true, group.continuousFrom)
        val attempt = checkNotNull(request.current)
        check(request.handingOff)
        publishing = attempt
        gate.until = group.lease ?: 0
        // Enter the handoff synchronously, ahead of slow UI/notification work.
        // Publication changes remain serialized by the microphone worker.
        rotationJob = guarded(CoroutineStart.UNDISPATCHED) { applyMic(plan, cut) }
    }

    private suspend fun applyMic(plan: RotationPlan? = null, cut: Long = 0) {
        if (retired) return
        val attempt = request.current
        if (attempt == null) {
            stopMic()
            return
        }
        val round = attempt.round
        fun authorized() = !retired && !transportClosed && request.current === attempt && !held && !gate.systemMuted &&
            group.active == round && group.permitted && gate.remaining() > 0 && available && microphonePermitted && captureAllowed()
        if (round == exhaustedRound) return revokeMicrophone(attempt, "AUDIO_ROUND_EXHAUSTED")
        if (plan == null) {
            if (!microphonePermitted) return revokeMicrophone(attempt, "MICROPHONE_PERMISSION")
            if (!authorized()) return revokeMicrophone(attempt)
        }
        if (request.confirmed && gate.micAllowed && audio.state.value.changingPreset) return
        if (micOn && synchronized(txLock) { txRound == round }) {
            intent()
            return
        }
        try {
            val continuing = plan != null
            if (continuing && (!recording || !request.handingOff)) return revokeMicrophone(attempt)
            if (!continuing) gate.micAllowed = false
            request.preparing()
            if (!continuing) intent()
            val old = plan?.track ?: microphone()
            val selection = plan?.selection ?: audio.settings.selected
            val route = plan?.route ?: audio.currentCallOutput()?.id
            fun sameInput() = authorized() && recording && inputMatches() && microphone() === old &&
                route != null && audio.currentCallOutput()?.id == route && !audio.state.value.changingPreset &&
                selection == audio.settings.selected && audioMonitor.checkCapture()
            var owner: CaptureCursor? = null
            var fresh: CompletableDeferred<Unit>? = null
            if (old == null) {
                if (continuing) return revokeMicrophone(attempt)
                publishing = attempt
                denoiser.resetCapture()
                publishMicrophone()
            } else {
                fun bind(sender: RtpSender) {
                    verify(authorized(), "GROUP_STATE_CHANGED")
                    publishing = attempt
                    verify(bindSender(sender, localAlias ?: invalid("INVALID_MEDIA_IDENTITY"), replacing = true),
                        "GROUP_STATE_CHANGED")
                }
                if (continuing) {
                    val proof = checkNotNull(plan).decision
                    // Only published immutable/volatile state and current device
                    // readings may be used by the recorder, never actor callbacks.
                    fun live(cursor: CaptureCursor) = !retired && !transportClosed &&
                        request.current === attempt && publishing === attempt &&
                        gate.micAllowed && !gate.systemMuted && gate.remaining() > 0 &&
                        capture.stillRecording(cursor, plan.input) && microphonePermitted &&
                        selection == audio.settings.selected && audio.currentCallOutput()?.id == route &&
                        deviceSafe() && audioMonitor.permitsRecording(plan.session)
                    owner = capture.withRecorder(old, proof, cut, gate.remaining(), ::sameInput) { cursor, sender ->
                        verify(live(cursor), "MICROPHONE_UNAVAILABLE")
                        verify(bindSender(sender, plan.alias, replacing = true, pending = attempt), "GROUP_STATE_CHANGED")
                        val frame = synchronized(txLock) { checkNotNull(tx) }
                        fresh = denoiser.awaitNewInput {
                            verify(capture.receivingFreshAudio && live(cursor), "MICROPHONE_UNAVAILABLE")
                            verify(cursor.head >= proof.position && cursor.consumed > cursor.head,
                                "MICROPHONE_UNAVAILABLE")
                            verify(frame.confirmCapture(), "GROUP_STATE_CHANGED")
                            capture.observer?.release(proof.drained, cursor.consumed)
                        }
                    }
                    if (owner == null) {
                        if (!sameInput() || !request.rebuilding(attempt)) return revokeMicrophone(attempt)
                        // Rebuild through the normal stopped-recorder fence. Keep
                        // the publication so two track IDs cannot overlap at Rx.
                        stopRecording()
                        intent()
                        rebuilding()
                        micUpdates.trySend(Unit)
                        return
                    }
                } else {
                    capture.block(true, minOf(gate.remaining(), 2000L))
                    if (!authorized()) return revokeMicrophone(attempt)
                    capture.observer?.pause()
                    old.withFreshAudioEncoder { sender ->
                        capture.observer?.drained()
                        denoiser.resetCapture()
                        bind(sender)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!authorized()) return revokeMicrophone(attempt)
            val publication = room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)
            val track = microphone() ?: invalid("MICROPHONE_UNAVAILABLE")
            verify(publication?.encryptionType == Encryption.Type.GCM &&
                synchronized(txLock) { tx != null && txRound == round }, "AUDIO_ENCRYPTION_FAILED")
            verify(publication?.muted == false, "MICROPHONE_UNAVAILABLE")
            if (owner != null) {
                if (!sameInput() || !capture.owns(owner)) return revokeMicrophone(attempt)
                withTimeout(minOf(gate.remaining(), 2000L)) { checkNotNull(fresh).await() }
                val confirmed = room.localParticipant.processing()?.confirms(selection.preset, denoiser.reading) == true
                if (!confirmed || !sameInput() || !capture.owns(owner) || !capture.receivingFreshAudio ||
                    !request.confirm(attempt)) return revokeMicrophone(attempt)
                intent()
                microphoneChanged(true, null)
                return
            }
            // Check the latest preset again after publication or encoder handoff.
            val options = audio.settings.preset.options()
            if (track.options != options) track.applyOptions(options).getOrThrow()
            audio.resetObservation(denoiser)
            if (!audioMonitor.checkCapture() || !authorized()) return revokeMicrophone(attempt)
            capture.resume()
            gate.micAllowed = true
            recording = true
            module.setAudioRecordEnabled(true)
            // Starting a recorder does not prove a fresh PCM buffer crossed the capture fence.
            // Keep native Tx disabled until the capture and processing callbacks agree.
            withTimeout(3_000) {
                while (gate.micAllowed && authorized()) {
                    val input = denoiser.reading
                    verify(!input.failed, "MICROPHONE_UNAVAILABLE")
                    if (capture.receivingFreshAudio && input.processing && input.preset == audio.settings.preset &&
                        audio.state.value.applied && inputMatches()) {
                        if (!microphonePermitted) return@withTimeout revokeMicrophone(attempt, "MICROPHONE_PERMISSION")
                        if (!audioMonitor.checkCapture() || !authorized()) return@withTimeout
                        if (!request.confirm(attempt)) return@withTimeout
                        intent()
                        microphoneChanged(true, null)
                        break
                    }
                    delay(25)
                }
            }
            if (!request.confirmed) revokeMicrophone(attempt)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (request.current !== attempt) return
            if (e is ChirpException && e.code in setOf("INVALID_MEDIA_IDENTITY", "AUDIO_ENCRYPTION_FAILED")) throw e
            revokeMicrophone(attempt, when {
                !microphonePermitted -> "MICROPHONE_PERMISSION"
                audio.state.value.unconfirmed -> "AUDIO_PRESET_FAILED"
                else -> "MICROPHONE_UNAVAILABLE"
            })
        } finally {
            // The worker serializes publication. Drain a stale completion
            // before the next attempt may use this module, even in one round.
            if (!retired && request.current !== attempt) stopMic()
        }
    }

    fun matchesReceiver(sample: TrackDiagnostic): Boolean {
        val rx = receivers[sample.trackID] ?: return false
        val peer = room.remoteParticipants.entries.singleOrNull { it.key.value == rx.alias }?.value ?: return false
        return available && !held && sample.receiver === rx.token &&
            peer.trackPublications[sample.trackID] === rx.publication && rx.publication.subscriptionAllowed &&
            (sample.lastDecryptedAt ?: 0L) > rx.since && !rx.publication.muted && playable(sample.identity, rx.publication) &&
            group.activeMembers.any { it.entry == rx.entry && it.alias == rx.alias }
    }

    private fun playable(entry: String, pub: RemoteTrackPublication): Boolean {
        val rx = receivers[pub.sid] ?: return false
        return playoutRunning && rx.entry == entry && rx.publication === pub && rx.track === pub.track &&
            pub.subscribed && rx.track.enabled
    }

    // A silent microphone (including Opus DTX) need not produce a packet to be ready.
    // Consult the live publications, not the last periodic stats or just the signaling connection.
    fun readyToListen(): Boolean {
        if (!available) return false
        val members = group.activeMembers
        for ((identity, participant) in room.remoteParticipants) {
            val entry = members.singleOrNull { it.alias == identity.value && it.entry != place.entry }?.entry ?: continue
            for (pub in participant.trackPublications.values.filterIsInstance<RemoteTrackPublication>()) {
                if (pub.kind != Track.Kind.AUDIO || pub.source != Track.Source.MICROPHONE || pub.muted) continue
                if (!playable(entry, pub)) {
                    awaitingPlayback = true
                    return false
                }
            }
        }
        return true
    }

    private fun refreshTracks() {
        if (!connected || retired) return
        val aliases = group.activeMembers.mapNotNull { m -> m.alias?.let { it to m.entry } }.toMap()
        val permitted = group.permitted
        val installed = mutableSetOf<String>()
        val present = mutableSetOf<String>()
        for ((identity, participant) in room.remoteParticipants) {
            val entry = aliases[identity.value]?.takeIf { it != place.entry }
            val publications = participant.trackPublications.values.filterIsInstance<RemoteTrackPublication>()
            for (pub in publications) {
                val audio = pub.kind == Track.Kind.AUDIO && pub.source == Track.Source.MICROPHONE
                if (entry != null && audio && pub.encryptionType != Encryption.Type.GCM) invalid("REMOTE_TRACK_UNENCRYPTED")
                // A microphone request cannot grant reception. Only keep an
                // existing receiver for an original member within its grace.
                val original = receivers[pub.sid]
                val subscribe = entry != null && audio &&
                    (permitted || pub.isDesired && original?.entry == entry && original.alias == identity.value &&
                        original.publication === pub && original.track === pub.track && group.mayReceive(entry)) &&
                    pub.subscriptionAllowed && pub.encryptionType == Encryption.Type.GCM
                if (pub.isDesired != subscribe) pub.setSubscribed(subscribe)
                val track = pub.track as? RemoteAudioTrack ?: continue
                if (!subscribe || !pub.subscribed) {
                    track.enabled = false
                    continue
                }
                verify(present.add(entry), "INVALID_MEDIA_IDENTITY")
                val old = receivers[pub.sid]
                if (old == null || old.track !== track || old.publication !== pub || old.entry != entry || old.alias != identity.value) {
                    track.enabled = false
                    old?.close()
                    track.installChirpReceiver { rtp ->
                        val frame = voice.bind(entry, null) { handle -> rtp.setFrameDecryptor(FrameDecryptor { handle }) }
                        receivers[pub.sid] = Receiver(entry, identity.value, pub, track, frame)
                    }
                }
                installed.add(pub.sid)
                val level = volumes[entry]?.takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1f
                receivers.getValue(pub.sid).play(!held, level)
            }
        }
        for ((sid, rx) in receivers.toMap()) if (sid !in installed) {
            rx.close()
            receivers.remove(sid)
        }
        if (awaitingPlayback && readyToListen()) {
            awaitingPlayback = false
            // refreshTracks can be called from CallController.synchronize. Never re-enter it inline.
            guarded { yield(); if (!retired) audioReady() }
        }
        publishSpeakers()
    }

    private fun publishSpeakers() {
        if (!connected || retired || !group.permitted || held) {
            lastSpeech = null
            speakers(emptySet())
            return
        }
        val active = buildSet {
            if (micOn) lastSpeech = denoiser.speechAt else if (!handingOff) lastSpeech = null
            // Preserve only the original meter sample's own lifetime. A new
            // capture, real mute or expired sample immediately replaces it.
            if (lastSpeech?.let { CaptureMeter.fresh(it, System.nanoTime() / 1_000_000) } == true) add(place.entry)
            val window = reception
            if (window != null && window.round == group.active) for (rx in receivers.values) {
                val pub = rx.publication
                if (pub.muted || !playable(rx.entry, pub)) continue
                val since = maxOf(rx.since, window.since)
                if (rx.meter.active(rx.frame.sample()?.last, SystemClock.elapsedRealtime(), since)) add(rx.entry)
            }
        }
        speakers(active)
    }

    fun retryReception(entry: String, repairDecryption: Boolean = false) {
        val window = reception ?: return
        if (!connected || retired || transportClosed || !group.permitted || group.awaitingSwitch ||
            window.round != group.active || held || entry == place.entry) return
        val alias = group.activeMembers.firstOrNull { it.entry == entry }?.alias ?: return
        val participant = room.remoteParticipants.entries.firstOrNull { it.key.value == alias }?.value ?: return
        for (pub in participant.trackPublications.values.filterIsInstance<RemoteTrackPublication>()) {
            if (pub.kind != Track.Kind.AUDIO || pub.source != Track.Source.MICROPHONE || pub.muted) continue
            if (playable(entry, pub) &&
                (!repairDecryption || receivers[pub.sid]?.frame?.sample()?.authenticationFailed != true)) continue
            val receiver = receivers[pub.sid]
            if (!playoutRunning && pub.subscribed && receiver != null && receiver.track === pub.track && !repairDecryption) {
                if (window.outputRetry?.isActive != true) window.outputRetry = guarded {
                    retryPlayout(restore = ::restoreOutput, failed = audioMonitor::playoutFailed) {
                        window === reception && !retired && !transportClosed && connected && !held &&
                            !playoutRunning && group.permitted && !group.awaitingSwitch && group.active == window.round &&
                            receivers[pub.sid] === receiver && receiver.publication === pub &&
                            receiver.track === pub.track && !pub.muted && pub.subscribed
                    }
                }
                continue
            }
            pub.track?.enabled = false
            receivers.remove(pub.sid)?.close()
            if (pub.isDesired) pub.setSubscribed(false)
            failures.remove(pub.sid)
        }
        recovery.resetTracks(entry)
        refreshTracks()
    }
    // A slow or replaced track must not stall other participants' diagnostics
    // or count its packets against a new receiver.
    private suspend fun collectStats(window: ReceptionWindow): ReceptionSample = coroutineScope {
        val aliases = group.activeMembers.mapNotNull { m -> m.alias?.let { it to m.entry } }.toMap()
        val tracks = mutableListOf<Deferred<TrackDiagnostic?>>()
        val present = mutableSetOf<String>()
        val participants = mutableSetOf<String>()
        for ((identity, participant) in room.remoteParticipants) {
            val entry = aliases[identity.value]?.takeUnless { it == place.entry } ?: continue
            participants.add(entry)
            for (pub in participant.trackPublications.values.filterIsInstance<RemoteTrackPublication>()) {
                if (pub.source != Track.Source.MICROPHONE || pub.kind != Track.Kind.AUDIO) continue
                present.add(pub.sid)
                val track = pub.track
                val rx = receivers[pub.sid]
                tracks += async {
                    val report = try {
                        withTimeoutOrNull(1000) { track?.getRTCStats() }?.statsMap?.values.orEmpty()
                    } catch (_: Exception) {
                        ensureActive()
                        emptyList()
                    }
                    if (retired || window !== reception || room.remoteParticipants[identity] !== participant ||
                        pub.track !== track || participant.trackPublications[pub.sid] !== pub ||
                        receivers[pub.sid] !== rx || group.activeMembers.none { it.entry == entry && it.alias == identity.value }
                    ) return@async null
                    val inbound = report.firstOrNull { it.type == "inbound-rtp" &&
                        (it.members["kind"] == "audio" || it.members["mediaType"] == "audio") }
                    val transportID = inbound?.members?.get("transportId")
                    val transport = report.firstOrNull { it.type == "transport" && (transportID == null || it.id == transportID) }
                    val selected = transport?.members?.get("selectedCandidatePairId")
                    val pair = report.firstOrNull { it.type == "candidate-pair" && it.id == selected }
                    fun number(value: Any?) = (value as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
                    val delay = number(inbound?.members?.get("jitterBufferDelay"))
                    val count = number(inbound?.members?.get("jitterBufferEmittedCount"))
                    val buffer = if (delay != null && count != null && count > 0) trackMilliseconds(delay / count) else null
                    val sample = rx?.frame?.sample()
                    verify(sample?.failed != true, "AUDIO_ENCRYPTION_FAILED")
                    val playable = playable(entry, pub)
                    val last = sample?.last?.takeIf { playable && it > maxOf(window.since, rx.since) }
                    val decryptionFailed = sample?.authenticationFailed == true && sample.errorAt > window.since
                    TrackDiagnostic(entry, pub.subscribed, pub.muted, participant.connectionQuality.name,
                        trackMilliseconds(number(inbound?.members?.get("jitter"))),
                        trackMilliseconds(number(pair?.members?.get("currentRoundTripTime"))),
                        number(inbound?.members?.get("packetsLost"))?.toLong(), number(inbound?.members?.get("packetsReceived"))?.toLong(),
                        last, pub.encryptionType == Encryption.Type.GCM, pub.sid, decryptionFailed, SystemClock.elapsedRealtime(),
                        failures[pub.sid] === pub || !pub.subscriptionAllowed, buffer, playable, rx?.token)
                }
            }
        }
        failures.keys.retainAll(present)
        val results = tracks.awaitAll().filterNotNull()
        ReceptionSample(window.round, SystemClock.elapsedRealtime(), participants, results)
    }

    fun retire() {
        if (retired) return
        retired = true
        request.update(false, null, false)
        gate.revoke()
        stopRecording()
        runCatching { voice.intent(false, false) }
        synchronized(txLock) { tx?.close(); tx = null }
        receivers.values.forEach { it.close() }
        receivers.clear()
        voice.close()
        jobs.cancel()
        audio.detach(denoiser)
        connected = false
    }
    suspend fun close() {
        retire()
        withContext(NonCancellable + Dispatchers.IO) {
            jobs.join()
            try { room.release() } finally { denoiser.close() }
        }
        audioMonitor.captureModule = null
    }
}
