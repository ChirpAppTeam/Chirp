package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.RoomMember
import cn.youzifeile.chirp.media.TrustResult
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private fun nowMs() = System.nanoTime() / 1_000_000

private fun frozenPair(session: ActiveAccount, peer: DeviceRef) =
    RoomVerification(session.api.site, "friends", hexId(31), hexId(32), hexId(33), session.local.ref, peer, session.verificationLogin)

// Only the two relay hops are local. Run both native SAS machines, compare the
// digits and verify both tags. This fixture makes no claim about formal room SAS.
private suspend fun proof(session: ActiveAccount, peer: LocalDevice): SasResult.Trusted {
    val own = session.local
    val site = session.api.site
    val invited = session.beginVerification(frozenPair(session, peer.ref)) { VerificationState.Ready }
    check(session.checkPeer(peer.bundle, invited) == peer.ref)
    NativeCore(site).use { a ->
        NativeCore(site).use { b ->
            val start = own.keys.peer().using { a.call(Op.SAS_START, own.bundle.wire, peer.bundle.wire, it) }
            val reply = peer.keys.peer().using { b.call(Op.SAS_REPLY, peer.bundle.wire, own.bundle.wire, it, start) }
            val next = a.call(Op.SAS_RECEIVE, reply)
            check(a.call(Op.SAS_RECEIVE, b.call(Op.SAS_RECEIVE, next)).isEmpty())
            val digits = a.call(Op.SAS_CODE)
            check(digits.contentEquals(b.call(Op.SAS_CODE)))
            val left = a.call(Op.SAS_CONFIRM, digits)
            val right = b.call(Op.SAS_CONFIRM, digits)
            check(a.call(Op.SAS_FINISH, right).hex() == peer.ref.fingerprint)
            check(b.call(Op.SAS_FINISH, left).hex() == own.ref.fingerprint)
        }
    }
    val id = randomBytes().hex()
    invited.bind(id)
    return SasResult.Trusted(id, peer.ref, invited)
}

private suspend fun pairedWithDeferredPickup(api: Gateway, http: ChirpHttp, issuer: ActiveAccount): LocalDevice = coroutineScope {
    var droppedPickup = false
    val flaky = object : Gateway by api {
        override suspend fun post(path: String, body: Fields): Any? {
            if (path == "/pair/pickup" && !droppedPickup) {
                droppedPickup = true
                throw ChirpException("CLIENT_NETWORK_TIMEOUT")
            }
            return api.post(path, body)
        }
    }
    var savedPickup: ByteArray? = null
    DevicePairing.request(flaky, ::nowMs) { check(it.root == issuer.local.ref.root) }.use { request ->
        DevicePairing.authorize(issuer.api, issuer.local, checkNotNull(request.qr), issuer.authority, ::nowMs).use { grant ->
            val pending = async { request.compare() }
            val sas = grant.compare()
            check(sas == pending.await())
            val received = async {
                runCatching {
                    request.confirm(sas, {}, { error("unexpected") }, {}, deferPickup = { deferred ->
                        savedPickup = deferred.encode()
                    })
                }.exceptionOrNull()
            }
            var issued: String? = null
            check(grant.confirm(sas, {}, {
                issuer.local.encode().using { LocalDevice.decode(issuer.api.core, it) }
            }, { issued = it }) == SasResult.Issued)
            val err = received.await()
            check(err is ChirpException && err.code == "CLIENT_NETWORK_TIMEOUT" && droppedPickup && savedPickup != null)
            val child = http.connect(api.site, api.generation).use { resumed ->
                PendingPickup.decode(checkNotNull(savedPickup)).use { ticket ->
                    ticket.collect(resumed, resumed.core)
                }
            }
            check(child.account == issuer.local.account && child.ref.fingerprint == issued &&
                child.sync.contentEquals(issuer.local.sync))
            println("PASS interrupted pairing pickup persists sealed claim and collects certificate on fresh tunnel")
            child
        }
    }
}

private class TrustProbe(val live: Gateway) : Gateway by live {
    val requests = mutableListOf<String>()
    val challenged = mutableListOf<String>()
    var directory: (List<StatusAccount>) -> List<StatusAccount> = { it }
    var offer: Fields? = null
    var read: suspend () -> Any? = { live.post("/sync/get") }
    var put: suspend (Fields) -> Any? = { live.post("/sync/put", it) }

    override suspend fun statusTargets(own: DeviceRef): List<StatusAccount> {
        requests += "/status/targets"
        return directory(live.statusTargets(own))
    }
    override suspend fun post(path: String, body: Fields): Any? {
        requests += path
        when (path) {
            "/state" -> offer?.let { return live.post(path, body).obj() + ("invitations" to listOf(it)) }
            "/sync/get" -> return read()
            "/sync/put" -> return put(body)
            "/status" -> challenged += body.bin("device").hex()
        }
        return live.post(path, body)
    }
}

private suspend fun coldConflicts(owner: ActiveAccount, peer: DeviceRef) {
    val local = owner.local
    val live = owner.api
    val real = live.post("/sync/get").obj()
    val version = real.long("version")
    val baseline = TrustSnapshot.open(live.site, local.ref, local.sync, real, 0, null)
    val changed = listOf(peer.copy(root = local.ref.root), peer.copy(fingerprint = local.ref.fingerprint),
        peer.copy(account = hexId(89)))
    for (replacement in changed) {
        val book = TrustBook().pin(listOf(replacement))
        val row = baseline.seal(live.site, local.ref, local.sync, book) + ("version" to version + 1)
        for (switch in listOf(false, true)) {
            val api = TrustProbe(live)
            val pins = Pins(MemoryRecords()).also { it.remember(live.site, api.generation) }
            var reads = 0
            api.read = { if (++reads == 1 && switch) real else row }
            val session = ActiveAccount(api, local, owner.login, pins, ::nowMs) { _, _ -> }
            session.trustChanged = { error("published a conflicting identity") }
            try {
                rejects("IDENTITY_CHANGED") { session.load() }
                check(api.requests.take(2) == listOf("/status/targets", "/sync/get"))
                check(reads == if (switch) 2 else 1)
                if (!switch && replacement.fingerprint == peer.fingerprint) check(peer.id !in api.challenged)
                check(pins.history(api.site, peer.account) == History())
                check(pins.history(api.site, local.account) == History())
                rejects("AUTHORIZATION_STALE") { session.check() }
            } finally { session.retire(true) }
        }
    }
    for (mode in listOf("corrupt", "missing")) {
        val api = TrustProbe(live)
        if (mode == "corrupt") api.read = { real + ("sealed" to real.bin("sealed").copyOf().also { it[0]++ }) }
        else api.directory = { targets -> targets.filterNot { it.account == peer.account } }
        val pins = Pins(MemoryRecords()).also { it.remember(api.site, api.generation) }
        val session = ActiveAccount(api, local, owner.login, pins, ::nowMs) { _, _ -> }
        try {
            rejects(if (mode == "corrupt") "TRUST_SYNC_INVALID" else "DIRECTORY_INVALID") { session.load() }
            check(api.requests == listOf("/status/targets", "/sync/get"))
            check(pins.history(api.site, peer.account) == History())
        } finally { session.retire(true) }
    }
    println("PASS cold corruption, omission, root, account and certificate conflicts never advance revisions")
}

private suspend fun sasConflicts(owner: ActiveAccount, peer: ActiveAccount) {
    val local = owner.local
    val other = peer.local
    val live = owner.api
    val real = live.post("/sync/get").obj()
    val before = real.long("version")
    val book = TrustSnapshot.open(live.site, local.ref, local.sync, real, 0, null).book
    val row = book.accounts.getValue(other.account)
    val changed = TrustBook(book.accounts + (other.account to row.copy(rootHash = rootHash(local.ref.root))))
    val fork = TrustSnapshot(before).seal(live.site, local.ref, local.sync, changed) + ("version" to before + 1)
    for (mode in listOf("before", "during", "bundle", "chain")) {
        val api = TrustProbe(live)
        val pins = Pins(MemoryRecords()).also { it.remember(api.site, api.generation) }
        val session = ActiveAccount(api, local, owner.login, pins, ::nowMs) { _, _ -> }
        try {
            session.load()
            val original = session.authorization
            val history = pins.history(api.site, other.account)
            val invited = session.beginVerification(frozenPair(session, other.ref)) { VerificationState.Ready }
            api.requests.clear()
            api.challenged.clear()
            if (mode == "during") enrollChild(peer.api, other) // make a premature revision commit observable
            api.read = { if (mode == "before" || mode == "during" && api.challenged.isNotEmpty()) fork else real }
            val bundle = when (mode) {
                "bundle" -> DeviceBundle(other.account, local.ref.root, other.bundle.chain)
                "chain" -> DeviceBundle(other.account, other.ref.root, other.bundle.chain.map { it.copyOf().also { b -> b[0]++ } })
                else -> other.bundle
            }
            rejects(if (mode == "chain") "NATIVE_REJECTED" else "IDENTITY_CHANGED") {
                session.checkPeer(bundle, invited)
            }
            check(api.challenged.size == if (mode == "during") 1 else 0)
            check(pins.history(api.site, other.account) == history)
            check(session.authorization.until == original.until && session.authorization.wallUntilMs == original.wallUntilMs)
            if (mode != "chain") check(session.authorization.match(other.ref) == null)
            check("/sync/put" !in api.requests)
        } finally { session.retire(true) }
    }
    println("PASS SAS rejects root changes before and during status, substituted roots and corrupt chains")
}

private suspend fun refreshConflicts(owner: ActiveAccount, peer: DeviceRef, other: DeviceRef) {
    val live = owner.api
    val local = owner.local
    val admin = checkNotNull(owner.administration)
    val api = TrustProbe(live)
    val pins = Pins(MemoryRecords()).also { it.remember(api.site, api.generation) }
    val denied = mutableSetOf<Pair<String, String?>>()
    val session = ActiveAccount(api, local, owner.login, pins, ::nowMs) { a, d -> denied += a to d }
    try {
        session.load()
        val old = session.authorization
        val history = pins.history(api.site, peer.account)
        val remote = live.post("/sync/get").obj()
        val before = remote.long("version")
        val different = TrustBook().pin(listOf(peer.copy(root = local.ref.root)))
        val changed = TrustSnapshot(before).seal(api.site, local.ref, local.sync, different) + ("version" to before + 1)
        api.read = { changed }
        val target = admin.read().devices.single { it.id == other.id }
        admin.confirm(admin.prepare(AdminAction.Member(target, AdminAction.Member.Operation.Ban)))
        api.requests.clear()
        api.challenged.clear()
        rejects("IDENTITY_CHANGED") { session.refreshTrust() }
        check(api.requests.first() == "/status/targets" && api.requests.last() == "/sync/get")
        check(api.requests.count { it == "/sync/get" } == 1 && peer.id in api.challenged)
        check(pins.history(api.site, peer.account) == history)
        check(session.snapshot().blocked.getValue(other.id).banned && pins.history(api.site, other.account).banned)
        check(session.authorization.match(peer) == null && session.authorization.until == old.until &&
            session.authorization.wallUntilMs == old.wallUntilMs)
        check((peer.account to null) in denied && (other.account to null) in denied)
        api.directory = { targets -> targets.map {
            if (it.account == peer.account) StatusAccount(it.account, local.ref.root, it.devices) else it
        } }
        api.requests.clear()
        api.challenged.clear()
        rejects("IDENTITY_CHANGED") { session.refreshTrust() }
        check(peer.id !in api.challenged && other.id in api.challenged && "/sync/get" !in api.requests)
        check(session.authorization.match(local.ref) != null)
    } finally { session.retire(true) }
    println("PASS refresh checks old pins first, rechecks new roots before publication and applies independent bans")
}

private suspend fun cleanup(session: ActiveAccount, api: TrustProbe, peer: DeviceRef, batch: PinBatch) = coroutineScope {
    val usage = session.trustUsage()
    val row = SeenDevice(peer.account, peer.id, peer.fingerprint)
    check(usage.devices == listOf(row))
    val original = session.snapshot()
    check(usage.used == original.trustUsed)
    val selected = listOf(row)
    suspend fun review() = session.previewForget(usage.version, selected)
    val room = frozenPair(session, peer)
    val member = RoomMember(room.peerEntry, peer.account, peer.id, true, null)
    val busy = review()
    session.roomDevices = { setOf(peer.id) }
    rejects("TRUST_CHANGED") { session.forgetSeen(busy) }
    check(session.trustUsage().devices.isEmpty())
    session.roomDevices = { emptySet() }
    val checking = review()
    session.beginVerification(room) { VerificationState.Ready }.use {
        rejects("TRUST_CHANGED") { session.forgetSeen(checking) }
        check(session.trustUsage().devices.isEmpty())
    }
    rejects("TRUST_CHANGED") { session.previewForget(usage.version, listOf(row.copy(fingerprint = hexId(1, 48)))) }
    val inFlight = review()
    val started = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    api.read = {
        started.complete(Unit)
        resume.await()
        api.live.post("/sync/get")
    }
    api.requests.clear()
    val deleting = async { rejects("TRUST_CHANGED") { session.forgetSeen(inFlight) } }
    started.await()
    // The built candidate reaches the writer queue during the confirmation read.
    val writing = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        session.trust().pinBuilt(batch) { batch }
    }
    resume.complete(Unit)
    deleting.await()
    check(writing.await() == usage.version && "/sync/put" !in api.requests)
    api.read = { api.live.post("/sync/get") }
    val failed = review()
    api.put = { throw ChirpException("DENIED", 403) }
    rejects("DENIED") { session.forgetSeen(failed) }
    check(session.trust().pinned(member)?.ref == peer && session.snapshot().trustUsed == original.trustUsed)
    rejects("TRUST_CHANGED") { session.forgetSeen(failed) }
    val stale = review()
    val friend = original.friends.entries.first()
    session.edit(friend, null)
    val other = session.snapshot().friends.entries.single()
    api.put = { api.live.post("/sync/put", it) }
    session.edit(other, "Revised")
    api.requests.clear()
    rejects("TRUST_CHANGED") { session.forgetSeen(stale) }
    check("/sync/put" !in api.requests)
    val current = session.trustUsage()
    val ready = session.previewForget(current.version, selected)
    check(ready.lostRoots == setOf(peer.account) && ready.released == 174)
    api.requests.clear()
    session.forgetSeen(ready)
    check(api.requests == listOf("/sync/get", "/sync/put", "/sync/get"))
    check(session.snapshot().trustUsed == current.used - ready.released && session.trust().pinned(member) == null)
    check(session.snapshot().friends.known(friend.ref) == null && session.trustUsage().devices.isEmpty())
    rejects("TRUST_CHANGED") { session.forgetSeen(ready) }
    session.trust().pinBuilt(batch) { batch }
    check(session.trust().pinned(member)?.ref == peer && session.trust().friend(member) == null)
    println("PASS exact cleanup, last root, live use, in-flight writer, failed put, stale selection and re-pin")
}

private suspend fun batchAndNotes(first: ActiveAccount, second: ActiveAccount, child: LocalDevice, other: DeviceRef) =
    coroutineScope {
        val local = first.local
        val api = TrustProbe(first.api)
        var diskFull = false
        // Persist only synthetic removal rows. The ordinary fixture holds the other floors in memory.
        val storage = MemoryRecords()
        val file = Files.createTempFile("chirp-local-removals-", ".cbor")
        fun records() = object : Records by storage {
            override suspend fun get(key: String): ByteArray? =
                if (key == removalKey(api.site, local.ref)) Files.readAllBytes(file).takeIf { it.isNotEmpty() }
                else storage.get(key)

            override suspend fun setLocalTrust(site: Site, owner: DeviceRef, value: ByteArray) {
                check(site == api.site && owner == local.ref)
                if (diskFull) invalid("VAULT_UNAVAILABLE")
                Files.write(file, value)
            }
        }
        val pins = Pins(records()).also { it.remember(api.site, api.generation) }
        val session = ActiveAccount(api, local, first.login, pins, ::nowMs) { _, _ -> }
        val parent = second.local
        try {
            val room = frozenPair(session, parent.ref)
            api.offer = fields("id" to randomBytes(), "account" to parent.account.unhex(), "device" to parent.id.unhex(),
                "fingerprint" to parent.ref.fingerprint.unhex(48), "room_context" to room.incoming.wire())
            session.load()
            val oldOffer = session.snapshot().lobby.invitations.single()
            rejects("IDENTITY_CHANGED") { session.beginVerification(room) { VerificationState.Ready } } // unpinned
            rejects("IDENTITY_CHANGED") {
                session.beginVerification(room.copy(site = api.site.copy(sid = hexId(51)))) { VerificationState.Ready }
            }
            rejects("VERIFICATION_ENDED") { room.copy(peerEntry = hexId(45)).join(oldOffer) }
            check(api.requests.none { it.startsWith("/sas/") })
            val batch = PinBatch(api.site, local.account, randomBytes().hex(), randomBytes().hex(),
                listOf(parent.ref, other).map { PinPeer(randomBytes().hex(), it) })
            val frozen = session.trust()
            val member = RoomMember(batch.peers.first().entry, parent.account, parent.id, true, null)
            check(frozen.authorized(member) != null && frozen.pinned(member) == null)
            check(frozen.result(member.copy(admitted = false), nowMs()) == TrustResult.eligible)
            check(api.requests.count { it == "/sync/get" } == 2 && "/sync/put" !in api.requests)
            for (foreign in listOf(batch.copy(owner = parent.account), batch.copy(site = api.site.copy(pin = hexId(44, 48))))) {
                rejects("GROUP_STATE_CHANGED") { frozen.pinBuilt(foreign) { foreign } }
            }
            val bad = batch.copy(peers = batch.peers + batch.peers.first())
            rejects("GROUP_STATE_CHANGED") { frozen.pinBuilt(bad) { bad } }
            rejects("GROUP_STATE_CHANGED") { frozen.pinBuilt(batch) { batch.copy(candidate = hexId(37)) } }
            val wrong = batch.copy(peers = batch.peers.dropLast(1) + PinPeer(hexId(38), other.copy(root = local.ref.root)))
            rejects("IDENTITY_CHANGED") { frozen.pinBuilt(wrong) { wrong } }
            check("/sync/put" !in api.requests)
            api.put = { throw ChirpException("DENIED", 403) }
            rejects("DENIED") { frozen.pinBuilt(batch) { batch } }
            check(session.trust().pinned(member) == null)
            api.requests.clear()
            api.put = {
                api.live.post("/sync/put", it)
                throw IOException("only the receipt was lost")
            }
            check(frozen.pinBuilt(batch) { batch } == 1L)
            check(api.requests == listOf("/sync/get", "/sync/put", "/sync/get"))
            check(session.trust().pinned(member)?.ref == parent.ref && frozen.pinned(member) == null)
            check(session.snapshot().friends.entries.isEmpty())
            check(frozen.pinBuilt(batch) { batch } == 1L && api.requests.count { it == "/sync/put" } == 1)
            val restarted = ActiveAccount(api, local, first.login, Pins(storage), ::nowMs) { _, _ -> }
            try {
                restarted.load()
                check(restarted.trust().pinned(member)?.ref == parent.ref && restarted.trust().friend(member) == null)
            } finally { restarted.retire(true) }
            val actual = pins.acceptTrust(api.site, local.ref, local.sync, api.live.post("/sync/get").obj())
            check(actual.book == TrustBook().pin(batch.peers.map { it.ref }))
            println("PASS synthetic BUILD boundary, all-or-none batch, idempotence and real commit with lost receipt")

            api.put = { api.live.post("/sync/put", it) }
            val initial = proof(session, parent)
            rejects("GROUP_STATE_CHANGED") { frozen.pinBuilt(batch) { null } }
            check(session.save(initial, "Cloud", "windows") {} == 2L)
            val nextBatch = batch.copy(candidate = randomBytes().hex(),
                peers = listOf(PinPeer(randomBytes().hex(), child.ref)))
            check(session.trust().pinBuilt(nextBatch) { nextBatch } == 3L)
            val invited = proof(session, child)
            val old = checkNotNull(session.snapshot().friends.known(parent.ref))
            check(session.snapshot().friends.known(child.ref) == null)
            val blocked = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            api.put = {
                blocked.complete(Unit)
                resume.await()
                api.live.post("/sync/put", it)
            }
            val editing = async { session.edit(old, "Rename") }
            blocked.await()
            val obsolete = async { rejects("TRUST_CHANGED") { session.save(invited, "Cloud", "android") {} } }
            resume.complete(Unit)
            editing.await()
            obsolete.await()
            check(session.snapshot().friends.entries.single() == old.copy(label = "Rename"))
            check(session.save(proof(session, child), "Rename", "android") {} == 5L)
            val verified = session.snapshot().friends
            check(verified.entries.size == 2 && verified.entries.all { it.label == "Rename" })
            val note = checkNotNull(verified.known(parent.ref))
            val pending = proof(session, parent)
            rejects("VERIFICATION_BUSY") { session.beginVerification(room) { VerificationState.Ready } }
            api.requests.clear()
            val notifications = mutableListOf<Boolean>()
            session.trustChanged = { notifications += it.friend(member) != null }
            diskFull = true
            rejects("VAULT_UNAVAILABLE") { session.edit(note, null) }
            check(session.snapshot().trusted(note) && api.requests.isEmpty() && notifications.isEmpty())
            diskFull = false
            session.edit(note, null)
            check(session.trust().result(member.copy(admitted = false), nowMs()) == TrustResult.eligible)
            check(api.requests.isEmpty() && session.trust().pinned(member) != null && notifications == listOf(false))
            session.trustChanged = {}
            rejects("TRUST_CHANGED") { session.save(pending, "Rename", "windows") {} }
            rejects("VERIFICATION_ENDED") { session.requireInvitation(room, oldOffer) }
            check(api.requests.isEmpty())
            session.refreshTrust()
            check(session.snapshot().friends.known(parent.ref) == null)
            val sibling = checkNotNull(session.snapshot().friends.known(child.ref))
            session.edit(sibling, "Together")
            val current = pins.acceptTrust(api.site, local.ref, local.sync, api.live.post("/sync/get").obj())
            check(current.book.accounts.getValue(parent.account).devices.values.all { it.state == TrustState.Verified })
            check(session.snapshot().friends.known(parent.ref) == null)
            val reopened = ActiveAccount(api, local, first.login, Pins(records()), ::nowMs) { _, _ -> }
            try {
                reopened.load()
                check(reopened.snapshot().friends.entries.single() == sibling.copy(label = "Together"))
                check(reopened.trust().pinned(member)?.ref == parent.ref && reopened.trust().friend(member) == null)
                val renamed = current.book.rename(sibling.copy(label = "Together"), "Remote")
                api.live.post("/sync/put", current.seal(api.site, local.ref, local.sync, renamed))
                session.refreshTrust()
                check(session.snapshot().friends.entries.single() == sibling.copy(label = "Remote"))
                check(session.trust().friend(member) == null)
                println("PASS file-backed removal across reopen and independent remote label change")
            } finally { reopened.retire(true) }
            val again = proof(session, parent)
            api.requests.clear()
            diskFull = true
            rejects("VAULT_UNAVAILABLE") { session.save(again, "Remote", "windows") {} }
            check(session.snapshot().friends.known(parent.ref) == null && "/sync/put" !in api.requests)
            diskFull = false
            check(session.save(proof(session, parent), "Remote", "windows") {} == current.version + 1)
            check("/sync/put" !in api.requests && session.snapshot().friends.entries.size == 2)
            rejects("VERIFICATION_ENDED") { pending.invited.requireCurrent() }
            friendUpdateFailure(api.live, local, first.login, pins, checkNotNull(session.snapshot().friends.known(parent.ref)))
            println("PASS signed SAS peer checks, concurrent account rename, local-only removal, stale and fresh rechecks")
            cleanup(session, api, other, batch)
            coldConflicts(session, parent.ref)
            sasConflicts(session, second)
            refreshConflicts(session, parent.ref, other)
        } finally {
            session.retire(true)
            Files.deleteIfExists(file)
        }
    }

private suspend fun coldLaunch(http: ChirpHttp, site: Site, child: LocalDevice, parent: LocalDevice, autoSignIn: Boolean) {
    val slot = IdentitySlot(child.account, child.id, child.ref.fingerprint, null, pending = false)
    val saved = SavedLogin(site, slot, autoSignIn)
    val choice = LaunchChoice(site.key, slot.account, slot.device, slot.fingerprint, enabled = autoSignIn)
    // Drop the tunnel without /logout, and discard the original in-memory login.
    val record = http.connect(site, 1).use { api ->
        api.login(child, clockCheck = {}).continuity.using { LaunchRecord.encode(choice, it) }
    }
    suspend fun restart(api: Gateway): Login {
        val previous = LaunchRecord.decode(record).use { checkNotNull(it.markerFor(saved, child.ref)) }
        return previous.using { resumeAfterUnlock(it) { mode -> api.login(child, mode, {}) } }
    }
    record.using {
        http.connect(site, 1).use { api ->
            val oldPath = runCatching { api.login(child, LoginMode.OnlyIfIdle, {}) }.exceptionOrNull()
            check(oldPath is ConditionalLoginDenied)
            restart(api).continuity.using { marker ->
                LaunchRecord.decode(record).use { check(marker.contentEquals(it.previous)) }
            }
            check(api.currentIdentity(child.ref).name == "Cumulus")
            api.post("/logout")
        }
        // A forgotten marker permits a fresh idle-only login, never a takeover.
        http.connect(site, 1).use { api ->
            restart(api).continuity.using { marker ->
                LaunchRecord.decode(record).use { check(!marker.contentEquals(it.previous)) }
            }
        }
        http.connect(site, 1).use { other ->
            other.login(parent, clockCheck = {}).continuity.fill(0)
            http.connect(site, 1).use { api ->
                check(runCatching { restart(api) }.exceptionOrNull() is ConditionalLoginDenied)
            }
            check(other.currentIdentity(parent.ref).name == "Cumulus")
            other.post("/logout")
        }
    }
    println("PASS cold launch (autoSignIn=$autoSignIn) resumes after disconnect, renews after expiry and preserves another device's login")
}

internal suspend fun trustInterop(
    http: ChirpHttp, first: ActiveAccount, second: ActiveAccount, originalPins: Pins, file: ByteArray, password: ByteArray,
) {
    val site = first.api.site
    val admin = checkNotNull(first.administration)
    val other = http.connect(site, 1).use { enroll(it, admin, 101) }
    http.connect(site, 1).use { fresh ->
        pairedWithDeferredPickup(fresh, http, second).use { child ->
            batchAndNotes(first, second, child, other)
            second.refreshTrust()
            val batch = PinBatch(site, second.local.account, randomBytes().hex(), randomBytes().hex(),
                listOf(PinPeer(randomBytes().hex(), first.local.ref)))
            second.trust().pinBuilt(batch) { batch }
            second.save(proof(second, first.local), "Nimbus", "android") {}
            val old = checkNotNull(second.snapshot().friends.known(first.local.ref))
            second.edit(old, null)
            second.refreshTrust()
            check(second.snapshot().friends.entries.isEmpty())
            val reloaded = ActiveAccount(second.api, second.local, second.login, originalPins, ::nowMs) { _, _ -> }
            try {
                reloaded.load()
                check(reloaded.snapshot().friends.entries.isEmpty())
            } finally { reloaded.retire(true) }
            // Conditional cold-launch login MUST refuse while another device is active and never displace it.
            val busy = runCatching { fresh.login(child, LoginMode.OnlyIfIdle, clockCheck = {}) }.exceptionOrNull()
            check(busy is ChirpException && busy.status == 403 && busy.code == "DENIED")
            check(second.api.currentIdentity(second.local.ref).name == "Cumulus")
            println("PASS conditional only_if_idle login refuses without displacing active device")
            second.api.post("/logout")
            val login = fresh.login(child, LoginMode.OnlyIfIdle, clockCheck = {})
            val pins = Pins(MemoryRecords()).also { it.remember(site, fresh.generation) }
            val paired = ActiveAccount(fresh, child, login, pins, ::nowMs) { _, _ -> }
            try {
                paired.load()
                check(paired.snapshot().friends.entries.single() == old)
                check(paired.snapshot().allowed[second.local.id] == second.local.ref)
                fresh.post("/logout")
            } finally { paired.retire(true); login.continuity.fill(0) }
            coldLaunch(http, site, child, second.local, autoSignIn = false)
            coldLaunch(http, site, child, second.local, autoSignIn = true)
            println("PASS original login keeps local removal while a newly paired device decrypts the verified record")
        }
    }
    http.connect(site, 1).use { fresh ->
        Enrollment.recover(fresh.core, file, password).use { recovered ->
            val local = recovered.device
            val request = fresh.application(local, true)
            admin.confirm(admin.prepare(AdminAction.Decision(request, true)))
            val login = fresh.login(local, clockCheck = {})
            local.application = null
            for (pins in listOf(originalPins, Pins(MemoryRecords()))) {
                pins.remember(site, fresh.generation)
                val session = ActiveAccount(fresh, local, login, pins, ::nowMs) { _, _ -> }
                try {
                    session.load()
                    check(session.snapshot().friends.known(first.local.ref)?.label == "Nimbus")
                    check(session.snapshot().allowed[second.local.id] == second.local.ref)
                } finally { session.retire(true) }
            }
            login.continuity.fill(0)
            println("PASS recovered login opens the same trust store with existing and fresh local history")
        }
    }
}
