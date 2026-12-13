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

/** Called behind an audio-record fence. Keep the publication, but drain the old encoder before rebinding Tx. */
fun LocalAudioTrack.withFreshAudioEncoder(cutover: (RtpSender) -> Unit) {
    val rtp = checkNotNull(sender)
    fun encoding(active: Boolean) {
        val parameters = rtp.parameters
        check(parameters.encodings.size == 1)
        parameters.encodings.single().active = active
        check(rtp.setParameters(parameters))
    }
    val capture = options
    encoding(false)
    applyOptions(capture.copy(echoCancellation = false, noiseSuppression = false, autoGainControl = false,
        highPassFilter = false)).getOrThrow()
    applyOptions(capture).getOrThrow()
    cutover(rtp)
    encoding(true)
}
