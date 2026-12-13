package io.livekit.android.room

/** Restart only the shared peer connection's audio output. The sender and its crypto binding stay untouched. */
suspend fun Room.restartChirpPlayout() {
    val transport = engine.transport as? SinglePeerConnectionTransport ?: error("No active room transport")
    check(transport.subscriber.withPeerConnection {
        setAudioPlayout(false)
        setAudioPlayout(true)
        true
    } == true)
}
