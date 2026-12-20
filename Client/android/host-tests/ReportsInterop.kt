package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Desktop JNI only. Real Rust contexts, no gateway, phone storage or exported report keys. */
private val site = fixture.copy(sid = hexId(0x41))
private val session = hexId(0x42)

private class Endpoint(i: Int) : AutoCloseable {
    val place = Admission("room_lab", hexId(i))
    val core = NativeCore(site)
    val keys = DeviceKeys(core.call(Op.DEVICE_NEW))
    val bundle = randomBytes().using { seed ->
        DeviceBundle(hexId(i + 16), core.call(Op.SIGN_PUBLIC, seed).hex(), emptyList())
            .issue(core, seed, hexId(i + 32).unhex(), keys.publicKeys(core))
    }
    val ref = bundle.verifyWith(core, keys)
    init {
        core.callEmpty(Op.ROOM_ENTER, place.room.utf8(), session.unhex(), place.entry.unhex(), bundle.wire)
        core.callEmpty(Op.AUTH_BEGIN)
        core.callEmpty(Op.AUTH_FINISH, 60_000L.be())
    }

    fun inputs(id: Int, kind: RoundKind, current: Long, base: RoundInputs?, members: List<Endpoint>): RoundInputs {
        val target = members.map { p ->
            val waiting = kind == RoundKind.first || kind == RoundKind.add && p === members.last()
            RoomMember(p.place.entry, p.ref.account, p.ref.id, !waiting, null)
        }
        return RoundInputs(site, place, session, hexId(id), kind, base?.round?.hex(), current, target, members.map { it.ref })
    }

    fun activate(input: RoundInputs, hash: ByteArray, inbox: Readies) {
        repeat(2) { core.verifyReady(input, hash, inbox) }
        rejects("NATIVE_REJECTED") { core.call(Op.SWITCH_BEGIN, input.round) }
        core.checkTrust(input)
        core.callEmpty(Op.SWITCH_BEGIN, input.round)
        core.callEmpty(Op.ACTIVATE, input.round, hash, inbox.data, 0L.be())
    }

    fun permit(input: RoundInputs, request: PermitRequest, from: PermitUpload?): List<Pair<RoomAudioStatus, Long>?> {
        val count = input.peers + 1
        val rotation = fields("number" to 1L, "reason" to if (count == 1) "initial_connection" else "members_changed",
            "established_at_ms" to 1L, "switched_at_ms" to 1L, "server_time_ms" to 1L, "interval_ms" to 60000L,
            "next_in_ms" to 60000L, "members" to count.toLong())
        val reply = fields("session" to session.unhex(), "round" to input.round.hex(), "entry_id" to place.entry,
            "ttl_ms" to 3000L, "refresh_ms" to 1000L, "rotation" to rotation,
            "audio_boxes" to (from?.audio ?: List(input.peers) { null }),
            "trust_boxes" to (from?.trust ?: List(input.peers) { null }))
        val grant = MediaPermit.parse(reply, input.round.hex(), input.peers, 0, 0)
        val audio = core.finishPermit(input, request.ticket, grant)
        check(audio.size == input.peers)
        rejects("NATIVE_REJECTED") { core.finishPermit(input, request.ticket, grant) }
        return audio
    }

    override fun close() {
        keys.close()
        core.close()
    }
}

private fun solo(a: Endpoint): RoundInputs {
    val first = a.inputs(0x40, RoundKind.first, 1, null, listOf(a))
    val core = a.core
    val id = first.round
    rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, id, first.roster) }
    rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, id, first.roster, first.target, byteArrayOf()) }
    rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, id, first.roster, first.target + 0.toByte()) }
    repeat(2) { core.startRound(first) }
    val offer = Cbor.decode(core.call(Op.PREPARE, id, a.place.entry.unhex())).array(2)
    check(offer[1].bytes().isEmpty())
    val tags = core.call(Op.CONSENT, id, Cbor.encode(listOf(offer[0])))
    check(tags.isEmpty())
    val empty = Cbor.encode(emptyList<Any>())
    val built = Cbor.decode(core.call(Op.BUILD, id, tags, empty)).array(3)
    check(built[0].bytes().isEmpty() && built[2].bytes().isEmpty())
    check(core.setTrust(first, 0) == 1uL)
    check(core.trustReady(first).isEmpty())
    val hash = built[1].bytes(48)
    val ready = readyFields(hash, built[2].bytes(), core.trustReady(first), 0)
    check(ready.keys == setOf("hash", "trust_boxes"))
    val inbox = Readies.parse(fields("data" to byteArrayOf(), "trust_boxes" to ready["trust_boxes"]), 0)
    a.activate(first, hash, inbox)
    check(core.trustView(first, 0).single() == TrustRow(1uL, 0, 0, "local"))
    core.beginPermit(first, 0).use {
        check(it.upload.audio.isEmpty() && it.upload.trust.isEmpty())
        a.permit(first, it, it.upload)
    }
    println("PASS JNI first, solo empty tags and arrays, local report, one-use permit")
    return first
}

private fun rejectTargets(b: Endpoint, candidate: RoundInputs) {
    val core = b.core
    val rows = Cbor.decode(candidate.roster).array()
    val invalid = Json.parseToJsonElement(vector("room-security-v1/reports.json").textUtf8()).jsonObject.getValue("negative")
    for (item in invalid.jsonArray) {
        val row = item.jsonObject
        if (row.getValue("reject").jsonPrimitive.content !in setOf("short_target", "long_target", "unknown_kind",
                "add_base", "zero_target_revision")) continue
        val bad = row.getValue("input_cbor").jsonPrimitive.content.hexToByteArray()
        rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, candidate.round, candidate.roster, bad) }
    }
    for (roster in listOf(rows.reversed(), rows.map { it.array().drop(1) }, rows.map { it.array() + listOf(null) })) {
        rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, candidate.round, Cbor.encode(roster), candidate.target) }
    }
    for (target in listOf(listOf("add", null, 2), listOf("add", null, "3"), listOf("add", "", 3))) {
        rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, candidate.round, candidate.roster, Cbor.encode(target)) }
    }
    // Both revisions would be possible on a fresh join. A changed retry discards this exact candidate.
    val attempt = hexId(0x61).unhex()
    core.callEmpty(Op.ROUND_START, attempt, candidate.roster, candidate.target)
    rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, attempt, candidate.roster, Cbor.encode(listOf("add", null, 4))) }
    rejects("NATIVE_REJECTED") { core.call(Op.TRUST_SET, attempt, byteArrayOf(0, 0)) }
    rejects("NATIVE_REJECTED") { core.call(Op.ROUND_START, attempt, candidate.roster, candidate.target) }
}

private fun pair(a: Endpoint, b: Endpoint, id: ByteArray) {
    val ae = a.place.entry.unhex()
    val be = b.place.entry.unhex()
    val first = a.keys.peer().using { a.core.call(Op.PAIR_START, id, be, b.bundle.wire, it) }
    val second = b.keys.peer().using { b.core.call(Op.PAIR_REPLY, id, ae, a.bundle.wire, it, first) }
    val third = a.core.call(Op.PAIR_FINISH, id, be, second)
    b.core.callEmpty(Op.PAIR_FINISH, id, ae, third)
}

private fun <T> inbound(rows: List<List<T>>, to: Int) = rows.indices.filter { it != to }.map { from ->
    rows[from][if (from < to) to - 1 else to]
}

private fun tags(rows: List<ByteArray>, to: Int): ByteArray {
    val parts = rows.map { row ->
        check(row.size == 32 * (rows.size - 1))
        List(rows.size - 1) { row.copyOfRange(it * 32, it * 32 + 32) }
    }
    return inbound(parts, to).fold(byteArrayOf()) { all, item -> all + item }
}

private fun fullMask(n: Int, i: Int) = ((1 shl n) - 1) xor (1 shl i)

private fun build(peers: List<Endpoint>, inputs: List<RoundInputs>, editAfterSeal: Boolean = true): List<Pair<ByteArray, Readies>> {
    val id = inputs.first().round
    val creator = peers.first().place.entry.unhex()
    val prepared = peers.map { Cbor.decode(it.core.call(Op.PREPARE, id, creator)).array(2) }
    val offers = Cbor.encode(prepared.map { it[0] })
    val consent = peers.map { it.core.call(Op.CONSENT, id, offers) }
    var material = Cbor.encode(prepared.drop(1).map { it[1].bytes() })
    val built = peers.mapIndexed { i, p ->
        Cbor.decode(p.core.call(Op.BUILD, id, tags(consent, i), material)).array(3).also {
            if (i == 0) material = it[0].bytes()
        }
    }
    val hash = built.first()[1].bytes(48)
    check(built.all { hash.contentEquals(it[1].bytes(48)) })
    val ready = built.map { it[2].bytes() }
    val boxes = peers.mapIndexed { i, p ->
        val input = inputs[i]
        rejects("NATIVE_REJECTED") { p.core.call(Op.TRUST_SET, id, 0L.be()) }
        val self = 1 shl i
        rejects("NATIVE_REJECTED") { p.core.call(Op.TRUST_SET, id, byteArrayOf((self ushr 8).toByte(), self.toByte())) }
        val mask = fullMask(peers.size, i)
        val revision = p.core.setTrust(input, mask)
        check(p.core.setTrust(input, mask) == revision)
        val sent = p.core.trustReady(input)
        check(sent.size == peers.size - 1 && sent.all { it.size == 26 })
        if (editAfterSeal) check(p.core.setTrust(input, 0) == revision + 1uL)
        check(Cbor.encode(sent).contentEquals(Cbor.encode(p.core.trustReady(input))))
        rejects("NATIVE_REJECTED") { p.core.trustView(input, 0) }
        sent
    }
    return peers.indices.map { i ->
        hash to Readies(tags(ready, i), inbound(boxes, i))
    }
}

/** Grow a real Rust group one member at a time. Only transpose encrypted
 * packets in the fixture. Every device must get its own projection from 73. */
private suspend fun tenDevices() {
    val peers = mutableListOf<Endpoint>()
    try {
        peers.add(Endpoint(1))
        var active = listOf(solo(peers.first()))
        val trackers = List(10) { RoomSecurityTracker() }
        for (n in 2..10) {
            peers.add(Endpoint(n))
            active = peers.mapIndexed { i, p -> p.inputs(0x70 + n, RoundKind.add, n.toLong(), active.getOrNull(i), peers) }
            peers.forEachIndexed { i, p -> p.core.startRound(active[i]) }
            for (p in peers.dropLast(1)) pair(p, peers.last(), active.first().round)
            val built = build(peers, active, editAfterSeal = false)
            peers.forEachIndexed { i, p ->
                p.activate(active[i], built[i].first, built[i].second)
                val rows = p.core.trustView(active[i], fullMask(n, i))
                check(trackers[i].sample(active[i], rows, 0, 0) == null)
                check(trackers[i].view(0).done == n * (n - 1) / 2)
            }
        }
        fun exchange() {
            val requests = peers.mapIndexed { i, p -> p.core.beginPermit(active[i], 1) }
            try {
                val audio = requests.map { it.upload.audio }
                val trust = requests.map { it.upload.trust }
                peers.forEachIndexed { i, p ->
                    p.permit(active[i], requests[i], PermitUpload(inbound(audio, i), inbound(trust, i), 9))
                }
            } finally { requests.forEach { it.close() } }
        }
        for ((mask, done) in listOf(0 to 36, fullMask(10, 0) to 45)) {
            peers.first().core.setTrust(active.first(), mask)
            repeat(2) { exchange() }
            peers.forEachIndexed { i, p ->
                val rows = p.core.trustView(active[i], if (i == 0) mask else fullMask(10, i))
                val event = checkNotNull(trackers[i].sample(active[i], rows, 0, 0))
                check(event.done == done && event.total == 45 && event.eventId == if (done == 36) 1L else 2L)
            }
        }
        println("PASS ten Android JNI contexts, all 45 authenticated pairs, 45 -> 36 -> 45")
        tenRotation(peers, active, trackers.first())
    } finally { peers.forEach { it.close() } }
}

private suspend fun tenRotation(peers: List<Endpoint>, base: List<RoundInputs>, tracker: RoomSecurityTracker) = coroutineScope {
    val n = peers.size
    val next = peers.mapIndexed { i, p -> p.inputs(0x7b, RoundKind.rotate, base[i].revision, base[i], peers) }
    peers.forEachIndexed { i, p -> p.core.startRound(next[i]) }
    val ready = build(peers, next, editAfterSeal = false)
    val challenges = peers.mapIndexed { i, p -> p.core.rotateChallenge(next[i]) }
    fun <T> inserted(change: Int?, initial: Int, allocate: (Int) -> T): T {
        val audio = AudioReports()
        var value = initial
        return audio.freeze({
            val old = value
            if (change != null && old != change) {
                value = change
                audio.changed()
            }
            if (old == 0) null else RoomAudioStatus.parse(old.toLong())
        }, allocate)
    }
    val states = listOf(4, 1, 4, 4, 4, 4, 4, 0, 1, 1)
    val controls = mapOf(2 to 3, 3 to 2, 4 to 3, 5 to 2)
    val boxes = peers.mapIndexed { i, p ->
        val input = next[i]
        val (hash, inbox) = ready[i]
        p.core.verifyReady(input, hash, inbox)
        // A real higher revision with the same membership after ready.
        if (i == 1) p.core.setTrust(input, 0)
        p.core.checkTrust(input)
        inserted(controls[i].takeIf { i < 4 }, states[i]) { p.core.rotateReport(input, challenges, it) }
    }
    // Two more controls land after 75 but before the base's final 64.
    val old = peers.mapIndexed { i, p ->
        inserted(controls[i], states[i]) { p.core.beginPermit(base[i], it) }
    }
    try {
        peers.forEachIndexed { i, p ->
            p.permit(base[i], old[i], PermitUpload(inbound(old.map { it.upload.audio }, i),
                inbound(old.map { it.upload.trust }, i), n - 1))
        }
    } finally { old.forEach { it.close() } }
    fun activate(i: Int): RotationResult {
        val p = peers[i]
        val input = next[i]
        val (hash, inbox) = ready[i]
        p.core.callEmpty(Op.SWITCH_BEGIN, input.round)
        val init = Cbor.encode(listOf(p.place.entry.unhex(), challenges[i], inbound(boxes, i),
            listOf(3000, 1000), 200, 100, 10, 3000, 1))
        return p.core.rotateActivate(input, hash, inbox.data, 990, init).also { result ->
            check(result.grantMs in 1001..2900 && result.proofMs in 1..990)
            val expected = listOf(4, 1, 3, 2, null, null, 4, null, 1, 1).filterIndexed { index, _ -> i != index }
            check(result.audio.map { it?.code } == expected)
        }
    }
    val me = peers.first()
    val opus = "f8fffe".hexToByteArray()
    lateinit var delayed: ByteArray
    lateinit var current: ByteArray
    fun now() = System.nanoTime() / 1_000_000
    NativeVoice(me.core).use { voice ->
        var oldTx = 0L
        var newTx = 0L
        val warning = WarningGate(this, ::now, { tracker.view(now()).scope }) { until -> voice.intent(true, true, until) }
        voice.bind(me.place.entry, base.first().id) { oldTx = it }.use {
            voice.intent(true, true)
            delayed = checkNotNull(FrameProbe.apply(oldTx, true, opus))
            check(HostFrameProbe.duringReceipt(oldTx, opus) { activate(0) } == null)
            check(FrameProbe.apply(oldTx, true, opus) == null)
            val before = now()
            val rows = me.core.trustView(next[0], fullMask(n, 0))
            val event = checkNotNull(tracker.sample(next[0], rows, before, now()))
            check(event.to == SecurityLevel.Limited && event.from == SecurityLevel.Verified && event.done == 36)
            warning.arm(event)
            voice.bind(me.place.entry, next.first().id) { newTx = it }.use {
                check(FrameProbe.apply(newTx, true, opus) == null && warning.until > now())
                check(warning.acknowledge(event, CueResult.Started))
            }
            val retired = voice.bind(me.place.entry, next.first().id, pending = true) { newTx = it }
            retired.close()
            voice.bind(me.place.entry, next.first().id, pending = true) { newTx = it }.use { pending ->
                check(!retired.confirmCapture())
                check(FrameProbe.apply(newTx, true, opus) == null)
                voice.intent(false, true)
                check(pending.confirmCapture() && FrameProbe.apply(newTx, true, opus) == null)
                voice.intent(true, true)
                current = checkNotNull(FrameProbe.apply(newTx, true, opus))
                check(FrameProbe.apply(oldTx, true, opus) == null)
            }
        }
    }
    NativeVoice(peers[1].core).use { listener ->
        listener.intent(false, true)
        var rx = 0L
        listener.bind(me.place.entry, null) { rx = it }.use {
            check(!it.confirmCapture())
            check(FrameProbe.firstReceived(rx, base[1].round) == 0L)
            activate(1)
            check(FrameProbe.apply(rx, false, delayed).contentEquals(opus))
            check(FrameProbe.firstReceived(rx, next[1].round) == 0L)
            check(FrameProbe.apply(rx, false, current).contentEquals(opus))
            val first = FrameProbe.firstReceived(rx, next[1].round)
            check(first > 0 && first == it.sample()?.last)
            check(FrameProbe.previousReceived(rx, next[1].round) in 1..first)
            check(FrameProbe.firstReceived(rx, base[1].round) == 0L)
            check(FrameProbe.apply(rx, false, current) == null && FrameProbe.firstReceived(rx, next[1].round) == first)
        }
    }
    for (i in 2 until n) activate(i)
    println("PASS JNI receiver distinguishes delayed base, first authenticated next frame and replay")
    println("PASS JNI 10 members 90 directions, inserted mute/listen at 64/75, 45 -> 36, old receipt and send during warning refused")
    val latest = listOf(4, 1, 3, 2, 3, 2, 3, 2, 1, 1)
    repeat(3) { step ->
        val requests = peers.mapIndexed { i, p -> p.core.beginPermit(next[i], latest[i]) }
        try {
            val audio = requests.map { it.upload.audio }
            val trust = requests.map { it.upload.trust }
            check(audio.flatten().all { it?.size == 37 })
            peers.forEachIndexed { i, p ->
                val upload = if (step == 0) null
                    else PermitUpload(inbound(audio, i), inbound(trust, i), n - 1)
                val status = p.permit(next[i], requests[i], upload)
                val expected = when (step) {
                    0 -> listOf(4, 1, 3, 2, null, null, 4, null, 1, 1)
                    1 -> listOf(4, 1, 3, 2, null, null, null, null, 1, 1)
                    else -> latest
                }
                check(status.map { it?.first?.code } == expected.filterIndexed { index, _ -> i != index })
                val rows = p.core.trustView(next[i], if (i == 1) 0 else fullMask(n, i))
                val times = rows.filterIndexed { j, _ -> j != i }.map { it.remainingMs } + status.mapNotNull { it?.second }
                check(times.all { if (step < 2) it in 1..1000 else it > 1000 })
            }
        } finally { requests.forEach { it.close() } }
    }
    println("PASS JNI first upload, empty and zero echo preserve only matching items, unknown until authenticated echo")
}

private suspend fun missingPinStopsPublication(a: Endpoint) = coroutineScope {
    val clock = { System.nanoTime() / 1_000_000 }
    val authority = Directory(mapOf(a.ref.id to Authorized(a.ref, a.bundle)), clock() + 30_000)
    val trust = RoomTrust(site, authority, FriendList(), clock)
    val waiting = fields("entry_id" to a.place.entry, "admitted" to false, "account" to a.ref.account,
        "device" to a.ref.id.unhex(), "status" to "preparing", "expires_in_ms" to 25_000L,
        "expiring" to false, "pairs" to emptyList<Any>())
    val state = fields("voice_profile" to VOICE_PROFILE, "session" to session.unhex(), "members" to emptyList<Any>(),
        "roster_revision" to 1L, "waiting" to listOf(waiting), "candidate" to hexId(0x60),
        "candidate_kind" to "first", "target" to listOf(a.place.entry), "creator" to a.place.entry)
    val sent = mutableListOf<String>()
    lateinit var offer: ByteArray
    val relay = TestGateway(site = site) { path, wire, _ ->
        if (path != "/room/heartbeat") sent.add(path.substringAfterLast('/'))
        val reply = when (path) {
            "/room/heartbeat", "/room/group/consent" -> fields()
            "/room/group/offer" -> fields().also { offer = Cbor.decode(wire).obj().bin("data") }
            "/room/group/offers" -> listOf(Cbor.decode(offer))
            "/room/group/consents" -> byteArrayOf()
            else -> error("Unexpected request before pinning: $path")
        }
        Reply(200, reply)
    }
    val api = object : Gateway by relay {
        override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing {
            receive(fields("kind" to "state", "state" to state))
            awaitCancellation()
        }
    }
    val failure = CompletableDeferred<Exception>()
    val actor = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    LocalDevice.validated(a.core, a.keys.copy(), randomBytes(), a.bundle).use { local ->
        GroupSession(api, a.place, local, trust, clock, this, actor).use { group ->
            group.failed = { failure.complete(it) }
            group.start()
            val result = withTimeout(10_000) { failure.await() }
            check(result is ChirpException && result.code == "GROUP_STATE_CHANGED" && group.stopped)
            check(sent == listOf("offer", "offers", "consent", "consents"))
        }
    }
    println("PASS JNI GroupSession stops before publish and ready without a pin writer")
}

// The mixed call can see every source on the same receiver, including
// packets sent after unmute but before the next cut. Exercise all slots
// without a device. These explicit activations are not timed rotations.
private fun receiverSources(peers: List<Endpoint>, initial: List<RoundInputs>) {
    val (a, b) = peers
    val opus = "f8fffe".hexToByteArray()
    NativeVoice(a.core).use { sender ->
        NativeVoice(b.core).use { receiver ->
            var rx = 0L
            receiver.bind(a.place.entry, null) { rx = it }.use { frame ->
                receiver.intent(false, true)
                sender.intent(true, true)
                var base = initial
                val seen = mutableListOf<Pair<ByteArray, Long>>()
                check(FrameProbe.firstReceived(rx, base.first().round) == 0L)
                repeat(6) { phase ->
                    val next = peers.mapIndexed { i, p ->
                        p.inputs(0x54 + phase, RoundKind.rotate, base[i].revision, base[i], peers)
                    }
                    peers.forEachIndexed { i, p -> p.core.startRound(next[i]) }
                    val ready = build(peers, next, editAfterSeal = false)
                    val challenges = peers.mapIndexed { i, p -> p.core.rotateChallenge(next[i]) }
                    val boxes = peers.mapIndexed { i, p ->
                        p.core.verifyReady(next[i], ready[i].first, ready[i].second)
                        p.core.checkTrust(next[i])
                        p.core.rotateReport(next[i], challenges, 4)
                    }
                    peers.forEachIndexed { i, p ->
                        p.core.callEmpty(Op.SWITCH_BEGIN, next[i].round)
                        val init = Cbor.encode(listOf(p.place.entry.unhex(), challenges[i], inbound(boxes, i),
                            listOf(3000, 1000), 200, 100, 10, 3000, 1))
                        val result = p.core.rotateActivate(next[i], ready[i].first, ready[i].second.data, 990, init)
                        check(result.grantMs > 1000)
                    }
                    var tx = 0L
                    sender.bind(a.place.entry, next.first().id) { tx = it }.use {
                        val round = next.first().round
                        check(FrameProbe.firstReceived(rx, round) == 0L)
                        val packet = checkNotNull(FrameProbe.apply(tx, true, opus))
                        check(FrameProbe.apply(rx, false, packet).contentEquals(opus))
                        val first = FrameProbe.firstReceived(rx, round)
                        check(first > 0 && first == frame.sample()?.last)
                        seen.add(round to first)
                        check(FrameProbe.apply(rx, false, packet) == null)
                        check(seen.all { (id, at) -> FrameProbe.firstReceived(rx, id) == at })
                    }
                    base = next
                }
            }
        }
    }
    println("PASS JNI six authenticated sources on one receiver, first times immutable across replay")
}

internal suspend fun checkReportAbi() {
    tenDevices()
    NativeCore(site).use { core ->
        // No admission exists. A failed voice acquisition follows the same fatal cleanup as JNI -2.
        rejects("NATIVE_FAILURE") { core.voiceHandle() }
        rejects("NATIVE_CLOSED") { core.call(Op.DEVICE_NEW) }
    }
    Endpoint(1).use { a ->
        missingPinStopsPublication(a)
        val first = solo(a)
        Endpoint(2).use { b ->
            val peers = listOf(a, b)
            val add = peers.map { p -> p.inputs(0x43, RoundKind.add, 2, first.takeIf { p === a }, peers) }
            check(add[0].target.contentEquals(add[1].target))
            rejectTargets(b, add[1])
            peers.forEachIndexed { i, p -> repeat(2) { p.core.startRound(add[i]) } }
            pair(a, b, add[0].round)
            val built = build(peers, add)
            peers.forEachIndexed { i, p ->
                p.activate(add[i], built[i].first, built[i].second)
                val view = p.core.trustView(add[i], 0)
                check(view[i].revision == 2uL && view[1 - i].mask == 1 shl i)
            }
            repeat(2) { i ->
                a.core.beginPermit(add[0], 1).use { x ->
                    b.core.beginPermit(add[1], 2).use { y ->
                        for (request in listOf(x, y)) {
                            check(request.upload.audio.single()?.size == if (i == 0) null else 37)
                            check(request.upload.trust.single().copyOf(8).readLong() == i + 1L)
                        }
                        a.permit(add[0], x, y.upload)
                        b.permit(add[1], y, x.upload)
                    }
                }
            }
            a.core.beginPermit(add[0], 1).use { req ->
                val empty = Cbor.encode(listOf(null))
                rejects("NATIVE_REJECTED") { a.core.call(Op.PERMIT_FINISH, add[0].round, req.ticket, 3000L.be(), 1000L.be(), empty) }
                rejects("NATIVE_REJECTED") { a.core.call(Op.PERMIT_FINISH, add[0].round, req.ticket, 3000L.be(), 1000L.be(), empty, empty) }
            }
            println("PASS JNI add from both sides, cached boxes, directional reports and six permit buffers")
            for (attempt in 0..1) {
                val rotate = peers.mapIndexed { i, p -> p.inputs(0x50 + attempt, RoundKind.rotate, 3, add[i], peers) }
                peers.forEachIndexed { i, p -> p.core.startRound(rotate[i]) }
                val (hash, inbox) = build(peers, rotate).first()
                val next = rotate[0]
                if (attempt == 0) {
                    rejects("NATIVE_REJECTED") { a.core.call(Op.VERIFY_READY, next.round, hash, inbox.data) }
                } else {
                    a.core.verifyReady(next, hash, inbox)
                    val altered = inbox.trustBoxes.single().copyOf().apply { this[0] = this[0].inc() }
                    rejects("NATIVE_REJECTED") { a.core.verifyReady(next, hash, Readies(inbox.data, listOf(altered))) }
                }
                rejects("NATIVE_REJECTED") { a.core.checkTrust(next) }
                a.core.trustView(add[0], 0)
                b.core.callEmpty(Op.DISCARD, next.round)
            }
            val rotate = peers.mapIndexed { i, p -> p.inputs(0x53, RoundKind.rotate, 3, add[i], peers) }
            peers.forEachIndexed { i, p -> p.core.startRound(rotate[i]) }
            val ready = build(peers, rotate, editAfterSeal = false)
            val challenges = peers.mapIndexed { i, p -> p.core.rotateChallenge(rotate[i]) }
            val packets = peers.mapIndexed { i, p ->
                val input = rotate[i]
                val (hash, inbox) = ready[i]
                check(challenges[i].contentEquals(p.core.rotateChallenge(input)))
                p.core.verifyReady(input, hash, inbox)
                p.core.setTrust(input, fullMask(2, i))
                p.core.checkTrust(input)
                val sent = p.core.rotateReport(input, challenges, 4 - i)
                check(sent.single().contentEquals(p.core.rotateReport(input, challenges, 0).single()))
                sent
            }
            peers.forEachIndexed { i, p ->
                val input = rotate[i]
                val (hash, inbox) = ready[i]
                p.core.callEmpty(Op.SWITCH_BEGIN, input.round)
                val init = Cbor.encode(listOf(p.place.entry.unhex(), challenges[i], inbound(packets, i),
                    if (i == 0) listOf(3000L, 1000L) else null, 200L, 100L, 10L, 3000L, 1L))
                val result = p.core.rotateActivate(input, hash, inbox.data, 990, init)
                if (i == 0) {
                    check(result.grantMs in 1001..2900 && result.proofMs in 1..990)
                    check(result.audio.single() == RoomAudioStatus(false, true))
                } else {
                    check(result.grantMs == 0L && result.proofMs == 0L && result.audio.single() == null)
                }
                rejects("NATIVE_REJECTED") { p.core.rotateActivate(input, hash, inbox.data, 990, init) }
                p.core.beginPermit(input, 3).use {
                    check((it.upload.audio.single() != null) == (i == 0))
                    p.permit(input, it, null)
                }
            }
            println("PASS JNI 74-76 cached rows, authenticated switches, grant and null grant")
            receiverSources(peers, rotate)
            a.core.callEmpty(Op.RETIRE)
            val rebuild = a.inputs(0x60, RoundKind.rebuild, 3, null, peers)
            a.core.startRound(rebuild)
            a.core.callEmpty(Op.DISCARD, rebuild.round)
            println("PASS JNI rotate and rebuild targets, invalid arity and changed retries leave no usable candidate")
        }
        a.core.close()
        rejects("NATIVE_CLOSED") { a.core.call(Op.AUTH_BEGIN) }
    }
}
