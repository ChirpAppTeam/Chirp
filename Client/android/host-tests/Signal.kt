package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.GroupSession
import cn.youzifeile.chirp.media.ReleasedPlace
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

// Tiny protobuf wire fixtures, decoded by the real Go LiveKit schema. No Android SDK dependency.
private val offer = "0a056f666665721205763d300d0a1807".hexToByteArray()

internal suspend fun GroupSession.signalRejected(expected: Int) = withTimeout(5_000) {
    val outgoing = Channel<ByteArray>()
    val failure = runCatching {
        api.signal(place.room, place.entry, if (expected == 400) byteArrayOf(-1) else offer, outgoing) {
            error("Unexpected LiveKit response")
        }
    }.exceptionOrNull()
    outgoing.cancel()
    check(failure is ChirpException && failure.status == expected) { "Signal expected $expected but received $failure" }
}

internal suspend fun GroupSession.signalExchange(early: Boolean, leaving: Boolean) {
    withTimeout(8_000) {
        val outgoing = Channel<ByteArray>(1)
        val incoming = Channel<ByteArray>(2)
        val request = async {
            try {
                api.signal(place.room, place.entry, offer.takeIf { early }, outgoing) {
                    check(incoming.trySend(it).isSuccess)
                }
                error("Unexpected successful EOF")
            } catch (e: Exception) {
                ensureActive()
                e
            } finally { incoming.close() }
        }
        try {
            for (n in 40..41) {
                outgoing.send(byteArrayOf(0x70, n.toByte())) // SignalRequest.ping = 14
                val pong = byteArrayOf(0x90.toByte(), 1, (n + if (early) 7 else 0).toByte())
                check(incoming.receive().contentEquals(pong)) // SignalResponse.pong = 18
                check(api.post("/me").obj().isNotEmpty())
            }
            check(request.isActive)
            if (leaving) {
                check(withdraw() == ReleasedPlace.admission)
                val failure = request.await()
                check(failure is IOException || failure is ChirpException)
                check(api.isOpen)
            } else request.cancelAndJoin()
        } finally {
            request.cancelAndJoin()
            outgoing.cancel()
            incoming.cancel()
        }
    }
    println("PASS duplex signal, parallel control, early offer=$early, server closure=$leaving")
}
