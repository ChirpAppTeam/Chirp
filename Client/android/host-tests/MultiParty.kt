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
    val session = ActiveAccount(api, device, login, pins, clock) { account, id ->
        group?.deny { it.account == account && (id == null || it.device == id) }
    }
    private var monitor: Job? = null
    val inbox = mutableListOf<Pair<String, String>>()
    var kicked = false

    suspend fun start() {
        session.load()
        session.trustChanged = { group?.updateTrust(it) }
        monitor = session.monitor(scope) { throw it }
    }

    suspend fun join() {
        check(group == null || room.stopped)
        val place = api.reserve(api.preflight("friends", ""))
        group = GroupSession(api, place, device, session.trust(), clock, scope,
            scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        room.failed = { if (!kicked) throw it }
        room.received = { sender, file, bytes ->
            check(!file)
            inbox.add(sender.device to bytes.textUtf8())
        }
        room.start()
    }

    suspend fun verifyWith(peer: Member) = coroutineScope {
        val to = room.targets.single { it.peer == peer.device.ref }
        val from = peer.room.targets.single { it.peer == device.ref }
        DevicePairing.friend(api, device, to.target, session.authority, clock).use { initiator ->
            val invitation = peer.api.lobby(peer.device.account).invitations.single { it.id == initiator.session }
            DevicePairing.friend(peer.api, peer.device, PeerTarget.from(invitation), peer.session.authority, clock).use { responder ->
                val offered = async { initiator.compare() }
                val code = responder.compare()
                check(code == offered.await())
                val wait = launch { initiator.watch() }
                delay(60)
                wait.cancelAndJoin()
                val proof = async {
                    initiator.confirm(code, { room.requireSave(to, initiator.session) }, { error("issuer") }, {})
                }
                val other = responder.confirm(code, { peer.room.requireSave(from, responder.session) }, { error("issuer") }, {})
                check((proof.await() as SasResult.Trusted).peer == peer.device.ref)
                check((other as SasResult.Trusted).peer == device.ref)
                session.save(to.peer, peer.session.snapshot().me.name) { check(to in room.targets) }
                room.saved(to, initiator.session)
                peer.session.save(from.peer, session.snapshot().me.name) { check(from in peer.room.targets) }
                peer.room.saved(from, responder.session)
            }
        }
    }

    override fun close() {
        monitor?.cancel()
        group?.close()
        session.retire(retainDevice = true)
    }
}

internal suspend fun multiParty(
    http: ChirpHttp, admin: Administration, password: ByteArray, clock: () -> Long,
    first: Gateway, owner: LocalDevice, ownerLogin: Login, ownerPins: Pins,
    second: Gateway, other: LocalDevice, otherLogin: Login, otherPins: Pins,
) = coroutineScope {
    suspend fun awaitState(block: () -> Boolean) = withTimeout(15_000) {
        while (!block()) delay(25)
    }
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
            val a = Member(first, owner, ownerLogin, ownerPins, this, clock)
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
                check(a.room.targets.isEmpty() && b.room.targets.isEmpty())
                c.join()
                awaitState { c.room.targets.size == 2 && a.room.targets.size == 1 && b.room.targets.size == 1 }
                val abandoned = c.room.place
                check(c.room.withdraw() == ReleasedPlace.reservation)
                awaitState { a.room.targets.isEmpty() && b.room.targets.isEmpty() }
                check(a.room.audience == pair && b.room.audience == pair)
                c.join()
                check(c.room.place != abandoned)
                awaitState { c.room.targets.size == 2 && a.room.targets.size == 1 && b.room.targets.size == 1 }
                check(a.room.permitted && b.room.permitted && !c.room.permitted)
                a.verifyWith(c)
                awaitState { a.room.targets.isEmpty() && c.room.targets.size == 1 }
                check(a.room.audience == pair && !c.room.permitted)
                a.room.send(pair, "existing participants".utf8())
                awaitState { b.inbox.size == 1 }
                check(c.inbox.isEmpty())
                println("PASS trusted re-entry, reservation withdrawal, one incomplete pair and waiting isolation")
                b.verifyWith(c)
                awaitState { all.all { it.room.permitted && it.room.active == a.room.active && it.room.activeMembers.size == 3 } }
                val trio = checkNotNull(a.room.audience)
                check(trio != pair && all.all { it.room.audience == trio })
                rejects("RECIPIENTS_CHANGED") { b.room.send(pair, "stale".utf8()) }
                c.room.send(trio, "third".utf8())
                awaitState { a.inbox.size == 1 && b.inbox.size == 2 }
                check(a.inbox.last() == device.id to "third" && a.inbox.last() == b.inbox.last())
                val round = a.room.active
                val kick = admin.prepare(AdminAction.Kick("friends", c.room.place.entry))
                check(c.room.permitted)
                c.kicked = true
                admin.confirm(kick)
                awaitState { c.room.stopped && a.room.permitted && b.room.permitted &&
                    a.room.active != round && a.room.active == b.room.active && a.room.activeMembers.size == 2 }
                check(a.room.audience == pair && b.room.audience == pair && !c.room.permitted)
                rejects("RECIPIENTS_CHANGED") { a.room.send(trio, "after removal".utf8()) }
                b.room.send(pair, "new keys".utf8())
                awaitState { a.inbox.size == 2 }
                check(a.inbox.last() == other.id to "new keys" && c.inbox.isEmpty())
                println("PASS three-member encrypted chat, exact-entry kick, fresh two-member round and stale audience refusal")
                check(b.room.withdraw() == ReleasedPlace.admission)
                awaitState { a.room.activeMembers.size == 1 && a.room.permitted }
                check(a.room.withdraw() == ReleasedPlace.admission)
                val added = b.session.snapshot().friends.known(device.ref) ?: error("missing friend")
                b.session.edit(added, "private note")
                check(b.session.snapshot().friends.known(device.ref)?.label == "private note")
                b.session.edit(added.copy(label = "private note"), null)
                check(b.session.snapshot().friends.known(device.ref) == null)
                println("PASS private rename and device-scoped removal")
            } finally {
                all.forEach { it.close() }
                login.continuity.fill(0)
            }
        }
    }
}
