package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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

/** One accept body per checked candidate. A switch can race even the first HTTP reply. */
internal class RoundConfirmation {
    private var submission = AtomicBoolean()
    val possible get() = submission.get()
    var finished = false
        private set
    private var ambiguous = false
    val unresolved get() = possible && (!finished || ambiguous)

    suspend fun confirm(recheck: suspend () -> Unit, send: suspend (written: () -> Unit) -> Unit) {
        if (finished) return
        repeat(2) { attempt ->
            recheck()
            val prior = possible
            val attemptSent = AtomicBoolean(prior)
            submission = attemptSent
            try {
                send { attemptSent.set(true) }
                currentCoroutineContext().ensureActive()
                verify(possible, "GROUP_STATE_CHANGED")
                finished = true
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                when {
                    e.busy -> {
                        submission = AtomicBoolean(prior)
                        if (prior) { finished = true; return }
                        if (attempt == 1) throw e
                        delay(250)
                    }
                    e is ChirpException && (e.status in 500..599 || e.status == 409 && e.code == "CONFLICT" ||
                        e.status == 0 && e.transientRoom) || e.retryableTransport -> {
                        // The original confirmation might already be committed.
                        // Never abort, re-seal, or infer a decision from a later BUSY.
                        if (attempt == 1 && !possible) throw e
                        ambiguous = possible
                        if (attempt == 1) finished = true
                    }
                    else -> throw e
                }
            }
        }
    }
}

internal enum class ReleasedPlace { reservation, admission, absent }
internal suspend fun Gateway.leaveRoom(place: Admission): ReleasedPlace {
    val reply = try { post("/room/leave", place.fields) } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (!isOpen || !e.transientRoom) throw e
        post("/room/leave", place.fields)
    }.obj()
    verify(reply.keys == setOf("entry_id", "released") && reply.id("entry_id") == place.entry)
    return ReleasedPlace.entries.firstOrNull { it.name == reply.text("released") } ?: invalid()
}
internal suspend fun Gateway.group(place: Admission, op: String, round: String? = null, data: Fields = emptyMap()): Any? {
    val payload = place.fields.toMutableMap()
    if (round != null) payload["round"] = round.also { verify(entryIDPattern.matches(it)) }
    verify(data.keys.none { it in setOf("room", "entry_id", "round") })
    for ((k, v) in data) if (v !is ByteArray || v.isNotEmpty()) payload[k] = v
    return post("/room/group/$op", payload)
}

internal fun candidateBoxes(value: Any?, peers: Int): List<ByteArray> {
    verify(peers in 0..9)
    return value.array(peers).map { it.bytes(26) }
}

internal fun readyFields(hash: ByteArray, data: ByteArray, boxes: Any?, peers: Int): Fields = reportFields {
    val row = fields("hash" to hash.bytes(48), "trust_boxes" to candidateBoxes(boxes, peers))
    verify(data.size == 32 * peers)
    if (peers == 0) row else row + ("data" to data)
}

internal class Readies(val data: ByteArray, val trustBoxes: List<ByteArray>) {
    companion object {
        fun parse(value: Any?, peers: Int): Readies = reportFields {
            val row = value.obj()
            verify(row.keys == setOf("data", "trust_boxes"))
            Readies(row.bin("data", 32 * peers), candidateBoxes(row["trust_boxes"], peers))
        }
    }
}

internal class RoundReplacement(val round: String, val hash: String) : Exception()

internal suspend fun Gateway.permit(
    place: Admission, session: String, round: String, upload: PermitUpload, started: Long, elapsed: () -> Long,
): MediaPermit {
    val args = permitFields {
        verify(entryIDPattern.matches(round) && started in 0..elapsed())
        place.fields + fields("session" to session.unhex(), "round" to round,
            "audio_boxes" to upload.audio, "trust_boxes" to upload.trust)
    }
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
        MediaPermit.parse(result.checked().obj(), round, upload.audio.size, started, elapsed()).also {
            verify(it.session == session && it.entry == place.entry)
        }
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
    private var requestID: String? = null
    private val answers = mutableMapOf<String, Answer>()
    private var sending: Job? = null
    fun cancel() { sending?.cancel(); sending = null }
    fun update(request: WaitingRequest, trust: RoomTrust, retry: Boolean, denied: Set<String> = emptySet(),
               refreshing: Boolean = false) {
        verify(requestID == null || requestID == request.id)
        requestID = request.id
        val peers = request.peers(place.entry)
        val now = elapsed()
        if (now >= request.expires) { cancel(); return }
        val results = peers.map { if (it.entry in denied) TrustResult.blocked else trust.result(it, now) }
        // Never send a partial batch computed either side of a refresh.
        if (refreshing && TrustResult.unavailable in results && TrustResult.blocked !in results) {
            cancel()
            return
        }
        var changed = false
        for ((peer, result) in peers.zip(results)) {
            val old = answers[peer.entry]
            verify(old == null || old.peer.same(peer))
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
                if (elapsed() < deadline) pending.forEach { it.confirmed = true }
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

/** Refresh the signed directory once for simultaneous unknown peers. The owner
 * republishes trust on the same actor. Always reread the live requests afterwards. */
internal class WaitingRefresh(
    private val scope: CoroutineScope, private val elapsed: () -> Long,
    private val updated: () -> Unit, private val fail: (Exception) -> Unit,
) {
    private var next = 0L
    private var job: Job? = null

    fun pending(trust: RoomTrust, requests: List<WaitingRequest>, local: String, denied: Set<String>): Boolean {
        val refresh = trust.refreshDirectory ?: return false
        if (job != null) return true
        val now = elapsed()
        if (now < next || requests.none { request ->
                request.expires > now && request.peers(local).any {
                    it.entry !in denied && trust.result(it, now) == TrustResult.unavailable
                }
            }) return false
        val work = scope.launch(start = CoroutineStart.LAZY) {
            // Do not reenter a snapshot update through a synchronous publication.
            yield()
            try {
                refresh()
            } catch (e: Exception) {
                ensureActive()
                if (!e.transientRoom) { fail(e); return@launch }
            } finally {
                next = elapsed() + 5_000
                job = null
            }
            ensureActive()
            updated()
        }
        job = work
        work.start()
        return true
    }
}
