package cn.youzifeile.chirp.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.telecom.CallEndpointCompat
import cn.youzifeile.chirp.data.ChirpException
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LogOutcome
import cn.youzifeile.chirp.data.verify
import io.livekit.android.AudioOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.track.LocalAudioTrackOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import livekit.org.webrtc.*
import livekit.org.webrtc.audio.AudioProcessingImplementation
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

internal data class AudioDevice(val id: Int, val name: String, val type: Int) {
    val builtInOutput get() = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
        type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
}
internal const val MIC_TEST_DURATION_MS = 10_000L
internal enum class MicrophoneTestPhase { Idle, Starting, Measuring, Stopping, PreparingPlayback, Playing }
internal data class AudioState(
    val preset: AudioPreset = AudioPreset.RNNoise,
    val activation: Boolean = false,
    val threshold: Float = -45f,
    val reading: CaptureReading = CaptureReading(),
    val inputs: List<AudioDevice> = emptyList(),
    val input: Int = 0,
    val actualInput: AudioDevice? = null,
    val outputs: List<AudioDevice> = emptyList(),
    val output: Int = 0,
    // Null follows Chirp's initial speaker preference. Zero explicitly follows Android.
    val preferredOutput: Int? = null,
    val test: MicrophoneTestPhase = MicrophoneTestPhase.Idle,
    val progress: Float = 0f,
    val error: String? = null,
    val applied: Boolean = false,
    val unconfirmed: Boolean = false,
    val changingPreset: Boolean = false,
    val fellBack: Boolean = false,
    val cleanupFailed: Boolean = false,
) {
    val actualOutput: AudioDevice?
        get() = outputs.singleOrNull { it.id == output && output != 0 }

    val selectedOutput: AudioDevice?
        get() = when (preferredOutput) {
            null -> if (outputs.all { it.builtInOutput }) outputs.singleOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else null
            0 -> null
            else -> outputs.singleOrNull { it.id == preferredOutput }
        }

    fun acceptsInput(id: Int?, previous: Int?): Boolean {
        if (id == null || id <= 0 || input != 0 && input != id) return false
        val source = inputs.singleOrNull { it.id == id } ?: return false
        // Some handsets route voice through different built-in microphones for
        // the earpiece and speaker. The input callback can precede the output.
        if (previous != null && previous != id) {
            return input == 0 && actualOutput?.builtInOutput == true &&
                source.type == AudioDeviceInfo.TYPE_BUILTIN_MIC &&
                inputs.singleOrNull { it.id == previous }?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
        // A Bluetooth call must not silently fall back to the handset mic.
        return !actualOutput.isBluetooth() || source.isBluetooth()
    }

    fun observedDevices(inputs: List<AudioDevice>, outputs: List<AudioDevice>, actualOutput: Int): AudioState {
        val lostInput = input != 0 && inputs.none { it.id == input }
        val lostOutput = preferredOutput != null && preferredOutput != 0 && outputs.none { it.id == preferredOutput }
        return copy(inputs = inputs, outputs = outputs, output = actualOutput,
            input = if (lostInput) 0 else input, preferredOutput = if (lostOutput) 0 else preferredOutput,
            fellBack = lostInput || lostOutput || fellBack)
    }

    // AudioManager IDs cannot be compared with Telecom's endpoint UUIDs.
    // Carry a built-in choice into the call only if there is no headset.
    fun initialEndpoint(current: Int, available: List<Int>): Int? {
        if (current !in available ||
            outputs.any { !it.builtInOutput } ||
            available.any { it != CallEndpointCompat.TYPE_SPEAKER && it != CallEndpointCompat.TYPE_EARPIECE }) return null
        val target = when (selectedOutput?.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallEndpointCompat.TYPE_SPEAKER
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallEndpointCompat.TYPE_EARPIECE
            else -> return null
        }
        return target.takeIf { current != target && available.count { type -> type == target } == 1 }
    }
}

internal fun AudioPreset.options() = LocalAudioTrackOptions(noiseSuppression = webRtcNoise,
    echoCancellation = true, autoGainControl = true, typingNoiseDetection = false)

internal fun LocalParticipant.processing(): PresetObservation? {
    val state = chirpAudioProcessing()?.takeIf { it.hasAudioProcessingModule } ?: return null
    val noise = when (state.noiseSuppression.effective) {
        AudioProcessingImplementation.SOFTWARE -> true
        AudioProcessingImplementation.DISABLED -> false
        else -> null
    }
    return PresetObservation(state.echoCancellation.effective == AudioProcessingImplementation.SOFTWARE, noise,
        state.autoGainControl.effective == AudioProcessingImplementation.SOFTWARE)
}

private fun AudioDeviceInfo.display() = AudioDevice(id, productName.toString(), type)
internal fun AudioDevice?.isBluetooth() = this != null &&
    (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET)

internal class AudioControl(
    private val context: Context,
    private val busy: () -> Boolean,
    private val changingAudio: () -> Boolean = { false },
    private val presetBlocked: () -> Boolean = changingAudio,
    private val inputChanged: () -> Unit = {},
    private val unrecoverable: (String) -> Unit = {},
) {
    val settings = CaptureSettings()
    private val mutable = MutableStateFlow(AudioState())
    val state = mutable.asStateFlow()
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = context.getSystemService(AudioManager::class.java)
    private var processor: RNNoiseProcessor? = null
    private var metering: Job? = null
    private var lastObservation = -1L
    private var inputTarget: ((AudioDeviceInfo?) -> Unit)? = null
    private var presetTarget: ((AudioPreset) -> Unit)? = null
    private var settingsOwner: String? = null
    private var modeBefore: Int? = null
    private var testJob: Job? = null
    private var testOwner: String? = null
    private var sampleDeadline = 0L
    private var playback: Job? = null
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
    }
    private val outputChanged = AudioManager.OnCommunicationDeviceChangedListener { refreshDevices() }
    private val modeChanged = AudioManager.OnModeChangedListener { mode ->
        if (mode != AudioManager.MODE_NORMAL && mode != AudioManager.MODE_IN_COMMUNICATION &&
            state.value.test != MicrophoneTestPhase.Idle) {
            stopTest()
            reportError("AUDIO_TEST_INTERRUPTED")
        }
    }

    init {
        manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        refreshDevices()
    }

    fun reportError(code: String) = mutable.update { it.copy(error = code) }

    fun retryPreset() {
        if (!state.value.unconfirmed || state.value.changingPreset) return
        val selected = settings.selected
        jobs.launch {
            try { change(selected.preset, selected.activation, selected.threshold, reapply = true) }
            catch (e: ChirpException) { reportError(e.code) }
        }
    }

    suspend fun change(preset: AudioPreset, activation: Boolean, threshold: Float, reapply: Boolean = false) {
        verify(!state.value.changingPreset, "AUDIO_TEST_BUSY")
        val owner = processor
        val previous = settings.selected
        if (previous.preset != preset || reapply) verify(!presetBlocked(), "AUDIO_PRESET_FAILED")
        if (owner == null || !owner.capturing || (previous.preset == preset && !reapply)) {
            configure(preset, activation, threshold, reapply)
            return
        }
        val apply = presetTarget ?: throw ChirpException("AUDIO_PRESET_FAILED")
        val next = CaptureSettings.Selection(preset, activation, activationThreshold(threshold))
        mutable.update { it.copy(changingPreset = true, applied = false, unconfirmed = false, error = null) }
        var confirmed = false
        try {
            applyLivePreset(previous, next, current = { processor === owner }, install = { choice ->
                apply(choice.preset)
                owner.tryPreset(choice)
                resetObservation(owner)
            }) {
                withTimeoutOrNull(3_000) {
                    while (processor === owner && owner.capturing) {
                        if (state.value.applied && state.value.reading.preset == preset) return@withTimeoutOrNull true
                        delay(25)
                    }
                    false
                } == true
            }
            confirmed = true
            LogEvent.selectPreset.record()
        } catch (e: ChirpException) {
            LogEvent.selectPreset.record(LogOutcome.failed, e.code)
            if (e.code == "CLIENT_AUDIO_PRESET_RECOVERY_FAILED") unrecoverable(e.code)
            throw e
        } finally {
            owner.finishPreset(confirmed)
            if (processor === owner) mutable.update { it.copy(changingPreset = false, preset = settings.preset,
                activation = settings.activation, threshold = settings.threshold) }
        }
    }

    fun resetObservation(owner: RNNoiseProcessor) {
        if (processor !== owner) return
        lastObservation = -1L
        mutable.update { it.copy(reading = CaptureReading(), applied = false, unconfirmed = false) }
    }

    fun configure(preset: AudioPreset, activation: Boolean, threshold: Float, reapply: Boolean = false) {
        val old = settings.preset
        val applying = old != preset || reapply
        if (applying) verify(state.value.test == MicrophoneTestPhase.Idle, "AUDIO_TEST_BUSY")
        try {
            if (applying) {
                presetTarget?.invoke(preset)
                lastObservation = -1L
                LogEvent.selectPreset.record()
            }
            if (settings.activation != activation) {
                (if (activation) LogEvent.enableVoiceActivation else LogEvent.disableVoiceActivation).record()
            }
            if (settings.threshold != threshold) LogEvent.changeActivationThreshold.record()
            processor?.configure(preset, activation, threshold, reapply)
                ?: settings.update(preset, activation, threshold)
            mutable.update { it.copy(preset = preset, activation = activation, threshold = settings.threshold,
                applied = it.applied && !applying, unconfirmed = it.unconfirmed && !applying, error = null) }
        } catch (_: Exception) {
            try { presetTarget?.invoke(old) } catch (_: Exception) {
                val reason = "CLIENT_AUDIO_PRESET_RECOVERY_FAILED"
                reportError(reason)
                unrecoverable(reason)
                throw ChirpException(reason)
            }
            throw ChirpException("AUDIO_PRESET_FAILED")
        }
    }

    fun attach(value: RNNoiseProcessor, module: JavaAudioDeviceModule, participant: LocalParticipant, apply: (AudioPreset) -> Unit) {
        verify(processor == null, "AUDIO_TEST_BUSY")
        processor = value
        inputTarget = { device -> ChirpAudioDeviceRoutes.setInput(module, device) }
        presetTarget = apply
        inputTarget?.invoke(inputInfo(state.value.input)); apply(settings.preset)
        lastObservation = -1L
        metering = jobs.launch {
            var observed: PresetObservation? = null
            var routed: AudioDevice? = null
            while (isActive && processor === value) {
                delay(100)
                val reading = value.reading
                val now = SystemClock.elapsedRealtime()
                val preset = value.selected.preset
                if (!reading.processing || reading.failed || reading.preset != preset) {
                    observed = null
                    routed = null
                    lastObservation = -1L
                } else if (lastObservation < 0 || now - lastObservation >= 1_000) {
                    observed = runCatching { participant.processing() }.getOrNull()
                    routed = runCatching { ChirpAudioDeviceRoutes.recordingSource(module)?.routedDevice?.display() }.getOrNull()
                    lastObservation = now
                }
                val applied = observed?.confirms(preset, reading) == true
                mutable.update { it.copy(reading = reading, applied = applied, actualInput = routed,
                    unconfirmed = lastObservation >= 0 && !applied) }
                if (reading.failed && busy()) {
                    reportError("MICROPHONE_UNAVAILABLE")
                    unrecoverable("MICROPHONE_UNAVAILABLE")
                    break
                }
            }
        }
    }

    fun detach(value: RNNoiseProcessor) {
        if (processor !== value) return
        metering?.cancel()
        metering = null
        processor = null; inputTarget = null; presetTarget = null
        mutable.update { it.copy(reading = CaptureReading(), applied = false, unconfirmed = false,
            changingPreset = false, actualInput = null) }
    }

    fun openSettings(owner: String) {
        settingsOwner?.takeIf { it != owner }?.let { stopTest(owner = it) }
        settingsOwner = owner
        val opening = !busy() && modeBefore == null && manager.mode == AudioManager.MODE_NORMAL
        if (opening) {
            modeBefore = manager.mode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.addOnCommunicationDeviceChangedListener(context.mainExecutor, outputChanged)
            manager.addOnModeChangedListener(context.mainExecutor, modeChanged)
        }
        refreshDevices(opening)
    }

    fun closeSettings(owner: String) {
        if (settingsOwner != owner) return
        settingsOwner = null
        stopTest(owner = owner)
        val recording = testJob
        val playing = playback
        jobs.launch {
            recording?.join()
            playing?.join()
            if (settingsOwner == null && !busy()) releaseIdleRoute()
        }
    }

    fun resumeSettingsIfIdle() { settingsOwner?.let { if (!busy()) openSettings(it) } }

    // A headset can become active between drawing a quick switch and releasing
    // the finger. Its platform callback might still be queued on the main thread.
    fun currentCallOutput(): AudioDevice? = try {
        manager.communicationDevice?.display() ?: state.value.actualOutput
    } catch (_: SecurityException) {
        state.value.actualOutput
    } catch (_: IllegalStateException) {
        state.value.actualOutput
    }

    // The user may explicitly select the phone speaker with a headset still
    // connected. A media AudioTrack would otherwise follow the music player.
    fun followSpeaker(track: AudioTrack) {
        if (track.streamType != RoomOutput.Speaker.stream) return
        val device = manager.communicationDevice ?: return
        if (device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) track.setPreferredDevice(device)
    }

    // The system can already be playing audio while Telecom is still missing its
    // first endpoint callback. Observe the route, but never select one by AudioManager
    // ID during a call. Only this call's own Telecom endpoints are actionable.
    suspend fun observeCallOutput(changed: (AudioDevice, AudioDevice?) -> Unit) {
        var previous: AudioDevice? = null
        fun updateOutput(device: AudioDeviceInfo?) {
            val old = previous
            val next = device?.display()
            previous = next
            mutable.update { it.copy(output = device?.id ?: 0) }
            if (old != null && (old.id != next?.id || old.type != next.type)) changed(old, next)
        }
        val call = currentCoroutineContext()
        val listener = AudioManager.OnCommunicationDeviceChangedListener { if (call.isActive) updateOutput(it) }
        try {
            manager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
            try {
                updateOutput(manager.communicationDevice)
                awaitCancellation()
            } finally {
                manager.removeOnCommunicationDeviceChangedListener(listener)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            updateOutput(null)
        } catch (_: IllegalStateException) {
            updateOutput(null)
        }
    }

    suspend fun prepareForCall() {
        val capture = testJob
        val player = playback
        capture?.cancel()
        player?.cancel()
        capture?.join()
        player?.join()
        mutable.update { it.copy(test = MicrophoneTestPhase.Idle, progress = 0f) }
        releaseIdleRoute()
        verify(!state.value.cleanupFailed, "AUDIO_TEST_CLEANUP_FAILED")
    }

    private fun releaseIdleRoute() {
        val previous = modeBefore ?: return
        modeBefore = null
        manager.removeOnCommunicationDeviceChangedListener(outputChanged)
        manager.removeOnModeChangedListener(modeChanged)
        manager.clearCommunicationDevice()
        manager.mode = previous
    }

    private fun inputInfo(id: Int): AudioDeviceInfo? = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).find { it.id == id }
    fun chooseInput(id: Int) {
        if (state.value.test != MicrophoneTestPhase.Idle || state.value.changingPreset || changingAudio()) return
        if (id == state.value.input) return
        inputChanged()
        val info = inputInfo(id)
        if (id != 0 && info == null) { LogEvent.selectInput.record(LogOutcome.failed, "AUDIO_ROUTE_UNAVAILABLE"); mutable.update { it.copy(error = "AUDIO_ROUTE_UNAVAILABLE") }; return }
        try { LogEvent.selectInput.measure(started = true) { inputTarget?.invoke(info) } }
        catch (_: Exception) { return reportError("AUDIO_ROUTE_UNAVAILABLE") }
        mutable.update { it.copy(input = id, error = null, fellBack = false) }
    }

    private fun setIdleOutput(device: AudioDeviceInfo): Boolean = try {
        manager.setCommunicationDevice(device)
    } catch (_: IllegalArgumentException) { false } // The device disconnected after enumeration.

    fun chooseIdleOutput(id: Int) {
        if (busy() || state.value.test != MicrophoneTestPhase.Idle) return
        if (modeBefore == null) return reportError("AUDIO_ROUTE_UNAVAILABLE")
        val ok = if (id == 0) { manager.clearCommunicationDevice(); true }
            else manager.availableCommunicationDevices.find { it.id == id }?.let(::setIdleOutput) == true
        LogEvent.preferOutput.record(if (ok) LogOutcome.succeeded else LogOutcome.failed, if (ok) null else "AUDIO_ROUTE_UNAVAILABLE")
        if (ok) {
            mutable.update { it.copy(preferredOutput = id, fellBack = false, error = null) }
        } else reportError("AUDIO_ROUTE_UNAVAILABLE")
        refreshDevices()
    }

    private fun refreshDevices(opening: Boolean = false) {
        val inputTypes = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET)
        val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type in inputTypes }.map { it.display() }
        val available = manager.availableCommunicationDevices
        val outputs = available.map { it.display() }
        val previous = state.value
        val output = manager.communicationDevice?.id ?: 0
        if (previous.inputs.map { it.id to it.type }.toSet() != inputs.map { it.id to it.type }.toSet()) inputChanged()
        mutable.update { it.observedDevices(inputs, outputs, output) }
        val audio = state.value
        if (previous.input != audio.input)
            runCatching { inputTarget?.invoke(null) }.onFailure { reportError("AUDIO_ROUTE_UNAVAILABLE") }
        if (modeBefore == null || busy()) return
        // Let Android take over when a headset arrives. Only apply the initial
        // speaker preference while the handset is the sole available route.
        val selected = audio.selectedOutput
        val defaultChanged = audio.preferredOutput == null && previous.selectedOutput?.id != selected?.id
        if (previous.preferredOutput != audio.preferredOutput || defaultChanged && selected == null) {
            manager.clearCommunicationDevice()
        } else if ((opening || defaultChanged) && selected != null &&
            (!selected.builtInOutput || outputs.all { it.builtInOutput })) {
            val device = available.singleOrNull { it.id == selected.id }
            if (device == null || !setIdleOutput(device)) reportError("AUDIO_ROUTE_UNAVAILABLE")
        }
    }

    fun startTest(owner: String) {
        if (state.value.cleanupFailed || busy() || testJob?.isCompleted == false || playback?.isCompleted == false ||
            settingsOwner != owner) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return reportError("MICROPHONE_PERMISSION")
        if (modeBefore == null) openSettings(owner)
        if (modeBefore == null || manager.mode != AudioManager.MODE_IN_COMMUNICATION && manager.mode != AudioManager.MODE_NORMAL)
            return reportError("AUDIO_TEST_INTERRUPTED")
        LogEvent.microphoneTestStarted.record()
        testOwner = owner
        mutable.update { it.copy(test = MicrophoneTestPhase.Starting, error = null) }
        testJob = jobs.launch {
            val capture = RNNoiseProcessor(MediaGate(), settings).apply { testing = true }
            var room: io.livekit.android.room.Room? = null
            var track: io.livekit.android.room.track.LocalAudioTrack? = null
            var peer: PeerConnection? = null
            var sinkPeer: PeerConnection? = null
            var module: JavaAudioDeviceModule? = null
            try {
                verify(!busy(), "AUDIO_TEST_BUSY")
                LiveKit.init(context)
                room = LiveKit.create(context, RoomOptions(audioTrackCaptureDefaults = settings.preset.options()), LiveKitOverrides(
                    audioOptions = AudioOptions(audioHandler = NoAudioHandler(), disableCommunicationModeWorkaround = true,
                        audioProcessorOptions = AudioProcessorOptions(capturePostProcessor = capture),
                        javaAudioDeviceModuleCustomizer = { it.setUseHardwareAcousticEchoCanceler(false); it.setUseHardwareNoiseSuppressor(false); it.setUseStereoInput(false) })))
                val local = room.localParticipant.createAudioTrack()
                track = local
                peer = room.localParticipant.chirpLocalCapturePeer(LocalPeerObserver()) ?: throw ChirpException("MICROPHONE_UNAVAILABLE")
                peer.addTrack(local.rtcTrack, listOf("local-test"))
                val sink = room.localParticipant.chirpLocalCapturePeer(LocalPeerObserver()) ?: throw ChirpException("MICROPHONE_UNAVAILABLE")
                sinkPeer = sink
                // Negotiate only between these in-memory peers so WebRTC creates
                // its send stream and APM. ICE is NONE: no candidates or transport.
                withTimeout(3000) {
                    val offer = localDescription(peer, offer = true)
                    setDescription(peer, offer, local = true); setDescription(sink, offer, local = false)
                    val answer = localDescription(sink, offer = false)
                    setDescription(sink, answer, local = true); setDescription(peer, answer, local = false)
                }
                val deviceModule = room.lkObjects.audioDeviceModule as? JavaAudioDeviceModule ?: throw ChirpException("MICROPHONE_UNAVAILABLE")
                module = deviceModule
                attach(capture, deviceModule, room.localParticipant) { local.applyOptions(it.options()).getOrThrow() }
                // Prewarming deliberately withholds frames from native processing.
                // Start the local ADM explicitly after the capture holder exists.
                verify(deviceModule.requestStartRecording(livekit.org.webrtc.audio.AudioProcessingOptions(true,
                    settings.preset.webRtcNoise, true, true)), "MICROPHONE_UNAVAILABLE")
                withTimeout(3000) { while (!capture.reading.processing) { verify(!capture.reading.failed, "MICROPHONE_UNAVAILABLE"); delay(25) } }
                val started = SystemClock.elapsedRealtime()
                sampleDeadline = started + MIC_TEST_DURATION_MS
                mutable.update { it.copy(test = MicrophoneTestPhase.Measuring) }
                while (true) {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    mutable.update { it.copy(progress = (elapsed.toFloat() / MIC_TEST_DURATION_MS).coerceIn(0f, 1f)) }
                    if (elapsed >= MIC_TEST_DURATION_MS) break
                    delay(minOf(100L, MIC_TEST_DURATION_MS - elapsed))
                    verify(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                        "MICROPHONE_PERMISSION")
                    val reading = capture.reading
                    verify(reading.processing && !reading.failed, "MICROPHONE_UNAVAILABLE")
                }
            } catch (_: TimeoutCancellationException) { mutable.update { it.copy(error = "MICROPHONE_UNAVAILABLE") } }
            catch (e: CancellationException) { throw e }
            catch (error: Exception) {
                val reason = if (error is ChirpException && error.code == "MICROPHONE_PERMISSION") error.code else "MICROPHONE_UNAVAILABLE"
                LogEvent.captureFailed.record(LogOutcome.failed, reason)
                mutable.update { it.copy(error = reason) }
            }
            finally {
                // A timeout or device error ends the recording before releasing
                // WebRTC. A user-initiated stop already owns the next transition.
                sampleDeadline = 0L
                val finishing = state.value.test == MicrophoneTestPhase.Starting ||
                    state.value.test == MicrophoneTestPhase.Measuring
                if (finishing) mutable.update { it.copy(test = MicrophoneTestPhase.Stopping) }
                capture.finishSample(false)
                detach(capture)
                val cleaned = withContext(NonCancellable + Dispatchers.IO) {
                    var ok = true
                    fun release(action: () -> Unit) {
                        try { action() } catch (_: RuntimeException) { ok = false }
                    }
                    release { module?.requestStopRecording() }
                    release { track?.stopPrewarm() }
                    release { peer?.close() }
                    release { sinkPeer?.close() }
                    release { peer?.dispose() }
                    release { sinkPeer?.dispose() }
                    release { track?.dispose() }
                    release { room?.release() }
                    release { capture.close() }
                    ok
                }
                // A second recorder cannot prove that a previously disposed native peer shut down.
                if (!cleaned) mutable.update { it.copy(cleanupFailed = true, error = "AUDIO_TEST_CLEANUP_FAILED") }
                if (finishing) mutable.update { it.copy(test = MicrophoneTestPhase.Idle, progress = 0f) }
            }
        }
    }

    fun stopTest(play: Boolean = false, owner: String? = null) {
        if (owner != null && testOwner != owner) return
        val phase = state.value.test
        if (phase == MicrophoneTestPhase.Idle || phase == MicrophoneTestPhase.Stopping ||
            play && phase != MicrophoneTestPhase.Measuring) return
        // The last displayed meter value can be older than a queued tap.
        val listen = play && SystemClock.elapsedRealtime() < sampleDeadline
        (if (listen) LogEvent.microphoneTestPlayback else LogEvent.microphoneTestStopped).record()
        if (phase == MicrophoneTestPhase.PreparingPlayback) {
            // Revoke the preview without interrupting the recorder cleanup or
            // allowing another capture before it finishes. The job wipes the PCM.
            mutable.update { it.copy(test = MicrophoneTestPhase.Stopping) }
            return
        }
        val pending = testJob
        val previous = playback
        if (pending?.isActive != true && previous?.isActive != true) return
        val sample = processor?.finishSample(listen)
        mutable.update { it.copy(test = if (listen) MicrophoneTestPhase.PreparingPlayback else MicrophoneTestPhase.Stopping) }
        pending?.cancel()
        previous?.cancel()
        playback = jobs.launch(start = CoroutineStart.UNDISPATCHED) {
            var output: AudioTrack? = null
            try {
                previous?.join()
                pending?.join()
                if (state.value.test != MicrophoneTestPhase.PreparingPlayback ||
                    state.value.cleanupFailed || settingsOwner != testOwner) return@launch
                if (sample == null || sample.second.isEmpty()) {
                    mutable.update { it.copy(error = "MICROPHONE_NO_SAMPLE") }
                    return@launch
                }
                val (rate, rendered) = sample
                verify(!busy(), "AUDIO_TEST_BUSY")
                val player = AudioTrack.Builder().setAudioAttributes(RoomOutput.Communication.attributes()).setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(rendered.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
                output = player
                verify(player.write(rendered, 0, rendered.size) == rendered.size, "MICROPHONE_NO_SAMPLE")
                player.play()
                mutable.update { it.copy(test = MicrophoneTestPhase.Playing, progress = 0f) }
                withTimeout(5000) {
                    while (player.playbackHeadPosition < rendered.size) {
                        mutable.update { it.copy(progress = player.playbackHeadPosition.toFloat() / rendered.size) }; delay(50)
                    }
                }
            } catch (_: TimeoutCancellationException) { mutable.update { it.copy(error = "MICROPHONE_NO_SAMPLE") } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutable.update { it.copy(error = "MICROPHONE_NO_SAMPLE") } }
            finally {
                try { output?.stop() } catch (_: IllegalStateException) { }
                try { output?.release() } finally {
                    sample?.second?.fill(0)
                    mutable.update { it.copy(test = MicrophoneTestPhase.Idle, progress = 0f) }
                }
            }
        }
    }
}

internal open class LocalPeerObserver : PeerConnection.Observer {
    override fun onSignalingChange(value: PeerConnection.SignalingState?) {}
    override fun onIceConnectionChange(value: PeerConnection.IceConnectionState?) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceGatheringChange(value: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidate(value: IceCandidate?) {}
    override fun onIceCandidatesRemoved(value: Array<out IceCandidate>?) {}
    override fun onAddStream(value: MediaStream?) {}
    override fun onRemoveStream(value: MediaStream?) {}
    override fun onDataChannel(value: DataChannel?) {}
    override fun onRenegotiationNeeded() {}
}

internal suspend fun localDescription(peer: PeerConnection, offer: Boolean): SessionDescription = suspendCancellableCoroutine { continuation ->
    val observer = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) { if (continuation.isActive) continuation.resume(description) }
        override fun onCreateFailure(error: String?) { if (continuation.isActive) continuation.resumeWithException(ChirpException("MICROPHONE_UNAVAILABLE")) }
        override fun onSetSuccess() {}
        override fun onSetFailure(error: String?) {}
    }
    if (offer) peer.createOffer(observer, MediaConstraints()) else peer.createAnswer(observer, MediaConstraints())
}

internal suspend fun setDescription(peer: PeerConnection, description: SessionDescription, local: Boolean): Unit = suspendCancellableCoroutine { continuation ->
    val observer = object : SdpObserver {
        override fun onSetSuccess() { if (continuation.isActive) continuation.resume(Unit) }
        override fun onSetFailure(error: String?) { if (continuation.isActive) continuation.resumeWithException(ChirpException("MICROPHONE_UNAVAILABLE")) }
        override fun onCreateSuccess(description: SessionDescription?) {}
        override fun onCreateFailure(error: String?) {}
    }
    if (local) peer.setLocalDescription(observer, description) else peer.setRemoteDescription(observer, description)
}
