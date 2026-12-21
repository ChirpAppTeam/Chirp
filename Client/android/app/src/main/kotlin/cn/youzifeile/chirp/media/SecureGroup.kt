package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    private val elapsedNanos: (() -> Long)? = null,
) : Closeable {
    // A rejected initial directory or native context must leave no child job
    // attached to the application's call lifetime.
    private val own = Authorized(local.ref, local.bundle).frozen()
    private val generation = api.generation
    private var trust = initial.also {
        it.requireValid(api.site, local.ref, elapsed())
        verify(it.login(api) && it.owns(own), "IDENTITY_CHANGED")
    }
    var core = NativeCore(api.site)
        private set
    private val jobs = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(actor + jobs)
    private val preparation = Dispatchers.Default.limitedParallelism(1)
    private val sending = Mutex()
    // Seal and activate share the native chat chain. Never hold this over HTTP.
    private val sealing = Mutex()
    private var state: GroupSnapshot? = null
    private val senders = mutableMapOf<String, WaitingReports>()
    private val withdrawn = mutableSetOf<String>()
    private val directoryRefresh = WaitingRefresh(scope, elapsed, { guard { updateReports(retry = true) } }, ::fail)
    // Only ordered activations populate these two maps. A new handshake
    // and its frozen certificates stay with the candidate until then.
    private val pinned = mutableMapOf<String, Authorized>()
    private val abandoned = mutableSetOf<String>()
    // Scoped to this admission and stream. Changing sessions clears the history.
    private val decisions = mutableMapOf<String, String>()
    private val links = mutableMapOf<String, PairLink>()
    private var candidate: Candidate? = null
    private var removal: Set<String>? = null
    private var removalDeadline: Long? = null
    private var entered = false
    private var stream: Job? = null
    private var renewal: PermitLoop? = null
    private val audioReports = AudioReports()
    private var lastCheck = 0L
    private var expiry: Job? = null
    private var permitDenied = false
    private var retiredChatRound: String? = null
    private var confirmation: String? = null
    private var activeInput: RoundInputs? = null
    private var activeMask: Int? = null
    private val securityTracker = RoomSecurityTracker()
    private val changes = MutableSharedFlow<SecurityChange>()
    private var entries = emptyList<String>()
    private var hardDeadline: Long? = null
    private var graceUntil = 0L
    private var gracePeers = emptySet<String>()
    private var reports = emptyMap<String, Pair<RoomAudioStatus, Long>>()
    private var sample: Rotation? = null
    private val keyDeadline get() = listOfNotNull(lease, hardDeadline).minOrNull()

    var stopped = false
        private set
    var active: String? = null
        private set
    var lease: Long? = null
        private set
    var continuousFrom: String? = null
        private set
    var retryingRequest: String? = null
        private set
    var awaitingSwitch = false
        private set
    var changed: () -> Unit = {}
    // Synchronous Tx fence before event delivery and before any new permit.
    // No playback or network wait on the actor.
    var beforeDowngrade: (SecurityChange) -> Unit = {}
    // Observer receives the ordered stream arrival time on entry to the actor.
    var onSwitchDispatch: ((Long) -> Unit)? = null
    // Observation point while only the immutable old capture binding exists.
    var afterRotationInstall: () -> Unit = {}
    // Only the ordered reader can prepare this one-use continuation. Preparation
    // neither changes the old sender nor grants the new one permission.
    class PreparedCapture(val installed: (Long) -> Unit, val start: (Long) -> Unit)
    var prepareCapture: (suspend () -> PreparedCapture?)? = null
    var permitSampled: ((Int) -> Unit)? = null
    val securityEvents = changes.asSharedFlow()
    val security: RoomSecurity get() = when {
        stopped -> RoomSecurity.Connecting
        permitDenied || removal != null -> RoomSecurity.Unsafe
        awaitingSwitch -> RoomSecurity.Pending
        active != null && (!authorizedRound || elapsed() >= (lease ?: Long.MAX_VALUE)) -> RoomSecurity.Unsafe
        else -> securityTracker.view(elapsed())
    }
    var localAudio: () -> RoomAudioStatus? = { null }
    fun audioChanged() {
        audioReports.changed()
        renewal?.notifyChange()
    }
    var failed: (Exception) -> Unit = {}
    var received: (RoomMember, Boolean, ByteArray) -> Unit = { _, _, _ -> }

    val members get() = state?.members.orEmpty()
    val requests get() = if (removal != null) emptyList() else state?.requests.orEmpty().filter {
        it.id !in withdrawn && it.expires > elapsed()
    }
    // Preserve the applicant's elapsed warning until the ordered stream ends.
    // An elapsed request is never reportable or eligible for preparation.
    val displayRequests get() = state?.requests?.singleOrNull { it.id == place.entry }?.let(::listOf) ?: requests

    // Called on the room actor. Include the last live credentials during a roster switch.
    fun protectedDevices(): Set<String> = buildSet {
        members.forEach { add(it.device) }
        state?.target?.forEach { add(it.device) }
        candidate?.target?.forEach { add(it.device) }
        entries.forEach { entry -> pinned[entry]?.let { add(it.ref.id) } }
    }

    fun verification(peerEntry: String): RoomVerification? {
        if (!authorizedRound || awaitingSwitch || permitDenied || peerEntry == place.entry) return null
        val peer = members.singleOrNull { it.entry == peerEntry && it.admitted } ?: return null
        val ref = trust.established(peer, pinned[peerEntry])?.ref ?: return null
        return RoomVerification(api.site, place.room, checkNotNull(state).session, place.entry, peerEntry,
            own.ref, ref, trust.verificationLogin)
    }

    // A third member can retire the round. The surviving entries keep their
    // original authenticated links, even while there is no active MLS group.
    fun verificationState(target: RoomVerification): VerificationState {
        val ends = setOf(target.localEntry, target.peerEntry)
        if (stopped || !api.isOpen || target.site != api.site || target.login !== trust.verificationLogin ||
            target.room != place.room || target.session != state?.session || target.localEntry != place.entry ||
            target.local != own.ref || ends.any { it in withdrawn || removal?.contains(it) == true } ||
            members.none { it.entry == place.entry && it.admitted && trusts(it) } ||
            members.none { it.entry == target.peerEntry && it.admitted && trusts(it) &&
                pinned[it.entry]?.ref == target.peer }) return VerificationState.Ended
        return if (authorizedRound && !awaitingSwitch && !permitDenied) VerificationState.Ready
            else VerificationState.Rebuilding
    }

    fun platform(target: RoomVerification): String {
        verify(verificationState(target) == VerificationState.Ready, "VERIFICATION_ENDED")
        return activeMembers.single { it.entry == target.peerEntry }.platform
    }

    private fun trusts(m: RoomMember): Boolean {
        if (m.entry in withdrawn) return false
        if (m.entry == place.entry) return m.account == local.account && m.device == local.id && trust.owns(own)
        val original = pinned[m.entry] ?: return false
        return trust.established(m, original) != null && original.sameCredential(links[m.entry]?.credential)
    }
    private val matches get() = active != null && activeInput?.id == active && removal == null &&
        state?.let { activeInput?.matches(it, place) } == true && members.all(::trusts)
    val activeMembers get() = if (matches) members else emptyList()
    val audience get() = if (matches) RoomAudience(api.site.sid, checkNotNull(state).session, members) else null
    private val authorizedRound get() = !stopped && api.isOpen && api.generation == generation && trust.login(api) && matches &&
        elapsed() < minOf(hardDeadline ?: 0L, trust.until)
    val permitted get() = !awaitingSwitch && authorizedRound && elapsed() < (lease ?: 0L)
    fun mayReceive(entry: String) = authorizedRound && (permitted || entry in gracePeers && elapsed() < graceUntil)
    val waitingForPermit get() = active != null && lease == null && !permitDenied
    // Unlike the current key, formal membership can survive a removal rebuild.
    // A reservation or a candidate never supplies this binding.
    val formalSession get() = state?.takeIf { snapshot ->
        !stopped && api.isOpen && trust.owns(own) && snapshot.members.any {
            it.admitted && it.entry == place.entry && it.account == local.account && it.device == local.id
        }
    }?.session
    val memberAudio get() = if (!permitted) emptyMap() else reports.filterValues { it.second > elapsed() }.mapValues { it.value.first }
    fun keySchedule(allowTransition: Boolean): KeySchedule? {
        val ordered = state ?: return null
        val schedule = sample?.schedule(elapsed(), members.size, ordered.candidate, ordered.kind, ordered.verifyReady,
            permitted && !awaitingSwitch, allowTransition && waitingForPermit && authorizedRound) ?: return null
        return schedule.takeIf { allowTransition || it.mode == ScheduleMode.Confirmed }
    }
    fun roster(): RoomRoster? {
        if (!authorizedRound) return null
        return trust.roster(checkNotNull(state).session, place, local.ref, members, pinned)
    }

    fun transcript(changed: (ChatState) -> Unit) = RoomChat(place, local.ref, ::roster, changed)

    private fun updateReports(retry: Boolean = false) {
        val snapshot = state ?: return
        // A denial during admission still needs a terminal report, including
        // when it was the applicant who rejected a formal peer.
        val visible = if (removal != null) emptyList() else snapshot.requests.filter { it.expires > elapsed() }
        for ((entry, sender) in senders.toMap()) {
            if (sender.session != snapshot.session || sender.revision != snapshot.revision ||
                snapshot.requests.none { it.id == entry }) {
                sender.cancel()
                senders.remove(entry)
            } else if (visible.none { it.id == entry }) sender.cancel()
        }
        val refreshing = directoryRefresh.pending(trust, visible, place.entry, withdrawn)
        for (request in visible.filter { it.pairs.isNotEmpty() }) {
            senders.getOrPut(request.id) { WaitingReports(snapshot, scope, api, place, elapsed, ::fail) }
                .update(request, trust, retry, withdrawn, refreshing)
        }
    }
    private fun requireFormalTrust() {
        if (members.any { it.entry == place.entry }) {
            verify(members.all { removal?.contains(it.entry) == true || trusts(it) }, "IDENTITY_CHANGED")
        }
    }
    private fun authorize() {
        core.callEmpty(Op.AUTH_BEGIN)
        val remaining = trust.until - elapsed()
        verify(remaining in 1..60_000, "AUTHORIZATION_STALE")
        core.callEmpty(Op.AUTH_FINISH, remaining.be())
    }

    private fun sampleSecurity(input: RoundInputs, bound: Long = lease ?: Long.MAX_VALUE): SecurityChange? {
        verify(activeInput === input && !awaitingSwitch && authorizedRound, "GROUP_STATE_CHANGED")
        val mask = trust.reportMask(input, pinned)
        val started = elapsed()
        val rows = core.trustView(input, mask)
        checkDeadlines()
        verify(authorizedRound, "GROUP_STATE_CHANGED")
        val event = securityTracker.sample(input, rows, started, elapsed(), bound)
        if (event?.to == SecurityLevel.Limited) beforeDowngrade(event)
        return event
    }

    // Keep all 70 writes on the actor. An old mask captured by a suspended
    // BUILD/check must never overwrite an intervening local save.
    private fun setCandidateMask(c: Candidate): Int {
        val input = checkNotNull(c.input)
        val mask = trust.reportMask(input, c.peers)
        if (c.mask != mask) {
            core.setTrust(input, mask)
            c.mask = mask
        }
        return mask
    }

    fun updateTrust(next: RoomTrust) = guard {
        checkDeadlines()
        next.requireValid(api.site, local.ref, elapsed())
        verify(next.login === trust.login && next.owns(own), "IDENTITY_CHANGED")
        trust = next
        requireFormalTrust()
        if (entered) authorize()
        lease = lease?.coerceAtMost(next.until)
        graceUntil = minOf(graceUntil, next.until)
        checkAddition()
        val input = activeInput?.takeUnless { awaitingSwitch }
        val mask = input?.let { trust.reportMask(it, pinned) }
        val edited = input != null && mask != activeMask
        if (edited) {
            core.setTrust(input, checkNotNull(mask))
            activeMask = mask
        }
        // Only a persisted candidate has a row. Preserve the original sealed
        // bytes, including while accept or the ordered switch is in flight.
        candidate?.takeIf { it.mask != null && trustsTarget(it) }?.let { setCandidateMask(it) }
        // AUTH_FINISH may have shortened evidence even for an unchanged mask.
        // Only a bit change spends a new revision and wakes the permit loop.
        val event = input?.let(::sampleSecurity)
        if (edited) renewal?.notifyChange()
        updateReports()
        refresh(event)
        schedule()
    }
    fun deny(matches: (RoomMember) -> Boolean) = guard {
        val removed = members.filter(matches).map { it.entry }.toSet()
        val canceled = state?.reservations.orEmpty().filter(matches).map { it.entry }
        verify(place.entry !in removed && place.entry !in canceled, "GROUP_STATE_CHANGED")
        withdrawn.addAll(canceled)
        if (removed.isNotEmpty() && members.any { it.entry == place.entry }) invalidateRoster(removed)
        else if (canceled.isNotEmpty() || removed.isNotEmpty()) {
            withdrawn.addAll(removed)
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
                api.events("/room/events", place.eventFields) { event ->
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
            closeCore()
            entered = false
            revoke()
            securityTracker.reset()
            jobs.children.filter { it !== stream }.forEach { it.cancel() }
            senders.clear()
            candidate = null
            state = null
            links.clear()
            decisions.clear()
            pinned.clear()
            retryingRequest = null
        }
        if (!keepStream) jobs.cancel()
    }
    private fun closeCore() {
        val owner = core
        // LEAVE closes the native voice book without waiting on MLS. Draining
        // pending native readers before freeing the context can take longer.
        if (entered) runCatching { owner.callEmpty(Op.ROOM_LEAVE) }
        scope.launch(NonCancellable + preparation) { owner.close() }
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
        verify(now in lastCheck..Long.MAX_VALUE - 120_000, "GROUP_LEASE_EXPIRED")
        lastCheck = now
        verify(!stopped && api.isOpen && api.generation == generation && trust.login(api), "GROUP_UNAVAILABLE")
        verify(trust.until > now && trust.owns(own), "AUTHORIZATION_STALE")
        verify((removalDeadline ?: Long.MAX_VALUE) > now, "DENIED")
        verify((keyDeadline ?: Long.MAX_VALUE) > now, "GROUP_LEASE_EXPIRED")
        candidate?.let { c ->
            if ((c.deadline ?: Long.MAX_VALUE) <= now) {
                verify(!c.accepting, "GROUP_STATE_CHANGED")
                cancelPreparation(c)
            }
        }
    }
    fun checkOnWake() = guard {
        checkDeadlines()
        refresh()
    }
    private fun refresh(event: SecurityChange? = null) {
        securityTracker.view(elapsed())
        armExpiry()
        changed()
        // Publish the matching CallState first. StateFlow may skip intermediate
        // snapshots, so deliver each transition separately, in actor order.
        if (event != null && !stopped) scope.launch(start = CoroutineStart.UNDISPATCHED) { changes.emit(event) }
    }
    private fun armExpiry() {
        expiry?.cancel()
        val end = listOfNotNull(graceUntil.takeIf { it > 0 }, removalDeadline, trust.until, keyDeadline, securityTracker.expires,
            sample?.expires, candidate?.deadline, reports.values.minOfOrNull { it.second }, requests.minOfOrNull { it.expires }).min()
        expiry = scope.launch {
            delay((end - elapsed()).coerceAtLeast(1))
            guard {
                checkDeadlines()
                if (graceUntil in 1..elapsed()) {
                    graceUntil = 0
                    gracePeers = emptySet()
                }
                if ((sample?.expires ?: Long.MAX_VALUE) <= elapsed()) sample = null
                reports = reports.filterValues { it.second > elapsed() }
                updateReports()
                refresh()
            }
        }
    }

    private suspend fun receive(event: Fields, arrived: Long) {
        checkDeadlines()
        if (removal != null && event.text("kind") != "state") return
        when (event.text("kind")) {
            "state" -> {
                verify(event.keys == setOf("kind", "state"))
                apply(GroupSnapshot.parse(event["state"].obj(), arrived))
            }
            "switch" -> {
                onSwitchDispatch?.invoke(arrived)
                val before = state ?: invalid()
                verify(event.bin("session", 32).hex() == before.session)
                val id = event.id("round")
                val fingerprint = before.switchDigest(event)
                decisions[id]?.let { verify(it == fingerprint); return }
                val c = candidate ?: invalid("GROUP_STATE_CHANGED")
                val next = before.switched(event)
                val init = c.rotation?.let {
                    RotationInit.parse(event["rotate_init"], place, id, it.challenge ?: invalid(), c.entries.size - 1, it.frozen)
                }
                activate(c, next, arrived, init)
                if (!stopped) decisions[id] = fingerprint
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
                if (active == null) return
                if (removal != null || permitDenied || event.id("round") == retiredChatRound) return
                val entry = event.id("from")
                val peer = activeMembers.find { it.entry == entry } ?: invalid()
                verify(event.id("round") == active && entry != place.entry && (hardDeadline ?: 0L) > elapsed())
                val packet = event.bin("data")
                val input = activeInput ?: invalid()
                val native = core
                verify(packet.size in 1..16 * 1024)
                // Keep ownership of the decrypted buffer even if we leave or
                // lose a member while the ordered reader is suspended.
                val message = try {
                    withContext(NonCancellable + Dispatchers.Default) {
                        val header = Cbor.decode(Cbor.decode(packet).array(3)[0].bytes()).array(5)
                        verify(header[2].bytes(32).hex() == entry)
                        native.call(Op.CHAT_OPEN, packet)
                    }
                } catch (e: ChirpException) {
                    if (input !== activeInput && e.code == "NATIVE_REJECTED") return
                    throw e
                }
                message.using { opened ->
                    if (input !== activeInput || permitDenied || !authorizedRound) return
                    checkDeadlines()
                    verify(opened.size > 33 && opened.copyOf(32).hex() == entry && opened[32].toInt() in 0..1)
                    opened.copyOfRange(33, opened.size).using { received(peer, opened[32].toInt() == 1, it) }
                }
            }
            else -> invalid()
        }
        schedule()
    }

    /** Ordinary snapshots may retire an active round. They can never install one. */
    private suspend fun apply(next: GroupSnapshot) {
        val me = next.recipient(place.entry)
        verify(me.device == local.id && me.account == local.account, "IDENTITY_CHANGED")
        removal?.let { removed ->
            if (next.active != null || next.members.any { it.entry in removed }) return
            removal = null
            removalDeadline = null
        }
        state?.takeIf { it.session != next.session }?.let { old ->
            verify(!me.admitted && old.reservations.singleOrNull()?.same(me) == true && (old.target.isEmpty() || old.kind == RoundKind.add) &&
                active == null && candidate?.accepting != true)
            candidate?.worker?.cancel()
            candidate = null
            closeCore()
            core = NativeCore(api.site)
            securityTracker.reset()
            entered = false
            pinned.clear()
            links.clear()
            decisions.clear()
            abandoned.clear()
            withdrawn.clear()
            retryingRequest = null
            state = null
        }
        val old = state
        val c = candidate
        if (old == null) verify(!me.admitted, "GROUP_STATE_CHANGED")
        else {
            verify(me.admitted == old.members.any { it.same(me) } && next.revision >= old.revision)
            if (next.revision == old.revision) verify(old.members.sameDevices(next.members))
            else verify(old.active == null || old.active != next.active)
            if (me.admitted) verify(next.members.all { peer -> old.members.any { it.same(peer) } })
            // A missing candidate in an otherwise unchanged snapshot does not
            // decide a lost accept. Keep the exact checked row for the switch.
            if (c != null && c.confirmation.unresolved && next.candidate == null &&
                next.active == old.active && next.hash == old.hash && next.revision == old.revision) return
            if (c?.kind == RoundKind.add && next.candidate != c.id) retryingRequest = c.applicant
            for (r in old.reservations) {
                next.reservations.find { it.entry == r.entry }?.let { verify(it.same(r)) }
            }
            if (next.active == null && active != null) retireActive()
            if (c != null && c.id != next.candidate) abandon(c)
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
        withdrawn.retainAll((next.reservations + next.members).map { it.entry }.toSet())
        requireFormalTrust()
        if (next.active != null) verify(next.active == active && next.hash == confirmation && matches, "GROUP_STATE_CHANGED")
        if (candidate == null && next.kind != null && next.candidate !in abandoned) {
            verify(next.candidate !in decisions)
            // Freeze at selection, before any suspension or directory refresh.
            val frozen = next.target.mapNotNull { peer ->
                if (peer.entry == place.entry) null else trust.eligible(peer)?.let { peer.entry to it.frozen() }
            }.toMap()
            candidate = Candidate(next, next.kind, trust, frozen)
        }
        candidate?.let {
            verify(it.preparing(next))
            it.rotation?.observe(next.challenges, it.entries.indexOf(place.entry))
        }
        checkAddition()
        if (!entered && candidate != null) {
            val native = core
            withContext(preparation) {
                native.callEmpty(Op.ROOM_ENTER, place.room.utf8(), next.session.unhex(), place.entry.unhex(), own.bundle.wire)
            }
            if (stopped || native !== core) return
            checkDeadlines()
            verify(state === next)
            entered = true
            authorize()
        }
        updateReports()
        refresh()
    }

    private fun sameBase(c: Candidate, input: RoundInputs): Boolean {
        val live = activeInput ?: return false
        val snapshot = state ?: return false
        return c.baseInput === live && c.base == active && c.baseHash == confirmation &&
            snapshot.hash == confirmation && authorizedRound && live.matches(snapshot, place) &&
            input.batch.site == api.site && input.place == place && input.base == live.id &&
            input.session == live.session && input.revision == live.revision &&
            input.roster.contentEquals(live.roster) && input.rosterHash.contentEquals(live.rosterHash)
    }

    /** Only the ordered reader may consume the decision. While waiting for chat
     * sealing a rotation base can still renew, be suspended by a 409 or be revoked. */
    private suspend fun activate(c: Candidate, next: GroupSnapshot, arrived: Long, init: RotationInit?) {
        val grace = next.switchGrace ?: invalid()
        val deadline = c.deadline ?: invalid()
        val built = c.built ?: invalid()
        val tags = c.tags ?: invalid()
        val input = c.input ?: invalid()
        val native = core
        val previous = active
        fun validate() {
            checkDeadlines()
            verify(native === core && c.owner === native && !permitDenied && candidate === c &&
                c.input === input && c.built === built && c.acceptBody != null && committing(c, next) &&
                trustsTarget(c) && readyLinks(c) && c.trustBoxes != null && c.hasPlace() && removal == null &&
                input.matches(next, place) && trust.login(api) && trust.site == api.site &&
                (init == null || sameBase(c, input)), "GROUP_STATE_CHANGED")
        }
        validate()
        c.deciding = true
        c.worker?.cancel()
        if (init == null && previous != null && !awaitingSwitch) {
            cancelRenewal()
            suspendSending(previous, grace > 0)
        }
        // The same devices still have an uninterrupted old grant. Let the
        // recorder reach the decision's hardware head before taking the lock.
        // The elapsed time is charged against every original deadline.
        val handoff = if (init?.ttl != null && permitted) {
            val now = elapsed()
            val firstEnd = minOf(trust.until, deadline, (c.rotation ?: invalid()).frozen + init.ttl)
            if (minOf(lease ?: 0, keyDeadline ?: 0) - now > 300 && firstEnd - now > 1300)
                prepareCapture?.invoke() else null
        } else null
        var first: FirstPermit? = null
        var installedAt = 0L
        sealing.withLock {
            validate()
            val refs = next.members.map { m ->
                if (m.entry == place.entry) own.ref else trust.established(m, c.peers[m.entry])?.ref ?: invalid("IDENTITY_CHANGED")
            }
            val checked = RoundInputs(api.site, place, c.session, c.id, c.kind, c.base, c.revision, c.target, refs)
            verify(checked.rosterHash.contentEquals(input.rosterHash) && checked.target.contentEquals(input.target) &&
                checked.roster.contentEquals(input.roster), "IDENTITY_CHANGED")
            setCandidateMask(c)
            val continuous = init != null && permitted
            val receive = if (awaitingSwitch) graceUntil else if (permitted && entries.size > 1) lease ?: 0 else 0
            val priorPeers = if (awaitingSwitch) gracePeers else entries.toSet() - place.entry
            cancelRenewal()
            // No suspension, publication or network work between the last
            // eligibility check and the complete replacement of the actor state.
            native.callEmpty(Op.SWITCH_BEGIN, input.round)
            val ns = elapsedNanos?.invoke()
            val h = ns?.div(1_000_000) ?: elapsed()
            val ceil = if (ns == null || ns % 1_000_000 == 0L) h else h + 1
            verify(arrived in 0..h && h <= Long.MAX_VALUE - 5000 && deadline > ceil && trust.until > ceil)
            val oldUntil: Long
            if (init != null) {
                val rotation = c.rotation ?: invalid()
                val window = RotationWindow(rotation.requested, rotation.frozen, arrived, h,
                    trust.until, deadline, keyDeadline ?: invalid(), receive, grace, continuous, ceil)
                oldUntil = window.oldUntil
                val result = native.rotateActivate(input, built.hash, tags, window.graceMs, window.encode(init))
                afterRotationInstall()
                installedAt = System.nanoTime()
                if (result.grantMs > 0) handoff?.installed?.invoke(installedAt)
                first = window.installed(init.ttl, result, elapsed())
            } else {
                val remaining = (minOf(receive, arrived + grace, trust.until, deadline) - ceil).coerceIn(0, 1000)
                native.callEmpty(Op.ACTIVATE, input.round, built.hash, tags, remaining.be())
                oldUntil = if (remaining > 0) h + remaining else 0
            }
            validate()
            graceUntil = minOf(oldUntil, trust.until)
            gracePeers = if (graceUntil > elapsed()) priorPeers else emptySet()
            previous?.let { retiredChatRound = it }
            links.putAll(c.links)
            pinned.putAll(c.peers)
            state = next
            active = c.id
            activeInput = input
            activeMask = checkNotNull(c.mask)
            awaitingSwitch = false
            confirmation = built.hash.hex()
            entries = c.entries
            hardDeadline = deadline
            lease = first?.deadline?.coerceAtMost(trust.until)
            continuousFrom = previous.takeIf { lease != null }
            sample = when {
                lease != null -> init?.rotation?.copy(expires = checkNotNull(lease))
                init != null -> sample
                else -> null
            }
            reports = first?.let { permit ->
                (entries - place.entry).zip(permit.audio).mapNotNull { (entry, audio) ->
                    audio?.let { entry to (it to permit.proof) }
                }.toMap()
            }.orEmpty()
            candidate = null
            retryingRequest = null
        }
        // The old sender has an immutable capture round. Arm the warning before
        // changed() can let the media worker install a new sender.
        val event = sampleSecurity(input, first?.proof ?: Long.MAX_VALUE)
        checkDeadlines()
        if (continuousFrom != null && permitted) handoff?.start?.invoke(installedAt)
        updateReports()
        refresh(event)
        if (!stopped && activeInput === input && !awaitingSwitch) renew(input)
    }

    private fun revoke() {
        cancelRenewal()
        continuousFrom = null
        reports = emptyMap()
        awaitingSwitch = false
        permitDenied = false
        if (removal == null) removalDeadline = null
        active?.let { retiredChatRound = it }
        active = null
        activeInput = null
        activeMask = null
        securityTracker.retire()
        confirmation = null
        entries = emptyList()
        lease = null
        sample = null
        hardDeadline = null
        graceUntil = 0
        gracePeers = emptySet()
    }

    // Do not wait for a BUILD to release the room lock on the UI thread.
    // This dispatcher also serializes cleanup before the next ROUND_START.
    private fun cleanup(work: (NativeCore) -> Unit) {
        val owner = core
        scope.launch(preparation) {
            try { work(owner) }
            catch (e: Exception) { withContext(actor) { if (owner === core) fail(e) } }
        }
    }
    private fun retireActive() {
        val round = active ?: return
        core.callEmpty(Op.SUSPEND, round.unhex(), byteArrayOf(0))
        revoke()
        cleanup { it.callEmpty(Op.RETIRE) }
        refresh()
    }
    private fun removePeer(entry: String) {
        pinned.remove(entry)
        if (entered) cleanup { it.callEmpty(Op.REMOVE, entry.unhex()) }
        links.remove(entry)
    }
    private fun invalidateRoster(removed: Set<String>) {
        if (removalDeadline == null) removalDeadline = elapsed() + 3000
        removal = removal.orEmpty() + removed
        retireActive()
        candidate?.let { abandon(it) }
        removed.forEach(::removePeer)
        updateReports()
        refresh()
    }

    /** Serialize text and descriptors on one sender chain. Never replay a spent step. */
    suspend fun send(to: RoomAudience, data: ByteArray, file: Boolean = false) = sending.withLock {
        checkDeadlines()
        verify(permitted && to == audience, "RECIPIENTS_CHANGED")
        val input = activeInput ?: invalid("CHAT_NOT_READY")
        val round = input.id
        val native = core
        // Once sealed, cancelling the caller (e.g. a stopped upload) must not discard this receipt.
        withContext(NonCancellable) {
            try {
                val packet = sealing.withLock {
                    verify(activeInput === input && core === native && permitted && to == audience, "RECIPIENTS_CHANGED")
                    withContext(Dispatchers.Default) { native.call(if (file) Op.CHAT_FILE else Op.CHAT_TEXT, data) }
                }
                verify(activeInput === input && core === native && permitted && to == audience, "RECIPIENTS_CHANGED")
                api.group(place, "chat", round, fields("data" to packet))
                verify(!stopped, "GROUP_STATE_CHANGED")
            } catch (e: Exception) {
                if (e is ChirpException && e.code == "NATIVE_FAILURE") fail(e)
                if (activeInput === input && core === native && !awaitingSwitch) {
                    cancelRenewal()
                    try { superseded(round, true, ChirpException("CHAT_SEND_FAILED")) }
                    catch (other: Exception) { if (activeInput === input && core === native) fail(other) }
                }
                throw e
            }
            Unit
        }
    }
    private fun suspendSending(round: String, keepReceiving: Boolean) {
        val keep = keepReceiving && candidate?.base == round &&
            candidate?.kind in setOf(RoundKind.add, RoundKind.rotate)
        core.callEmpty(Op.SUSPEND, round.unhex(), byteArrayOf(if (keep) 1 else 0))
        graceUntil = if (keep && permitted) minOf(lease ?: 0, hardDeadline ?: 0, trust.until) else 0
        gracePeers = if (keep) entries.toSet() - place.entry else emptySet()
        awaitingSwitch = true
        securityTracker.retire()
        hardDeadline = keyDeadline
        lease = null
        if (!keepReceiving || candidate?.kind != RoundKind.rotate) sample = null
        continuousFrom = null
        reports = emptyMap()
        refresh()
    }
    private suspend fun superseded(round: String, allow: Boolean, error: Exception) {
        val input = activeInput ?: return
        val owner = core
        permitDenied = !allow
        if (permitDenied && removalDeadline == null) removalDeadline = elapsed() + 3000
        suspendSending(round, allow && candidate?.accepting == true)
        val next = withTimeout(3000) { GroupSnapshot.parse(api.group(place, "state").obj(), elapsed()) }
        if (stopped || owner !== core || activeInput !== input || active != round) return
        checkDeadlines()
        val me = next.recipient(place.entry)
        if (next.session != state?.session || !me.admitted || me.account != local.account || me.device != local.id) throw error
        for (peer in next.members) {
            val old = members.find { it.entry == peer.entry } ?: continue
            if (!old.same(peer)) throw error
        }
        val removed = entries.toSet() - next.members.map { it.entry }.toSet()
        if (removed.isNotEmpty()) { invalidateRoster(removed); return }
        if (next.active == round) throw error
        if (next.active == null) { invalidateRoster(emptySet()); return }
        val c = candidate ?: throw error
        if (!allow || !c.hasPlace() || !trustsTarget(c) || !readyLinks(c) || !committing(c, next)) throw error
    }
    private fun cancelRenewal() {
        val old = renewal ?: return
        renewal = null
        old.job.cancel()
    }

    /** Join at most one early refresh. Do not spend a healthy base waiting on
     * a stuck HTTP request. A genuinely short lease must renew or expire. */
    private suspend fun beforeAccept(c: Candidate) {
        val loop = renewal ?: invalid("GROUP_STATE_CHANGED")
        if (!loop.dueSoon(elapsed(), lease)) return
        val completed = loop.completion
        if (!loop.inFlight) loop.notifyChange()
        withTimeoutOrNull(300) { completed.await() }
        while (true) {
            current(c)
            verify(loop === renewal && activeInput === c.baseInput, "GROUP_STATE_CHANGED")
            if (lease == null || checkNotNull(lease) - elapsed() > 1000) return
            loop.completion.await()
        }
    }

    private fun renew(input: RoundInputs) {
        cancelRenewal()
        val round = input.id
        val native = core
        val loop = PermitLoop(continuousFrom != null, input.peers)
        renewal = loop
        fun current() = !stopped && core === native && renewal === loop && activeInput === input && !awaitingSwitch
        loop.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (isActive && current()) {
                    checkDeadlines()
                    verify(matches, "GROUP_STATE_CHANGED")
                    val sequence = loop.begin()
                    fun ownsRequest() = isActive && current() && loop.inFlight && sequence == loop.sequence
                    val start = elapsed()
                    val request = audioReports.freeze({ if (permitted) localAudio() else null }) { state ->
                        checkDeadlines()
                        verify(ownsRequest() && matches, "GROUP_STATE_CHANGED")
                        native.beginPermit(input, state).also { permitSampled?.invoke(state) }
                    }
                    val success = request.use { req ->
                        if (!ownsRequest()) return@launch
                        val grant = try {
                            api.permit(place, input.session, round, req.upload, start, elapsed)
                        } catch (e: RoundReplacement) {
                            if (!ownsRequest()) return@launch
                            checkDeadlines()
                            val c = candidate ?: invalid("INVALID_MEDIA_LEASE")
                            verify(matches && c.preparing(checkNotNull(state)) && c.hasPlace() && c.baseInput === input &&
                                c.kind in setOf(RoundKind.add, RoundKind.rotate) && c.trustBoxes != null &&
                                trustsTarget(c) && readyLinks(c) && c.accepting && c.session == input.session &&
                                c.base == round && c.id == e.round && c.built?.hash?.hex() == e.hash &&
                                c.acceptBody != null && c.tags != null, "INVALID_MEDIA_LEASE")
                            suspendSending(round, true)
                            return@launch
                        } catch (e: Exception) {
                            if (!ownsRequest()) return@launch
                            if (e.denial) {
                                superseded(round, false, e)
                                return@launch
                            }
                            if (!e.retryPermit) throw e
                            checkDeadlines()
                            null
                        }
                        if (!ownsRequest()) return@launch
                        grant != null && install(grant, input, req.ticket)
                    }
                    if (!ownsRequest()) return@launch
                    val evidence = listOfNotNull(securityTracker.expires, reports.values.minOfOrNull { it.second }).minOrNull()
                    loop.complete(start, elapsed(), success, evidence)
                    while (isActive && current()) {
                        val wait = loop.next - elapsed()
                        if (wait <= 0 || withTimeoutOrNull(wait) { loop.wake.receive() } != null) break
                    }
                }
            } catch (e: Exception) {
                if (isActive && renewal === loop && activeInput === input && !stopped) fail(e)
            }
        }
        loop.job.start()
    }

    // The actor owns ticket consumption and projection together. No old 65
    // may resume during 68/76, overwrite the new lease or clear a new report.
    private fun install(grant: MediaPermit, input: RoundInputs, ticket: ByteArray): Boolean {
        checkDeadlines()
        val peers = entries - place.entry
        verify(matches && activeInput === input && peers.size == input.peers, "INVALID_MEDIA_LEASE")
        val now = elapsed()
        if (grant.deadline <= now) return false
        val audio = core.finishPermit(input, ticket, grant)
        checkDeadlines()
        val until = minOf(grant.deadline, hardDeadline ?: invalid(), trust.until)
        verify(elapsed() < until, "GROUP_LEASE_EXPIRED")
        lease = until
        sample = grant.rotation
        reports = peers.zip(audio).mapNotNull { (peer, row) ->
            row?.let { peer to (it.first to minOf(now + it.second, until)) }
        }.toMap()
        val event = sampleSecurity(input)
        checkDeadlines()
        refresh(event)
        return true
    }

    private class Flight(val number: Int, val data: ByteArray)
    private class PairLink(val credential: Authorized, var outbound: Flight?) {
        val received = mutableMapOf<Int, ByteArray>()
        var established = false
    }
    private class Built(val welcome: ByteArray, val hash: ByteArray, val ready: ByteArray)
    private inner class Candidate(
        snapshot: GroupSnapshot, val kind: RoundKind, val selected: RoomTrust, val peers: Map<String, Authorized>,
    ) {
        val id = checkNotNull(snapshot.candidate)
        val session = snapshot.session
        val revision = snapshot.revision
        val base = snapshot.active
        val baseHash = snapshot.hash
        val baseInput = activeInput
        val owner = core
        val rotation = if (kind == RoundKind.rotate) RotationExchange() else null
        var acceptBody: ByteArray? = null
        val target = snapshot.target.toList()
        val entries = target.map { it.entry }
        val applicant = target.firstOrNull { !it.admitted }?.entry
        var deadline: Long? = null
        var worker: Job? = null
        var dirty = false
        val newLinks = mutableSetOf<String>()
        val incoming = mutableMapOf<String, Flight>()
        val links = mutableMapOf<String, PairLink>()
        fun link(entry: String) = links[entry] ?: this@GroupSession.links[entry]
        val confirmation = RoundConfirmation()
        val accepting get() = confirmation.possible
        var deciding = false
        var offer: Pair<ByteArray, ByteArray>? = null
        var offered = false
        var consent: ByteArray? = null
        var consented = false
        var input: RoundInputs? = null
        var built: Built? = null
        var mask: Int? = null
        var trustBoxes: List<ByteArray>? = null
        var published = false
        var ready = false
        var tags: ByteArray? = null
        fun hasPlace() = applicant == null || requests.any { it.id == applicant && it.status == WaitingStatus.preparing }
        fun preparing(s: GroupSnapshot) = s.session == session && id == s.candidate && revision == s.revision && kind == s.kind &&
            base == s.active && baseHash == s.hash && target.sameDevices(s.target) && target.indices.all { target[it].admitted == s.target[it].admitted } &&
            (tags == null && rotation?.challenge == null || s.verifyReady)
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
        verify(entry != place.entry && n in 1..3 && data.size in 1..4096 && trustsTarget(c) && ((n == 2) == (local.id < peer.device)))
        verify(entry !in links)
        val link = c.links[entry]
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
    private fun trustsTarget(c: Candidate) = c.selected.login === trust.login && trust.owns(own) &&
        c.peers.size == c.entries.size - 1 && c.target.all { m ->
            m.entry !in withdrawn && when (m.entry) {
                place.entry -> m.account == own.ref.account && m.device == own.ref.id
                else -> {
                    val peer = if (c.trustBoxes != null || m.entry in pinned) trust.pinned(m) else trust.eligible(m)
                    peer != null && peer.sameCredential(c.peers[m.entry]) &&
                        (m.entry !in pinned || trusts(m))
                }
            }
        }
    private fun readyLinks(c: Candidate) = c.incoming.isEmpty() && place.entry in c.entries && c.target.all { m ->
        val link = c.link(m.entry)
        m.entry == place.entry || link != null && link.established && link.outbound == null &&
            link.credential.sameCredential(c.peers[m.entry])
    }
    private fun checkAddition() {
        candidate?.let {
            if (it.kind == RoundKind.add && !trustsTarget(it)) {
                verify(!it.deciding && !awaitingSwitch, "GROUP_STATE_CHANGED")
                if (!it.accepting) cancelPreparation(it)
            }
        }
    }
    private fun abandon(c: Candidate) {
        if (candidate !== c) return
        c.worker?.cancel()
        abandoned.add(c.id)
        candidate = null
        if (c.deadline == null) return
        val tentative = c.newLinks.toList()
        cleanup { owner ->
            try { owner.callEmpty(Op.DISCARD, c.id.unhex()) } catch (e: ChirpException) {
                if (e.code != "NATIVE_REJECTED") throw e
            }
            for (entry in tentative) owner.callEmpty(Op.REMOVE, entry.unhex())
        }
    }
    private fun cancelPreparation(c: Candidate) {
        if (candidate !== c) return
        verify(!awaitingSwitch && !c.accepting, "GROUP_STATE_CHANGED")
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
                    if (isActive && current() && !e.denial && !e.transientRoom) fail(e)
                }
            }
        }
        refresh()
    }
    private class WaitForEvent : Exception()
    private fun schedule() {
        val c = candidate ?: return
        if (!entered || stopped || removal != null || awaitingSwitch || c.deciding || c.confirmation.finished) return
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
                        if (c.accepting) throw e
                        val transient = e.transientRoom || e is ChirpException && e.status in 500..599
                        val rejected = e is ChirpException && e.code in setOf("NATIVE_REJECTED", "INVALID_RESPONSE",
                            "TRUST_REPORT_INVALID", "TRUST_STORE_FULL", "TRUST_CHANGED", "VAULT_UNAVAILABLE",
                            "IDENTITY_CHANGED", "GROUP_STATE_CHANGED")
                        when {
                            c.kind == RoundKind.add && (transient || rejected || e.denial) -> {
                                requireFormalTrust()
                                cancelPreparation(c)
                            }
                            active == null && transient && e is ChirpException && e.status in setOf(409, 429) -> Unit
                            (transient || rejected) && permitted && c.entries == entries -> cancelPreparation(c)
                            else -> throw e
                        }
                    }
                }
            } catch (e: Exception) {
                if (isActive && candidate === c && !c.deciding && !stopped) fail(e)
            } finally { if (c.worker === coroutineContext[Job]) c.worker = null }
        }
        c.worker = worker
        worker.start()
    }
    private fun current(c: Candidate) {
        checkDeadlines()
        val s = state ?: invalid()
        verify(candidate === c && core === c.owner && !c.deciding && !awaitingSwitch && removal == null && s.candidate == c.id && c.preparing(s) &&
            trustsTarget(c) && c.hasPlace(), "GROUP_STATE_CHANGED")
    }
    private suspend fun <T> prepare(c: Candidate, work: (NativeCore) -> T): T {
        current(c)
        val owner = core
        val result = withContext(preparation) { work(owner) }
        current(c)
        return result
    }

    private suspend fun advance(c: Candidate) {
        fun retry(): Boolean {
            current(c)
            return true
        }
        if (c.confirmation.finished) return
        val round = c.id.unhex()
        if (c.deadline == null) {
            c.deadline = elapsed() + 120_000
            armExpiry()
            val selected = c.target.map { m -> if (m.entry == place.entry) own else c.peers.getValue(m.entry) }
            c.input = prepare(c) { native ->
                val refs = selected.map { peer ->
                    peer.bundle.verifyWith(native).also { verify(it == peer.ref, "IDENTITY_CHANGED") }
                }
                RoundInputs(api.site, place, c.session, c.id, c.kind, c.base, c.revision, c.target, refs)
                    .also { native.startRound(it) }
            }
        }
        val input = c.input ?: invalid()
        for (peer in c.target.filter { it.entry != place.entry }) {
            val e = peer.entry
            val auth = c.peers.getValue(e)
            val link = c.link(e)
            verify(link == null || auth.sameCredential(link.credential), "IDENTITY_CHANGED")
            val initiate = local.id < peer.device
            val inbound = c.incoming[e]
            if (inbound != null) {
                if (inbound.number == 1) {
                    c.newLinks.add(e)
                    val reply = prepare(c) { native ->
                        local.keys.peer().using { native.call(Op.PAIR_REPLY, round, e.unhex(), auth.bundle.wire, it, inbound.data) }
                    }
                    c.links[e] = PairLink(auth, Flight(2, reply)).apply { received[1] = inbound.data }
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
                c.links[e] = PairLink(auth, Flight(1, first))
            }
            val send = c.links[e]?.outbound ?: continue
            try {
                retryBusy(::retry) {
                    withTimeout(5_000) {
                        val reply = api.group(place, "pair", c.id, fields("session" to c.session.unhex(), "peer" to e,
                            "flight" to send.number, "data" to send.data))
                        verify(reply.obj().isEmpty())
                    }
                }
            } catch (error: ChirpException) {
                if (error.status != 409 || !error.transientRoom) throw error
                current(c)
                continue
            }
            current(c)
            c.links[e]?.outbound = null
        }
        if (!readyLinks(c)) return
        suspend fun request(op: String, fields: Fields = emptyMap()): Any? {
            current(c)
            if (op == "publish" || op == "ready") verify(c.built != null && c.trustBoxes != null && readyLinks(c))
            val result = try {
                retryBusy(::retry) {
                    withTimeout(5_000) { api.group(place, op, c.id, fields) }
                }
            } catch (e: ChirpException) {
                if (c.entries.size > 1 && e.status == 409 && e.code == "CONFLICT" &&
                    (op in setOf("offers", "consents", "welcome") ||
                        op == "offer" && c.entries.size > 2 && c.kind != RoundKind.rotate)) throw WaitForEvent()
                throw e
            }
            current(c)
            if (op in setOf("offer", "consent", "publish", "ready")) verify(result.obj().isEmpty())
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
                verify(Cbor.encode(offers[input.self]).contentEquals(offer.first))
                c.consent = prepare(c) { it.call(Op.CONSENT, round, Cbor.encode(offers)).bytes(32 * input.peers) }
            }
            request("consent", fields("data" to checkNotNull(c.consent)))
            c.consented = true
        }
        val built = c.built ?: run {
            val tags = request("consents").bytes(32 * input.peers)
            val material = if (creator == place.entry) {
                Cbor.encode(c.entries.drop(1).map { e ->
                    request("packages", fields("peer" to e)).bytes().also { verify(it.size in 1..32768) }
                })
            } else request("welcome").bytes().also { verify(it.size in 1..256 * 1024) }
            prepare(c) {
                it.call(Op.BUILD, round, tags, material).using { wire ->
                    val v = Cbor.decode(wire).array(3)
                    val welcome = v[0].bytes()
                    verify(if (creator == place.entry && input.peers > 0) welcome.size in 1..256 * 1024 else welcome.isEmpty())
                    Built(welcome, v[1].bytes(48), v[2].bytes(32 * input.peers))
                }
            }.also { c.built = it; changed() }
        }
        if (c.trustBoxes == null) {
            // Re-read the live candidate at each sync boundary. No media or native lock across persistence.
            val version = c.selected.pinBuilt(input.batch) {
                val snapshot = state
                if (!stopped && api.isOpen && candidate === c && c.built === built && snapshot != null &&
                    c.preparing(snapshot) && removal == null && !awaitingSwitch && c.hasPlace() &&
                    elapsed() < minOf(c.deadline ?: 0L, trust.until) && trustsTarget(c) && readyLinks(c)) input.batch
                else null
            }
            current(c)
            verify(version == trust.version && c.hasPlace() && readyLinks(c), "GROUP_STATE_CHANGED")
            setCandidateMask(c)
            c.trustBoxes = prepare(c) { it.trustReady(input) }
            current(c)
        }
        if (place.entry == creator && !c.published) {
            request("publish", fields("data" to built.welcome))
            c.published = true
        }
        if (!c.ready) {
            request("ready", readyFields(built.hash, built.ready, c.trustBoxes, input.peers))
            c.ready = true
        }
        val rotation = c.rotation
        if (state?.verifyReady == true && c.tags == null) {
            val query = rotation?.request(elapsed()) { core.rotateChallenge(input) }.orEmpty()
            val reply = try {
                request("readies", query)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (rotation == null || !e.transientRoom || e.busy) throw e
                current(c)
                request("readies", query)
            }
            val inbox = Readies.parse(reply, input.peers)
            prepare(c) { it.verifyReady(input, built.hash, inbox) }
            c.tags = inbox.data
        }
        if (c.tags == null || rotation != null && rotation.challenges == null) return
        if (rotation != null && c.acceptBody == null) beforeAccept(c)
        c.confirmation.confirm(recheck = {
            current(c)
            verify(state?.verifyReady == true && c.ready && readyLinks(c))
            if (rotation != null) verify(sameBase(c, input))
            // 72, the actual controls and 75 see the same live row. Rechecking
            // on retry must never replace the first ciphertext or its clock.
            setCandidateMask(c)
            core.checkTrust(input)
            if (c.acceptBody == null) {
                val body = place.fields + fields("round" to c.id, "hash" to built.hash)
                val boxes = rotation?.let {
                    audioReports.freeze({ if (permitted) localAudio() else null }) { code ->
                        current(c)
                        verify(sameBase(c, input))
                        it.freeze(elapsed()) { challenges -> core.rotateReport(input, challenges, code) }
                    }
                }
                c.acceptBody = Cbor.encode(if (boxes == null) body else body + ("rotate_boxes" to boxes), 4096)
            }
            current(c)
        }) { written ->
            val wire = checkNotNull(c.acceptBody)
            val result = withTimeout(5_000) {
                withContext(RequestWritten("/room/group/accept", wire, written)) {
                    api.post("/room/group/accept", Cbor.decode(wire).obj())
                }
            }
            current(c)
            verify(result.obj().isEmpty())
        }
    }
}
