package cn.youzifeile.chirp.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun removalKey(site: Site, owner: DeviceRef) = "removed/${site.key}/${owner.account}/${owner.id}"

/** Stores only local metadata. Device signing, login, peer and sync secrets use a separate user-presence key. */
internal interface Records {
    suspend fun get(key: String): ByteArray?
    suspend fun set(key: String, value: ByteArray?)
    suspend fun setLocalTrust(site: Site, owner: DeviceRef, value: ByteArray) = set(removalKey(site, owner), value)
}

/** A complete server reply can revoke access. Finish the local check and commit
 * before honoring cancellation. No network request belongs inside this block. */
internal suspend fun <T> commitAuthorization(block: suspend () -> T): T {
    val result = withContext(NonCancellable) { block() }
    currentCoroutineContext().ensureActive()
    return result
}

internal data class History(val revision: Long = 0, val banned: Boolean = false, val revoked: Set<String> = emptySet()) {
    fun denies(id: String) = banned || id in revoked
    fun encode(): ByteArray {
        // One account may have all 8192 devices. Avoid a CBOR header per ID in the vault.
        val packed = ByteArray(revoked.size * 32)
        revoked.sorted().forEachIndexed { index, id -> id.unhex().copyInto(packed, index * 32) }
        return Cbor.encode(listOf(revision, banned, packed))
    }
    companion object {
        fun read(raw: ByteArray?): History {
            if (raw == null) return History()
            val row = Cbor.decode(raw).array(3)
            val packed = row[2].bytes()
            verify(packed.size % 32 == 0)
            val ids = List(packed.size / 32) { packed.toHexString(it * 32, it * 32 + 32) }
            verify(ids == ids.distinct().sorted())
            return History(row[0].number(), row[1].bool(), ids.toSet())
        }
    }
}

/** Recheck every floor after network I/O. Never roll back a denial on a late successful response. */
internal class Pins(private val storage: Records) {
    private val writer = Mutex()
    // A local write may fail after an authenticated /sync receipt. A later
    // retry may persist that exact version or a newer one, never roll back.
    private val unsaved = mutableMapOf<String, Pair<Long, String>>()
    private fun siteKey(site: Site) = "$APPLICATION_PROFILE/pin/" + sha384(site.pinAuthority.utf8()).hex()
    private fun revisionKey(site: Site, account: String) = "revision/${site.key}/$account"
    private fun directoryKey(site: Site) = "revisions/${site.key}"

    private suspend fun current(site: Site): Long {
        val data = storage.get(siteKey(site)) ?: return 0
        val row = Cbor.decode(data).array(3)
        verify(row[0].bytes(32).hex() == site.sid && row[1].bytes(48).hex() == site.pin, "SERVER_CONFIGURATION_CHANGED")
        return row[2].number().also { verify(it > 0) }
    }
    suspend fun floor(site: Site) = writer.withLock { current(site) }
    suspend fun remember(site: Site, generation: Long) = writer.withLock {
        val old = current(site)
        verify(generation > 0 && generation >= old, "AUTHORIZATION_STALE")
        if (generation > old) storage.set(siteKey(site), Cbor.encode(listOf(site.sid.unhex(), site.pin.unhex(48), generation)))
    }
    // A directory advances all its floors with a single AtomicFile replacement. Independent
    // device checks and urgent denials keep their per-account record and cannot be rolled back.
    private suspend fun revisions(site: Site): MutableMap<String, Long> {
        val result = mutableMapOf<String, Long>()
        val raw = storage.get(directoryKey(site)) ?: return result
        for (entry in Cbor.decode(raw).array()) {
            val row = entry.array(2)
            val revision = row[1].number()
            verify(revision > 0 && result.put(row[0].bytes(32).hex(), revision) == null)
        }
        return result
    }
    private suspend fun history(site: Site, account: String, floors: Map<String, Long>): History {
        val local = History.read(storage.get(revisionKey(site, account)))
        return local.copy(revision = maxOf(local.revision, floors[account] ?: 0))
    }
    suspend fun history(site: Site, account: String) = writer.withLock { history(site, account, revisions(site)) }

    suspend fun floors(site: Site, targets: List<StatusAccount>) = writer.withLock {
        val floors = revisions(site)
        targets.associate { it.account to history(site, it.account, floors).revision }
    }

    suspend fun commitDirectory(api: Gateway, observed: Map<String, Long>, prepare: (Map<String, History>) -> Directory) =
        writer.withLock {
            verify(api.generation == current(api.site), "AUTHORIZATION_STALE")
            val floors = revisions(api.site)
            var dirty = false
            val histories = observed.mapValues { (account, revision) ->
                val old = history(api.site, account, floors)
                verify(revision >= old.revision && revision > 0, "AUTHORIZATION_STALE")
                if (revision > old.revision) {
                    floors[account] = revision
                    dirty = true
                }
                old
            }
            val next = prepare(histories)
            currentCoroutineContext().ensureActive()
            if (dirty) storage.set(directoryKey(api.site), Cbor.encode(floors.map { listOf(it.key.unhex(), it.value) }))
            next
        }

    suspend fun record(api: Gateway, account: String, device: String?, revision: Long?, banned: Boolean, revoked: Boolean) =
        writer.withLock {
            verify(api.generation == current(api.site) && (device != null || (banned && !revoked)), "AUTHORIZATION_STALE")
            val old = history(api.site, account, revisions(api.site))
            val next = History(maxOf(revision ?: 0, old.revision), old.banned || banned,
                if (revoked && device != null) old.revoked + device else old.revoked)
            if (next != old) storage.set(revisionKey(api.site, account), next.encode())
            verify(revision == null || revision >= old.revision, "AUTHORIZATION_STALE")
            verify(banned || revoked || (device != null && !next.denies(device)), "IDENTITY_BLACKLISTED")
        }

    // The floor is shared by all local envelopes for this account. Replacing an
    // active device or retrying a staged recovery must never reset it.
    suspend fun acceptTrust(
        site: Site, owner: DeviceRef, syncKey: ByteArray, body: Fields, observed: TrustSnapshot = TrustSnapshot(),
    ): TrustSnapshot = writer.withLock {
        val key = "trust/${site.key}/${owner.account}"
        val record = storage.get(key)?.let { Cbor.decode(it).array(2) }
        val floor = record?.get(0)?.number() ?: 0L
        val prior = record?.let {
            verify(floor > 0, "AUTHORIZATION_STALE")
            it[1].bytes(48).hex()
        }
        verify(floor > observed.version || floor == observed.version && prior == observed.digest, "AUTHORIZATION_STALE")
        val next = TrustSnapshot.open(site, owner, syncKey, body, floor, prior)
        unsaved[key]?.let { (version, digest) ->
            verify(next.version > version || next.version == version && next.digest == digest, "AUTHORIZATION_STALE")
        }
        if (next.version > floor) {
            unsaved[key] = next.version to checkNotNull(next.digest)
            storage.set(key, Cbor.encode(listOf(next.version, checkNotNull(next.digest).unhex(48))))
        }
        unsaved.remove(key)
        next
    }

    private suspend fun removals(key: String): Map<String, String> {
        val data = storage.get(key) ?: return emptyMap()
        return buildMap {
            for (raw in Cbor.decode(data).array()) {
                val row = raw.array(2)
                verify(put(row[0].bytes(32).hex(), row[1].bytes(48).hex()) == null, "VAULT_UNAVAILABLE")
            }
        }
    }
    suspend fun removals(site: Site, owner: DeviceRef) = writer.withLock { removals(removalKey(site, owner)) }

    suspend fun setRemoved(site: Site, owner: DeviceRef, ref: DeviceRef, removed: Boolean) = writer.withLock {
        val key = removalKey(site, owner)
        val old = removals(key)
        verify(ref.account != owner.account && (ref.id !in old || old[ref.id] == ref.fingerprint), "IDENTITY_CHANGED")
        val next = if (removed) old + (ref.id to ref.fingerprint) else old - ref.id
        if (old != next) storage.setLocalTrust(site, owner,
            Cbor.encode(next.toSortedMap().map { listOf(it.key.unhex(), it.value.unhex(48)) }))
        next
    }
}

internal class Authorized(val ref: DeviceRef, val bundle: DeviceBundle)
internal data class BlockedDevice(val ref: DeviceRef, val banned: Boolean, val revoked: Boolean)

internal data class Directory(
    val allowed: Map<String, Authorized>, val until: Long, val wallUntilMs: Long = Long.MAX_VALUE,
    val blocked: Map<String, BlockedDevice> = emptyMap(),
    val conflicts: Map<String, Authorized> = emptyMap(),
) {
    fun identity(id: String) = allowed[id]?.ref ?: blocked[id]?.ref ?: conflicts[id]?.ref
    val identities: Map<String, DeviceRef> get() = buildMap {
        allowed.forEach { (id, peer) -> put(id, peer.ref) }
        blocked.forEach { (id, peer) -> put(id, peer.ref) }
        conflicts.forEach { (id, peer) -> put(id, peer.ref) }
    }
    fun quarantine(account: String, device: String?): Directory {
        val affected = allowed.filterValues { if (device == null) it.ref.account == account else it.ref.id == device }
        if (affected.isEmpty()) return this
        return copy(allowed = allowed - affected.keys, conflicts = conflicts + affected)
    }

    fun match(ref: DeviceRef): Authorized? = allowed[ref.id]?.takeIf { it.ref == ref }

    fun restrict(banned: Set<String>, revoked: Set<String>): Directory {
        if (banned.isEmpty() && revoked.isEmpty()) return this
        val denied = blocked.mapValuesTo(mutableMapOf()) { (id, old) ->
            old.copy(banned = old.banned || old.ref.account in banned, revoked = old.revoked || id in revoked)
        }
        fun active(device: Authorized): Boolean {
            val ref = device.ref
            val ban = ref.account in banned
            val revoke = ref.id in revoked
            if (ban || revoke) denied[ref.id] = BlockedDevice(ref, ban, revoke)
            return !ban && !revoke
        }
        return copy(allowed = allowed.filterValues(::active), conflicts = conflicts.filterValues(::active), blocked = denied)
    }
}

internal class PendingDirectory(val own: DeviceRef, val devices: Map<String, Authorized>,
                                val revisions: Map<String, Long>, val until: Long, val wallUntilMs: Long)

internal class Authority(
    private val api: Gateway,
    private val pins: Pins,
    private val elapsed: () -> Long,
    private val onFailure: (Exception) -> Unit = {},
    private val onConflict: (account: String, device: String?) -> Unit = { _, _ -> },
    private val onDeny: (account: String, device: String?) -> Unit = { _, _ -> },
) {
    private class Verified(val device: Authorized, val revision: Long, val expiry: Long, val banned: Boolean, val revoked: Boolean)
    private suspend fun <T> tracking(block: suspend () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (e !is CancellationException) onFailure(e)
        throw e
    }

    private suspend fun record(account: String, device: String?, revision: Long?, banned: Boolean, revoked: Boolean) {
        tracking {
            if (banned || revoked) withContext(NonCancellable) {
                // Cut off the affected tracks immediately. A screen closing or a session
                // expiring inside the callback must not discard an acknowledged denial.
                try {
                    if (banned) onDeny(account, null)
                    if (revoked) onDeny(account, device)
                } finally { pins.record(api, account, device, revision, banned, revoked) }
            } else pins.record(api, account, device, revision, false, false)
        }
    }

    private suspend fun observe(account: String, id: String, root: String, floor: Long): Verified {
        currentCoroutineContext().ensureActive()
        val nonce = randomBytes()
        val challenge = fields("account" to account.unhex(), "device" to id.unhex(), "nonce" to nonce)
        val wire = api.post("/status", challenge).bytes()
        val status = commitAuthorization {
            val verified = withContext(Dispatchers.Default) {
                val a = Cbor.decode(api.core.call(Op.VERIFY_STATUS, wire, account.unhex(), id.unhex(),
                    root.unhex(2592), nonce, floor.be())).array(9)
                verify(a[0].number() == api.generation)
                val bundle = DeviceBundle.read(a[7])
                val ref = bundle.verifyWith(api.core)
                verify(ref.account == account && ref.root == root && ref.id == id, "IDENTITY_CHANGED")
                Verified(Authorized(ref, bundle), a[1].number(), a[4].number(), a[5].bool(), a[6].bool())
            }
            // Only a verified denial may affect the live session before the complete scan commits.
            if (verified.banned || verified.revoked) record(account, id, null, verified.banned, verified.revoked)
            verified
        }
        verify(status.expiry > nowSeconds() && status.expiry <= 253402300799, "AUTHORIZATION_STALE")
        return status
    }

    suspend fun requireCurrent(ref: DeviceRef, beforeCommit: suspend (Authorized) -> Unit = {}): Authorized {
        val floor = tracking { pins.history(api.site, ref.account).revision }
        val current = observe(ref.account, ref.id, ref.root, floor)
        verify(!current.banned && !current.revoked, "IDENTITY_BLACKLISTED")
        if (current.device.ref != ref) {
            onConflict(ref.account, ref.id)
            invalid("IDENTITY_CHANGED")
        }
        beforeCommit(current.device)
        verify(current.expiry > nowSeconds(), "AUTHORIZATION_STALE")
        record(ref.account, ref.id, current.revision, false, false)
        verify(current.expiry > nowSeconds(), "AUTHORIZATION_STALE")
        return current.device
    }
    suspend fun denied(account: String, device: String?) {
        record(account, device, null, banned = device == null, revoked = device != null)
    }

    suspend fun inspect(own: DeviceRef, previous: Directory?, baseline: suspend () -> TrustBook): PendingDirectory {
        val until = elapsed() + 60_000
        var wall = System.currentTimeMillis() + 60_000
        val targets = api.statusTargets(own)
        val known = previous?.identities.orEmpty()
        val owners = buildMap { for (target in targets) for (id in target.devices) put(id, target.account) }
        verify(owners.keys.containsAll(known.keys), "DIRECTORY_INVALID")
        // A truncated sequence must never trigger even the first cold sync read.
        val book = baseline()
        verify(owners.keys.containsAll(book.owners.keys), "DIRECTORY_INVALID")
        val roots = known.values.associate { it.account to it.root }
        val floors = tracking { pins.floors(api.site, targets) }
        val revisions = mutableMapOf<String, Long>()
        val result = mutableMapOf<String, Authorized>()
        var conflict = false
        fun reject(account: String, device: String?) {
            conflict = true
            onConflict(account, device)
        }
        // Skip conflicts, but finish checking independent roots for signed denials.
        // Keep devices ordered within an account and bound concurrent challenges.
        for (batch in targets.chunked(6)) {
            val replies = coroutineScope {
                batch.map { target ->
                    async {
                        val account = target.account
                        if (!book.matchesRoot(account, target.root) || roots[account]?.let { it != target.root } == true) {
                            reject(account, null)
                            return@async emptyList<Verified>()
                        }
                        var floor = floors.getValue(account)
                        target.devices.mapNotNull { id ->
                            val prior = known[id]
                            val oldOwner = book.owners[id] ?: prior?.account
                            if (oldOwner != null && oldOwner != account) {
                                reject(oldOwner, id)
                                return@mapNotNull null
                            }
                            val status = observe(account, id, target.root, floor)
                            if (status.banned && account == own.account || status.revoked && id == own.id)
                                invalid("IDENTITY_BLACKLISTED")
                            val ref = status.device.ref
                            if (!book.matchesDevice(ref) || prior != null && prior != ref) {
                                reject(account, id)
                                return@mapNotNull null
                            }
                            floor = status.revision
                            status
                        }
                    }
                }.awaitAll()
            }
            for (s in replies.flatten()) {
                wall = minOf(wall, s.expiry * 1000)
                revisions[s.device.ref.account] = s.revision
                result[s.device.ref.id] = s.device
            }
        }
        verify(!conflict, "IDENTITY_CHANGED")
        verify(result[own.id]?.ref == own, "IDENTITY_CHANGED")
        val deadline = minOf(until, elapsed() + (wall - System.currentTimeMillis()))
        verify(deadline > elapsed(), "AUTHORIZATION_STALE")
        return PendingDirectory(own, result, revisions, deadline, wall)
    }

    suspend fun commit(pending: PendingDirectory, checkSession: () -> Unit = {}): Directory {
        fun checkCurrent() {
            checkSession()
            verify(elapsed() < pending.until && System.currentTimeMillis() < pending.wallUntilMs, "AUTHORIZATION_STALE")
        }
        checkCurrent()
        val next = tracking {
            pins.commitDirectory(api, pending.revisions) { histories ->
                val banned = histories.filterValues { it.banned }.keys
                val revoked = histories.values.flatMapTo(mutableSetOf()) { it.revoked }
                val value = Directory(pending.devices, pending.until, pending.wallUntilMs).restrict(banned, revoked)
                verify(value.match(pending.own) != null, "IDENTITY_BLACKLISTED")
                checkCurrent()
                value
            }
        }
        currentCoroutineContext().ensureActive()
        checkCurrent()
        return next
    }
}
