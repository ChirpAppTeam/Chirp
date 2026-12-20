package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*

/** Three independent identities, three live server directories, no mocked room or trust data. */
private class Member(
    val api: Gateway, val device: LocalDevice, login: Login, pins: Pins,
    private val scope: CoroutineScope, private val clock: () -> Long,
) : AutoCloseable {
    private var group: GroupSession? = null
    val room get() = checkNotNull(group)
    lateinit var probe: RotationProbe
    val session = ActiveAccount(api, device, login, pins, clock) { account, id ->
        group?.deny { it.account == account && (id == null || it.device == id) }
    }
    private var monitor: Job? = null
    private var observer: Job? = null
    val changes = mutableListOf<SecurityChange>()
    val pauses = mutableListOf<SecurityChange>()
    val snapshots = mutableListOf<Pair<String?, RoomSecurity>>()
    val inbox = mutableListOf<Pair<String, String>>()
    var kicked = false

    suspend fun start() {
        session.load()
        session.roomDevices = { group?.protectedDevices().orEmpty() }
        session.trustChanged = { group?.updateTrust(it) }
        monitor = session.monitor(scope) { if (!kicked) throw it }
    }

    suspend fun join(transport: Gateway = api) {
        check(group == null || room.stopped)
        val place = api.reserve(api.preflight("friends", ""))
        probe = RotationProbe(transport)
        group = GroupSession(probe, place, device, session.trust(), clock, scope,
            scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        room.afterRotationInstall = { probe.trial?.let { it.installs++ } }
        observer?.cancel()
        changes.clear()
        pauses.clear()
        snapshots.clear()
        room.localAudio = { RoomAudioStatus(false, false) }
        room.changed = {
            probe.trial?.observe()
            val snapshot = room.active to room.security
            if (snapshots.lastOrNull() != snapshot) snapshots.add(snapshot)
        }
        room.beforeDowngrade = {
            check(it.scope == room.security.scope && it.to == SecurityLevel.Limited)
            pauses.add(it)
        }
        observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            room.securityEvents.collect { event ->
                check(event.eventId == changes.size + 1L && event.scope.entry == place.entry)
                if (event.to == SecurityLevel.Limited) check(pauses.last() == event)
                changes.add(event)
            }
        }
        room.failed = { if (!kicked) throw it }
        room.received = { sender, file, bytes ->
            check(!file)
            inbox.add(sender.device to bytes.textUtf8())
        }
        room.start()
    }

    class Comparison(
        val initiator: DevicePairing, val responder: DevicePairing, val code: String,
        val leftNote: String, val rightNote: String,
    ) : AutoCloseable {
        suspend fun complete() = coroutineScope {
            val save = async { initiator.confirmFriend(code, leftNote) }
            responder.confirmFriend(code, rightNote)
            save.await()
        }

        suspend fun rejectLeft(reason: String) = coroutineScope {
            val fail = async { rejects(reason) { initiator.confirmFriend(code, leftNote) } }
            responder.confirmFriend(code, rightNote)
            fail.await()
        }

        override fun close() { initiator.close(); responder.close() }
    }

    suspend fun compare(peer: Member): Comparison = coroutineScope {
        val to = checkNotNull(room.verification(peer.room.place.entry))
        val from = checkNotNull(peer.room.verification(room.place.entry))
        val initiator = DevicePairing.openFriend(session, room, to, clock)
        try {
            awaitState { peer.session.snapshot().lobby.incoming(from)?.id == initiator.session }
            val invitation = checkNotNull(peer.session.snapshot().lobby.incoming(from))
            val responder = DevicePairing.joinFriend(peer.session, peer.room, from, invitation, clock)
            try {
                val offered = async { initiator.compare() }
                val code = responder.compare()
                check(code == offered.await())
                Comparison(initiator, responder, code, session.snapshot().verificationLabel(to.peer),
                    peer.session.snapshot().verificationLabel(from.peer))
            } catch (e: Throwable) { responder.close(); throw e }
        } catch (e: Throwable) { initiator.close(); throw e }
    }

    suspend fun verifyWith(peer: Member) = compare(peer).use { it.complete() }

    // Independently bind the live roster in the test, without exporting raw
    // report rows or a revision counter through GroupSession's UI interface.
    fun localRow(): TrustRow {
        val scope = checkNotNull(room.security.scope)
        val trust = session.trust()
        val members = room.activeMembers
        val peers = members.associate { it.entry to checkNotNull(trust.authorized(it)) }
        val input = RoundInputs(api.site, room.place, scope.session, checkNotNull(room.active),
            RoundKind.rebuild, null, scope.rosterRevision, members, members.map { peers.getValue(it.entry).ref })
        return room.core.trustView(input, trust.reportMask(input, peers))[input.self]
    }

    override fun close() {
        observer?.cancel()
        monitor?.cancel()
        group?.close()
        session.retire(retainDevice = true)
    }
}

private suspend fun awaitState(block: () -> Boolean) = withTimeout(15_000) {
    while (!block()) delay(25)
}

/** A second scheduled turn deliberately loses evidence. Keep this independent
 * of the clean run: neither an absent proof nor the 409 may be hidden. */
private suspend fun rotationFaults(all: List<Member>, clock: () -> Long) {
    val (a, b, c) = all
    val faults = listOf(RotationTrial.Fault.EarlyReplacement, RotationTrial.Fault.Damaged, RotationTrial.Fault.Controls)
    val trials = all.zip(faults).map { (m, fault) ->
        RotationTrial(m.room, fault, clock).also { m.probe.trial = it }
    }
    val (early, gap, control) = trials
    withTimeout(75_000) {
        while (trials.any { it.starts.size < 4 } || all.any { it.room.security.done != 3 || it.room.memberAudio.size != 2 })
            delay(20)
    }
    check(all.all { it.changes.size == 1 && it.pauses.isEmpty() && it.room.permitted })
    check(trials.all { it.installs == 1 })
    check(early.snapshots.first().let { !it.permit && !it.fromBase && it.audio.isEmpty() && it.security.level == SecurityLevel.Pending })
    check(early.starts[1] - early.starts[0] >= 900)
    val damaged = gap.snapshots.first()
    check(damaged.permit && damaged.fromBase && damaged.audio.size == 1 && damaged.security.done == 1 &&
        damaged.security.level == SecurityLevel.Pending)
    check(gap.starts[2] - gap.starts[1] >= 900 && gap.snapshots.any { it.permit && it.audio.isEmpty() })
    check(control.snapshots.first().let { it.permit && it.fromBase && it.audio.size == 2 && it.security.done == 3 })
    check(listOf(a, b).all { it.room.memberAudio[c.room.place.entry] == RoomAudioStatus(false, true) })
    for (m in all) m.probe.trial = null
    c.room.localAudio = { RoomAudioStatus(false, false) }
    c.room.audioChanged()
    awaitState { listOf(a, b).all { it.room.memberAudio[c.room.place.entry] == RoomAudioStatus(false, false) } }
    println("PASS scheduled faults: early 409, corrupt initial row, 429 cancels quick requests, proof expiry and real listening change")
}

private suspend fun progress(members: List<Member>, done: Int) {
    awaitState { members.all { it.room.security.total == 3 && it.room.security.done == done } }
    val level = if (done == 3) SecurityLevel.Verified else SecurityLevel.Limited
    check(members.all { it.room.security.level == level && it.room.permitted })
    println("PASS all three Android projections $done/3 while muted and not listening")
}

private suspend fun exerciseSas(
    all: List<Member>, acrossAddition: Member.Comparison, sas: SasProbe, probe: AdditionProbe,
    clock: () -> Long, first: Gateway, ownerLogin: Login, ownerPins: Pins,
) = coroutineScope {
    val (a, b, c) = all
    val owner = a.device
    val other = b.device
    // Keep this comparison from the original pair through the failed
    // addition and the eventual three-party switch. Never trust a third caller.
    val busy = runCatching {
        DevicePairing.openFriend(c.session, c.room, checkNotNull(c.room.verification(a.room.place.entry)), clock)
    }.exceptionOrNull()
    check(busy is ChirpException && busy !is CrossedInvitation && busy.status == 409 && busy.code == "SAS_PEER_BUSY")
    val original = a.room.active
    val initialWrites = sas.puts
    sas.tag = { it + ("wire" to ByteArray(0)) }
    acrossAddition.use { it.rejectLeft("SAS_TAG_INVALID") }
    sas.tag = null
    check(a.session.snapshot().friends.entries.isEmpty() && sas.puts == initialWrites)
    check(a.room.security.mine.single { it.second == b.room.place.entry }.status == PairStatus.CheckDevice)
    sas.write = { throw ChirpException("BUSY", 503) }
    a.compare(b).use { it.rejectLeft("BUSY") }
    sas.write = null
    awaitState { b.room.security.mine.single { it.second == a.room.place.entry }.status == PairStatus.WaitingForPeer }
    check(a.session.snapshot().friends.known(other.ref) == null && b.session.snapshot().friends.known(owner.ref) != null)
    progress(all, 0)
    check(all.all { it.changes.isEmpty() && it.room.permitted && it.room.active == original })
    checkVoice(a.room, b.room)
    println("PASS comparison across third caller and new round, peer busy, empty first tag and one-sided save remain 0/3")

    val beforePut = sas.puts
    sas.write = { probe.post("/sync/put", it); throw java.io.IOException("lost test receipt") }
    a.verifyWith(b)
    sas.write = null
    check(sas.puts == beforePut + 1 && a.room.active == original)
    progress(all, 1)
    check(a.session.snapshot().friends.known(other.ref) != null)
    check(b.session.snapshot().friends.known(owner.ref) != null)
    friendUpdateFailure(first, owner, ownerLogin, ownerPins, checkNotNull(a.session.snapshot().friends.known(other.ref)))
    val saved = a.session.snapshot().friends
    val unchanged = a.localRow()
    val faults = listOf<(Fields) -> Fields>(
        { it - "wire" }, { it + ("wire" to ByteArray(0)) }, { it + ("wire" to ByteArray(47)) },
        { it + ("wire" to it.bin("wire").copyOf().also { tag -> tag[0]++ }) },
    )
    for (fault in faults) {
        sas.tag = fault
        a.compare(b).use { it.rejectLeft("SAS_TAG_INVALID") }
        sas.tag = null
        check(a.session.snapshot().friends == saved && a.localRow().revision == unchanged.revision)
        checkVoice(a.room, b.room)
    }
    val sent = sas.tags
    a.compare(b).use {
        val watch = async { rejects("VERIFICATION_ENDED") { it.responder.watch() } }
        delay(60)
        check(!it.initiator.rejectFriend(randomBytes().hex(), it.code))
        check(it.initiator.rejectFriend(it.initiator.session, it.code))
        rejects("VERIFICATION_ENDED") { it.initiator.confirmFriend(it.code, "obsolete") }
        it.initiator.cancel()
        withTimeout(3000) { watch.await() }
    }
    check(sas.tags == sent && a.session.snapshot().friends == saved && a.room.active == original)
    progress(all, 1)
    println("PASS lost receipt read back once, missing/empty/short/modified tags and cancelled recheck preserve trust")
}

private suspend fun reentryDuringSave(all: List<Member>, sas: SasProbe, relay: Gateway) = coroutineScope {
    val (a, b, c) = all
    val original = c.room.place.entry
    val target = checkNotNull(a.room.verification(original))
    val submitted = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val writes = sas.puts
    a.compare(c).use { exchange ->
        sas.write = {
            relay.post("/sync/put", it)
            submitted.complete(Unit)
            release.await()
            throw java.io.IOException("receipt lost after departure")
        }
        val saving = async {
            rejects("VERIFICATION_ENDED") { exchange.initiator.confirmFriend(exchange.code, "Cloud bank") }
        }
        try {
            exchange.responder.confirmFriend(exchange.code, exchange.rightNote)
            withTimeout(5000) { submitted.await() }
            check(c.room.withdraw() == ReleasedPlace.admission)
            awaitState { a.room.verificationState(target) == VerificationState.Ended }
        } finally { release.complete(Unit) }
        saving.await()
        sas.write = null
        check(sas.puts == writes + 1 && a.session.snapshot().friends.known(c.device.ref)?.label == "Cloud bank")
        awaitState { a.room.permitted && b.room.permitted && a.room.activeMembers.size == 2 && a.room.security.allMine }
        c.join()
        awaitState { all.all { it.room.permitted && it.room.activeMembers.size == 3 && it.room.security.allMine } }
        progress(all, 3)
        check(c.room.place.entry != original && a.room.verificationState(target) == VerificationState.Ended)
        check(a.changes.size == 1 && b.changes.size == 1 && c.changes.isEmpty())
        rejects("VERIFICATION_ENDED") { exchange.initiator.confirmFriend(exchange.code, "old entry") }
        check(sas.puts == writes + 1)
    }
    println("PASS receipt lost during leave, durable result re-read without retry, no confirmation to re-entry or new grade")
}

private suspend fun addFourth(
    http: ChirpHttp, admin: Administration, password: ByteArray, clock: () -> Long, all: List<Member>,
) = coroutineScope {
    val first = all.first().api
    val events = all.map { it.changes.size }
    http.connect(first.site, first.generation).use { api ->
        Enrollment.register(api.core, "Drizzle", password).use { setup ->
            setup.readBack(api.core, checkNotNull(setup.backup), password)
            val device = setup.device
            val receipt = api.application(device, true)
            admin.confirm(admin.prepare(AdminAction.Decision(receipt, true)))
            val login = api.login(device, clockCheck = {})
            device.application = null
            val pins = Pins(MemoryRecords()).also { it.remember(api.site, api.generation) }
            try {
                Member(api, device, login, pins, this, clock).use { d ->
                    d.start()
                    all.forEach { it.session.refreshTrust() }
                    d.join()
                    awaitState { (all + d).all { it.room.permitted && it.room.security.total == 6 &&
                        it.room.security.done == 2 && it.room.security.level == SecurityLevel.Limited } }
                    check(d.changes.isEmpty())
                    check(d.room.withdraw() == ReleasedPlace.admission)
                }
            } finally { login.continuity.fill(0) }
        }
    }
    progress(all, 2)
    check(all.map { it.changes.size } == events)
    println("PASS a fourth stranger joins and leaves a limited room with no new grade event")
}

internal suspend fun multiParty(
    http: ChirpHttp, admin: Administration, password: ByteArray, clock: () -> Long,
    first: Gateway, owner: LocalDevice, ownerLogin: Login, ownerPins: Pins,
    second: Gateway, other: LocalDevice, otherLogin: Login, otherPins: Pins, records: Memory,
) = coroutineScope {
    val site = first.site
    http.connect(site, first.generation).use { third ->
        Enrollment.register(third.core, "Cirrus", password).use { enrollment ->
            enrollment.readBack(third.core, checkNotNull(enrollment.backup), password)
            val device = enrollment.device
            val receipt = third.application(device, true)
            admin.confirm(admin.prepare(AdminAction.Decision(receipt, true)))
            val login = third.login(device, clockCheck = {})
            device.application = null
            val pins = Pins(MemoryRecords()).also { it.remember(site, third.generation) }
            val probe = AdditionProbe(first)
            val sas = SasProbe(probe)
            val a = Member(sas, owner, ownerLogin, ownerPins, this, clock)
            val b = Member(second, other, otherLogin, otherPins, this, clock)
            val c = Member(third, device, login, pins, this, clock)
            val all = listOf(a, b, c)
            try {
                all.forEach { it.start() }
                a.join()
                awaitState { a.room.permitted }
                b.join()
                awaitState { a.room.permitted && b.room.permitted && a.room.active == b.room.active && a.room.activeMembers.size == 2 }
                val pair = checkNotNull(a.room.audience)
                check(all.all { it.session.snapshot().friends.entries.isEmpty() })
                check(a.session.snapshot().friends.version == 1L && b.session.snapshot().friends.version == 1L)
                val previous = a.room.active
                probe.pairs.clear()
                val gate = AdmissionGate(c.api)
                c.join(gate)
                awaitState { c.room.requests.isNotEmpty() && a.room.requests.isNotEmpty() && b.room.requests.isNotEmpty() }
                val abandoned = c.room.place
                check(a.room.verification(abandoned.entry) == null && c.room.verification(a.room.place.entry) == null)
                check(c.room.withdraw() == ReleasedPlace.reservation)
                awaitState { a.room.requests.isEmpty() && b.room.requests.isEmpty() }
                check(a.room.audience == pair && b.room.audience == pair)
                c.join(gate)
                check(c.room.place != abandoned)
                awaitState { c.room.requests.isNotEmpty() && a.room.requests.isNotEmpty() && b.room.requests.isNotEmpty() }
                check(a.room.permitted && b.room.permitted && !c.room.permitted)
                check(c.room.verification(a.room.place.entry) == null)
                a.room.send(pair, "existing participants".utf8())
                awaitState { b.inbox.size == 1 }
                check(c.inbox.isEmpty())
                println("PASS unverified re-entry, reservation withdrawal and waiting isolation")
                val acrossAddition = a.compare(b)
                val fault = PinFault()
                records.fault = fault
                gate.proceed()
                withTimeout(10_000) { fault.blocked.await() }
                val oldLease = checkNotNull(a.room.lease)
                try {
                    // A real /sync/put has succeeded, but the authenticated floor
                    // isn't on disk yet. Wait out the entire original permit.
                    delay(3200)
                    check(clock() > oldLease && a.room.permitted && b.room.permitted && !c.room.permitted)
                    check(a.room.active == previous && a.room.audience == pair && a.room.lease!! > oldLease)
                    checkVoice(a.room, b.room)
                    checkVoice(b.room, a.room)
                    a.room.send(pair, "pin still pending".utf8())
                    awaitState { b.inbox.size == 2 }
                    check(c.inbox.isEmpty())
                    VoicePath(a.room, b.room).use { voice ->
                        val early = checkNotNull(voice.seal())
                        val late = checkNotNull(voice.seal())
                        fault.release.complete(Unit)
                        awaitState { b.room.active != previous && b.room.active != null }
                        check(voice.receive(early))
                        delay(1100)
                        voice.retired(late)
                    }
                    println("PASS only original receivers retain old audio for at most one second")
                } finally { fault.release.complete(Unit) }
                awaitState { all.all { it.room.permitted && it.room.active == a.room.active && it.room.activeMembers.size == 3 } }
                val failed = probe.aborted.single()
                check(failed !in probe.published && failed !in probe.ready && probe.retried)
                check(probe.pairs.isNotEmpty() && probe.pairs.all { it == c.room.place.entry })
                check(all.all { it.session.snapshot().friends.entries.isEmpty() })
                check(c.session.snapshot().friends.version == 1L)
                for (p in all) {
                    val authors = checkNotNull(p.room.roster()).authors
                    check(authors.count { it.identity == RoomIdentity.Unverified } == 2)
                    for (otherPeer in all - p) {
                        val member = p.room.activeMembers.single { it.entry == otherPeer.room.place.entry }
                        check(p.session.trust().pinned(member)?.ref == otherPeer.device.ref)
                        checkVoice(p.room, otherPeer.room)
                    }
                }
                println("PASS disk failure before publish/ready, independent renewals, fresh retry, identical ready and six voice directions")
                val trio = checkNotNull(a.room.audience)
                check(trio != pair && all.all { it.room.audience == trio })
                rejects("RECIPIENTS_CHANGED") { b.room.send(pair, "stale".utf8()) }
                c.room.send(trio, "third".utf8())
                awaitState { a.inbox.size == 1 && b.inbox.size == 3 }
                check(a.inbox.last() == device.id to "third" && a.inbox.last() == b.inbox.last())
                for (sender in listOf(a, b)) {
                    sender.room.send(trio, sender.device.id.take(6).utf8())
                    awaitState { (all - sender).all { it.inbox.lastOrNull()?.first == sender.device.id } }
                }
                check(c.inbox.size == 2)
                groupFile(a.room, listOf(b.room, c.room), trio)
                groupFile(c.room, listOf(a.room, b.room), trio)
                check(all.all { it.session.snapshot().friends.entries.isEmpty() })
                println("PASS three strangers exchange text and authenticated file contents before any SAS")
                progress(all, 0)
                check(all.all { it.changes.isEmpty() })
                exerciseSas(all, acrossAddition, sas, probe, clock, first, ownerLogin, ownerPins)
                a.verifyWith(c)
                progress(all, 2)
                check(a.room.security.allMine && a.room.security.othersIncomplete == 1)
                check(!b.room.security.allMine && !c.room.security.allMine && all.all { it.changes.isEmpty() })
                check(b.session.snapshot().friends.known(device.ref) == null && c.session.snapshot().friends.known(other.ref) == null)
                val rotating = System.getenv("CHIRP_TEST_ROTATION") == "1"
                val before = a.room.active
                if (rotating) {
                    // Let a real 20 second watch return wait, then cancel and
                    // immediately open another exchange on the same login.
                    a.compare(b).use {
                        val waits = sas.waits
                        val watch = async { rejects("VERIFICATION_ENDED") { it.initiator.watch() } }
                        withTimeout(25_000) { while (sas.waits == waits) delay(25) }
                        it.responder.cancel()
                        withTimeout(3000) { watch.await() }
                    }
                    println("PASS real long poll wait, renewed watch ends on 403")
                    // The server opens verification only at the scheduled switch.
                    // Wait for all three sealed rows, then save the last pair near t=55.
                    withTimeout(65_000) {
                        while (true) {
                            val sample = a.room.keySchedule(true)?.sample
                            if (sample?.kind == RoundKind.rotate && sample.ready == 3 && !sample.verifying &&
                                sample.target - clock() <= 5000) break
                            delay(30)
                        }
                    }
                }
                b.verifyWith(c)
                progress(all, 3)
                awaitState { all.all { it.changes.size == 1 } }
                check(all.all { it.changes.single().to == SecurityLevel.Verified && it.pauses.isEmpty() })
                if (rotating) {
                    check(all.all { it.room.active == before })
                    for (member in all) {
                        check(member.room.memberAudio.size == 2 && member.room.memberAudio.values.all { it.code == 1 })
                        member.probe.trial = RotationTrial(member.room, RotationTrial.Fault.None, clock)
                    }
                    a.compare(b).use { pending ->
                        awaitState { all.all { it.room.active != before && it.room.permitted && it.room.active == a.room.active } }
                        pending.complete()
                    }
                    progress(all, 3)
                    awaitState { all.all { checkNotNull(it.probe.trial).starts.size >= 5 } }
                    for (member in all) {
                        val next = member.snapshots.filter { it.first == member.room.active }.map { it.second }
                        check(next.isNotEmpty() && next.all { it.level == SecurityLevel.Verified && !it.rosterChanged && it.done == 3 })
                        checkNotNull(member.probe.trial).verifyContinuous(SecurityLevel.Verified,
                            (all - member).associate { it.room.place.entry to RoomAudioStatus(false, false) })
                        check(member.changes.size == 1 && member.pauses.isEmpty())
                    }
                    println("PASS scheduled trio late SAS, perpetual mute and listening off, first permit 3/3 without pending")
                    rotationFaults(all, clock)
                }
                check(all.all { it.room.permitted && it.room.audience == trio })
                println("PASS subsequent room SAS and encrypted trust sync")
                val index = a.room.activeMembers.filter { it.entry != a.room.place.entry }.indexOfFirst { it.entry == b.room.place.entry }
                for (damage in listOf(true, false)) {
                    val gap = ReportGap(index, damage)
                    probe.gap = gap
                    try {
                        withTimeout(4000) { gap.blocked.await() }
                        val deadline = a.room.lease
                        // Different echoes give B and C independent deadlines. Wait for
                        // the withheld direction in the callback, never poll the live getter.
                        awaitState {
                            a.snapshots.last().second.mine.any {
                                it.second == b.room.place.entry && it.status == PairStatus.Pending
                            }
                        }
                        val view = a.snapshots.last().second
                        check(!view.rosterChanged && !view.allMine && a.changes.size == 1 && a.pauses.isEmpty())
                        check(view.level == SecurityLevel.Pending)
                        check(a.room.permitted && a.room.lease == deadline)
                        checkVoice(a.room, b.room)
                    } finally {
                        probe.gap = null
                        gap.resume.complete(Unit)
                    }
                    awaitState { a.room.security.level == SecurityLevel.Verified }
                    check(a.changes.size == 1 && a.pauses.isEmpty())
                }
                println("PASS bad tag and missing box expire while renewal stalls, live audio and silent recovery")
                reentryDuringSave(all, sas, probe)
                val prior = a.room.active
                val added = b.session.snapshot().friends.known(device.ref) ?: error("missing friend")
                val verified = b.localRow()
                b.session.edit(added, "private note")
                check(b.session.snapshot().friends.known(device.ref)?.label == "private note")
                check(b.localRow() == verified && b.changes.size == 1)
                b.session.edit(added.copy(label = "private note"), null)
                check(b.session.snapshot().friends.known(device.ref) == null)
                check(b.room.security.level == SecurityLevel.Limited && b.pauses.size == 1 &&
                    b.room.security.mine.single { it.second == c.room.place.entry }.status == PairStatus.CheckDevice)
                check(b.localRow().revision == verified.revision + 1uL)
                progress(all, 2)
                awaitState { a.changes.size == 2 && b.changes.size == 2 && c.changes.size == 1 }
                check(all.all { it.room.active == prior && it.pauses.single() == it.changes.last() })
                check(c.room.security.mine.single { it.second == b.room.place.entry }.status == PairStatus.WaitingForPeer)
                println("PASS private rename preserves native revision, local removal immediately downgrades without rekey")
                addFourth(http, admin, password, clock, all)
                val round = a.room.active
                val beforeRebuild = a.compare(b)
                val kickEntry = c.room.place.entry
                val kick = admin.prepare(AdminAction.Kick("friends", kickEntry))
                check(c.room.permitted)
                c.kicked = true
                var saving: Deferred<Unit>? = null
                VoicePath(a.room, b.room).use { voice ->
                    voice.checkAudio()
                    val stale = checkNotNull(voice.seal())
                    val barrier = CompletableDeferred<Unit>()
                    probe.rebuild = barrier
                    try {
                        admin.confirm(kick)
                        awaitState { a.room.active == null && b.room.active == null }
                        check(!a.room.permitted && !b.room.permitted && a.room.audience == null)
                        voice.retired(stale)
                        val sentBefore = sas.tags
                        saving = async { beforeRebuild.complete() }
                        delay(150)
                        check(sas.tags == sentBefore && !checkNotNull(saving).isCompleted)
                    } finally { barrier.complete(Unit) }
                }
                awaitState { c.room.stopped && a.room.permitted && b.room.permitted &&
                    a.room.active != round && a.room.active == b.room.active && a.room.activeMembers.size == 2 }
                beforeRebuild.use { withTimeout(5000) { checkNotNull(saving).await() } }
                check(a.room.audience == pair && b.room.audience == pair && !c.room.permitted)
                println("PASS no tag during rebuild, same pair resumes on the confirmed roster")
                awaitState { a.room.security.allMine && b.room.security.allMine }
                awaitState { a.changes.size == 3 && b.changes.size == 3 }
                rejects("RECIPIENTS_CHANGED") { a.room.send(trio, "after removal".utf8()) }
                b.room.send(pair, "new keys".utf8())
                awaitState { a.inbox.last() == other.id to "new keys" }
                check(c.inbox.size == 2)
                checkVoice(a.room, b.room)
                println("PASS three-member encrypted chat, exact-entry kick, fresh two-member round and stale audience refusal")
                c.kicked = false
                val output = object : CueOutput {
                    override var played = 0
                    override val routed = true
                    override fun failure(): CueResult? = null
                    override fun write(pcm: ShortArray, offset: Int, count: Int): Int {
                        check(offset == played)
                        played += count
                        return count
                    }
                }
                val synthetic = CuePlayer { _, deadline, started ->
                    delay(90)
                    streamCue(shortArrayOf(0, 2000), output, clock, deadline, started)
                }
                val timing = warningTrial(a.room, b.room, clock, synthetic, { true }) {
                    c.join()
                    awaitState { all.all { it.room.permitted && it.room.active == a.room.active && it.room.activeMembers.size == 3 } }
                }
                check(output.played == 2)
                println("PASS ordered downgrade with simulated PCM output and JNI sender $timing ms")
                check(c.room.place.entry != kickEntry && b.session.snapshot().friends.known(device.ref) == null)
                progress(all, 2)
                awaitState { a.changes.size == 4 && b.changes.size == 4 }
                check(c.changes.isEmpty() && a.room.security.allMine &&
                    c.room.security.mine.single { it.second == b.room.place.entry }.status == PairStatus.WaitingForPeer)
                val interrupted = b.compare(c)
                val revoke = admin.prepare(AdminAction.Member(admin.read().devices.single { it.id == device.id },
                    AdminAction.Member.Operation.BanDevice))
                val removedRound = a.room.active
                val ordered = CompletableDeferred<Unit>()
                probe.dropping = ordered
                c.kicked = true
                try {
                    admin.confirm(revoke)
                    a.session.refreshTrust()
                    check(device.id !in a.session.snapshot().allowed && a.room.active == null && !a.room.permitted)
                } finally { ordered.complete(Unit) }
                awaitState { c.room.stopped && a.room.permitted && b.room.permitted && a.room.active != removedRound &&
                    a.room.active == b.room.active && a.room.audience == pair }
                interrupted.use {
                    check(b.room.verificationState(checkNotNull(it.initiator.target)) == VerificationState.Ended)
                    val error = runCatching { it.initiator.confirmFriend(it.code, "revoked") }.exceptionOrNull()
                    check(error is ChirpException && b.session.snapshot().friends.known(device.ref) == null)
                }
                checkVoice(b.room, a.room)
                awaitState { a.changes.size == 5 && b.changes.size == 5 }
                for (p in listOf(a, b)) {
                    check(p.changes.map { it.to } == listOf(SecurityLevel.Verified, SecurityLevel.Limited, SecurityLevel.Verified,
                        SecurityLevel.Limited, SecurityLevel.Verified))
                    check(p.pauses == listOf(p.changes[1], p.changes[3]) && p.changes.last().scope == p.room.security.scope)
                }
                println("PASS ordered changes across re-entry, local removal and rebuild, no replay to the new member")
                println("PASS verified re-entry, signed device denial before ordered removal and a fresh surviving pair")
                check(b.room.withdraw() == ReleasedPlace.admission)
                awaitState { a.room.activeMembers.size == 1 && a.room.permitted }
                check(a.room.security.level == SecurityLevel.Solo && a.changes.size == 5)
                check(a.room.withdraw() == ReleasedPlace.admission)
                check(a.room.security == RoomSecurity.Connecting)
                device.ref
            } finally {
                all.forEach { it.close() }
                login.continuity.fill(0)
            }
        }
    }
}
