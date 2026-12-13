package io.livekit.android.room

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import livekit.LivekitModels
import livekit.LivekitRtc
import livekit.org.webrtc.RtpSender
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChirpSignalTest {
    private val ping = LivekitRtc.SignalRequest.newBuilder().setPing(42).build()

    @Test
    fun admissionOnlyAllowsEncryptedMicrophoneTracks() {
        fun allowed(track: LivekitRtc.AddTrackRequest.Builder) =
            LivekitRtc.SignalRequest.newBuilder().setAddTrack(track).build().isChirpMedia()

        val mic = LivekitRtc.AddTrackRequest.newBuilder().setType(LivekitModels.TrackType.AUDIO)
            .setSource(LivekitModels.TrackSource.MICROPHONE)
        assertFalse(allowed(mic))
        assertTrue(allowed(mic.setEncryption(LivekitModels.Encryption.Type.GCM)))
        assertFalse(allowed(mic.setType(LivekitModels.TrackType.VIDEO)))
        assertFalse(allowed(mic.setType(LivekitModels.TrackType.AUDIO).setSource(LivekitModels.TrackSource.CAMERA)))
        assertFalse(LivekitRtc.SignalRequest.getDefaultInstance().isChirpMedia())
        assertFalse(LivekitRtc.SignalRequest.newBuilder().setSyncState(LivekitRtc.SyncState.getDefaultInstance()).build().isChirpMedia())
        assertTrue(ping.isChirpMedia())
    }

    private class Exchange(private val onReply: (WebSocket) -> Unit = {}) : ChirpTransport, WebSocketListener() {
        val offerBytes = byteArrayOf(1, 2)
        var entered = 0
        var disconnected = 0
        var failures = 0
        val replies = mutableListOf<ByteString>()
        override suspend fun signal(offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>, receive: (ByteArray) -> Unit) {
            entered++
            assertArrayEquals(offerBytes, offer)
            receive(outgoing.receive())
        }
        override fun installSender(sender: RtpSender, identity: String) = error("Unexpected sender")
        override fun disconnected() { disconnected++ }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            replies.add(bytes)
            onReply(webSocket)
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failures++ }
    }

    @Test
    fun oneDuplexStreamNoSdkReconnectOnEof() = runBlocking {
        val exchange = Exchange()
        val socket = ChirpSignal(exchange, exchange.offerBytes, this, exchange)
        val bytes = ping.toByteArray().toByteString()
        assertFalse(socket.send("text"))
        assertTrue(socket.send(bytes))
        socket.start()
        yield()
        assertEquals(listOf(bytes), exchange.replies)
        assertEquals(1, exchange.entered)
        assertEquals(1, exchange.failures)
        assertEquals(1, exchange.disconnected)
        assertFalse(socket.send(bytes))
        assertFalse(socket.close(1000, null))
        socket.start()
        yield()
        assertEquals(1, exchange.entered)
    }

    @Test
    fun normalLeaveAndSignalEofReportOnlyOneDisconnect() = runBlocking {
        val leave = LivekitRtc.LeaveRequest.newBuilder()
            .setAction(LivekitRtc.LeaveRequest.Action.DISCONNECT)
            .setReason(LivekitModels.DisconnectReason.ROOM_DELETED)
        val bytes = LivekitRtc.SignalResponse.newBuilder().setLeave(leave).build().toByteArray().toByteString()
        for (closeOnDelivery in listOf(true, false)) {
            // SDK close may run immediately or follow the EOF of the signal stream.
            val exchange = Exchange { if (closeOnDelivery) assertTrue(it.close(1000, null)) }
            val socket = ChirpSignal(exchange, exchange.offerBytes, this, exchange)
            assertTrue(socket.send(bytes))
            socket.start()
            yield()
            assertEquals(listOf(bytes), exchange.replies)
            assertFalse(socket.close(1000, null))
            assertFalse(socket.send(bytes))
            assertEquals(1, exchange.entered)
            assertEquals(1, exchange.disconnected)
            assertEquals(if (closeOnDelivery) 0 else 1, exchange.failures)
        }
    }

    @Test
    fun remoteMuteCannotEnableTheLocalMicrophone() = runBlocking {
        for (muted in listOf(false, true)) {
            val exchange = Exchange()
            val socket = ChirpSignal(exchange, exchange.offerBytes, this, exchange)
            val command = LivekitRtc.MuteTrackRequest.newBuilder().setSid("track").setMuted(muted)
            val bytes = LivekitRtc.SignalResponse.newBuilder().setMute(command).build().toByteArray().toByteString()
            assertTrue(socket.send(bytes))
            socket.start()
            yield()
            assertEquals(if (muted) listOf(bytes) else emptyList(), exchange.replies)
        }
    }

    @Test
    fun cancellationDoesNotReportSpuriousFailureOrDeliverPackets() = runBlocking {
        val exchange = Exchange()
        val socket = ChirpSignal(exchange, exchange.offerBytes, this, exchange)
        socket.start()
        yield()
        socket.cancel()
        yield()
        assertFalse(socket.send(ping.toByteArray().toByteString()))
        assertEquals(0, exchange.failures)
        assertTrue(exchange.replies.isEmpty())
    }

    @Test
    fun overloadStopsTheAdmissionInsteadOfSilentlyDroppingSignals() = runBlocking {
        for (limit in listOf(false, true)) {
            val exchange = Exchange()
            val socket = ChirpSignal(exchange, exchange.offerBytes, this, exchange)
            val bytes = if (limit) ByteArray(262145).toByteString() else ping.toByteArray().toByteString()
            if (!limit) repeat(16) { assertTrue(socket.send(bytes)) }
            assertFalse(socket.send(bytes))
            assertFalse(socket.send(bytes))
            assertEquals(1, exchange.disconnected)
            assertEquals(1, exchange.failures)
        }
    }
}
