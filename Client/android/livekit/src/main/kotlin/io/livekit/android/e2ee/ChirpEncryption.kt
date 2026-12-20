package io.livekit.android.e2ee

import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.RemoteAudioTrack
import livekit.org.webrtc.CryptoOptions
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender

/** Preserve SRTP and require the native frame callbacks on every network audio stream. */
fun chirpVoiceCryptoOptions(): CryptoOptions = CryptoOptions.builder()
    .setEnableGcmCryptoSuites(true)
    .setEnableEncryptedRtpHeaderExtensions(true)
    .setRequireFrameEncryption(true)
    .createCryptoOptions()

fun RemoteAudioTrack.installChirpReceiver(install: (RtpReceiver) -> Unit) = install(receiver)

private fun LocalAudioTrack.encoding(rtp: RtpSender, active: Boolean) {
    check(sender === rtp)
    val parameters = rtp.parameters
    parameters.encodings.single().active = active
    check(rtp.setParameters(parameters))
    check(sender === rtp && rtp.parameters.encodings.single().active == active)
}

/** M150 drains and resets the codec on stop. With a retained recorder
 * this runs entirely on its reader between two native deliveries. Always
 * restore the native buffer on failure. Both the retired sender and a
 * pending replacement are unable to encrypt in the meantime. */
fun LocalAudioTrack.rotateChirpEncoder(cutover: (RtpSender) -> Unit) {
    val rtp = checkNotNull(sender)
    encoding(rtp, false)
    try {
        cutover(rtp)
    } finally {
        encoding(rtp, true)
    }
}

/** Stopped recorder or synthetic input. Rebuild the processing configuration as well. */
fun LocalAudioTrack.withFreshAudioEncoder(cutover: (RtpSender) -> Unit) {
    val capture = options
    rotateChirpEncoder { rtp ->
        applyOptions(capture.copy(echoCancellation = false, noiseSuppression = false, autoGainControl = false,
            highPassFilter = false)).getOrThrow()
        applyOptions(capture).getOrThrow()
        cutover(rtp)
    }
}
