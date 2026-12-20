package cn.youzifeile.chirp.data

import java.security.GeneralSecurityException

internal const val TRUST_REQUEST_LIMIT = 256 * 1024
internal const val TRUST_LIMIT = TRUST_REQUEST_LIMIT - 64

internal fun devicePlatform(value: String) = when (value) {
    "windows", "android", "ios", "macos" -> value
    else -> ""
}

/** Read-only projection. Neither this list nor local removals can be serialized to /sync/put. */
internal data class Friend(val ref: DeviceRef, val label: String, val platform: String = "") {
    init { verify(validLabel(label), "INVALID_LABEL") }
    companion object {
        fun validLabel(name: String): Boolean = name.utf8Length(320) > 0 &&
            name.codePointCount(0, name.length) <= 80 && name == name.trim() &&
            name.none { it.isISOControl() || it.bidiControl() || it in "\u2028\u2029" } &&
            name.codePoints().anyMatch { visibleLabelScalar(it) && Character.getType(it) != Character.FORMAT.toInt() }
    }
}

internal data class FriendList(val version: Long = 0, val entries: List<Friend> = emptyList()) {
    fun known(ref: DeviceRef) = entries.firstOrNull { it.ref == ref }
}

internal data class FriendAccount(val account: String, val label: String, val devices: List<Friend>)

internal fun SignedIn.friendAccounts() = friends.entries.groupBy { it.ref.account }.map { (account, rows) ->
    FriendAccount(account, rows.first().label, rows.sortedWith(
        compareByDescending<Friend> { allowed[it.ref.id] == it.ref }.thenBy { it.platform }.thenBy { it.ref.id }))
}.sortedWith(compareBy<FriendAccount> { it.label.lowercase() }.thenBy { it.account })

internal enum class TrustState(val wire: Int) { Seen(1), Verified(2) }
internal data class TrustDevice(val certHash: String, val state: TrustState, val platform: String = "") {
    init {
        verify(digestPattern.matches(certHash) && platform == devicePlatform(platform) &&
            (state == TrustState.Verified || platform.isEmpty()))
    }
}
internal data class TrustAccount(val rootHash: String, val label: String?, val devices: Map<String, TrustDevice>) {
    init {
        verify(digestPattern.matches(rootHash) && devices.isNotEmpty())
        verify((label != null) == devices.values.any { it.state == TrustState.Verified })
        verify(label == null || Friend.validLabel(label))
    }
}

internal fun rootHash(root: String) = sha384(root.unhex(2592)).hex()

/** Only digests live here. Directory and SAS continue to authenticate full roots and chains. */
internal data class TrustBook(val accounts: Map<String, TrustAccount> = emptyMap()) {
    val owners = buildMap {
        for ((account, row) in accounts) {
            verify(entryIDPattern.matches(account))
            for (id in row.devices.keys) verify(entryIDPattern.matches(id) && put(id, account) == null)
        }
    }

    fun matchesRoot(account: String, root: String) = accounts[account]?.rootHash?.let { it == rootHash(root) } ?: true
    fun matches(ref: DeviceRef): Boolean = matchesRoot(ref.account, ref.root) && matchesDevice(ref)
    fun matchesDevice(ref: DeviceRef) = owners[ref.id] == null ||
        accounts[ref.account]?.devices?.get(ref.id)?.certHash == ref.fingerprint

    // Merge only missing identities. Never downgrade an existing verification or move a device.
    fun pin(refs: List<DeviceRef>): TrustBook {
        verify(refs.distinctBy { it.id }.size == refs.size, "IDENTITY_CHANGED")
        val next = accounts.toMutableMap()
        for (ref in refs) {
            verify(matches(ref), "IDENTITY_CHANGED")
            if (ref.id in owners) continue
            val old = next[ref.account]
            val hash = rootHash(ref.root)
            verify(old == null || old.rootHash == hash, "IDENTITY_CHANGED")
            next[ref.account] = TrustAccount(hash, old?.label,
                old?.devices.orEmpty() + (ref.id to TrustDevice(ref.fingerprint, TrustState.Seen)))
        }
        return TrustBook(next)
    }

    fun verified(ref: DeviceRef, label: String, platform: String): TrustBook {
        verify(Friend.validLabel(label), "INVALID_LABEL")
        verify(matches(ref), "IDENTITY_CHANGED")
        val updated = TrustDevice(ref.fingerprint, TrustState.Verified, devicePlatform(platform))
        val account = TrustAccount(rootHash(ref.root), label, accounts[ref.account]?.devices.orEmpty() + (ref.id to updated))
        return TrustBook(accounts + (ref.account to account))
    }

    fun rename(old: Friend, label: String): TrustBook {
        verify(Friend.validLabel(label), "INVALID_LABEL")
        val row = accounts[old.ref.account] ?: invalid("TRUST_CHANGED")
        verify(matches(old.ref) && row.label == old.label && row.devices[old.ref.id]?.state == TrustState.Verified,
            "TRUST_CHANGED")
        return TrustBook(accounts + (old.ref.account to row.copy(label = label)))
    }

    // Bind every row, including bans and revocations. An explicit cleanup
    // elsewhere may remove idle seen rows, never a verified row or its pin.
    fun bind(previous: TrustBook, identities: Map<String, DeviceRef>, conflict: (String, String?) -> Unit) {
        var changed = false
        fun reject(account: String, id: String?) {
            changed = true
            conflict(account, id)
        }
        for ((account, old) in previous.accounts) {
            val row = accounts[account]
            if (row != null && old.rootHash != row.rootHash) reject(account, null)
            for ((id, dev) in old.devices) {
                val current = row?.devices?.get(id)
                if (dev.state == TrustState.Verified && current?.state != TrustState.Verified ||
                    id in owners && current?.certHash != dev.certHash) reject(account, id)
            }
        }
        for ((account, row) in accounts) {
            var root: String? = null
            for ((id, dev) in row.devices) {
                val ref = identities[id] ?: invalid("DIRECTORY_INVALID")
                if (ref.account != account || ref.fingerprint != dev.certHash) reject(ref.account, id)
                if (ref.account == account && root != ref.root) {
                    if (!matchesRoot(account, ref.root)) reject(account, null)
                    root = ref.root
                }
            }
        }
        verify(!changed, "IDENTITY_CHANGED")
    }

    fun friends(version: Long, directory: Directory, removed: Map<String, String>): FriendList {
        val entries = buildList {
            for ((account, row) in accounts) for ((id, dev) in row.devices) {
                if (dev.state != TrustState.Verified || removed[id] == dev.certHash) continue
                val ref = directory.identity(id) ?: continue
                if (ref.account == account && matches(ref)) add(Friend(ref, checkNotNull(row.label), dev.platform))
            }
        }
        return FriendList(version, entries)
    }

    fun encode(owner: DeviceRef): ByteArray {
        verify(owner.account !in accounts && owner.id !in owners)
        // Canonical fixed-width lower-case hex compares in unsigned raw ID order.
        val rows = accounts.toSortedMap().map { (account, row) ->
            listOf(account.unhex(), row.rootHash.unhex(48), row.label, row.devices.toSortedMap().map { (id, dev) ->
                listOf(id.unhex(), dev.certHash.unhex(48), dev.state.wire, dev.platform)
            })
        }
        return Cbor.encode(listOf(APPLICATION_PROFILE, rows), TRUST_LIMIT, "TRUST_STORE_FULL")
    }

    companion object {
        fun decode(owner: DeviceRef, plain: ByteArray): TrustBook {
            verify(plain.size <= TRUST_LIMIT)
            val wire = Cbor.decode(plain).array(2)
            verify(wire[0].str() == APPLICATION_PROFILE)
            var lastAccount = ""
            val accounts = linkedMapOf<String, TrustAccount>()
            for (raw in wire[1].array()) {
                val row = raw.array(4)
                val account = row[0].bytes(32).hex()
                verify(account > lastAccount && account != owner.account)
                lastAccount = account
                var lastDevice = ""
                val devices = linkedMapOf<String, TrustDevice>()
                for (item in row[3].array()) {
                    val device = item.array(4)
                    val id = device[0].bytes(32).hex()
                    verify(id > lastDevice && id != owner.id)
                    lastDevice = id
                    val state = when (device[2].number()) {
                        1L -> TrustState.Seen
                        2L -> TrustState.Verified
                        else -> invalid()
                    }
                    val platform = device[3].str()
                    verify(state == TrustState.Verified || platform.isEmpty())
                    devices[id] = TrustDevice(device[1].bytes(48).hex(), state, devicePlatform(platform))
                }
                accounts[account] = TrustAccount(row[1].bytes(48).hex(), row[2]?.str(), devices)
            }
            return TrustBook(accounts)
        }
    }
}

internal fun trustAAD(site: Site, owner: String, target: Long): ByteArray {
    verify(target > 0)
    return Cbor.encode(listOf(APPLICATION_PROFILE, "trust-store", site.sid.unhex(), site.origin,
        site.pin.unhex(48), owner.unhex(), target))
}

internal fun trustPut(base: Long, sealed: ByteArray): Fields {
    verify(base in 0 until Long.MAX_VALUE && sealed.size in 28..TRUST_REQUEST_LIMIT, "TRUST_STORE_FULL")
    val request = fields("version" to base, "sealed" to sealed)
    Cbor.encode(request, TRUST_REQUEST_LIMIT, "TRUST_STORE_FULL").fill(0)
    return request
}

internal data class TrustSnapshot(val version: Long = 0, val digest: String? = null, val book: TrustBook = TrustBook(),
                                  val used: Int = 0) {
    fun seal(site: Site, owner: DeviceRef, key: ByteArray, next: TrustBook): Fields {
        verify(version in 0 until Long.MAX_VALUE, "TRUST_STORE_FULL")
        val aad = trustAAD(site, owner.account, version + 1)
        return next.encode(owner).using { trustPut(version, aesBox(key, aad, it, false)) }
    }

    companion object {
        fun open(site: Site, owner: DeviceRef, key: ByteArray, body: Fields, floor: Long, prior: String?): TrustSnapshot {
            verify(body.keys == setOf("version", "sealed"))
            val version = body.long("version")
            verify(floor >= 0 && version >= floor, "AUTHORIZATION_STALE")
            if (version == 0L) {
                verify(body["sealed"] == null)
                return TrustSnapshot()
            }
            val sealed = body.bin("sealed")
            verify(sealed.size in 28..TRUST_REQUEST_LIMIT)
            val digest = sha384(sealed).hex()
            verify(version > floor || digest == prior, "AUTHORIZATION_STALE")
            val aad = trustAAD(site, owner.account, version)
            val plain = try { aesBox(key, aad, sealed, true) }
            catch (_: GeneralSecurityException) { invalid("TRUST_SYNC_INVALID") }
            return TrustSnapshot(version, digest, plain.using { TrustBook.decode(owner, it) }, plain.size)
        }
    }
}
