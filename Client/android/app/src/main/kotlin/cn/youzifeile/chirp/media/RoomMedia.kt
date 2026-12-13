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
import livekit.LivekitModels.Encryption
import livekit.org.webrtc.AudioTrackSink
import livekit.org.webrtc.FrameDecryptor
import livekit.org.webrtc.FrameEncryptor
import livekit.org.webrtc.RtpSender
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
    private val audioMonitor: RoomAudioMonitor, private val fault: (String) -> Unit,
    private val microphoneChanged: (Boolean, String?) -> Unit, private val speakers: (Set<String>) -> Unit,
    private val audioReady: () -> Unit, private val diagnostics: (ReceptionSample, Long) -> Unit,
) : ChirpTransport {
    private val place = group.place
    private val gate = MediaGate()
    private val capture = CaptureHandoff()
    private val denoiser = RNNoiseProcessor(gate, audio.settings)
    private val voice = NativeVoice(group.core)
    private val room: Room
    private val jobs = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(jobs + Dispatchers.Main.immediate)
    private val micUpdates = Channel<Unit>(Channel.CONFLATED)
    private val failures = mutableMapOf<String, RemoteTrackPublication>()
    private val recovery = DecryptionRecovery()
    private class Receiver(
        val entry: String, val publication: RemoteTrackPublication, val track: RemoteAudioTrack, val frame: NativeVoice.Frame,
    ) {
        val meter = VoiceActivity(SystemClock.elapsedRealtime())
        private val sink = AudioTrackSink { data, bits, _, channels, frames, _ ->
            meter.render(data, bits, channels, frames, SystemClock.elapsedRealtime())
        }
        private var gain: Double? = null
        init {
            try { track.addSink(sink) } catch (e: Throwable) { frame.close(); throw e }
        }

        fun play(enabled: Boolean, volume: Float) {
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
    @Volatile private var targetRound: String? = null
    @Volatile private var localAlias: String? = null
    @Volatile private var retired = false
    @Volatile private var transportClosed = false
    private val request = MicrophoneRequest()
    private var listening = true
    private var held = false
    private var volumes: Map<String, Float> = emptyMap()
    private class ReceptionWindow(val round: String, val since: Long = SystemClock.elapsedRealtime()) {
        var outputRetry: Job? = null
    }
    private var reception: ReceptionWindow? = null
    private var awaitingPlayback = false
    private var playoutRunning = false
    private var outputFailed = false
    private var appliedIntent: RoomAudioStatus? = null
    private var recording = false
    var connected = false
        private set
    val micOn get() = !transportClosed && request.confirmed && gate.micAllowed && !gate.systemMuted && gate.remaining() > 0 &&
        capture.receivingFreshAudio && denoiser.reading.processing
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
                        audioProcessorOptions = AudioProcessorOptions(capturePostProcessor = denoiser),
                        javaAudioDeviceModuleCustomizer = { builder ->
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
                            builder.setAudioBufferCallback { buffer, format, channels, _, bytesRead, time ->
                                val fresh = capture.accept(format, channels, bytesRead, time)
                                if (!fresh || !gate.micAllowed || gate.systemMuted || gate.remaining() == 0L) {
                                    for (i in 0 until buffer.limit()) buffer.put(i, 0)
                                }
                                time
                            }
                        },
                    ),
                ),
            )
            allocated = room
            val module = room.lkObjects.audioDeviceModule as JavaAudioDeviceModule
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
        val attempt = request.current ?: return
        gate.micAllowed = false
        guarded { revokeMicrophone(attempt, "MICROPHONE_UNAVAILABLE") }
    }
    private fun revokeMicrophone(attempt: MicrophoneRequest.Attempt, reason: String) {
        if (retired || !request.reject(attempt)) return
        gate.micAllowed = false
        intent()
        // Clear both owners before a conflated update can retry a failed open.
        microphoneChanged(false, reason)
        micUpdates.trySend(Unit)
    }
    private fun playoutChanged(running: Boolean) {
        guarded {
            if (retired) return@guarded
            playoutRunning = running
            if (running) outputFailed = false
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
        room.restartChirpPlayout()
        while (!retired && !playoutRunning && receivers.values.any { !it.publication.muted && it.publication.subscribed }) delay(25)
        currentCoroutineContext().ensureActive()
        verify(!retired, "MEDIA_DISCONNECTED")
    }
    private fun guarded(action: suspend CoroutineScope.() -> Unit) = scope.launch {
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
            runCatching { voice.intent(false, false) }
            scope.launch { if (!retired) fault("MEDIA_DISCONNECTED") }
        }
    }
    override fun installSender(sender: RtpSender, identity: String) = synchronized(txLock) {
        val round = targetRound ?: invalid("GROUP_STATE_CHANGED")
        verify(!retired && !transportClosed && identity == localAlias, "INVALID_MEDIA_IDENTITY")
        tx?.close()
        tx = voice.bind(place.entry, round) { handle -> sender.setFrameEncryptor(FrameEncryptor { handle }) }
        txRound = round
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
                            request.current?.let { revokeMicrophone(it, "MICROPHONE_UNAVAILABLE") }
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
                if (own != null) {
                    verify(own == alias, "INVALID_MEDIA_IDENTITY")
                    break
                }
                delay(25)
            }
        }
        localAlias = alias
        connected = true
        guarded { for (update in micUpdates) applyMic() }
        guarded {
            while (isActive) {
                request.current?.let {
                    if (!microphonePermitted) revokeMicrophone(it, "MICROPHONE_PERMISSION")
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

    fun update(mic: Boolean, listen: Boolean, onHold: Boolean, systemMute: Boolean, volume: Map<String, Float>) {
        if (retired || transportClosed) return
        val outputChanged = listening != listen || held != onHold
        listening = listen
        held = onHold
        volumes = volume
        gate.systemMuted = systemMute
        val round = group.active
        val valid = connected && group.permitted
        request.update(mic && !onHold && !systemMute, round, valid)
        if (round != targetRound || !valid || request.current == null) gate.micAllowed = false
        gate.until = if (valid && !onHold) group.lease ?: 0 else 0
        val listeningRound = round?.takeIf { valid && !group.awaitingSwitch && !onHold && listen }
        if (listeningRound != reception?.round) {
            reception?.outputRetry?.cancel()
            reception = listeningRound?.let { ReceptionWindow(it) }
            recovery.observe(emptyList(), SystemClock.elapsedRealtime())
            failures.clear()
        }
        if (outputChanged) room.setSpeakerMute(!listen || onHold)
        if (connected) {
            val me = group.activeMembers.firstOrNull { it.entry == place.entry }
            if (me != null) verify(me.alias == localAlias, "INVALID_MEDIA_IDENTITY")
            // Rust alone decides if a previously granted receive grace is still alive.
            intent()
            refreshTracks()
            micUpdates.trySend(Unit)
        }
    }
    private fun intent() {
        val value = RoomAudioStatus(micOn, !transportClosed && listening && !held && group.active != null)
        if (appliedIntent != value) {
            voice.intent(value.microphone, value.listening)
            appliedIntent = value
        }
    }

    private fun microphone() = room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
    private fun stopMic() {
        gate.micAllowed = false
        targetRound = null
        if (!retired) intent()
        synchronized(txLock) { tx?.close(); tx = null; txRound = null }
        microphone()?.let { room.localParticipant.unpublishTrack(it) }
        if (recording) denoiser.resetCapture()
        recording = false
    }
    private suspend fun applyMic() {
        if (retired) return
        val attempt = request.current
        if (attempt == null) {
            stopMic()
            microphoneChanged(false, null)
            return
        }
        val round = attempt.round
        fun authorized() = !retired && !transportClosed && request.current === attempt && !held && !gate.systemMuted &&
            group.active == round && group.permitted && gate.remaining() > 0
        if (round == exhaustedRound) return revokeMicrophone(attempt, "AUDIO_ROUND_EXHAUSTED")
        if (!microphonePermitted) return revokeMicrophone(attempt, "MICROPHONE_PERMISSION")
        if (!authorized()) return
        if (request.confirmed && gate.micAllowed && audio.state.value.changingPreset) return
        if (micOn && synchronized(txLock) { txRound == round }) {
            intent()
            return
        }
        try {
            gate.micAllowed = false
            request.preparing()
            intent()
            val old = microphone()
            if (old == null) {
                capture.resume()
                targetRound = round
                denoiser.resetCapture()
                verify(room.localParticipant.setMicrophoneEnabled(true), "MICROPHONE_UNAVAILABLE")
                recording = true
            } else {
                capture.block(recording, minOf(gate.remaining(), 2000L))
                if (!authorized()) return
                targetRound = round
                old.withFreshAudioEncoder { sender ->
                    denoiser.resetCapture()
                    installSender(sender, localAlias ?: invalid("INVALID_MEDIA_IDENTITY"))
                    capture.resume()
                }
            }
            currentCoroutineContext().ensureActive()
            if (!authorized()) return
            if (!microphonePermitted) return revokeMicrophone(attempt, "MICROPHONE_PERMISSION")
            val publication = room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)
            val track = microphone() ?: invalid("MICROPHONE_UNAVAILABLE")
            verify(publication?.encryptionType == Encryption.Type.GCM &&
                synchronized(txLock) { tx != null && txRound == round }, "AUDIO_ENCRYPTION_FAILED")
            verify(publication?.muted == false, "MICROPHONE_UNAVAILABLE")
            // LiveKit keeps the default local track after unpublishing it on
            // mute. A preset chosen while muted only updated the room defaults.
            val options = audio.settings.preset.options()
            if (track.options != options) track.applyOptions(options).getOrThrow()
            audio.resetObservation(denoiser)
            gate.micAllowed = true
            // Starting a recorder does not prove a fresh PCM buffer crossed the capture fence.
            // Keep native Tx disabled until the capture and processing callbacks agree.
            withTimeout(3_000) {
                while (gate.micAllowed && authorized()) {
                    val input = denoiser.reading
                    verify(!input.failed, "MICROPHONE_UNAVAILABLE")
                    if (capture.receivingFreshAudio && input.processing && input.preset == audio.settings.preset &&
                        audio.state.value.applied) {
                        if (!microphonePermitted) return@withTimeout revokeMicrophone(attempt, "MICROPHONE_PERMISSION")
                        if (!audioMonitor.checkCapture()) return@withTimeout
                        if (!request.confirm(attempt)) return@withTimeout
                        intent()
                        microphoneChanged(true, null)
                        break
                    }
                    delay(25)
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChirpException && e.code in setOf("INVALID_MEDIA_IDENTITY", "AUDIO_ENCRYPTION_FAILED")) throw e
            revokeMicrophone(attempt, when {
                !microphonePermitted -> "MICROPHONE_PERMISSION"
                audio.state.value.unconfirmed -> "AUDIO_PRESET_FAILED"
                else -> "MICROPHONE_UNAVAILABLE"
            })
        }
    }

    private fun playable(entry: String, pub: RemoteTrackPublication): Boolean {
        val rx = receivers[pub.sid] ?: return false
        return playoutRunning && rx.entry == entry && rx.publication === pub && rx.track === pub.track &&
            pub.subscribed && rx.track.enabled
    }

    // A silent microphone (including Opus DTX) need not produce a packet to be ready.
    // Consult the live publications, not the last periodic stats or just the signaling connection.
    fun readyToListen(): Boolean {
        if (!connected || retired) return false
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
        val bridging = group.canPrepareMic
        val installed = mutableSetOf<String>()
        val present = mutableSetOf<String>()
        for ((identity, participant) in room.remoteParticipants) {
            val entry = aliases[identity.value]?.takeIf { it != place.entry }
            val publications = participant.trackPublications.values.filterIsInstance<RemoteTrackPublication>()
            for (pub in publications) {
                val audio = pub.kind == Track.Kind.AUDIO && pub.source == Track.Source.MICROPHONE
                if (entry != null && audio && pub.encryptionType != Encryption.Type.GCM) invalid("REMOTE_TRACK_UNENCRYPTED")
                val subscribe = (permitted || bridging && pub.isDesired) && entry != null && audio &&
                    pub.subscriptionAllowed && pub.encryptionType == Encryption.Type.GCM
                if (pub.isDesired != subscribe) pub.setSubscribed(subscribe)
                val track = pub.track as? RemoteAudioTrack ?: continue
                if (!subscribe || !pub.subscribed) {
                    track.enabled = false
                    continue
                }
                verify(present.add(entry), "INVALID_MEDIA_IDENTITY")
                val old = receivers[pub.sid]
                if (old == null || old.track !== track || old.publication !== pub || old.entry != entry) {
                    track.enabled = false
                    old?.close()
                    track.installChirpReceiver { rtp ->
                        val frame = voice.bind(entry, null) { handle -> rtp.setFrameDecryptor(FrameDecryptor { handle }) }
                        receivers[pub.sid] = Receiver(entry, pub, track, frame)
                    }
                }
                installed.add(pub.sid)
                receivers.getValue(pub.sid).play(listening && !held, volumes[entry] ?: 1f)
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
            speakers(emptySet())
            return
        }
        val active = buildSet {
            if (micOn) {
                val input = denoiser.reading
                if (if (audio.settings.activation) input.open else input.db >= -45f) add(place.entry)
            }
            val window = reception
            if (listening && window != null && window.round == group.active) for (rx in receivers.values) {
                val pub = rx.publication
                if (pub.muted || !pub.subscribed || pub.track !== rx.track) continue
                val stamp = rx.frame.sample()?.last?.takeIf { it > window.since }
                if (rx.meter.active(stamp, SystemClock.elapsedRealtime(), window.since)) add(rx.entry)
            }
        }
        speakers(active)
    }

    fun retryReception(entry: String, repairDecryption: Boolean = false) {
        val window = reception ?: return
        if (!connected || retired || transportClosed || !group.permitted || group.awaitingSwitch ||
            window.round != group.active || held || !listening || entry == place.entry) return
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
                        window === reception && !retired && !transportClosed && connected && listening && !held &&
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
                    val last = sample?.last?.takeIf { playable && it > window.since }
                    val first = sample?.first?.takeIf { playable && it > window.since }
                    val failure = if (sample?.authenticationFailed == true && sample.errorAt > window.since)
                        VoiceFailure.DecryptionFailed else null
                    TrackDiagnostic(entry, pub.subscribed, pub.muted, participant.connectionQuality.name,
                        trackMilliseconds(number(inbound?.members?.get("jitter"))),
                        trackMilliseconds(number(pair?.members?.get("currentRoundTripTime"))),
                        number(inbound?.members?.get("packetsLost"))?.toLong(), number(inbound?.members?.get("packetsReceived"))?.toLong(),
                        last, pub.encryptionType == Encryption.Type.GCM, pub.sid, failure, SystemClock.elapsedRealtime(),
                        failures[pub.sid] === pub || !pub.subscriptionAllowed, first, buffer, last, playable)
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
        targetRound = null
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
