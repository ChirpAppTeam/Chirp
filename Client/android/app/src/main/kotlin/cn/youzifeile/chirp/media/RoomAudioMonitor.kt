package cn.youzifeile.chirp.media

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.MediaRecorder.AudioSource
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import cn.youzifeile.chirp.data.verify
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

internal const val AUDIO_TAKEN_OVER = "CLIENT_AUDIO_TAKEN_OVER"
internal const val CAPTURE_SILENCED = "MICROPHONE_SILENCED"

/** Application lifetime, including checks and release before a CallService exists. */
internal class MicrophoneProtection(context: Context, stop: () -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private fun safeMode(mode: Int) = mode == AudioManager.MODE_NORMAL || mode == AudioManager.MODE_IN_COMMUNICATION
    val safe get() = power.isInteractive && !keyguard.isKeyguardLocked && !manager.isMicrophoneMute && safeMode(manager.mode)

    init {
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF || manager.isMicrophoneMute) stop()
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED)
        }, Context.RECEIVER_NOT_EXPORTED)
        manager.addOnModeChangedListener(context.mainExecutor) { mode ->
            if (!safeMode(mode)) stop()
        }
    }
}

internal data class MicrophoneSession(val id: Int, val silenced: Boolean)
internal enum class CaptureAccess { Available, Silenced, TakenOver }

// A zero PCM buffer may just be a quiet room. Only the framework can tell us
// that concurrent capture policy has silenced this particular recorder.
internal fun captureAccess(
    sessions: List<MicrophoneSession>, current: Int?, last: Int?, systemCall: Boolean,
): CaptureAccess {
    if (systemCall) return CaptureAccess.TakenOver
    val active = current?.takeIf { it > 0 }
    val own = active ?: last?.takeIf { it > 0 }
    val receiving = sessions.filterNot { it.silenced }
    if (receiving.isNotEmpty() && receiving.none { it.id == own }) return CaptureAccess.TakenOver
    if (active != null && sessions.any { it.id == active && it.silenced }) return CaptureAccess.Silenced
    return CaptureAccess.Available
}

/** Telecom owns playback focus. Observe the system call mode and the microphones actually receiving input. */
internal class RoomAudioMonitor(
    context: Context,
    private val devices: StateFlow<AudioState>,
    private val playbackInterrupted: () -> Unit,
    private val takenOver: () -> Unit,
    private val captureSilenced: () -> Unit = takenOver,
) : AudioManager.AudioRecordingCallback(), AudioManager.OnModeChangedListener {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = context.mainExecutor
    var captureModule: JavaAudioDeviceModule? = null
    private var lastCaptureSession: Int? = null
    private var observed: AudioRecord? = null
    private var originalInput: Int? = null
    private val moved = AudioRouting.OnRoutingChangedListener { source ->
        // A queued callback from a retired recorder cannot close a later action.
        if (source === observed && !devices.value.acceptsInput(source.routedDevice?.id, originalInput)) captureSilenced()
    }

    suspend fun duringCall(block: suspend () -> Unit) {
        manager.addOnModeChangedListener(main, this)
        try {
            manager.registerAudioRecordingCallback(this, Handler(Looper.getMainLooper()))
            try {
                // Do not displace an existing system call when opening a new one.
                verify(available(), AUDIO_TAKEN_OVER)
                currentCoroutineContext().ensureActive()
                block()
            } finally {
                stopObservingInput()
                manager.unregisterAudioRecordingCallback(this)
            }
        } finally {
            manager.removeOnModeChangedListener(this)
        }
    }

    override fun onModeChanged(mode: Int) {
        if (mode in systemModes) takenOver()
    }

    override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
        checkCapture()
    }

    fun available() = access() != CaptureAccess.TakenOver

    // Keep the first validated input as the reference throughout this recording,
    // including across a speaker/earpiece switch and a simultaneous key rotation.
    fun boundInput(): Int? = captureModule?.let(ChirpAudioDeviceRoutes::recordingSource)?.let(::observeInput)

    fun observeInput(source: AudioRecord): Int? {
        if (source.recordingState != AudioRecord.RECORDSTATE_RECORDING ||
            observed != null && observed !== source) return null
        val id = source.routedDevice?.id ?: return null
        if (!devices.value.acceptsInput(id, originalInput)) return null
        if (observed == null) {
            source.addOnRoutingChangedListener(moved, Handler(Looper.getMainLooper()))
            observed = source
            originalInput = id
        }
        return originalInput
    }

    fun stopObservingInput() {
        val old = observed
        observed = null
        originalInput = null
        runCatching { old?.removeOnRoutingChangedListener(moved) }
    }

    fun checkCapture(): Boolean {
        when (access()) {
            CaptureAccess.Available -> return true
            CaptureAccess.Silenced -> captureSilenced()
            CaptureAccess.TakenOver -> takenOver()
        }
        return false
    }

    private fun recordings() = manager.activeRecordingConfigurations.mapNotNull {
        if (it.clientAudioSource in microphoneSources) MicrophoneSession(it.clientAudioSessionId, it.isClientSilenced) else null
    }

    // Read-only check for the first buffer on an already established input.
    // The main actor alone may invoke the takeover callbacks or change routes.
    fun permitsRecording(session: Int): Boolean {
        return !manager.isMicrophoneMute &&
            captureAccess(recordings(), session, session, manager.mode in systemModes) == CaptureAccess.Available
    }

    private fun access(): CaptureAccess {
        // A queued start/stop notification can outlive its recorder. Compare a fresh snapshot with
        // WebRTC's session, retaining its ID while Android finishes removing a stopped recording.
        val recorder = captureModule?.let(ChirpAudioDeviceRoutes::recordingSource)
        val session = recorder?.audioSessionId?.takeIf { it > 0 }
        if (session != null) lastCaptureSession = session
        val current = if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) session else null
        return captureAccess(recordings(), current, lastCaptureSession, manager.mode in systemModes)
    }

    fun playoutFailed() {
        // Android can mix ordinary media with a call. It is evidence of contention only if our
        // player also failed. Chirp's tracks and room cues both use USAGE_VOICE_COMMUNICATION.
        if (manager.activePlaybackConfigurations.any { it.audioAttributes.usage in competingPlayback }) takenOver()
        else playbackInterrupted()
    }

    private companion object {
        val systemModes = buildSet {
            add(AudioManager.MODE_RINGTONE)
            add(AudioManager.MODE_IN_CALL)
            add(AudioManager.MODE_CALL_REDIRECT)
            if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                add(AudioManager.MODE_ASSISTANT_CONVERSATION)
            }
        }
        val microphoneSources = setOf(AudioSource.DEFAULT, AudioSource.MIC, AudioSource.CAMCORDER,
            AudioSource.VOICE_RECOGNITION, AudioSource.VOICE_COMMUNICATION, AudioSource.UNPROCESSED,
            AudioSource.VOICE_PERFORMANCE)
        val competingPlayback = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_ASSISTANT, AudioAttributes.USAGE_ALARM, AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
    }
}
