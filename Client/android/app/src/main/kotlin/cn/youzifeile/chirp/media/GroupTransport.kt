package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.io.IOException
import kotlinx.coroutines.*

// Invalid protocol bytes and TLS failures are IOExceptions too. They cannot
// justify preserving a round under the network retry policy.
private val Exception.retryableTransport: Boolean get() = this is TimeoutCancellationException ||
    this is IOException && clientFailure().code in setOf("CLIENT_NETWORK_TIMEOUT", "CLIENT_NETWORK_FAILURE", "CLIENT_NETWORK_UNAVAILABLE")

internal val Exception.transientRoom: Boolean get() = when (this) {
    is ChirpException -> when (code) {
        "BUSY", "CLIENT_NETWORK_TIMEOUT", "CLIENT_NETWORK_FAILURE", "CLIENT_NETWORK_UNAVAILABLE" -> status in setOf(0, 409, 429, 503)
        "CONFLICT", "MAINTENANCE", "CLIENT_HTTP_FAILURE", "INTERNAL" -> status in setOf(409, 429, 503)
        else -> false
    }
    else -> retryableTransport
}
internal val Exception.denial get() = this is ChirpException && status == 403 && code == "DENIED"
internal val Exception.busy get() = this is ChirpException && status == 429 && code == "BUSY"
internal val Exception.retryPermit get() = busy || when (this) {
    is ChirpException -> status == 0 && (transientRoom || code == "GROUP_LEASE_EXPIRED")
    else -> retryableTransport
}
internal suspend fun <T> retryBusy(current: () -> Boolean, send: suspend () -> T): T = try {
    send()
} catch (e: ChirpException) {
    if (!e.busy || !current()) throw e
    delay(250)
    if (!current()) throw e
    send()
}

internal enum class ReleasedPlace { reservation, admission, absent }
internal suspend fun Gateway.leaveRoom(place: Admission): ReleasedPlace {
    val reply = try { post("/room/leave", place.fields) } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (!isOpen || !e.transientRoom) throw e
        post("/room/leave", place.fields)
    }.obj()
    verify(reply.id("entry_id") == place.entry)
    return ReleasedPlace.entries.firstOrNull { it.name == reply.text("released") } ?: invalid()
}
internal suspend fun Gateway.group(place: Admission, op: String, round: String? = null, data: Fields = emptyMap()): Any? {
    val payload = place.fields.toMutableMap()
    if (round != null) payload["round"] = round
    for ((k, v) in data) if (v !is ByteArray || v.isNotEmpty()) payload[k] = v
    return post("/room/group/$op", payload)
}

internal class RoundReplacement(val round: String, val hash: String) : Exception()

internal suspend fun Gateway.permit(
    place: Admission, session: String, round: String, boxes: List<*>, started: Long, elapsed: () -> Long,
): MediaPermit {
    val args = place.fields + fields("session" to session.unhex(), "round" to round, "audio_boxes" to boxes)
    val result = Cbor.encode(args).using { wire ->
        withTimeoutOrNull(3000L - (elapsed() - started)) { request("/room/group/permit", wire) }
    } ?: invalid("GROUP_LEASE_EXPIRED")
    return permitFields {
        if (result.status == 409 && result.body is Map<*, *> && result.body["code"] == "ROUND_REPLACED") {
            val row = result.body.obj()
            val next = row.id("replacement")
            verify(row.keys == setOf("code", "session", "entry_id", "round", "replacement", "hash") &&
                row.bin("session", 32).hex() == session && row.id("entry_id") == place.entry &&
                row.id("round") == round && next != round, "INVALID_MEDIA_LEASE")
            throw RoundReplacement(next, row.bin("hash", 48).hex())
        }
        val reply = result.checked().obj()
        verify(reply.bin("session", 32).hex() == session && reply.id("entry_id") == place.entry, "INVALID_MEDIA_LEASE")
        MediaPermit.parse(reply, round, boxes.size, started, elapsed())
    }
}

/** Sequence numbers are scoped to the directed pair and roster revision. Never wait on I/O in the event reader. */
internal class WaitingReports(
    state: GroupSnapshot, private val scope: CoroutineScope, private val api: Gateway, private val place: Admission,
    private val elapsed: () -> Long, private val fail: (Exception) -> Unit,
) {
    val session = state.session
    val revision = state.revision
    private class Answer(val peer: RoomMember, val result: TrustResult, val seq: Long) {
        var confirmed = false
        val wire get() = fields("peer" to peer.entry, "device" to peer.device.unhex(), "seq" to seq, "result" to result.name)
    }
    private val answers = mutableMapOf<String, Answer>()
    private var sending: Job? = null
    fun cancel() { sending?.cancel(); sending = null }
    suspend fun requireMissing(entry: String) {
        if (answers[entry]?.confirmed != true) sending?.join()
        val answer = answers[entry]
        verify(answer?.result == TrustResult.missing && answer.confirmed, "GROUP_STATE_CHANGED")
    }
    fun update(request: WaitingRequest, trust: RoomTrust, saving: Set<String>, retry: Boolean) {
        val peers = if (request.id == place.entry) request.pairs.map { it.member } else listOf(request.applicant)
        var changed = false
        for (peer in peers) {
            var result = trust.result(peer, elapsed())
            if (result == TrustResult.trusted && peer.entry in saving) result = TrustResult.missing
            val old = answers[peer.entry]
            if (old?.result == result) continue
            val last = old?.seq ?: 0
            verify(last < Long.MAX_VALUE)
            answers[peer.entry] = Answer(peer, result, last + 1)
            changed = true
        }
        if (changed) cancel()
        if (sending != null || !(changed || retry)) return
        val pending = peers.mapNotNull { answers[it.entry] }.filterNot { it.confirmed }
        if (pending.isEmpty()) return
        val body = fields("session" to session.unhex(), "roster_revision" to revision, "request_id" to request.id,
            "results" to pending.map { it.wire })
        val deadline = minOf(request.expires, trust.until)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (elapsed() >= deadline) return@launch
                val response = api.group(place, "report", data = body)
                ensureActive()
                verify(response.obj().isEmpty())
                pending.forEach { it.confirmed = true }
            } catch (e: Exception) {
                if (isActive && !e.transientRoom && !e.denial) fail(e)
            } finally {
                if (sending === coroutineContext[Job]) sending = null
            }
        }
        sending = job
        job.start()
    }
}
