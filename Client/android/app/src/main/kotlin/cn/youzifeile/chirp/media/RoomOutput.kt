package cn.youzifeile.chirp.media

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.core.telecom.CallEndpointCompat

internal fun CallState.speakerVolume(observed: AudioDevice?) =
    admitted && phase != CallPhase.Leaving && !held && !routeChanging &&
        (endpoint == null || endpoint.type == CallEndpointCompat.TYPE_SPEAKER) &&
        RoomOutput.forDevice(observed?.type) == RoomOutput.Speaker

/** Telecom still owns device selection. Only a confirmed loudspeaker uses media volume. */
internal enum class RoomOutput(val usage: Int, val stream: Int) {
    Speaker(AudioAttributes.USAGE_MEDIA, AudioManager.STREAM_MUSIC),
    Communication(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioManager.STREAM_VOICE_CALL);

    fun attributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        .build()

    companion object {
        fun forDevice(type: Int?) = if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) Speaker else Communication
    }
}
