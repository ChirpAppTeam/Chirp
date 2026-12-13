package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One admission, one ordered reader. All state is confined to [actor] (Main.immediate on Android).
 * HTTP suspensions and serial MLS preparation never stall the reader, heartbeats or permit renewals.
 * An independent status denial can remove authority, never install it.
 */
internal class GroupSession(
    val api: Gateway, val place: Admission, private val local: LocalDevice, initial: RoomTrust,
    private val elapsed: () -> Long, parent: CoroutineScope,
    private val actor: CoroutineDispatcher = Dispatchers.Main.immediate,
) : Closeable {
    // A rejected initial directory or native context must leave no child job
    // attached to the application's call lifetime.
    private var trust = initial.also { it.requireValid(api.site, local.ref, elapsed()) }
    var core = NativeCore(api.site)
        private set
    private val jobs = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(actor + jobs)
    private val preparation = Dispatchers.Default.limitedParallelism(1)
    private val sending = Mutex()
    private var state: GroupSnapshot? = null
    private val senders = mutableMapOf<String, WaitingReports>()
    private val saving = mutableMapOf<String, String>()
    private val withdrawn = mutableSetOf<String>()
    private val pinned = mutableMapOf<String, Authorized>()
    private val abandoned = mutableSetOf<String>()
    private val decisions = mutableSetOf<String>()
    private val links = mutableMapOf<String, PairLink>()
    private var candidate: Candidate? = null
    private var removal: Set<String>? = null
    private var entered = false
    private var stream: Job? = null
    private var renewal: Job? = null
    private var expiry: Job? = null
    private var permitDenied = false
    private var retiredChatRound: String? = null
    private var confirmation: String? = null
    private var entries = emptyList<String>()
    private var hardDeadline: Long? = null
    private var graceUntil = 0L
    private val reports = mutableMapOf<String, Pair<RoomAudioStatus, Long>>()
    private var sample: Rotation? = null
    private val keyDeadline get() = listOfNotNull(lease, hardDeadline).minOrNull()

    var stopped = false
        private set
    var active: String? = null
        private set
    var lease: Long? = null
        private set
    var retryingRequest: String? = null
        private set
    var awaitingSwitch = false
        private set
    var changed: () -> Unit = {}
    var localAudio: () -> RoomAudioStatus? = { null }
    var failed: (Exception) -> Unit = {}
    var received: (RoomMember, Boolean, ByteArray) -> Unit = { _, _, _ -> }

    val members get() = state?.members.orEmpty()
    val reservations get() = state?.reservations.orEmpty().map { it.entry }.toSet() - withdrawn
    val requests get() = if (removal != null) emptyList() else state?.requests.orEmpty().filter {
        it.id !in withdrawn && it.expires > elapsed()
    }
    val targets: List<RoomVerification> get() {
        val snapshot = state ?: return emptyList()
        if (elapsed() >= trust.until) return emptyList()
        return requests.flatMap { r ->
            r.pairs.filter { it.needsVerification }.mapNotNull {
                val peer = if (r.id == place.entry) it.member else r.applicant
                trust.authorized(peer)?.let { auth ->
                    RoomVerification(snapshot.session, snapshot.revision, place.entry, peer.entry, auth.ref)
                }
            }
        }
    }
    private fun trusts(m: RoomMember): Boolean {
        if (m.entry == place.entry) return m.account == local.account && m.device == local.id
        val peer = trust.trusted(m) ?: return false
        return pinned[m.entry]?.sameCredential(peer) ?: true
    }
    private val matches get() = active != null && state?.active == active && removal == null &&
        entries == members.map { it.entry } && place.entry in entries &&
        members.all { trusts(it) && (it.entry == place.entry || it.entry in pinned) }
    val activeMembers get() = if (matches) members else emptyList()
    val audience get() = if (matches) RoomAudience(api.site.sid, checkNotNull(state).session, members) else null
    private val authorizedRound get() = !stopped && api.isOpen && matches &&
        elapsed() < minOf(hardDeadline ?: 0L, trust.until)
    val permitted get() = authorizedRound && elapsed() < (lease ?: 0L)
    val waitingForPermit get() = active != null && lease == null && !permitDenied
    val canPrepareMic get() = permitted || (waitingForPermit && authorizedRound &&
        (!awaitingSwitch || candidate?.accepting == true))
    val memberAudio get() = if (!permitted) emptyMap() else reports.filterValues { it.second > elapsed() }.mapValues { it.value.first }
    fun keySchedule(allowTransition: Boolean): KeySchedule? {
        val ordered = state ?: return null
        val schedule = sample?.schedule(elapsed(), members.size, ordered.candidate, ordered.kind, ordered.verifyReady,
            permitted && !awaitingSwitch, allowTransition && waitingForPermit && authorizedRound) ?: return null
        return schedule.takeIf { allowTransition || it.mode == ScheduleMode.Confirmed }
    }
    fun author(member: RoomMember): RoomAuthor {
        verify(member in activeMembers, "GROUP_STATE_CHANGED")
        return RoomAuthor(member.account, if (member.entry == place.entry) null else trust.friend(member) ?: invalid("IDENTITY_CHANGED"),
            member.entry)
    }

    // A positive answer from an earlier sync must not combine with the peer's new answer
    // when the current verification has not yet been saved successfully on both devices.
    suspend fun requireSave(target: RoomVerification, exchange: String) {
        verify(target in targets, "GROUP_STATE_CHANGED")
        val sender = senders[target.peerEntry] ?: senders[place.entry] ?: invalid("GROUP_STATE_CHANGED")
        saving[target.peerEntry] = exchange
        updateReports(retry = true)
        checkAddition()
        sender.requireMissing(target.peerEntry)
        verify(target in targets && saving[target.peerEntry] == exchange, "GROUP_STATE_CHANGED")
    }
    fun saved(target: RoomVerification, exchange: String) {
        val peer = (members + state?.reservations.orEmpty()).find { it.entry == target.peerEntry }
        verify(target in targets && saving[target.peerEntry] == exchange && peer != null &&
            trust.friend(peer)?.ref == target.peer, "GROUP_STATE_CHANGED")
        saving.remove(target.peerEntry)
        updateReports()
    }
    private fun updateReports(retry: Boolean = false) {
        val snapshot = state ?: return
        val visible = requests
        val peers = if (place.entry in reservations) snapshot.members else snapshot.reservations
        saving.keys.retainAll(peers.map { it.entry }.toSet() - withdrawn)
        for ((entry, sender) in senders.toMap()) {
            if (sender.session != snapshot.session || sender.revision != snapshot.revision ||
                snapshot.requests.none { it.id == entry } || entry in withdrawn) {
                sender.cancel()
                senders.remove(entry)
            } else if (visible.none { it.id == entry }) sender.cancel()
        }
        for (request in visible.filter { it.pairs.isNotEmpty() }) {
            senders.getOrPut(request.id) { WaitingReports(snapshot, scope, api, place, elapsed, ::fail) }
                .update(request, trust, saving.keys, retry)
        }
    }
    private fun requireFormalTrust() {
        if (members.any { it.entry == place.entry }) {
            verify(members.all { removal?.contains(it.entry) == true || trusts(it) }, "IDENTITY_CHANGED")
        }
    }
    private fun authorize() {
        core.call(Op.AUTH_BEGIN)
        val remaining = trust.until - elapsed()
        verify(remaining in 1..60_000, "AUTHORIZATION_STALE")
        core.call(Op.AUTH_FINISH, remaining.be())
    }
    fun updateTrust(next: RoomTrust) = guard {
        checkDeadlines()
        next.requireValid(api.site, local.ref, elapsed())
        trust = next
        requireFormalTrust()
        if (entered) authorize()
        lease = lease?.coerceAtMost(next.until)
        graceUntil = minOf(graceUntil, next.until)
        updateReports()
        checkAddition()
        refresh()
        schedule()
    }
    fun deny(matches: (RoomMember) -> Boolean) = guard {
        val removed = members.filter(matches).map { it.entry }.toSet()
        val canceled = state?.reservations.orEmpty().filter(matches).map { it.entry }
        verify(place.entry !in removed && place.entry !in canceled, "GROUP_STATE_CHANGED")
        withdrawn.addAll(canceled)
        if (removed.isNotEmpty()) invalidateRoster(removed)
        else if (canceled.isNotEmpty()) {
            updateReports()
            checkAddition()
            refresh()
        }
    }

    fun start() {
        verify(!stopped && stream == null)
        armExpiry()
        stream = scope.launch {
            try {
                api.events("/room/events", place.fields) { event ->
                    val arrived = elapsed()
                    withContext(actor) { if (!stopped) receive(event, arrived) }
                }
            } catch (e: Exception) { if (!stopped) fail(e) }
        }
        scope.launch {
            try {
                while (isActive) {
                    val next = elapsed() + 2_000
                    api.post("/room/heartbeat", place.fields)
                    delay(next - elapsed())
                    ensureActive()
                    checkDeadlines()
                    updateReports(retry = true)
                    schedule()
                }
            } catch (e: Exception) { if (!stopped) fail(e) }
        }
    }
    /** Stop local content before I/O. Keep the inert stream until the exact leave receipt arrives. */
    suspend fun withdraw(): ReleasedPlace {
        stop(keepStream = true)
        return withContext(NonCancellable) {
            try { api.leaveRoom(place) } finally { jobs.cancel() }
        }
    }
    override fun close() = stop(keepStream = false)
    private fun stop(keepStream: Boolean) {
        if (!stopped) {
            stopped = true
            if (entered) runCatching { core.call(Op.ROOM_LEAVE) }
            core.close()
            entered = false
            revoke()
            jobs.children.filter { it !== stream }.forEach { it.cancel() }
            senders.clear()
            saving.clear()
            candidate = null
            state = null
            links.clear()
            decisions.clear()
            pinned.clear()
            retryingRequest = null
        }
        if (!keepStream) jobs.cancel()
    }
    private fun fail(error: Exception) {
        if (!stopped) {
            close()
            failed(error)
        }
    }
    private inline fun guard(block: () -> Unit) {
        if (!stopped) try { block() } catch (e: Exception) { fail(e) }
    }
    private fun checkDeadlines() {
        val now = elapsed()
        verify(!stopped && api.isOpen, "GROUP_UNAVAILABLE")
        verify(trust.until > now, "AUTHORIZATION_STALE")
        verify((keyDeadline ?: Long.MAX_VALUE) > now, "GROUP_LEASE_EXPIRED")
        candidate?.let { c ->
            if ((c.deadline ?: Long.MAX_VALUE) <= now) {
                verify(!c.accepting, "GROUP_STATE_CHANGED")
                cancelPreparation(c)
            }
        }
    }
    private fun refresh() { armExpiry(); changed() }
    private fun armExpiry() {
        expiry?.cancel()
        val end = listOfNotNull(trust.until, keyDeadline, sample?.expires, candidate?.deadline, reports.values.minOfOrNull { it.second },
            requests.minOfOrNull { it.expires }).min()
        expiry = scope.launch {
            delay((end - elapsed()).coerceAtLeast(1))
            guard {
                checkDeadlines()
                if ((sample?.expires ?: Long.MAX_VALUE) <= elapsed()) sample = null
                reports.entries.removeAll { it.value.second <= elapsed() }
                updateReports()
                refresh()
            }
        }
    }

    private fun receive(event: Fields, arrived: Long) {
        checkDeadlines()
        when (event.text("kind")) {
            "state" -> apply(GroupSnapshot.parse(event["state"].obj(), arrived), arrived)
            "switch" -> {
                val fingerprint = sha384(Cbor.encode(event)).hex()
                if (fingerprint in decisions) return
                apply((state ?: invalid()).switched(event), arrived)
                decisions.add(fingerprint)
            }
            "pair" -> {
                verify(event.bin("session", 32).hex() == state?.session)
                val id = event.id("round")
                val c = candidate?.takeIf { it.id == id } ?: return
                try { queuePair(c, event) } catch (e: ChirpException) {
                    if (c.kind != RoundKind.add || c.accepting) throw e
                    cancelPreparation(c)
                }
            }
            "chat" -> {
                if (removal != null || permitDenied || event.id("round") == retiredChatRound) return
                val entry = event.id("from")
                val peer = activeMembers.find { it.entry == entry } ?: invalid()
                verify(event.id("round") == active && entry != place.entry && (hardDeadline ?: 0L) > elapsed())
                val packet = event.bin("data")
                val header = Cbor.decode(Cbor.decode(packet).array(3)[0].bytes()).array(5)
                verify(header[2].bytes(32).hex() == entry)
                core.call(Op.CHAT_OPEN, packet).using { opened ->
                    verify(opened.size > 33 && opened.copyOf(32).hex() == entry && opened[32].toInt() in 0..1)
                    opened.copyOfRange(33, opened.size).using { received(peer, opened[32].toInt() == 1, it) }
                }
            }
            else -> invalid()
        }
        schedule()
    }

    private fun apply(next: GroupSnapshot, arrived: Long) {
        val me = next.recipient(place.entry)
        verify(me.device == local.id && me.account == local.account, "IDENTITY_CHANGED")
        state?.takeIf { it.session != next.session }?.let { old ->
            verify(!me.admitted && old.reservations == listOf(me) && (old.target.isEmpty() || old.kind == RoundKind.add) &&
                active == null && candidate?.accepting != true)
            candidate?.worker?.cancel()
            candidate = null
            if (entered) core.call(Op.ROOM_LEAVE)
            core.close()
            core = NativeCore(api.site)
            entered = false
            pinned.clear()
            links.clear()
            decisions.clear()
            abandoned.clear()
            retryingRequest = null
            removal = null
            state = null
        }
        val old = state
        val c = candidate
        if (old == null) verify(!me.admitted, "GROUP_STATE_CHANGED")
        else {
            verify((me.admitted || me in old.reservations) && next.revision >= old.revision)
            if (next.revision == old.revision) verify(old.members.sameDevices(next.members))
            else verify(old.active == null || old.active != next.active)
            if (me.admitted && old.reservations.any { it.entry == me.entry }) {
                verify(next.switchGrace != null && c?.applicant == me.entry)
            }
            if (next.switchGrace == null && old.members.any { it.entry == me.entry }) {
                verify(next.members.all { peer -> old.members.any { it.same(peer) } })
            }
            if (c?.applicant != null && next.active == c.id) verify(requests.any { it.id == c.applicant })
            else if (c?.kind == RoundKind.add && next.candidate != c.id) retryingRequest = c.applicant
            for (r in old.reservations) {
                val current = (next.reservations + next.members).find { it.entry == r.entry }
                if (current == null) pinned.remove(r.entry) else verify(current.same(r))
            }
            for (m in old.members) {
                val current = next.members.find { it.entry == m.entry }
                if (current != null) verify(current.same(m) && (m.alias == null || current.alias == m.alias))
                else {
                    verify(next.reservations.none { it.entry == m.entry })
                    removePeer(m.entry)
                }
            }
        }
        state = next
        if (next.requests.none { it.id == retryingRequest && it.status in setOf(WaitingStatus.queued, WaitingStatus.preparing) }) {
            retryingRequest = null
        }
        withdrawn.retainAll(next.reservations.map { it.entry }.toSet())
        removal?.let { removed ->
            if (next.active != null || next.members.any { it.entry in removed }) { changed(); return }
            removal = null
        }
        requireFormalTrust()
        if (!entered && (me.admitted || me in next.target)) {
            core.call(Op.ROOM_ENTER, place.room.utf8(), next.session.unhex(), place.entry.unhex(), local.bundle.wire)
            entered = true
            authorize()
        }
        when {
            next.active == null -> if (active != null) {
                core.call(Op.RETIRE)
                revoke()
            }
            next.active == active -> verify(next.hash == confirmation && matches)
            c != null && next.active == c.id -> activate(c, next, arrived)
            else -> invalid("GROUP_STATE_CHANGED")
        }
        if (candidate?.id != next.candidate) {
            candidate?.let(::abandon)
            if (next.kind != null && next.candidate !in abandoned) candidate = Candidate(next, next.kind)
        }
        candidate?.let { verify(it.preparing(next)) }
        updateReports()
        checkAddition()
        refresh()
    }

    private fun activate(c: Candidate, next: GroupSnapshot, arrived: Long) {
        val grace = next.switchGrace ?: invalid()
        val deadline = c.deadline ?: invalid()
        val hash = c.built?.hash ?: invalid()
        val tags = c.tags ?: invalid()
        verify(!permitDenied && committing(c, next) && trustsTarget(c) && readyLinks(c) &&
            minOf(deadline, trust.until) > elapsed())
        val old = if (awaitingSwitch) graceUntil else lease ?: 0
        graceUntil = if (active == null) 0 else minOf(arrived + grace, old, hardDeadline ?: 0, trust.until)
        val id = c.id.unhex()
        core.call(Op.SWITCH_BEGIN, id)
        core.call(Op.ACTIVATE, id, hash, tags, (graceUntil - elapsed()).coerceIn(0, 1000).be())
        c.worker?.cancel()
        active?.let { retiredChatRound = it }
        active = c.id
        awaitingSwitch = false
        confirmation = hash.hex()
        entries = c.entries
        hardDeadline = deadline
        lease = null
        if (c.kind != RoundKind.rotate) sample = null
        reports.clear()
        candidate = null
        renew(c.id)
    }
    private fun revoke() {
        renewal?.cancel()
        reports.clear()
        awaitingSwitch = false
        permitDenied = false
        active?.let { retiredChatRound = it }
        active = null
        confirmation = null
        entries = emptyList()
        lease = null
        sample = null
        hardDeadline = null
        graceUntil = 0
    }
    private fun removePeer(entry: String) {
        pinned.remove(entry)
        if (entered) core.call(Op.REMOVE, entry.unhex())
        links.remove(entry)
    }
    private fun invalidateRoster(removed: Set<String>) {
        removal = removal.orEmpty() + removed
        revoke()
        if (entered) core.call(Op.RETIRE)
        candidate?.let { abandon(it) }
        removed.forEach(::removePeer)
        updateReports()
        refresh()
    }

    /** Serialize text and descriptors on one sender chain. Never replay a spent step. */
    suspend fun send(to: RoomAudience, data: ByteArray, file: Boolean = false) = sending.withLock {
        checkDeadlines()
        verify(permitted && to == audience, "RECIPIENTS_CHANGED")
        val round = active ?: invalid("CHAT_NOT_READY")
        val packet = try { core.call(if (file) Op.CHAT_FILE else Op.CHAT_TEXT, data) }
        catch (e: ChirpException) { if (e.code == "NATIVE_FAILURE") fail(e); throw e }
        // Once sealed, cancelling the caller (e.g. a stopped upload) must not discard this receipt.
        withContext(NonCancellable) {
            try {
                api.group(place, "chat", round, fields("data" to packet))
                verify(!stopped, "GROUP_STATE_CHANGED")
            } catch (e: Exception) {
                if (active == round && !awaitingSwitch) {
                    renewal?.cancel()
                    try { superseded(round, true, ChirpException("CHAT_SEND_FAILED")) }
                    catch (other: Exception) { if (active == round) fail(other) }
                }
                throw e
            }
            Unit
        }
    }
    private fun suspendSending(round: String, keepReceiving: Boolean) {
        core.call(Op.SUSPEND, round.unhex(), byteArrayOf(if (keepReceiving) 1 else 0))
        if (!awaitingSwitch) graceUntil = lease ?: 0
        if (!keepReceiving) graceUntil = 0
        awaitingSwitch = true
        hardDeadline = keyDeadline
        lease = null
        if (!keepReceiving || candidate?.kind != RoundKind.rotate) sample = null
        reports.clear()
        refresh()
    }
    private suspend fun superseded(round: String, allow: Boolean, error: Exception) {
        permitDenied = !allow
        suspendSending(round, allow && candidate?.accepting == true)
        val next = GroupSnapshot.parse(api.group(place, "state").obj(), elapsed())
        if (stopped || active != round) return
        val me = next.recipient(place.entry)
        if (next.session != state?.session || !me.admitted || me.account != local.account || me.device != local.id) throw error
        val removed = entries.toSet() - next.members.map { it.entry }.toSet()
        if (removed.isNotEmpty()) { invalidateRoster(removed); return }
        if (next.active == round) throw error
        if (next.active == null) { invalidateRoster(emptySet()); return }
        val c = candidate ?: throw error
        if (!allow || !trustsTarget(c) || !readyLinks(c) || !committing(c, next)) throw error
    }
    private fun renew(round: String) {
        renewal?.cancel()
        renewal = scope.launch {
            try {
                val id = round.unhex()
                while (isActive && active == round) {
                    checkDeadlines()
                    val start = elapsed()
                    val session = state?.session ?: invalid()
                    val audio = localAudio()?.code ?: 0
                    val req = core.call(Op.PERMIT_BEGIN, id, byteArrayOf(audio.toByte())).using { Cbor.decode(it).array(2) }
                    val ticket = req[0].bytes()
                    try {
                        val grant = try {
                            api.permit(place, session, round, req[1].array(), start, elapsed)
                        } catch (e: RoundReplacement) {
                            if (!isActive || active != round) return@launch
                            val c = candidate ?: invalid("INVALID_MEDIA_LEASE")
                            verify(matches && trustsTarget(c) && readyLinks(c) && c.accepting && c.session == session &&
                                c.base == round && c.id == e.round && c.built?.hash?.hex() == e.hash && c.tags != null, "INVALID_MEDIA_LEASE")
                            suspendSending(round, true)
                            return@launch
                        } catch (e: Exception) {
                            if (!isActive || active != round) return@launch
                            if (e.denial) {
                                superseded(round, false, e)
                                return@launch
                            }
                            if (!e.retryPermit) throw e
                            checkDeadlines()
                            null
                        }
                        if (!isActive || state?.session != session || active != round || awaitingSwitch) return@launch
                        // No transport retry after the native permit ticket has been consumed.
                        if (grant != null) install(grant, id, ticket)
                    } finally { ticket.fill(0) }
                    delay(start + 1000 - elapsed())
                }
            } catch (e: Exception) { if (isActive && active == round) fail(e) }
        }
    }
    private fun install(grant: MediaPermit, id: ByteArray, ticket: ByteArray) {
        checkDeadlines()
        val peers = entries.filter { it != place.entry }
        verify(matches && peers.size == grant.boxes.size, "INVALID_MEDIA_LEASE")
        val now = elapsed()
        if (grant.deadline <= now) return
        val result = Cbor.decode(core.call(Op.PERMIT_FINISH, id, ticket, grant.ttl.be(), 1000L.be(), Cbor.encode(grant.boxes))).array(3)
        verify(!result[1].bool() && result[2].array().isEmpty(), "INVALID_MEDIA_LEASE")
        lease = minOf(grant.deadline, hardDeadline ?: invalid(), trust.until)
        sample = grant.rotation
        reports.clear()
        for ((peer, row) in peers.zip(result[0].array(peers.size))) {
            if (row == null) continue
            val detail = row.array(2)
            val ttl = detail[1].number()
            verify(ttl in 1..5000)
            reports[peer] = RoomAudioStatus.parse(detail[0].number()) to (now + ttl)
        }
        refresh()
    }

    private class Flight(val number: Int, val data: ByteArray)
    private class PairLink(val credential: Authorized, var outbound: Flight?) {
        val received = mutableMapOf<Int, ByteArray>()
        var established = false
    }
    private class Built(val welcome: ByteArray, val hash: ByteArray, val ready: ByteArray)
    private class Candidate(snapshot: GroupSnapshot, val kind: RoundKind) {
        val id = checkNotNull(snapshot.candidate)
        val session = snapshot.session
        val revision = snapshot.revision
        val base = snapshot.active
        val target = snapshot.target
        val entries = target.map { it.entry }
        val applicant = target.firstOrNull { !it.admitted }?.entry
        var deadline: Long? = null
        var worker: Job? = null
        var dirty = false
        val newLinks = mutableSetOf<String>()
        val incoming = mutableMapOf<String, Flight>()
        var attempts = 0
        val accepting get() = attempts > 0
        var offer: Pair<ByteArray, ByteArray>? = null
        var offered = false
        var consent: ByteArray? = null
        var consented = false
        var built: Built? = null
        var published = false
        var ready = false
        var tags: ByteArray? = null
        var accepted = false
        fun preparing(s: GroupSnapshot) = s.session == session && revision == s.revision && kind == s.kind &&
            base == s.active && target.sameDevices(s.target) && (!accepting || s.verifyReady)
    }
    private fun committing(c: Candidate, s: GroupSnapshot): Boolean {
        if (!c.accepting || c.tags == null || s.active != c.id || c.built?.hash?.hex() != s.hash ||
            c.session != s.session || c.base != active || !c.target.sameDevices(s.members)) return false
        val promoted = c.revision < Long.MAX_VALUE && s.revision == c.revision + 1
        return when (c.kind) {
            RoundKind.first -> entries.isEmpty() && promoted
            RoundKind.rebuild -> entries.isEmpty() && c.revision == s.revision
            RoundKind.rotate -> entries == c.entries && c.revision == s.revision
            RoundKind.add -> promoted && c.applicant != null && if (place.entry == c.applicant) {
                c.base == null && entries.isEmpty()
            } else c.base != null && entries == c.target.filter { it.admitted }.map { it.entry }
        }
    }
    private fun queuePair(c: Candidate, row: Fields) {
        val entry = row.id("from")
        val n = row.int("flight")
        val data = row.bin("data")
        val peer = c.target.find { it.entry == entry } ?: invalid()
        verify(entry != place.entry && n in 1..3 && data.size in 1..4096 && trusts(peer) && ((n == 2) == (local.id < peer.device)))
        val link = links[entry]
        val old = link?.received?.get(n)
        val queued = c.incoming[entry]
        when {
            old != null -> verify(old.contentEquals(data))
            queued != null -> verify(queued.number == n && queued.data.contentEquals(data))
            else -> {
                verify(!c.accepting && link?.established != true && ((n == 1) == (link == null)))
                c.incoming[entry] = Flight(n, data)
            }
        }
    }
    private fun trustsTarget(c: Candidate) = c.target.all { trusts(it) && it.entry !in withdrawn && it.entry !in saving }
    private fun readyLinks(c: Candidate) = c.incoming.isEmpty() && place.entry in c.entries && c.target.all { m ->
        val link = links[m.entry]
        m.entry == place.entry || link != null && link.established && link.outbound == null &&
            link.credential.sameCredential(pinned[m.entry]) && link.credential.sameCredential(trust.trusted(m))
    }
    private fun checkAddition() {
        candidate?.let { if (it.kind == RoundKind.add && !trustsTarget(it)) cancelPreparation(it) }
    }
    private fun abandon(c: Candidate) {
        if (candidate !== c) return
        c.worker?.cancel()
        abandoned.add(c.id)
        candidate = null
        for (entry in c.newLinks) links.remove(entry)
        if (c.deadline == null) return
        // Queue cleanup behind the native operation it invalidates and before any new preparation.
        val owner = core
        val tentative = c.newLinks.toList()
        scope.launch(preparation) {
            try {
                try { owner.call(Op.DISCARD, c.id.unhex()) } catch (e: ChirpException) {
                    if (e.code != "NATIVE_REJECTED") throw e
                }
                for (entry in tentative) owner.call(Op.REMOVE, entry.unhex())
            } catch (e: Exception) {
                withContext(actor) { if (owner === core) fail(e) }
            }
        }
    }
    private fun cancelPreparation(c: Candidate) {
        if (candidate !== c) return
        verify(!awaitingSwitch, "GROUP_STATE_CHANGED")
        abandon(c)
        if (c.kind == RoundKind.add) {
            retryingRequest = c.applicant
            scope.launch {
                fun current() = !stopped && state?.let {
                    it.session == c.session && it.revision == c.revision && it.candidate == c.id
                } == true
                try {
                    val result = retryBusy(::current) { api.group(place, "abort", c.id) }
                    verify(result.obj().isEmpty())
                } catch (e: Exception) {
                    if (!isActive || !current() || !c.accepting && !e.denial && e.transientRoom) return@launch
                    try {
                        val check = GroupSnapshot.parse(api.group(place, "state").obj(), elapsed())
                        if (!current()) return@launch
                        val me = check.recipient(place.entry)
                        verify(check.session == c.session && me.device == local.id && me.account == local.account &&
                            check.active != c.id && (!c.accepting || check.candidate != c.id), "GROUP_STATE_CHANGED")
                    } catch (error: Exception) { if (current()) fail(error) }
                }
            }
        }
        refresh()
    }
    private class WaitForEvent : Exception()
    private fun schedule() {
        val c = candidate ?: return
        if (stopped || removal != null || awaitingSwitch) return
        c.dirty = true
        if (c.worker != null) return
        val worker = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (isActive && candidate === c && c.dirty && !awaitingSwitch) {
                    c.dirty = false
                    try {
                        current(c)
                        advance(c)
                    } catch (_: WaitForEvent) {
                        // Another pair, offer, consent or welcome is still in flight.
                    } catch (e: Exception) {
                        if (candidate !== c || awaitingSwitch || !isActive) return@launch
                        checkDeadlines()
                        if (candidate !== c) return@launch
                        val transient = e.transientRoom
                        val rejected = e is ChirpException && e.code in setOf("NATIVE_REJECTED", "INVALID_RESPONSE")
                        when {
                            c.accepting && transient -> Unit
                            c.kind == RoundKind.add && (transient || rejected || e.denial) -> {
                                requireFormalTrust()
                                cancelPreparation(c)
                            }
                            active == null && transient && e is ChirpException && e.status in setOf(409, 429) -> Unit
                            !c.accepting && (transient || rejected) && permitted && c.entries == entries -> cancelPreparation(c)
                            else -> throw e
                        }
                    }
                }
            } catch (e: Exception) { if (!stopped && (isActive || e !is CancellationException)) fail(e) }
            finally { c.worker = null }
        }
        c.worker = worker
        worker.start()
    }
    private fun current(c: Candidate) {
        checkDeadlines()
        val s = state ?: invalid()
        verify(candidate === c && !awaitingSwitch && removal == null && s.candidate == c.id && c.preparing(s) &&
            trustsTarget(c), "GROUP_STATE_CHANGED")
    }
    private suspend fun <T> prepare(c: Candidate, work: (NativeCore) -> T): T {
        current(c)
        val owner = core
        val result = withContext(preparation) { work(owner) }
        current(c)
        return result
    }

    private suspend fun advance(c: Candidate) {
        fun hasPlace() = c.applicant == null || requests.any { it.id == c.applicant && it.status == WaitingStatus.preparing }
        fun retryAddition(): Boolean {
            current(c)
            return c.kind == RoundKind.add && hasPlace()
        }
        if (!hasPlace() || c.accepted) return
        val round = c.id.unhex()
        if (c.deadline == null) {
            c.deadline = elapsed() + 120_000
            armExpiry()
            val selected = c.target.map { m ->
                if (m.entry == place.entry) Authorized(local.ref, local.bundle) else {
                    val peer = trust.trusted(m) ?: invalid("IDENTITY_CHANGED")
                    pinned[m.entry] = peer
                    peer
                }
            }
            prepare(c) { native ->
                val roster = c.target.zip(selected).map { (m, peer) ->
                    val ref = peer.bundle.verifyWith(native)
                    verify(ref == peer.ref && ref.id == m.device && ref.account == m.account, "IDENTITY_CHANGED")
                    listOf(m.entry.unhex(), ref.id.unhex(), ref.fingerprint.unhex(48))
                }
                native.call(Op.ROUND_START, round, Cbor.encode(roster))
            }
        }
        for (peer in c.target.filter { it.entry != place.entry }) {
            val e = peer.entry
            val auth = pinned[e] ?: invalid("IDENTITY_CHANGED")
            val link = links[e]
            verify(auth.sameCredential(trust.trusted(peer)) && (link == null || auth.sameCredential(link.credential)), "IDENTITY_CHANGED")
            val initiate = local.id < peer.device
            val inbound = c.incoming[e]
            if (inbound != null) {
                if (inbound.number == 1) {
                    c.newLinks.add(e)
                    val reply = prepare(c) { native ->
                        local.keys.peer().using { native.call(Op.PAIR_REPLY, round, e.unhex(), auth.bundle.wire, it, inbound.data) }
                    }
                    links[e] = PairLink(auth, Flight(2, reply)).apply { received[1] = inbound.data }
                } else {
                    val pending = link ?: invalid()
                    verify(!pending.established)
                    val reply = prepare(c) { it.call(Op.PAIR_FINISH, round, e.unhex(), inbound.data) }
                    verify(reply.size == if (initiate) 80 else 0)
                    pending.outbound = if (initiate) Flight(3, reply) else null
                    pending.received[inbound.number] = inbound.data
                    pending.established = true
                }
                c.incoming.remove(e)
            } else if (initiate && link == null) {
                c.newLinks.add(e)
                val first = prepare(c) { native ->
                    local.keys.peer().using { native.call(Op.PAIR_START, round, e.unhex(), auth.bundle.wire, it) }
                }
                links[e] = PairLink(auth, Flight(1, first))
            }
            val send = links[e]?.outbound ?: continue
            try {
                retryBusy(::retryAddition) {
                    api.group(place, "pair", c.id, fields("session" to c.session.unhex(), "peer" to e,
                        "flight" to send.number, "data" to send.data))
                }
            } catch (error: ChirpException) {
                if (error.status != 409 || !error.transientRoom) throw error
                current(c)
                continue
            }
            current(c)
            links[e]?.outbound = null
        }
        if (!readyLinks(c)) return
        suspend fun request(op: String, fields: Fields = emptyMap()): Any? {
            current(c)
            if (!hasPlace()) throw WaitForEvent()
            if (op == "accept") {
                verify(c.tags != null && state?.verifyReady == true && readyLinks(c))
                c.attempts++
            }
            val result = try { retryBusy(::retryAddition) { api.group(place, op, c.id, fields) } }
            catch (e: ChirpException) {
                if (c.entries.size > 1 && e.status == 409 && e.code == "CONFLICT" &&
                    (op in setOf("offers", "consents", "welcome") ||
                        op == "offer" && c.entries.size > 2 && c.kind != RoundKind.rotate)) throw WaitForEvent()
                throw e
            }
            current(c)
            return result
        }
        val creator = c.entries.first()
        val offer = c.offer ?: prepare(c) {
            val v = Cbor.decode(it.call(Op.PREPARE, round, creator.unhex())).array(2)
            Cbor.encode(v[0]) to v[1].bytes()
        }.also { c.offer = it }
        if (!c.offered) {
            request("offer", fields("data" to offer.first, "package" to offer.second))
            c.offered = true
        }
        if (!c.consented) {
            if (c.consent == null) {
                val offers = request("offers").array()
                verify(offers.map { it.array(4)[0].bytes(32).hex() } == c.entries)
                c.consent = prepare(c) { it.call(Op.CONSENT, round, Cbor.encode(offers)) }
            }
            request("consent", fields("data" to checkNotNull(c.consent)))
            c.consented = true
        }
        val built = c.built ?: run {
            val tags = request("consents").bytes()
            val input = if (creator == place.entry) {
                Cbor.encode(c.entries.drop(1).map { e ->
                    request("packages", fields("peer" to e)).bytes().also { verify(it.size in 1..32768) }
                })
            } else request("welcome").bytes().also { verify(it.size in 1..256 * 1024) }
            prepare(c) {
                val v = Cbor.decode(it.call(Op.BUILD, round, tags, input)).array(3)
                Built(v[0].bytes(), v[1].bytes(48), v[2].bytes())
            }.also { c.built = it; changed() }
        }
        if (place.entry == creator && !c.published) {
            request("publish", fields("data" to built.welcome))
            c.published = true
        }
        if (!c.ready) {
            request("ready", fields("hash" to built.hash, "data" to built.ready))
            c.ready = true
        }
        if (state?.verifyReady == true && c.tags == null) {
            val tags = request("readies").bytes()
            prepare(c) { it.call(Op.VERIFY_READY, round, built.hash, tags) }
            c.tags = tags
        }
        if (c.tags != null && c.attempts < 2) {
            request("accept", fields("hash" to built.hash))
            c.accepted = true
        }
    }
}
