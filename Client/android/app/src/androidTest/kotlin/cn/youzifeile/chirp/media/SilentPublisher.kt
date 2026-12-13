package cn.youzifeile.chirp.media

import android.content.Context
import android.media.AudioFormat
import android.os.SystemClock
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.e2ee.withFreshAudioEncoder
import io.livekit.android.room.ChirpTransport
import io.livekit.android.room.ProtocolVersion
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.Track
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import livekit.LivekitModels.Encryption
import livekit.LivekitRtc.SignalResponse
import livekit.org.webrtc.FrameEncryptor
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/** Test sender only. There is no Android AudioRecord and no app microphone request. */
internal class SilentPublisher(private val context: Context, private val group: GroupSession) : LocalMediaPeer, ChirpTransport {
    private val silence = ByteArray(480 * 2)
    private val supplied = AtomicInteger()
    private val signalEnded = CompletableDeferred<Unit>()
    private val disconnectReported = CompletableDeferred<Unit>()
    private val pongs = AtomicInteger()
    @Volatile private var signalOpened = 0L
    @Volatile private var lastReply = 0L
    @Volatile private var signalExit = "active"
    private val options = LocalAudioTrackOptions(noiseSuppression = false, echoCancellation = false,
        autoGainControl = false, highPassFilter = false, typingNoiseDetection = false)
    @Volatile private var handoff: CaptureHandoff? = null
    @Volatile private var failure: String? = null
    private val room: Room
    private val module: JavaAudioDeviceModule
    private val voice = NativeVoice(group.core)
    private var stopped = false
    private var frame: NativeVoice.Frame? = null
    private var target: String? = null
    private var alias: String? = null

    init {
        var allocated: Room? = null
        try {
            requireNoCapturePermission(context)
            LiveKit.init(context)
            room = LiveKit.create(context, RoomOptions(), LiveKitOverrides(
                okHttpClient = group.api.outer.newBuilder().addInterceptor { error("Unexpected SDK HTTP") }.build(),
                audioOptions = AudioOptions(
                    audioHandler = NoAudioHandler(), disableAudioPrewarming = true,
                    disableCommunicationModeWorkaround = true,
                    javaAudioDeviceModuleCustomizer = { builder ->
                        builder.setAudioFormat(AudioFormat.ENCODING_PCM_16BIT)
                            .setInputSampleRate(48_000)
                            .setUseStereoInput(false)
                            .setUseHardwareAcousticEchoCanceler(false)
                            .setUseHardwareNoiseSuppressor(false)
                            .setAudioBufferCallback { buffer, format, channels, rate, bytes, timestamp ->
                                // With the recorder disabled the buffer starts empty. Supply complete
                                // silent PCM frames, including the 10 ms clock normally provided by the device.
                                buffer.clear()
                                handoff?.accept(format, channels, bytes, timestamp)
                                if (format == AudioFormat.ENCODING_PCM_16BIT && channels == 1 &&
                                    rate == 48_000 && buffer.remaining() == silence.size) {
                                    buffer.put(silence)
                                    supplied.incrementAndGet()
                                } else {
                                    failure = "unexpected PCM format"
                                    while (buffer.hasRemaining()) buffer.put(0)
                                }
                                SystemClock.sleep(10)
                                System.nanoTime()
                            }
                    },
                ),
            ))
            allocated = room
            module = room.lkObjects.audioDeviceModule as JavaAudioDeviceModule
            module.setAudioRecordEnabled(false)
            module.setSpeakerMute(true)
            checkSilent()
        } catch (e: Throwable) {
            voice.close()
            allocated?.release()
            throw e
        }
    }

    private fun checkSilent() {
        requireNoCapturePermission(context)
        check(ChirpAudioDeviceRoutes.recordingSource(module) == null)
        failure?.let { error("Silent publisher failed: $it") }
    }

    override suspend fun signal(offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>, receive: (ByteArray) -> Unit) {
        signalOpened = SystemClock.elapsedRealtime()
        try {
            group.api.signal(group.place.room, group.place.entry, offer, outgoing) { packet ->
                lastReply = SystemClock.elapsedRealtime()
                when (SignalResponse.parseFrom(packet).messageCase) {
                    SignalResponse.MessageCase.PONG, SignalResponse.MessageCase.PONG_RESP -> pongs.incrementAndGet()
                    SignalResponse.MessageCase.LEAVE -> signalExit = "leave"
                    else -> Unit
                }
                receive(packet)
            }
            if (signalExit == "active") signalExit = "returned"
        } catch (e: Exception) {
            if (signalExit == "active") signalExit = when (e) {
                is java.net.SocketTimeoutException -> "timeout"
                is java.io.EOFException -> "eof"
                is java.io.IOException -> "io"
                is kotlinx.coroutines.CancellationException -> "cancelled"
                else -> "failure"
            }
            throw e
        } finally {
            signalEnded.complete(Unit)
        }
    }

    @Synchronized override fun disconnected() {
        if (!stopped && !disconnectReported.isCompleted) {
            // Only fixed categories and time deltas. Keep packet data and exception text private.
            val now = SystemClock.elapsedRealtime()
            val frames = Throwable().stackTrace
            val source = when {
                frames.any { "startPingTimeout" in it.className } -> "ping"
                frames.any { it.methodName == "onAvailable" || "Network" in it.className } -> "network"
                frames.any { it.methodName == "onConnectionChange" } -> "ice"
                frames.any { "onLeave" in it.methodName } -> "leave"
                frames.any { "ChirpSignal" in it.className } -> "signal"
                else -> "transport"
            }
            failure = "disconnected ($source, $signalExit, after=${now - signalOpened}, " +
                "idle=${now - lastReply}, pongs=${pongs.get()})"
            voice.intent(false, false)
        }
        disconnectReported.complete(Unit)
    }

    @Synchronized override fun installSender(sender: RtpSender, identity: String) {
        check(!stopped && failure == null && identity == alias && frame == null)
        frame = voice.bind(group.place.entry, checkNotNull(target)) { handle ->
            sender.setFrameEncryptor(FrameEncryptor { handle })
        }
    }

    override suspend fun connect() {
        room.connect("wss://chirp.invalid", "", ConnectOptions(autoSubscribe = false,
            singlePeerConnection = true, protocolVersion = ProtocolVersion.v16, chirp = this))
        check(room.name == group.place.room)
        group.localAudio = { if (group.permitted) RoomAudioStatus(false, true) else null }
    }

    override fun sees(other: GroupSession): Boolean {
        checkSilent()
        if (!group.permitted || room.state != Room.State.CONNECTED) return false
        val own = group.activeMembers.singleOrNull { it.entry == group.place.entry }?.alias ?: return false
        val peer = group.activeMembers.singleOrNull { it.entry == other.place.entry }?.alias ?: return false
        check(own == room.localParticipant.identity?.value)
        return room.remoteParticipants.keys.singleOrNull()?.value == peer &&
            group.memberAudio[other.place.entry] == RoomAudioStatus(false, true)
    }

    suspend fun verifyFrames(
        progress: () -> String, onUnpublished: suspend () -> Unit, received: (Long) -> Boolean,
        beforeFirstMute: (suspend (LocalAudioTrack) -> Unit)?,
        beforeSecondMute: suspend (NativeVoice.Frame) -> Unit,
    ) {
        checkSilent()
        val capture = if (beforeFirstMute == null) options else AudioPreset.EchoOnly.options()
        val track = room.localParticipant.createAudioTrack(options = capture)
        try {
            // The app reuses one audio track after mute. Each publication must survive
            // SDP answers, stop successfully, and disappear from the receiving peer.
            repeat(2) {
                try {
                    publishAndReceive(track, progress, received)
                    if (it == 0) beforeFirstMute?.invoke(track)
                    else beforeSecondMute(synchronized(this) { checkNotNull(frame) })
                } finally {
                    voice.intent(false, false)
                    synchronized(this) { frame?.close(); frame = null; target = null }
                    room.localParticipant.unpublishTrack(track)
                }
                check(!track.enabled && room.localParticipant.trackPublications.isEmpty())
                onUnpublished()
            }
        } finally {
            track.dispose()
        }
    }

    suspend fun withdrawDuringPublication(progress: () -> String, received: (Long) -> Boolean) {
        checkSilent()
        // Room.release() owns the default track. Keep its publication in place until
        // the gateway ends this exact admission's signal stream, before releasing the SDK.
        room.audioTrackCaptureDefaults = options
        val track = room.localParticipant.getOrCreateDefaultAudioTrack()
        publishAndReceive(track, progress, received)
        check(room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track === track)
        check(!signalEnded.isCompleted && !disconnectReported.isCompleted)
        voice.intent(false, false)
        retire()
        check(group.withdraw() == ReleasedPlace.admission)
        signalEnded.await()
        disconnectReported.await()
        checkSilent()
    }

    suspend fun verifyRotation(
        track: LocalAudioTrack, other: GroupSession, checkGroups: () -> Unit, received: (Long) -> Boolean,
    ) {
        val publication = checkNotNull(room.localParticipant.getTrackPublication(Track.Source.MICROPHONE))
        val old = synchronized(this) { checkNotNull(frame) }
        val request = MicrophoneRequest()
        val previousChanged = group.changed
        var paused = false
        fun checkPublication() {
            checkGroups()
            checkSilent()
            check(room.state == Room.State.CONNECTED && publication.track === track && !publication.muted)
            check(room.localParticipant.getTrackPublication(Track.Source.MICROPHONE) === publication)
        }
        request.update(true, group.active, group.permitted)
        val initial = checkNotNull(request.current)
        check(request.confirm(initial))
        group.changed = {
            previousChanged()
            // Keep the user's request across a normal rotation, but revoke the
            // sending intent until the new round has a fresh grant and input.
            request.update(request.current != null && group.canPrepareMic, group.active, group.permitted)
            if (!request.confirmed && !paused) {
                voice.intent(false, false)
                paused = true
            }
        }
        try {
            val round = awaitScheduledRotation(other, ::checkPublication)
            val next = checkNotNull(request.current)
            check(paused && next.round == round && !request.confirmed && !request.confirm(initial))
            verifyOldBindingRejected(old)

            request.preparing()
            val fence = CaptureHandoff()
            handoff = fence
            try {
                val lease = checkNotNull(group.lease) - SystemClock.elapsedRealtime()
                check(lease > 0)
                fence.block(recording = true, leaseMillis = minOf(lease, 2_000L))
                checkPublication()
                check(group.active == round && group.permitted && request.current === next)
                track.withFreshAudioEncoder { sender ->
                    synchronized(this) {
                        check(frame === old)
                        old.close()
                        frame = null
                        target = round
                        installSender(sender, checkNotNull(room.localParticipant.identity?.value))
                    }
                    fence.resume()
                }
            } finally {
                handoff = null
            }
            val fresh = synchronized(this) { checkNotNull(frame) }
            check(fresh !== old && old.sample() == null && track.options == AudioPreset.EchoOnly.options())
            val count = supplied.get()
            check(withTimeoutOrNull(10_000) {
                // There is no hardware clock or AudioRecord. Count new synthetic PCM
                // callbacks after the encoder handoff before enabling native transmission.
                while (supplied.get() - count < 2) delay(10)
                checkPublication()
                check(group.permitted && group.active == round && request.confirm(next))
                voice.intent(true, false)
                // Old receive keys have a grace period of at most one second.
                val afterGrace = SystemClock.elapsedRealtime() + 1_100
                while (true) {
                    checkPublication()
                    check(group.permitted && group.active == round && request.confirmed)
                    val sample = checkNotNull(fresh.sample())
                    check(!sample.failed && !sample.exhausted)
                    if ((sample.last ?: 0) >= afterGrace && received(afterGrace)) break
                    delay(25)
                }
                true
            } == true) { "No freshly decrypted audio after rotation" }
        } finally {
            group.changed = previousChanged
        }
    }

    private suspend fun awaitScheduledRotation(other: GroupSession, checkPublication: () -> Unit): String {
        val initial = checkNotNull(group.active)
        val audience = checkNotNull(group.audience)
        val before = checkNotNull(group.keySchedule(false)).sample
        check(other.active == initial && other.audience == audience && before.members == 2)
        return checkNotNull(withTimeoutOrNull(75_000) {
            while (true) {
                checkPublication()
                val round = group.active
                val after = group.keySchedule(false)?.sample
                val peer = other.keySchedule(false)?.sample
                if (round != null && round != initial && round == other.active && after != null && peer != null) {
                    check(group.permitted && other.permitted && group.audience == audience && other.audience == audience)
                    check(after.reason == "scheduled_rotation" && peer.reason == after.reason)
                    check(after.number == before.number + 1 && peer.number == after.number)
                    check(after.established == before.established && peer.established == after.established)
                    check(after.switched > before.switched && peer.switched == after.switched)
                    break
                }
                delay(50)
            }
            group.active
        }) { "Scheduled rotation did not finish" }
    }

    private suspend fun verifyOldBindingRejected(old: NativeVoice.Frame) {
        val last = checkNotNull(old.sample()?.last)
        val start = SystemClock.elapsedRealtime()
        check(start - last in 0L..5_000L)
        val count = supplied.get()
        // Negative probe with generated silence only. Even when intent is briefly
        // enabled under the new grant, a callback bound to the old round must fail.
        voice.intent(true, false)
        try {
            check(withTimeoutOrNull(1_000) {
                while (true) {
                    checkSilent()
                    val sample = checkNotNull(old.sample())
                    check(!sample.failed && !sample.exhausted && sample.last == last)
                    if (sample.errorAt > start && supplied.get() - count >= 3) break
                    delay(10)
                }
                true
            } == true) { "Old capture round did not reject a fresh encoder callback" }
        } finally {
            voice.intent(false, false)
        }
    }

    private suspend fun publishAndReceive(track: LocalAudioTrack, progress: () -> String, received: (Long) -> Boolean) {
        checkSilent()
        val round = checkNotNull(group.active)
        check(group.permitted)
        synchronized(this) {
            alias = checkNotNull(room.localParticipant.identity?.value)
            target = round
        }
        voice.intent(false, false)
        val before = supplied.get()
        check(withTimeoutOrNull(12_000) {
            track.start()
            check(room.localParticipant.publishAudioTrack(track, AudioTrackPublishOptions(dtx = false, red = false)))
            val pub = checkNotNull(room.localParticipant.getTrackPublication(Track.Source.MICROPHONE))
            check(pub.track === track && pub.encryptionType == Encryption.Type.GCM && !pub.muted)
            check(group.permitted && group.active == round)
            checkSilent()
            val start = SystemClock.elapsedRealtime()
            val binding = synchronized(this@SilentPublisher) {
                check(!stopped && failure == null)
                checkNotNull(frame).also { voice.intent(true, false) }
            }
            while (true) {
                checkSilent()
                check(group.permitted && group.active == round)
                val sample = checkNotNull(binding.sample())
                check(!sample.failed && !sample.exhausted)
                if (supplied.get() - before >= 2 && (sample.last ?: 0) >= start && received(start)) break
                delay(25)
            }
            true
        } == true) {
            val encrypted = synchronized(this) { frame?.sample()?.last != null }
            "Silent RTP timeout (PCM=${supplied.get() - before}, encrypted=$encrypted, ${progress()})"
        }
    }

    private fun retire() {
        group.localAudio = { null }
        synchronized(this) {
            if (stopped) return
            stopped = true
            frame?.close()
            frame = null
            target = null
            voice.close()
        }
    }

    override suspend fun close() {
        retire()
        withContext(Dispatchers.IO) { room.release() }
        check(room.state == Room.State.DISCONNECTED)
    }
}
