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

/** Stores only local metadata. Device signing, login, peer and sync secrets use a separate user-presence key. */
internal interface Records {
    suspend fun get(key: String): ByteArray?
    suspend fun set(key: String, value: ByteArray?)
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
    fun encode() = Cbor.encode(listOf(revision, banned, revoked.sorted().map { it.unhex() }))
    companion object {
        fun read(raw: ByteArray?): History {
            if (raw == null) return History()
            val row = Cbor.decode(raw).array(3)
            val ids = row[2].array().map { it.bytes(32).hex() }
            verify(ids == ids.distinct().sorted())
            return History(row[0].number(), row[1].bool(), ids.toSet())
        }
    }
}

/** Recheck every floor after network I/O. Never roll back a denial on a late successful response. */
internal class Pins(private val storage: Records) {
    private val writer = Mutex()
    private fun siteKey(site: Site) = "pin/" + sha384(site.pinAuthority.utf8()).hex()
    private fun revisionKey(site: Site, account: String) = "revision/${site.key}/$account"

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
    suspend fun history(site: Site, account: String) = History.read(storage.get(revisionKey(site, account)))
    suspend fun record(api: Gateway, account: String, device: String?, revision: Long?, banned: Boolean, revoked: Boolean) =
        writer.withLock {
            verify(api.generation == current(api.site) && (device != null || (banned && !revoked)), "AUTHORIZATION_STALE")
            val old = history(api.site, account)
            val next = History(maxOf(revision ?: 0, old.revision), old.banned || banned,
                if (revoked && device != null) old.revoked + device else old.revoked)
            if (next != old) storage.set(revisionKey(api.site, account), next.encode())
            verify(revision == null || revision >= old.revision, "AUTHORIZATION_STALE")
            verify(banned || revoked || (device != null && !next.denies(device)), "IDENTITY_BLACKLISTED")
        }

    suspend fun friends(site: Site, owner: LocalDevice, body: Fields): FriendList = writer.withLock {
        val key = "friends/${site.key}/${owner.account}"
        val record = storage.get(key)?.let { Cbor.decode(it).array(2) }
        val floor = record?.get(0)?.number() ?: 0L
        val priorDigest = record?.let {
            verify(floor > 0, "AUTHORIZATION_STALE")
            it[1].bytes(48)
        }
        val version = body.long("version")
        verify(version >= floor && "sealed" in body, "AUTHORIZATION_STALE")
        if (version == 0L) {
            verify(body["sealed"] == null)
            return@withLock FriendList()
        }
        val cipher = body.bin("sealed")
        val digest = sha384(cipher)
        if (priorDigest != null && version == floor) verify(priorDigest.contentEquals(digest), "AUTHORIZATION_STALE")
        val list = FriendList.open(owner, version, cipher)
        if (version > floor) storage.set(key, Cbor.encode(listOf(version, digest)))
        list
    }
}

internal class Authorized(val ref: DeviceRef, val bundle: DeviceBundle)
internal data class Directory(val allowed: Map<String, Authorized>, val until: Long, val wallUntil: Long = Long.MAX_VALUE) {
    fun match(ref: DeviceRef): Authorized? = allowed[ref.id]?.takeIf { it.ref == ref }
}

internal class Authority(
    private val api: Gateway,
    private val pins: Pins,
    private val elapsed: () -> Long,
    private val onFailure: (Exception) -> Unit = {},
    private val onDeny: (account: String, device: String?) -> Unit = { _, _ -> },
) {
    private class Target(val account: String, val root: String, val devices: List<String>)
    private class Status(val device: Authorized?, val expiry: Long)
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
                try { onDeny(account, if (banned) null else device) }
                finally { pins.record(api, account, device, revision, banned, revoked) }
            } else pins.record(api, account, device, revision, false, false)
        }
    }

    private suspend fun status(account: String, id: String, root: String): Status {
        val nonce = randomBytes()
        val floor = tracking { pins.history(api.site, account).revision }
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
            record(account, id, verified.revision, verified.banned, verified.revoked)
            verified
        }
        verify(status.expiry > nowSeconds() && status.expiry <= 253402300799, "AUTHORIZATION_STALE")
        return Status(status.device.takeUnless { status.banned || status.revoked }, status.expiry)
    }

    suspend fun requireCurrent(ref: DeviceRef): Authorized {
        val current = status(ref.account, ref.id, ref.root).device ?: invalid("IDENTITY_BLACKLISTED")
        verify(current.ref == ref, "IDENTITY_CHANGED")
        return current
    }
    suspend fun denied(account: String, device: String?) {
        record(account, device, null, banned = device == null, revoked = device != null)
    }

    suspend fun refresh(own: DeviceRef): Directory {
        val start = elapsed()
        val seen = mutableSetOf<String>()
        val accounts = mutableSetOf<String>()
        val result = mutableMapOf<String, Authorized>()
        var expires = Long.MAX_VALUE
        val targets = api.post("/status/targets").array().map { row ->
            val target = row.obj()
            val account = target.bin("account", 32).hex()
            verify(accounts.add(account))
            Target(account, target.bin("root", 2592).hex(), target.items("devices").map {
                it.bytes(32).hex().also { id -> verify(seen.add(id)) }
            })
        }
        // Revisions are per account. Keep devices of the same account ordered and bound the
        // number of simultaneous streams so room traffic can continue during a refresh.
        for (batch in targets.chunked(6)) {
            val replies = coroutineScope {
                batch.map { target ->
                    async { target.devices.map { id -> status(target.account, id, target.root) } }
                }.awaitAll()
            }
            for (s in replies.flatten()) {
                expires = minOf(expires, s.expiry)
                s.device?.let { result[it.ref.id] = it }
            }
        }
        for (target in targets) {
            val history = pins.history(api.site, target.account)
            target.devices.filter(history::denies).forEach(result::remove)
        }
        verify(result[own.id]?.ref == own, "IDENTITY_BLACKLISTED")
        val deadline = minOf(start + 60_000, elapsed() + expires * 1000 - System.currentTimeMillis())
        verify(deadline > elapsed(), "AUTHORIZATION_STALE")
        return Directory(result.toMap(), deadline, expires)
    }
}
