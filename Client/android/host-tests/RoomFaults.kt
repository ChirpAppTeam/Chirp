package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlin.coroutines.ContinuationInterceptor

/** One real scheduled decision. Delay transports, never issue a substitute grant.
 * A blocked old HTTP can finish even after cancellation by the actor. */
internal class RotationTrial(private val room: GroupSession, val fault: Fault, private val now: () -> Long) {
    enum class Fault { None, LateOK, LateReplacement, EarlyReplacement, Damaged, Controls }
    private val base = checkNotNull(room.active)
    @Volatile private var target: String? = null
    private val challenges = CompletableDeferred<Unit>()
    private val committed = CompletableDeferred<Unit>()
    private val submitted = CompletableDeferred<Unit>()
    private val retried = CompletableDeferred<Unit>()
    private val first = CompletableDeferred<Unit>()
    private val oldDone = CompletableDeferred<Unit>()
    private val paused = CompletableDeferred<Unit>()
    private val holdOld = fault in setOf(Fault.LateOK, Fault.LateReplacement, Fault.EarlyReplacement)
    private var holding = false
    private var original: ByteArray? = null
    var lateReply = false
        private set
    var installs = 0
    val starts = mutableListOf<Long>()
    val snapshots = mutableListOf<View>()
    class View(val permit: Boolean, val fromBase: Boolean, val security: RoomSecurity, val audio: Map<String, RoomAudioStatus>)

    fun observe() {
        if (room.awaitingSwitch && room.active == base) paused.complete(Unit)
        if (room.active != null && room.active == target) snapshots.add(
            View(room.permitted, room.continuousFrom == base, room.security, room.memberAudio))
    }

    suspend fun post(api: Gateway, path: String, body: Fields): Any? {
        if (path == "/room/group/readies" && "challenge" in body) {
            target = body.id("round")
            check(body.bin("challenge", 32).size == 32 && Cbor.encode(body).size <= 4096)
            val reply = api.post(path, body)
            if (fault == Fault.LateOK) withTimeout(2500) { challenges.await() }
            return reply
        }
        if (path != "/room/group/accept" || body.id("round") != target) return api.post(path, body)
        check(challenges.isCompleted && body.items("rotate_boxes").all { it.bytes(35).size == 35 })
        val wire = Cbor.encode(body, 4096)
        if (original != null) {
            check(fault == Fault.LateOK && wire.contentEquals(original))
            return api.post(path, body).also { retried.complete(Unit) }
        }
        original = wire
        if (holdOld) {
            holding = true
            room.audioChanged()
            withTimeout(2200) { submitted.await() }
        }
        if (fault == Fault.Controls) {
            // The immutable report says muted and listening off. The first
            // ordinary upload must now report the real change to listening.
            room.localAudio = { RoomAudioStatus(false, true) }
        }
        if (fault == Fault.LateReplacement) withContext(NonCancellable) {
            api.post(path, body)
            withTimeout(3000) { first.await() }
            lateReply = true
            throw IOException("late accept")
        }
        val reply = api.post(path, body)
        if (fault == Fault.LateOK) throw IOException("lost accept")
        return reply
    }

    suspend fun request(api: Gateway, path: String, wire: ByteArray, intent: String?): Reply {
        if (path != "/room/group/permit") return api.request(path, wire, intent)
        val request = Cbor.decode(wire).obj()
        val id = request.id("round")
        if (id == base && holding) {
            holding = false
            return withContext(NonCancellable) {
                withTimeout(4000) {
                    val saved = if (fault == Fault.LateOK) api.request(path, wire, intent) else null
                    submitted.complete(Unit)
                    committed.await()
                    if (fault != Fault.EarlyReplacement) first.await()
                    val reply = saved ?: api.request(path, wire, intent)
                    if (saved != null) check(reply.status == 200)
                    else check(reply.status == 409 && reply.body.obj().text("code") == "ROUND_REPLACED")
                    oldDone.complete(Unit)
                    reply
                }
            }
        }
        if (id != target) return api.request(path, wire, intent)
        starts.add(now())
        if (starts.size == 1) {
            val noGrant = fault == Fault.EarlyReplacement
            check(request.items("audio_boxes").all { if (noGrant) it == null else it.bytes(37).size == 37 })
            check(room.permitted == !noGrant && (room.lease != null) == !noGrant)
            first.complete(Unit)
            if (holdOld) withTimeout(1500) { oldDone.await() }
        }
        if (fault == Fault.Damaged && starts.size == 2) return Reply(429, "BUSY")
        return api.request(path, wire, intent)
    }

    suspend fun deliver(event: Fields, receive: suspend (Fields) -> Unit) {
        if (event.text("kind") == "state" && "rotate_challenges" in event["state"].obj()) challenges.complete(Unit)
        if (event.text("kind") != "switch" || event.id("round") != target) return receive(event)
        check(event["rotate_init"].obj()["grant"] != null)
        committed.complete(Unit)
        if (fault == Fault.EarlyReplacement) withTimeout(2000) { paused.await() }
        if (fault == Fault.LateOK) withTimeout(2000) { retried.await() }
        if (fault == Fault.Damaged) {
            val init = event["rotate_init"].obj()
            val boxes = init.items("rotate_boxes").toMutableList()
            boxes[0] = boxes[0].bytes(35).copyOf().apply { this[34] = this[34].inc() }
            receive(event + ("rotate_init" to init + ("rotate_boxes" to boxes)))
        } else {
            receive(event)
            if (fault == Fault.LateOK) receive(event)
        }
    }

    fun verifyContinuous(level: SecurityLevel, expected: Map<String, RoomAudioStatus>) {
        check(installs == 1 && starts.size >= 5 && snapshots.size >= 5 && !paused.isCompleted)
        check(starts[3] - starts[0] < 1000 && starts[4] - starts[3] >= 900)
        check(snapshots.all { it.permit && it.fromBase && it.security.level == level && it.audio == expected })
        if (fault == Fault.LateOK) check(retried.isCompleted && oldDone.isCompleted)
        if (fault == Fault.LateReplacement) check(lateReply && oldDone.isCompleted)
        println("PASS scheduled $fault snapshots=${snapshots.size} permit_ms=${starts.take(5).map { it - starts.first() }}")
    }
}

internal class RotationProbe(private val relay: Gateway) : Gateway by relay {
    @Volatile var trial: RotationTrial? = null
    override suspend fun post(path: String, body: Fields): Any? {
        val test = trial ?: return relay.post(path, body)
        return test.post(relay, path, body)
    }
    override suspend fun request(path: String, wire: ByteArray, intent: String?) =
        trial?.request(relay, path, wire, intent) ?: relay.request(path, wire, intent)
    override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
        relay.events(path, body) { event ->
            val test = trial
            if (path == "/room/events" && test != null) test.deliver(event, receive) else receive(event)
        }
}

/** Alter receipts and delivery order only. All decisions, keys and grants come from the fixture. */
internal class SwitchGate(private val relay: Gateway) : Gateway by relay {
    val delayed = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val replayed = CompletableDeferred<Unit>()
    val grant = CompletableDeferred<Unit>()
    private val retried = CompletableDeferred<Unit>()
    private var original: ByteArray? = null
    private var failed: String? = null
    private var built: String? = null
    private val aborted = mutableListOf<String>()
    private val announced = mutableSetOf<String>()
    private var solo: String? = null
    var attempts = 0
        private set

    fun checkFailure() {
        check(aborted.single() == checkNotNull(failed) && failed !in announced)
    }

    override suspend fun request(path: String, wire: ByteArray, intent: String?): Reply {
        if (path == "/room/group/permit" && release.isCompleted && Cbor.decode(wire).obj().id("round") != solo) {
            grant.await()
        }
        return relay.request(path, wire, intent)
    }

    override suspend fun post(path: String, body: Fields): Any? {
        when (path) {
            "/room/group/consents" -> built = body.id("round")
            "/room/group/publish", "/room/group/ready" -> announced.add(body.id("round"))
            "/room/group/abort" -> aborted.add(body.id("round"))
            "/sync/put" -> if (failed == null) {
                failed = checkNotNull(built)
                throw ChirpException("BUSY", 503)
            }
        }
        if (path == "/room/group/accept") {
            if (solo == null) solo = body.id("round")
            if (body.id("round") != solo && !release.isCompleted) {
                val wire = Cbor.encode(body)
                if (++attempts == 1) {
                    original = wire
                    relay.post(path, body)
                    throw ChirpException("INTERNAL", 500)
                }
                check(wire.contentEquals(original) && attempts == 2)
                retried.complete(Unit)
                throw ChirpException("BUSY", 429)
            }
        }
        return relay.post(path, body)
    }

    override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing {
        if (path != "/room/events") relay.events(path, body, receive)
        var before: Fields? = null
        relay.events(path, body) { event ->
            if (event.text("kind") == "state") before = event["state"].obj()
            if (event.text("kind") == "switch" && event.text("candidate_kind") == "add") {
                retried.await()
                val blank = checkNotNull(before).filterKeys {
                    it in setOf("session", "roster_revision", "members", "hash", "active", "voice_profile")
                } + ("waiting" to emptyList<Fields>())
                receive(fields("kind" to "state", "state" to blank))
                delayed.complete(Unit)
                release.await()
                receive(event)
                receive(event)
                replayed.complete(Unit)
            } else receive(event)
        }
    }
}

internal class PinFault {
    val blocked = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    suspend fun blockWrite(): Nothing {
        blocked.complete(Unit)
        release.await()
        invalid("VAULT_UNAVAILABLE")
    }
}

/** Damage or omit just one incoming trust box. The next request stalls before
 * reaching the gateway, so only the independent local timer can withdraw green. */
internal class ReportGap(val index: Int, val damage: Boolean) {
    val blocked = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    var sent = false
}

internal class AdditionProbe(private val relay: Gateway) : Gateway by relay {
    val aborted = mutableSetOf<String>()
    val published = mutableSetOf<String>()
    val ready = mutableSetOf<String>()
    val pairs = mutableListOf<String>()
    private var retry: ByteArray? = null
    var retried = false
    var rebuild: CompletableDeferred<Unit>? = null
    var gap: ReportGap? = null
    @Volatile var dropping: CompletableDeferred<Unit>? = null
    override suspend fun request(path: String, wire: ByteArray, intent: String?): Reply {
        val missing = gap
        if (path != "/room/group/permit" || missing == null) return relay.request(path, wire, intent)
        if (missing.sent) {
            missing.blocked.complete(Unit)
            missing.resume.await()
            return relay.request(path, wire, intent)
        }
        val reply = relay.request(path, wire, intent)
        check(reply.status == 200)
        val body = reply.body.obj()
        val boxes = body.items("trust_boxes").toMutableList()
        val original = boxes[missing.index].bytes(42)
        boxes[missing.index] = if (!missing.damage) null else original.copyOf().apply { this[41] = this[41].inc() }
        missing.sent = true
        return Reply(200, body + ("trust_boxes" to boxes))
    }

    override suspend fun post(path: String, body: Fields): Any? {
        when (path) {
            "/room/group/abort" -> aborted.add(body.id("round"))
            "/room/group/publish" -> published.add(body.id("round"))
            "/room/group/pair" -> pairs.add(body.id("peer"))
            "/room/group/offer" -> rebuild?.await()
            "/room/group/ready" -> {
                ready.add(body.id("round"))
                if (aborted.isNotEmpty() && !retried) {
                    val wire = Cbor.encode(body)
                    if (retry == null) {
                        retry = wire
                        throw ChirpException("BUSY", 429)
                    }
                    check(wire.contentEquals(retry))
                    retried = true
                }
            }
        }
        return relay.post(path, body)
    }

    override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
        relay.events(path, body) { event ->
            if (path == "/room/events" && event.text("kind") == "state" &&
                event["state"].obj().items("members").size == 2 && "active" !in event["state"].obj()) dropping?.await()
            receive(event)
        }
}

internal class VoicePath(from: GroupSession, to: GroupSession) : AutoCloseable {
    private val sender = NativeVoice(from.core)
    private val receiver = NativeVoice(to.core)
    private var tx = 0L
    private var rx = 0L
    private val send = sender.bind(from.place.entry, checkNotNull(from.active)) { tx = it }
    private val listen = receiver.bind(from.place.entry, null) { rx = it }
    private val opus = "f80102030405060708".hexToByteArray()
    init {
        sender.intent(true, false)
        receiver.intent(false, true)
    }
    fun seal() = FrameProbe.apply(tx, true, opus)
    fun receive(packet: ByteArray) = FrameProbe.apply(rx, false, packet).contentEquals(opus)
    fun checkAudio() {
        val packet = checkNotNull(seal())
        check(FrameProbe.apply(rx, false, packet).contentEquals(opus))
        check(FrameProbe.apply(rx, false, packet) == null)
    }
    fun retired(packet: ByteArray) {
        check(seal() == null && FrameProbe.apply(rx, false, packet) == null)
    }
    override fun close() {
        send.close()
        listen.close()
        sender.close()
        receiver.close()
    }
}

internal fun checkVoice(from: GroupSession, to: GroupSession) = VoicePath(from, to).use { it.checkAudio() }

/** Test each failure against a separate, fully admitted entry. Never advance the server or native clock. */
internal suspend fun roomFailures(account: ActiveAccount) = coroutineScope {
    val relay = account.api
    val actor = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    // Even a genuine query showing the promoted roster cannot replace a decision.
    for (query in listOf(true, false)) {
        account.refreshTrust()
        val place = relay.reserve(relay.preflight("friends", ""))
        val failed = CompletableDeferred<Exception>()
        val substituted = CompletableDeferred<Unit>()
        val api = object : Gateway by relay {
            override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
                relay.events(path, body) { event ->
                    if (event.text("kind") != "switch") receive(event)
                    else {
                        val snapshot = relay.group(place, "state").obj()
                        check(snapshot.id("active") == event.id("round"))
                        substituted.complete(Unit)
                        if (query) receive(fields("kind" to "state", "state" to snapshot))
                        else receive(event + ("hash" to event.bin("hash").copyOf().also { it[0] = it[0].inc() }))
                    }
                }
        }
        GroupSession(api, place, account.local, account.trust(), { System.nanoTime() / 1_000_000 }, this, actor).use { room ->
            account.trustChanged = room::updateTrust
            account.roomDevices = room::protectedDevices
            room.failed = { failed.complete(it) }
            room.changed = { check(room.active == null && !room.permitted) }
            room.start()
            val error = withTimeout(10_000) { failed.await() }
            check(substituted.isCompleted && error is ChirpException && error.code in setOf("GROUP_STATE_CHANGED", "INVALID_RESPONSE"))
            check(room.stopped && room.active == null && room.lease == null)
            relay.leaveRoom(place)
        }
    }
    println("PASS neither a real post-commit snapshot nor a switch with a different digest can activate")
    for (cause in listOf("GROUP_LEASE_EXPIRED", "AUTHORIZATION_STALE", "CLIENT_NETWORK_FAILURE", "LOGIN_EXPIRED", "DENIED")) {
        account.refreshTrust()
        var offset = 0L
        fun clock() = System.nanoTime() / 1_000_000 + offset
        val disconnect = CompletableDeferred<Unit>()
        var received = false
        val api = object : Gateway by relay {
            override suspend fun request(path: String, wire: ByteArray, intent: String?): Reply {
                if (path == "/room/group/permit" && received) {
                    if (cause == "GROUP_LEASE_EXPIRED") throw IOException()
                    if (cause == "LOGIN_EXPIRED") return Reply(409, cause)
                    if (cause == "DENIED") return Reply(403, cause)
                }
                return relay.request(path, wire, intent)
            }
            override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
                coroutineScope {
                    launch { disconnect.await(); throw IOException() }
                    relay.events(path, body, receive)
                }
        }
        val place = api.reserve(api.preflight("friends", ""))
        val ended = CompletableDeferred<String>()
        GroupSession(api, place, account.local, account.trust(), ::clock, this, actor).use { room ->
            account.roomDevices = room::protectedDevices
            account.trustChanged = room::updateTrust
            room.failed = { ended.complete(it.clientFailure().code) }
            room.start()
            withTimeout(10_000) { while (!room.permitted) delay(10) }
            received = true
            val deadline = checkNotNull(room.lease)
            check(deadline - clock() in 1..3000)
            NativeVoice(room.core).use { voice ->
                var tx = 0L
                voice.bind(place.entry, room.active) { tx = it }.use {
                    voice.intent(true, false)
                    val frame = byteArrayOf(-8, 1, 2)
                    check(FrameProbe.apply(tx, true, frame) != null)
                    if (cause == "AUTHORIZATION_STALE") {
                        offset = 60_001
                        room.updateTrust(account.trust())
                    }
                    if (cause == "CLIENT_NETWORK_FAILURE") disconnect.complete(Unit)
                    check(withTimeout(6000) { ended.await() } == cause)
                    if (cause == "GROUP_LEASE_EXPIRED") check(clock() >= deadline)
                    check(room.stopped && !room.permitted && room.audience == null && FrameProbe.apply(tx, true, frame) == null)
                }
            }
            api.leaveRoom(place)
        }
    }
    println("PASS permit expiry, elapsed authorization, interrupted stream, expired login and permit denial disable live bindings")
}
