package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.RoomTrust
import cn.youzifeile.chirp.media.sameCredential
import java.io.IOException
import java.net.ProtocolException
import java.nio.charset.CharacterCodingException
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val Exception.interruption: Boolean get() = when (this) {
    is ChirpException -> when (code) {
        "PROFILE_REQUIRED", "PROFILE_MISMATCH", "MAINTENANCE" -> false
        "CLIENT_NETWORK_FAILURE", "CLIENT_NETWORK_TIMEOUT", "CLIENT_NETWORK_UNAVAILABLE", "CLIENT_RATE_LIMITED",
        "TUNNEL_CLOSED", "TUNNEL_INTERRUPTED" -> true
        else -> status in 500..599
    }
    // Certificate, framing and text validation failures also subclass IOException.
    // They must never prompt a continuity retry or retain a malformed directory.
    is SSLException, is ProtocolException, is CharacterCodingException -> false
    is IOException, is TimeoutCancellationException -> true
    else -> false
}

/** A locally elapsed lease can be revalidated. A stale signature or version may never take this path. */
internal class ExpiredAuthorization : ChirpException("AUTHORIZATION_STALE")

internal fun Directory.checkDeadline(elapsed: Long, wallMs: Long) {
    if (elapsed >= until || wallMs >= wallUntilMs) throw ExpiredAuthorization()
}

internal data class SignedIn(
    val ref: DeviceRef, val admin: Boolean, val lobby: Lobby, val profiles: Map<String, Profile>,
    val allowed: Map<String, DeviceRef>, val friends: FriendList,
    val certificateExpiry: Long?,
    val blocked: Map<String, BlockedDevice> = emptyMap(), val trustUsed: Int = 0,
    val verificationLogin: VerificationLogin = VerificationLogin(),
) {
    val me get() = profiles.getValue(ref.account)
    fun trusted(friend: Friend) = allowed[friend.ref.id] == friend.ref && friends.known(friend.ref) != null
    fun verificationLabel(peer: DeviceRef) = friends.entries.firstOrNull { it.ref.account == peer.account }?.label
        ?: profiles[peer.account]?.name.orEmpty()
}

internal fun Map<String, Profile>.mergeProfiles(rows: List<Profile>): Map<String, Profile> =
    rows.associate { incoming ->
        val old = this[incoming.id]
        incoming.id to (old?.takeIf { it.revision >= incoming.revision } ?: incoming)
    }

internal data class PinPeer(val entry: String, val ref: DeviceRef)
internal data class PinBatch(
    val site: Site, val owner: String, val session: String, val candidate: String, val peers: List<PinPeer>,
)

/** Capture the exact pair and local decision before either relay request. */
internal class VerificationStart(
    val room: RoomVerification, private val state: () -> VerificationState,
    private val unchanged: () -> Boolean, private val release: (VerificationStart) -> Unit,
) : AutoCloseable {
    @Volatile private var closed = false
    private var invitation: String? = null
    fun bind(id: String) {
        verify(invitation == null && entryIDPattern.matches(id), "VERIFICATION_ENDED")
        invitation = id
    }
    fun checkId(id: String) = verify(invitation == id, "VERIFICATION_ENDED")

    fun requireLive(): VerificationState {
        verify(!closed, "VERIFICATION_ENDED")
        return state().also { verify(it != VerificationState.Ended, "VERIFICATION_ENDED") }
    }
    fun requireCurrent(): VerificationState {
        val status = requireLive()
        verify(unchanged(), "TRUST_CHANGED")
        return status
    }

    // Never wait under ActiveAccount.updates. The new candidate may need it for BUILD.
    suspend fun awaitReady(check: () -> Unit) {
        while (true) {
            currentCoroutineContext().ensureActive()
            check()
            if (requireCurrent() == VerificationState.Ready) return
            delay(50)
        }
    }
    override fun close() {
        closed = true
        release(this)
    }
}

/**
 * One connection and one authenticated device. The owner serializes all mutations on its
 * dispatcher. A slow avatar or directory read must never extend a signed authorization.
 */
internal class ActiveAccount(
    val api: Gateway,
    val local: LocalDevice,
    val login: Login,
    private val pins: Pins,
    private val elapsed: () -> Long,
    private val deny: (String, String?) -> Unit,
) {
    private var stopped = false
    // A resumed login can have the same site, account, device and credential.
    private val roomLogin: (Gateway) -> Boolean = { it.core === api.core }
    val verificationLogin = VerificationLogin()
    private val verifying = java.util.concurrent.ConcurrentHashMap.newKeySet<VerificationStart>()
    private val obsoleteInvitations = mutableSetOf<String>()
    private val invitationDeadlines = mutableMapOf<String, Long>()
    private val removals = mutableMapOf<String, Long>()
    private val pendingWrites = mutableMapOf<String, Int>()
    private var preview: ForgetPreview? = null
    var roomDevices: () -> Set<String> = { emptySet() }
    private data class Grant(
        val directory: Directory, val trust: TrustSnapshot, val removed: Map<String, String>,
        val friends: FriendList = trust.book.friends(trust.version, directory, removed),
    )
    private var grant: Grant? = null
    private val directory get() = grant?.directory
    private var profiles = emptyMap<String, Profile>()
    private var lobby: Lobby? = null
    private var syncInvalid = false
    private var endSession: ((Exception) -> Unit)? = null
    private val sync = TrustSync(api, local.ref, local.sync, pins) {
        if (!stopped && !syncInvalid) {
            syncInvalid = true
            endSession?.invoke(ChirpException("TRUST_SYNC_INVALID"))
        }
    }
    // Directory scans, signed peer checks, edits and local decisions share one writer.
    // Urgent denials bypass this mutex and can only shrink the current grant.
    private val updates = Mutex()
    private val deniedDevices = mutableSetOf<String>()
    private val deniedAccounts = mutableSetOf<String>()
    private var selfDenied = false
    private var historyFailure: Exception? = null
    val administration = if (login.admin) Administration(api, elapsed) else null
    val authority = Authority(api, pins, elapsed, onFailure = { error ->
        // The final guarded write can also encounter an expired session or a closed tunnel.
        if (!stopped && historyFailure == null && error !is ExpiredAuthorization &&
            !(error is ChirpException && error.code == "TUNNEL_CLOSED")) {
            historyFailure = error
            endSession?.invoke(error)
        }
    }, onConflict = ::quarantine, onDeny = ::applyDenial)
    var changed: () -> Unit = {}
    var trustChanged: (RoomTrust) -> Unit = {}

    private fun quarantine(account: String, device: String?) {
        val old = grant ?: return
        val restricted = old.directory.quarantine(account, device)
        if (restricted === old.directory) return
        grant = old.copy(directory = restricted)
        deny(account, device)
        if (restricted.match(local.ref) == null) {
            syncInvalid = true
            endSession?.invoke(ChirpException("IDENTITY_CHANGED"))
        } else {
            trustChanged(trust())
            changed()
        }
    }

    private fun applyDenial(account: String, device: String?) {
        if (stopped) return
        val added = if (device == null) deniedAccounts.add(account) else deniedDevices.add(device)
        if (!added) return
        if (account == local.account && (device == null || device == local.id)) selfDenied = true
        grant = grant?.let { it.copy(directory = it.directory.restrict(deniedAccounts, deniedDevices)) }
        deny(account, device)
        if (selfDenied) endSession?.invoke(ChirpException("IDENTITY_BLACKLISTED"))
        else if (grant != null) {
            trustChanged(trust())
            changed()
        }
    }

    fun canRestore(error: Exception) = !stopped && !selfDenied && !syncInvalid && historyFailure == null &&
        (error is ExpiredAuthorization || error.interruption)

    private fun checkSession() {
        verify(!stopped, "SESSION_ENDED")
        historyFailure?.let { throw it }
        verify(!syncInvalid, "TRUST_SYNC_INVALID")
        verify(!selfDenied, "IDENTITY_BLACKLISTED")
        verify(api.isOpen, "TUNNEL_CLOSED")
        directory?.checkDeadline(elapsed(), System.currentTimeMillis())
    }
    fun check() {
        checkSession()
        verify(directory != null, "AUTHORIZATION_STALE")
    }
    val authorization: Directory
        get() {
            check()
            return checkNotNull(directory)
        }
    fun trust(): RoomTrust {
        val signed = authorization
        val current = checkNotNull(grant)
        return RoomTrust(api.site, signed, current.friends, elapsed, book = current.trust.book,
            deniedAccounts = deniedAccounts.toSet(), deniedDevices = deniedDevices.toSet(), profiles = { profiles },
            login = roomLogin, verificationLogin = verificationLogin,
            live = { !stopped && !selfDenied && !syncInvalid && historyFailure == null && api.isOpen },
            refreshDirectory = ::refreshRoomDirectory,
            pin = { batch, live -> pinBuilt(signed, batch, live) })
    }
    fun snapshot(): SignedIn {
        val current = authorization
        val latest = checkNotNull(lobby)
        val visible = latest.invitations.filter { it.id !in obsoleteInvitations && elapsed() < (invitationDeadlines[it.id] ?: 0L) }
        return SignedIn(local.ref, login.admin, latest.copy(invitations = visible), profiles,
            current.allowed.mapValues { it.value.ref }, checkNotNull(grant).friends,
            api.onlineExpiry.takeIf { login.admin }, current.blocked, checkNotNull(grant).trust.used, verificationLogin)
    }

    /** Nothing is published until every required read and the exact-device comparison succeed. */
    suspend fun load(): Authorized {
        refreshTrust()
        refreshProfiles()
        apply(api.lobby(local.account))
        return authorization.match(local.ref) ?: invalid("IDENTITY_CHANGED")
    }

    private fun apply(update: Lobby) {
        check()
        val old = lobby?.maintenance
        verify(old == null || update.maintenance.revision > old.revision || update.maintenance == old, "INVALID_RESPONSE")
        // The server expires friend exchanges ten minutes after open. No creation
        // time travels on the wire. First observation is only a local upper bound.
        val now = elapsed()
        val ids = update.invitations.map { it.id }.toSet()
        invitationDeadlines.entries.removeAll { it.key !in ids && it.value <= now }
        for (invite in update.invitations) invitationDeadlines.putIfAbsent(invite.id, now + FRIEND_LIFETIME_MS)
        lobby = update
        apply(update.me)
        changed()
    }
    suspend fun refreshLobby() {
        check()
        val previous = lobby
        val snapshot = api.lobby(local.account)
        check()
        // An intervening ordered event wins over a delayed manual read.
        if (lobby === previous) apply(snapshot)
    }

    suspend fun findInvitation(room: RoomVerification): Invitation? {
        verify(room.login === verificationLogin && room.site == api.site && room.local == local.ref, "VERIFICATION_ENDED")
        allowed(room.peer)
        val previous = lobby
        val fresh = api.lobby(local.account)
        if (lobby === previous) apply(fresh)
        allowed(room.peer)
        val match = fresh.incoming(room) ?: return null
        return match.takeIf { snapshot().lobby.incoming(room) == match }
    }

    suspend fun requireInvitation(room: RoomVerification, invitation: Invitation): Long {
        verify(invitation.id !in obsoleteInvitations && room.matches(invitation) && findInvitation(room) == invitation,
            "VERIFICATION_ENDED")
        return invitationDeadlines.getValue(invitation.id)
    }

    fun consumeInvitation(id: String) {
        if (!stopped && obsoleteInvitations.add(id)) changed()
    }

    fun apply(profile: Profile) {
        check()
        val old = profiles[profile.id] ?: return
        if (profile.revision > old.revision) {
            profiles = profiles + (profile.id to profile)
            changed()
        }
    }
    suspend fun refreshProfiles() {
        val rows = try { api.profiles(local.account) }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e.interruption && profiles.isNotEmpty() && api.isOpen) return
            throw e
        }
        check()
        profiles = profiles.mergeProfiles(rows)
        changed()
    }
    // A quarantined peer must not extend the old grant or end an unrelated call.
    private suspend fun refreshRoomDirectory() {
        try { refreshTrust() } catch (e: ChirpException) {
            if (e.code != "IDENTITY_CHANGED" || directory?.conflicts.isNullOrEmpty()) throw e
            check()
        }
    }

    suspend fun refreshTrust() = updates.withLock {
        checkSession()
        val old = grant
        lateinit var baseline: TrustSnapshot
        val pending = authority.inspect(local.ref, old?.directory) {
            baseline = old?.trust ?: sync.read()
            baseline.book
        }
        checkSession()
        verify(pending.devices.getValue(local.id).bundle.wire.contentEquals(local.bundle.wire), "IDENTITY_CHANGED")
        val fresh = sync.read()
        fresh.book.bind(baseline.book, pending.devices.mapValues { it.value.ref }, ::quarantine)
        val removed = old?.removed ?: pins.removals(api.site, local.ref)
        val incoming = authority.commit(pending, ::checkSession).restrict(deniedAccounts, deniedDevices)
        install(Grant(incoming, fresh, removed))
    }

    private fun install(next: Grant) {
        // Single actor publication. Do not suspend between the last checks and the callbacks.
        checkSession()
        next.directory.checkDeadline(elapsed(), System.currentTimeMillis())
        verify(next.directory.match(local.ref) != null, "IDENTITY_BLACKLISTED")
        grant = next
        trustChanged(trust())
        changed()
    }

    private fun publish(fresh: TrustSnapshot) {
        val signed = authorization
        val old = checkNotNull(grant)
        fresh.book.bind(old.trust.book, signed.identities, ::quarantine)
        if (fresh != old.trust) install(Grant(signed, fresh, old.removed))
    }

    private fun allowed(ref: DeviceRef): Authorized {
        val signed = authorization
        verify(ref.account != local.account, "IDENTITY_CHANGED")
        verify(ref.id !in signed.blocked, "IDENTITY_BLACKLISTED")
        return signed.match(ref) ?: invalid("IDENTITY_CHANGED")
    }

    /** The room supplies the live built candidate again at each suspension boundary.
     * The snapshot it started with also binds the exact full credential used for BUILD. */
    private suspend fun pinBuilt(frozen: Directory, batch: PinBatch, live: () -> PinBatch?): Long {
        val expected = batch.copy(peers = batch.peers.toList())
        val peers = expected.peers
        verify(expected.site == api.site && expected.owner == local.account &&
            entryIDPattern.matches(expected.session) && entryIDPattern.matches(expected.candidate) &&
            peers.size <= 9 && peers.all { entryIDPattern.matches(it.entry) } &&
            peers.distinctBy { it.entry }.size == peers.size && peers.distinctBy { it.ref.id }.size == peers.size &&
            peers.distinctBy { it.ref.account }.size == peers.size,
            "GROUP_STATE_CHANGED")
        fun validate() {
            verify(live() == expected, "GROUP_STATE_CHANGED")
            verify(frozen.match(local.ref)?.sameCredential(authorization.match(local.ref)) == true, "IDENTITY_CHANGED")
            for (peer in peers) {
                val current = allowed(peer.ref)
                verify(current.sameCredential(frozen.match(peer.ref)), "IDENTITY_CHANGED")
            }
        }
        return writing(peers.map { it.ref.id }) {
            val version = sync.change(::validate, ::publish, pinning = true) { it.pin(peers.map(PinPeer::ref)) }
            validate()
            val stored = checkNotNull(grant).trust
            verify(stored.version == version && peers.all { peer ->
                stored.book.owners[peer.ref.id] == peer.ref.account && stored.book.matches(peer.ref)
            }, "TRUST_CHANGED")
            version
        }
    }

    // Announce a pending writer before it can suspend behind a cleanup.
    private suspend fun <T> writing(ids: List<String>, block: suspend () -> T): T {
        for (id in ids) pendingWrites[id] = (pendingWrites[id] ?: 0) + 1
        try { return updates.withLock { block() } }
        finally {
            for (id in ids) {
                val count = pendingWrites.getValue(id)
                if (count == 1) pendingWrites.remove(id) else pendingWrites[id] = count - 1
            }
        }
    }

    fun beginVerification(room: RoomVerification, state: () -> VerificationState): VerificationStart {
        check()
        val ref = room.peer
        verify(room.login === verificationLogin && room.site == api.site && room.local == local.ref, "IDENTITY_CHANGED")
        allowed(ref)
        val row = checkNotNull(grant).trust.book.accounts[ref.account] ?: invalid("IDENTITY_CHANGED")
        val device = row.devices[ref.id]
        verify(device?.certHash == ref.fingerprint && row.rootHash == rootHash(ref.root), "IDENTITY_CHANGED")
        verify(verifying.isEmpty(), "VERIFICATION_BUSY")
        val decision = removals[ref.id]
        val removed = checkNotNull(grant).removed[ref.id]
        val start = VerificationStart(room, {
            allowed(ref)
            // Do not allow a remove / re-verify cycle to revive an older exchange.
            verify(decision == removals[ref.id], "TRUST_CHANGED")
            state()
        }, {
            val next = checkNotNull(grant).trust.book.accounts[ref.account]
            val target = next?.devices?.get(ref.id)
            removed == checkNotNull(grant).removed[ref.id] && row.label == next?.label &&
                device == target && row.rootHash == next?.rootHash
        }, verifying::remove)
        verify(start.requireCurrent() == VerificationState.Ready, "VERIFICATION_ENDED")
        verifying.add(start)
        return start
    }

    suspend fun checkPeer(bundle: DeviceBundle, invited: VerificationStart): DeviceRef = updates.withLock {
        verify(invited in verifying, "VERIFICATION_ENDED")
        invited.requireCurrent()
        val target = invited.room.peer
        verify(bundle.account == target.account && bundle.account != local.account, "IDENTITY_CHANGED")
        sync.read(::publish)
        val book = checkNotNull(grant).trust.book
        if (!book.matchesRoot(bundle.account, bundle.root)) {
            quarantine(bundle.account, null)
            invalid("IDENTITY_CHANGED")
        }
        val ref = bundle.verifyWith(api.core)
        if (!book.matchesDevice(ref)) {
            quarantine(book.owners.getValue(ref.id), ref.id)
            invalid("IDENTITY_CHANGED")
        }
        verify(target == ref && allowed(ref).bundle.wire.contentEquals(bundle.wire), "IDENTITY_CHANGED")
        requirePeer(ref)
        invited.requireCurrent()
        ref
    }

    // A new sync pin discovered while /status was in flight must be checked
    // before advancing the account's revision floor, including during SAS.
    private suspend fun requirePeer(ref: DeviceRef) {
        allowed(ref)
        authority.requireCurrent(ref) { signed ->
            sync.read(::publish)
            verify(signed.sameCredential(allowed(ref)), "IDENTITY_CHANGED")
        }
        allowed(ref)
    }

    suspend fun edit(old: Friend, label: String?): Unit = writing(listOf(old.ref.id)) {
        check()
        verify(checkNotNull(grant).friends.known(old.ref) == old, "TRUST_CHANGED")
        if (label == null) {
            localDecision(old.ref, true)
            return@writing
        }
        sync.change({ check() }, ::publish) { it.rename(old, label.trim()) }
    }

    private suspend fun localDecision(ref: DeviceRef, removed: Boolean) = commitAuthorization {
        val updated = pins.setRemoved(api.site, local.ref, ref, removed)
        val current = checkNotNull(grant)
        if (removed) {
            removals[ref.id] = (removals[ref.id] ?: 0L) + 1
            lobby?.invitations?.filter { it.device == ref.id }?.forEach { obsoleteInvitations.add(it.id) }
        }
        install(Grant(current.directory, current.trust, updated))
    }

    private class RosterChanging : Exception()

    suspend fun save(proof: SasResult.Trusted, label: String, platform: String, current: () -> Unit): Long {
        val ref = proof.peer
        val invited = proof.invited
        val note = label.trim()
        verify(invited in verifying && invited.room.peer == ref, "VERIFICATION_ENDED")
        invited.checkId(proof.id)
        fun validate() {
            current()
            invited.requireLive()
        }
        fun ready() {
            validate()
            if (invited.requireCurrent() == VerificationState.Rebuilding) throw RosterChanging()
        }
        try {
            // A rebuild may start during a signed challenge or encryption. Release
            // the writer and retry only before submitting the compare-and-swap.
            var saved: Long? = null
            while (saved == null) {
                invited.awaitReady(current)
                try {
                    saved = writing(listOf(ref.id)) {
                        ready()
                        sync.change(::validate, ::publish, recheck = {
                            ready()
                            requirePeer(ref)
                            ready()
                        }, pinning = true, beforePut = ::ready) { it.verified(ref, note, platform) }
                    }
                } catch (_: RosterChanging) { /* no put was sent */ }
            }
            // The submitted bytes have been read back. Never replay them, even
            // when a departure or local edit overtook the receipt.
            while (true) {
                validate()
                val confirmed = writing(listOf(ref.id)) {
                    validate()
                    val stored = checkNotNull(grant)
                    val row = stored.trust.book.accounts[ref.account]
                    verify(row?.label == note && row.devices[ref.id] ==
                        TrustDevice(ref.fingerprint, TrustState.Verified, devicePlatform(platform)), "TRUST_CHANGED")
                    if (invited.requireLive() != VerificationState.Ready) return@writing false
                    if (stored.removed[ref.id] == ref.fingerprint) localDecision(ref, false)
                    validate()
                    verify(checkNotNull(grant).friends.known(ref)?.label == note, "TRUST_CHANGED")
                    invited.requireLive() == VerificationState.Ready
                }
                if (confirmed) return saved
                delay(50)
            }
        } finally { invited.close() }
    }

    private fun protectedDevices() = roomDevices() + pendingWrites.keys + verifying.map { it.room.peer.id } + local.id

    private fun usage(): TrustUsage {
        val current = checkNotNull(grant)
        return current.trust.usage(local.ref, authorization, current.removed, protectedDevices())
    }

    suspend fun trustUsage(): TrustUsage = updates.withLock {
        preview = null
        check()
        val fresh = sync.read(::publish)
        val eligible = usage()
        withContext(Dispatchers.Default) { eligible.measured(fresh, local.ref) }
    }

    suspend fun previewForget(version: Long, selected: List<SeenDevice>): ForgetPreview = updates.withLock {
        preview = null
        check()
        val fresh = sync.read(::publish)
        verify(version == fresh.version, "TRUST_CHANGED")
        val usage = usage()
        withContext(Dispatchers.Default) { fresh.preview(local.ref, usage, selected) }.also { preview = it }
    }

    suspend fun forgetSeen(confirmed: ForgetPreview): Unit = updates.withLock {
        val pending = preview
        preview = null
        verify(confirmed === pending, "TRUST_CHANGED")
        val selected = confirmed.selected
        fun validate() {
            val signed = authorization
            val busy = protectedDevices()
            verify(selected.all {
                val ref = signed.allowed[it.id]?.ref
                it.id !in busy && ref?.account == it.account && ref.fingerprint == it.fingerprint
            }, "TRUST_CHANGED")
        }
        sync.change(::validate, ::publish, expectedVersion = confirmed.version) { it.forget(usage(), selected) }
    }

    fun monitor(parent: CoroutineScope, ended: (Exception) -> Unit): Job {
        endSession = ended
        val dispatcher = parent.coroutineContext.minusKey(Job)
        val job = SupervisorJob(parent.coroutineContext[Job])
        val scope = CoroutineScope(dispatcher + job)
        fun watch(block: suspend CoroutineScope.() -> Unit) = scope.launch {
            try { block() }
            catch (e: Exception) { if (isActive && !stopped) ended(e) }
        }
        watch {
            api.events("/events") { event ->
                val snapshot = Lobby.parse(event, local.account)
                withContext(dispatcher) { ensureActive(); apply(snapshot) }
            }
        }
        watch { while (isActive) { delay(1000); check() } }
        fun repeatEvery(interval: Long, refresh: suspend () -> Unit) = watch {
            var next = elapsed() + interval
            while (isActive) {
                delay(next - elapsed())
                ensureActive()
                next = elapsed() + interval
                refresh()
            }
        }
        repeatEvery(20_000, ::refreshRoomDirectory)
        repeatEvery(20_000) { refreshProfiles() }
        return job
    }

    // A silent recovery may take ownership of the device and continuity bytes. It never carries a room.
    fun retire(retainDevice: Boolean) {
        stopped = true
        roomDevices = { emptySet() }
        preview = null
        verifying.clear()
        obsoleteInvitations.clear()
        invitationDeadlines.clear()
        endSession = null
        changed = {}
        trustChanged = {}
        administration?.close()
        if (!retainDevice) {
            local.close()
            login.continuity.fill(0)
        }
    }
}
