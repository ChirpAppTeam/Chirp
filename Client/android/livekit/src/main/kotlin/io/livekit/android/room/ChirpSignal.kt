package io.livekit.android.room

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import livekit.LivekitModels
import livekit.LivekitRtc.SignalRequest
import livekit.LivekitRtc.SignalRequest.MessageCase
import livekit.LivekitRtc.SignalResponse
import livekit.org.webrtc.RtpSender
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** One authenticated room admission. There is no SDK URL, JWT or reconnect credential on the wire. */
interface ChirpTransport {
    suspend fun signal(offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>, receive: (ByteArray) -> Unit)
    /** False leaves an obsolete publication disabled until its owner unpublishes it. */
    fun installSender(sender: RtpSender, identity: String): Boolean
    fun disconnected()
}

internal fun SignalRequest.isChirpMedia(): Boolean = when (messageCase) {
    MessageCase.OFFER, MessageCase.TRICKLE, MessageCase.MUTE, MessageCase.SUBSCRIPTION,
    MessageCase.TRACK_SETTING, MessageCase.LEAVE, MessageCase.SUBSCRIPTION_PERMISSION,
    MessageCase.PING, MessageCase.PING_REQ, MessageCase.UPDATE_AUDIO_TRACK -> true
    MessageCase.ADD_TRACK -> addTrack.type == LivekitModels.TrackType.AUDIO &&
        addTrack.source == LivekitModels.TrackSource.MICROPHONE && addTrack.encryption == LivekitModels.Encryption.Type.GCM
    else -> false
}

/** Adapter to the SDK's existing protobuf listener. No socket factory or URL loader is invoked. */
internal class ChirpSignal(
    private val transport: ChirpTransport, offer: ByteArray?, scope: CoroutineScope, private val listener: WebSocketListener,
) : WebSocket {
    private val requests = Channel<ByteArray>(16)
    private val closed = AtomicBoolean()
    private val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            transport.signal(offer, requests) { message ->
                if (closed.get()) return@signal
                // The SDK applies a remote MUTE command directly to the local
                // WebRTC track. Only a local action may turn capture back on.
                val response = SignalResponse.parseFrom(message)
                if (response.hasMute() && !response.mute.muted) return@signal
                if (!closed.get()) listener.onMessage(this@ChirpSignal, message.toByteString())
            }
            if (isActive) fail()
        } catch (_: Exception) {
            if (isActive) fail()
        } finally { requests.cancel() }
    }
    fun start() { job.start() }
    override fun request(): Request = Request.Builder().url("https://chirp.invalid/").build()
    override fun queueSize() = 0L
    override fun send(text: String): Boolean = false
    override fun send(bytes: ByteString): Boolean {
        if (closed.get()) return false
        if (bytes.size !in 1..262144 || requests.trySend(bytes.toByteArray()).isFailure) {
            fail()
            return false
        }
        return true
    }
    fun fail() {
        if (!closed.compareAndSet(false, true)) return
        requests.cancel()
        transport.disconnected()
        listener.onFailure(this, IOException("Chirp media stream ended"), null)
        job.cancel()
    }
    override fun cancel() {
        closed.set(true)
        requests.cancel()
        job.cancel()
    }
    override fun close(code: Int, reason: String?): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        requests.cancel()
        job.cancel()
        transport.disconnected()
        return true
    }
}
