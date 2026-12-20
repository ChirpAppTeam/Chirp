package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** TestWindowsProtocolProcesses accepts a private CA, creates a TempDir vault
 * and drives the shipping Windows room actor without an SFU. No user profile. */
internal suspend fun windowsSas(
    command: List<String>, certificate: ByteArray, session: ActiveAccount, admin: Administration, clock: () -> Long,
    rotation: Boolean,
) = coroutineScope {
    val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val messages = Channel<String>(Channel.UNLIMITED)
    launch(Dispatchers.IO) {
        try { process.inputStream.bufferedReader().useLines { lines -> lines.forEach { messages.trySend(it) } } }
        finally { messages.close() }
    }
    val output = process.outputStream.bufferedWriter()
    fun send(line: String) { output.write(line); output.newLine(); output.flush() }
    suspend fun next() = withTimeout(20_000) { messages.receive() }
    suspend fun until(check: () -> Boolean) = withTimeout(15_000) { while (!check()) delay(25) }
    val api = session.api
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    try {
        send(certificate.hex())
        send(api.site.connectionCode())
        val (request, hash) = next().split(' ')
        val registration = admin.read().requests.single { it.id == request && it.fingerprint == hash }
        admin.confirm(admin.prepare(AdminAction.Decision(registration, true)))
        session.refreshTrust()
        session.refreshProfiles()
        val monitor = session.monitor(this) { throw it }
        val place = api.reserve(api.preflight("friends", ""))
        val probe = RotationProbe(api)
        GroupSession(probe, place, session.local, session.trust(), clock, this, dispatcher).use { room ->
            val content = EndpointExchange(room, first = true)
            session.trustChanged = room::updateTrust
            room.failed = { throw it }
            room.start()
            until { room.permitted }
            send("approved")
            until { room.permitted && room.activeMembers.size == 2 }
            val entry = room.activeMembers.single { it.entry != place.entry }.entry
            val target = checkNotNull(room.verification(entry))
            var round = checkNotNull(room.active)
            suspend fun rotate(verified: Boolean) {
                val base = checkNotNull(room.active)
                val number = checkNotNull(room.keySchedule(true)).sample.number
                val audience = room.audience
                val level = if (verified) SecurityLevel.Verified else SecurityLevel.Limited
                val local = RoomAudioStatus(verified, !verified)
                val remote = RoomAudioStatus(!verified, !verified)
                room.localAudio = { local.takeIf { room.permitted } }
                room.audioChanged()
                send("rotate")
                until { room.memberAudio[entry] == remote && room.security.level == level }
                val trial = RotationTrial(room, RotationTrial.Fault.None, clock)
                val evidence = RotationEvidence(room, clock)
                probe.trial = trial
                var cut = 0L
                val views = mutableListOf<Pair<Long, Boolean>>()
                room.afterRotationInstall = { trial.installs++; cut = clock() }
                room.changed = {
                    trial.observe()
                    if (room.active != base) evidence.observe(cut)
                    views.add(clock() to (room.permitted && room.memberAudio[entry] == remote &&
                        room.localAudio() == local && room.security.level == level && room.security.total == 1 &&
                        room.security.done == (if (verified) 1 else 0) && room.audience == audience))
                }
                withTimeout(75_000) {
                    while (cut == 0L || clock() < cut + 5200) delay(30)
                }
                val window = views.filter { it.first in cut - 5000..cut + 5000 }
                check(window.any { it.first < cut } && window.any { it.first >= cut } && window.all { it.second })
                trial.verifyContinuous(level, mapOf(entry to remote))
                evidence.verify()
                val sample = checkNotNull(room.keySchedule(true)).sample
                check(sample.reason == "scheduled_rotation" && sample.number == number + 1 && sample.members == 2)
                check(room.active != base && room.verification(entry) == target && next() == room.active)
                println("PASS mixed protocol only Android level=$level views=${window.size} local=${local.code} remote=${remote.code} " +
                    "lease_ms=${evidence.grant} proof_ms=${evidence.proof} echo_ms=${evidence.echo}")
                room.changed = {}
                room.afterRotationInstall = {}
                probe.trial = null
            }
            check(room.platform(target) == "windows")
            content.exchange(java.io.File(System.getProperty("java.io.tmpdir")))
            check(next() == "exchanged")
            check(session.snapshot().friends.known(target.peer) == null && room.active == round)
            println("PASS Android and Windows exchanged text and multi-record files both ways before SAS")
            if (rotation) rotate(false)
            round = checkNotNull(room.active)
            for (open in listOf(true, false)) {
                val exchange = if (open) {
                    DevicePairing.openFriend(session, room, target, clock).also { send(it.session) }
                } else {
                    send("open")
                    val id = next()
                    until { session.snapshot().lobby.incoming(target)?.id == id }
                    val offer = checkNotNull(session.snapshot().lobby.incoming(target))
                    DevicePairing.joinFriend(session, room, target, offer, clock)
                }
                exchange.use {
                    val digits = it.compare()
                    check(it.peer == target.peer && digits == next())
                    send("match")
                    it.confirmFriend(digits, "Fjord")
                    check(session.snapshot().friends.known(target.peer) == Friend(target.peer, "Fjord", "windows"))
                    check(next() == "verified")
                    until { room.security.allMine && room.security.level == SecurityLevel.Verified }
                    check(room.permitted && room.active == round && room.verification(entry) == target)
                    if (open) {
                        session.edit(checkNotNull(session.snapshot().friends.known(target.peer)), null)
                        until { room.security.level == SecurityLevel.Limited }
                    }
                }
            }
            if (rotation) rotate(true)
            send("leave")
            check(next() == "done")
            until { room.permitted && room.activeMembers.size == 1 }
            room.withdraw()
            println("PASS Android opens, Windows saves, Android removes locally, Windows opens, both restore in the same room")
        }
        monitor.cancelAndJoin()
    } finally {
        output.close()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
    }
}

/** Reuse a live, previously unverified pair. Polling never owns the media scope. */
internal suspend fun exerciseInvitations(
    owner: ActiveAccount, a: GroupSession, peer: ActiveAccount, b: GroupSession, clock: () -> Long,
) = coroutineScope {
    val to = checkNotNull(a.verification(b.place.entry))
    val from = checkNotNull(b.verification(a.place.entry))
    check(from.incoming == to.outgoing)
    val initial = a.active
    check(a.verificationState(to.copy(login = VerificationLogin())) == VerificationState.Ended)
    check(a.verificationState(to.copy(peerEntry = randomBytes().hex())) == VerificationState.Ended)
    check(a.verificationState(to.copy(peer = to.peer.copy(root = to.local.root))) == VerificationState.Ended)
    check(a.verificationState(to.copy(local = to.local.copy(fingerprint = to.peer.fingerprint))) == VerificationState.Ended)
    var now = clock()
    DevicePairing.openFriend(owner, a, to) { now }.use { opened ->
        check(opened.deadline == now + FRIEND_LIFETIME_MS)
        now = opened.deadline
        rejects("VERIFICATION_ENDED") { opened.compare() }
        opened.cancel()
    }
    DevicePairing.openFriend(owner, a, to, clock).use { opened ->
        val polling = async { rejects("VERIFICATION_ENDED") { opened.compare() } }
        val reverse = try {
            DevicePairing.openFriend(peer, b, from, clock)
            error("Crossed invitation was joined silently")
        } catch (crossed: CrossedInvitation) { crossed.offer }
        check(reverse.id == opened.session && reverse == peer.snapshot().lobby.incoming(from))
        rejects("VERIFICATION_BUSY") { DevicePairing.openFriend(owner, a, to, clock) }
        // A genuine second request on the occupied relay gets a definitive 429.
        val busy = runCatching { owner.api.post("/sas/open", to.openBody()) }.exceptionOrNull()
        check(busy is ChirpException && busy.status == 429 && busy.code == "BUSY")
        rejects("VERIFICATION_ENDED") {
            DevicePairing.joinFriend(peer, b, from, reverse.copy(id = randomBytes().hex()), clock)
        }
        peer.refreshLobby()
        check(peer.snapshot().lobby.incoming(from) == reverse) // Later has no relay side effect.
        DevicePairing.decline(peer, b, from, reverse)
        withTimeout(3000) { polling.await() }
    }
    repeat(2) {
        DevicePairing.openFriend(owner, a, to, clock).use { opened ->
            val invite = checkNotNull(peer.findInvitation(from))
            val firstSeen = clock()
            delay(80)
            DevicePairing.joinFriend(peer, b, from, invite, clock).use { joined ->
                check(joined.deadline <= firstSeen + FRIEND_LIFETIME_MS && joined.session == opened.session)
                val initiator = async { opened.compare() }
                val code = joined.compare()
                check(initiator.await() == code)
                val watched = async { rejects("VERIFICATION_ENDED") { opened.watch() } }
                delay(75)
                joined.cancel()
                withTimeout(3000) { watched.await() }
            }
        }
    }
    check(owner.snapshot().friends.entries.isEmpty() && peer.snapshot().friends.entries.isEmpty())
    check(a.active == initial && b.active == initial && a.permitted && b.permitted)
    println("PASS exact crossed invitation, stale id, 429 BUSY, decline, watch cancellation and immediate retries")
}

/** Mutations are applied only to a received tag or to a test account's write receipt. */
internal class SasProbe(private val api: Gateway) : Gateway by api {
    var tag: ((Fields) -> Fields)? = null
    var write: (suspend (Fields) -> Any?)? = null
    var tags = 0
    var puts = 0
    var waits = 0
    override suspend fun post(path: String, body: Fields): Any? {
        if (path == "/sas/send" && body["kind"] == "tag") {
            check(body.bin("wire").size == 48)
            tags++
        }
        if (path == "/sync/put") {
            puts++
            write?.let { return it(body) }
        }
        val row = api.post(path, body)
        if (path == "/sas/next") {
            val packet = row.obj()
            if (packet["kind"] == "wait") waits++
            if (packet["kind"] == "tag") tag?.let { return it(packet) }
        }
        return row
    }
}
