package cn.youzifeile.chirp.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import cn.youzifeile.chirp.ui.hasLocalAccess
import io.livekit.android.room.Room
import io.livekit.android.room.restartChirpPlayout
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes

/** Only the disposable, debug emulator fixture calls this. Never ask for recording permission. */
internal fun requireNoCapturePermission(context: Context) {
    check(context.hasLocalAccess()) {
        "Local LiveKit UDP needs ACCESS_LOCAL_NETWORK on API 37+ on the dedicated emulator"
    }
    check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_DENIED) {
        "Run the LiveKit fixture on a dedicated emulator before granting microphone permission"
    }
}

internal interface LocalMediaPeer {
    suspend fun connect()
    fun sees(other: GroupSession): Boolean
    suspend fun close()
}

private class SilentPeer(private val context: Context, scope: CoroutineScope, private val group: GroupSession) : LocalMediaPeer {
    private var failure: String? = null
    private var sample: ReceptionSample? = null
    private var call = CallState(phase = CallPhase.Connected, entryID = group.place.entry, systemMuted = true)
    private val audio = AudioControl(context, busy = { true })
    private val monitor = RoomAudioMonitor(context, audio.state, { failure = "playback interrupted" }, { failure = "audio takeover" })
    private val media = RoomMedia(context, group, scope, audio, monitor,
        warning = WarningGate(scope, SystemClock::elapsedRealtime, { group.security.scope }) {},
        fault = { failure = it },
        captureAllowed = { false },
        microphoneChanged = { on, error -> if (on || error != null) failure = error ?: "unexpected microphone" },
        speakers = { if (it.isNotEmpty()) failure = "unexpected speaker" },
        audioReady = {},
        diagnostics = { value, _ -> sample = value })

    // Room.connect can finish the signalling handshake before the WebRTC peer connects.
    // Observe the SDK's actual state in this debug-only test without exposing it in the app.
    private val sdk by lazy {
        RoomMedia::class.java.getDeclaredField("room").apply { isAccessible = true }.get(media) as Room
    }

    private fun sync() = media.update(mic = false, onHold = call.held,
        systemMute = true, volume = emptyMap())

    override suspend fun connect() {
        group.changed = ::sync
        group.localAudio = { if (group.permitted && media.connected) call.reportedAudio(media.micOn) else null }
        media.connect()
        // An unrelated network's loss/availability used to tear down two healthy peers.
        // Verify the pinned SDK has not subscribed this room to its global reconnect trigger.
        val manager = Room::class.java.getDeclaredField("networkCallbackManager")
            .apply { isAccessible = true }.get(sdk)
        val subscribed = manager.javaClass.getDeclaredField("isRegistered")
            .apply { isAccessible = true }.get(manager) as AtomicBoolean
        check(!subscribed.get())
        sync()
    }

    private fun checkSilent() {
        failure?.let { error("LiveKit peer failed: $it") }
        requireNoCapturePermission(context)
        check(!media.micOn && !audio.state.value.reading.processing)
        check(ChirpAudioDeviceRoutes.recordingSource(checkNotNull(monitor.captureModule)) == null)
        check(sdk.localParticipant.trackPublications.isEmpty())
    }

    override fun sees(other: GroupSession): Boolean {
        checkSilent()
        if (sdk.remoteParticipants.values.any { it.trackPublications.isNotEmpty() }) return false
        if (!group.permitted || !media.connected || sdk.state != Room.State.CONNECTED) return false
        val own = group.activeMembers.singleOrNull { it.entry == group.place.entry }?.alias ?: return false
        val peer = group.activeMembers.singleOrNull { it.entry == other.place.entry }?.alias ?: return false
        check(own != peer && own != group.place.entry && peer != other.place.entry)
        check(sdk.localParticipant.identity?.value == own)
        if (sdk.remoteParticipants.keys.singleOrNull()?.value != peer) return false
        // Require both the ordered audio reports and the application's alias-to-entry projection.
        val recent = sample ?: return false
        return recent.current(group.active, SystemClock.elapsedRealtime()) && recent.tracks.isEmpty() &&
            recent.participants == setOf(other.place.entry) && media.readyToListen() &&
            group.memberAudio[other.place.entry] == RoomAudioStatus(false, true)
    }

    fun receivedFrames(other: GroupSession, started: Long): Boolean {
        checkSilent()
        check(group.permitted && group.active == other.active && sdk.state == Room.State.CONNECTED)
        val recent = sample ?: return false
        if (!recent.current(group.active, SystemClock.elapsedRealtime()) || recent.at < started) return false
        val track = recent.tracks.singleOrNull() ?: return false
        check(track.identity == other.place.entry && track.encrypted && !track.decryptionFailed)
        return track.subscribed && !track.muted && track.playable && (track.received ?: 0) >= 2 &&
            (track.lastDecryptedAt ?: 0) >= started && media.readyToListen()
    }

    fun currentTrack() = checkNotNull(sample?.tracks?.singleOrNull())

    // Diagnostics intentionally stop during a system hold. Inspect the installed receiver
    // separately so a frozen diagnostic alone cannot pass the no-decryption assertion.
    private fun receiverFrame(trackID: String): NativeVoice.Frame {
        val receivers = RoomMedia::class.java.getDeclaredField("receivers")
            .apply { isAccessible = true }.get(media) as Map<*, *>
        val receiver = checkNotNull(receivers[trackID])
        return receiver.javaClass.getDeclaredField("frame")
            .apply { isAccessible = true }.get(receiver) as NativeVoice.Frame
    }

    suspend fun verifyListening(other: GroupSession, sender: NativeVoice.Frame, checkGroups: () -> Unit) {
        val round = checkNotNull(group.active)
        val sid = currentTrack().trackID
        val peer = sdk.remoteParticipants.values.single()
        val publication = checkNotNull(peer.trackPublications[sid])
        val track = checkNotNull(publication.track)
        val receiver = receiverFrame(sid)
        check(track.enabled && receiver.sample()?.last != null)

        // Exercise the actual WebRTC output while the sender keeps publishing silence.
        // Merely changing the builder or the Activity's volume stream cannot pass this.
        val module = checkNotNull(monitor.captureModule)
        val original = checkNotNull(ChirpAudioDeviceRoutes.playoutTarget(module))
        val first = if (original.streamType == RoomOutput.Speaker.stream) RoomOutput.Speaker else RoomOutput.Communication
        for (route in listOf(RoomOutput.entries.single { it != first }, first)) {
            sdk.restartChirpPlayout(route.attributes())
            check(withTimeoutOrNull(4_000) {
                while (ChirpAudioDeviceRoutes.playoutTarget(module)?.streamType != route.stream) delay(25)
                true
            } == true) { "WebRTC did not switch to ${route.name}" }
            checkSilent()
        }

        suspend fun apply(next: CallState, audible: Boolean) {
            val before = checkNotNull(sample)
            val packets = checkNotNull(currentTrack().received)
            call = next
            sync()
            // A previously accepted callback can finish publishing its timestamp after sync.
            // Compare to the completed gate transition, not the last one-second stats snapshot.
            val boundary = SystemClock.elapsedRealtime()
            val fresh = boundary + 200L
            val expected = RoomAudioStatus(false, audible)
            check(call.reportedAudio(media.micOn) == expected && !call.wantsMic)
            while (true) {
                checkGroups()
                checkSilent()
                check(group.permitted && other.permitted && group.active == round && other.active == round)
                check(media.connected && sdk.state == Room.State.CONNECTED)
                check(peer.trackPublications[sid] === publication && publication.track === track)
                check(publication.subscribed && !publication.muted && track.enabled == audible)
                val rx = checkNotNull(receiver.sample())
                val tx = checkNotNull(sender.sample())
                check(!rx.failed && !rx.authenticationFailed && !tx.failed && !tx.exhausted)
                if (!audible) {
                    check(sample === before && checkNotNull(rx.last) <= boundary) {
                        "Reception advanced while listening was suspended"
                    }
                }
                // The other side must keep encrypting and see the V6 audio report. Inbound
                // RTP packets may still arrive while playback and decryption are disabled.
                if ((tx.last ?: 0L) >= fresh && other.memberAudio[group.place.entry] == expected) {
                    if (!audible) break
                    if (sample !== before && receivedFrames(other, fresh)) {
                        val current = currentTrack()
                        check(current.trackID == sid)
                        if (checkNotNull(current.received) > packets) break
                    }
                }
                delay(50)
            }
        }

        check(withTimeoutOrNull(20_000) {
            repeat(2) {
                apply(call.interrupted(), audible = false)
                check(call.held)
                call = call.copy(resumingAudio = true)
                media.restoreOutput()
                check(!track.enabled)
                apply(call.copy(held = false, resumingAudio = false), audible = true)
            }
            true
        } == true) { "System interruption did not settle (held=${call.held})" }
    }

    fun receptionProgress(): String {
        val track = sample?.tracks?.singleOrNull() ?: return "no remote track"
        return "subscribed=${track.subscribed}, playable=${track.playable}, " +
            "packets=${track.received}, decrypted=${track.lastDecryptedAt != null}"
    }

    fun aloneAfter(previousRound: String): Boolean {
        checkSilent()
        check(media.connected && sdk.state == Room.State.CONNECTED)
        if (!group.permitted || group.active == previousRound || sdk.remoteParticipants.isNotEmpty()) return false
        val me = group.activeMembers.singleOrNull() ?: return false
        val recent = sample ?: return false
        return me.entry == group.place.entry && me.alias == sdk.localParticipant.identity?.value &&
            group.memberAudio.isEmpty() && recent.current(group.active, SystemClock.elapsedRealtime()) &&
            recent.participants.isEmpty() && recent.tracks.isEmpty() && media.readyToListen()
    }

    override suspend fun close() {
        group.changed = {}
        group.localAudio = { null }
        media.close()
        check(!media.connected && monitor.captureModule == null && sdk.state == Room.State.DISCONNECTED)
    }
}

internal suspend fun withLocalLiveKit(
    context: Context, a: GroupSession, b: GroupSession, checkGroups: () -> Unit,
    onFrames: (() -> Unit)?, onRotation: (() -> Unit)?, onPeerExit: (() -> Unit)?, exchange: suspend () -> Unit,
) = coroutineScope {
    requireNoCapturePermission(context)
    val left = SilentPeer(context, this, a)
    try {
        val right: LocalMediaPeer = if (onFrames == null) SilentPeer(context, this, b)
        else SilentPublisher(context, b)
        try {
            suspend fun verifyBoth() {
                check(withTimeoutOrNull(20_000) {
                    while (true) {
                        checkGroups()
                        val active = left.sees(b)
                        if (right.sees(a) && active && a.active == b.active) break
                        delay(50)
                    }
                    true
                } == true) { "Both LiveKit peers must connect and observe each other's admission" }
            }
            check(withTimeoutOrNull(25_000) {
                left.connect()
                right.connect()
                true
            } == true) { "LiveKit signalling did not finish" }
            verifyBoth()
            exchange()
            verifyBoth()
            if (right is SilentPublisher) {
                fun received(started: Long): Boolean {
                    checkGroups()
                    return left.receivedFrames(b, started)
                }
                right.verifyFrames(left::receptionProgress, ::verifyBoth, ::received,
                    beforeFirstMute = if (onRotation == null) null else ({ track ->
                        // Keep the same publication across two successive scheduled rotations.
                        repeat(2) {
                            val original = left.currentTrack()
                            right.verifyRotation(track, a, checkGroups) { afterGrace ->
                                if (!received(afterGrace)) false else {
                                    val fresh = left.currentTrack()
                                    check(fresh.trackID == original.trackID)
                                    checkNotNull(fresh.received) > checkNotNull(original.received)
                                }
                            }
                            onRotation()
                        }
                    }), beforeSecondMute = { sender -> left.verifyListening(b, sender, checkGroups) })
                checkNotNull(onFrames).invoke()
                if (onPeerExit != null) {
                    val previous = checkNotNull(a.active)
                    check(withTimeoutOrNull(25_000) {
                        right.withdrawDuringPublication(left::receptionProgress, ::received)
                        while (!left.aloneAfter(previous)) {
                            checkGroups()
                            delay(50)
                        }
                        checkGroups()
                        true
                    } == true) { "Signal shutdown and fresh single-member audio state required" }
                    onPeerExit()
                }
            }
        } finally {
            withContext(NonCancellable) { right.close() }
        }
    } finally {
        withContext(NonCancellable) { left.close() }
    }
}
