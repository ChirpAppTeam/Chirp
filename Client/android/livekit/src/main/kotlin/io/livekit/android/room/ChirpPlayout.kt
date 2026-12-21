package io.livekit.android.room

import android.media.AudioAttributes
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/** Restart only the shared peer connection's audio output. The sender and its crypto binding stay untouched. */
suspend fun Room.restartChirpPlayout(attributes: AudioAttributes) {
    val transport = engine.transport as? SinglePeerConnectionTransport ?: error("No active room transport")
    val module = lkObjects.audioDeviceModule as JavaAudioDeviceModule
    check(transport.subscriber.withPeerConnection {
        setAudioPlayout(false)
        ChirpAudioDeviceRoutes.setPlayoutAttributes(module, attributes)
        setAudioPlayout(true)
        true
    } == true)
}
