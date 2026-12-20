package cn.youzifeile.chirp.data

import kotlin.system.measureNanoTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

private fun ticks() = System.nanoTime() / 1_000_000

// As in TestDirectoryGateway, only the measured account needs a backup and a login.
// All other roots, approvals, activation proofs and certificates are disposable.
internal suspend fun enroll(issuer: Gateway, admin: Administration, n: Int): DeviceRef {
    val core = issuer.core
    val device = core.call(Op.ACCOUNT_NEW).using { raw ->
        val keys = DeviceKeys(core.call(Op.DEVICE_NEW))
        val bundle = raw.copyOfRange(0, 32).using { seed ->
            DeviceBundle(raw.copyOfRange(64, 96).hex(), core.call(Op.SIGN_PUBLIC, seed).hex(), emptyList())
                .issue(core, seed, randomBytes(), keys.publicKeys(core))
        }
        LocalDevice.validated(core, keys, raw.copyOfRange(32, 64), bundle,
            ApplicationRecord(randomBytes().hex(), "Member$n"))
    }
    return device.use {
        val request = issuer.application(device, submit = true)
        admin.confirm(admin.prepare(AdminAction.Decision(request, true)))
        val challenge = issuer.post("/activate/challenge", device.ids).bytes(1568)
        device.keys.login().using { core.call(Op.LOGIN, device.bundle.wire, it, challenge) }.using {
            issuer.post("/activate", fields("mac" to it, "backup_confirmed" to true))
        }
        device.ref
    }
}

internal suspend fun enrollChild(api: Gateway, owner: LocalDevice): DeviceRef {
    val id = randomBytes()
    val bundle = DeviceKeys(api.core.call(Op.DEVICE_NEW)).use { keys ->
        owner.keys.signing().using { owner.bundle.issue(api.core, it, id, keys.publicKeys(api.core)) }
    }
    val box = randomBytes().using { aesBox(it, id, owner.sync, false) }
    api.post("/pair", fields("cert" to bundle.chain.last(), "box" to box)).bytes(32).fill(0)
    return bundle.verifyWith(api.core)
}

private enum class Fault { Truncated, Omitted, Root, Replay, Signature, Sync }

// Keep all real wire and signature checks. Only the selected test reply is altered.
private class Probe(private val live: Gateway) : Gateway by live {
    var fault: Fault? = null
    var replace: String? = null
    private val nonces = mutableSetOf<String>()
    private val inFlight = mutableSetOf<String>()
    private val requested = mutableSetOf<String>()
    private val last = mutableMapOf<String, String>()
    var started = 0L
    var syncReads = 0
    val challenges get() = requested.size

    override suspend fun statusTargets(own: DeviceRef): List<StatusAccount> {
        started = System.nanoTime()
        check(inFlight.isEmpty())
        requested.clear()
        last.clear()
        syncReads = 0
        val rows = live.statusTargets(own)
        return when (fault) {
            Fault.Truncated -> readDirectory(byteArrayOf(0x5a, 0).inputStream(), own)
            Fault.Omitted -> rows.filter { it.account == own.account }
            Fault.Root -> {
                val other = rows.first { it.account != own.account && it.devices.first() == replace }
                rows.map { if (it === other) StatusAccount(it.account, own.root, it.devices) else it }
            }
            else -> rows
        }
    }

    override suspend fun post(path: String, body: Fields): Any? {
        if (path == "/sync/get") {
            syncReads++
            if (fault == Fault.Sync) throw ChirpException("BUSY", 503)
        }
        if (path != "/status") return live.post(path, body)
        val account = body.bin("account", 32).hex()
        val id = body.bin("device", 32).hex()
        check(nonces.add(body.bin("nonce", 32).hex()) && requested.add(id))
        check(last.getOrDefault(account, "") < id)
        last[account] = id
        check(inFlight.add(account) && inFlight.size <= 6)
        try {
            val request = if (fault == Fault.Replay) body + fields("nonce" to randomBytes()) else body
            val signed = live.post(path, request).bytes()
            if (fault == Fault.Signature && requested.size >= 7) signed[signed.lastIndex] = signed.last().inc()
            return signed
        } finally { inFlight.remove(account) }
    }
}

private suspend fun scheduledRefresh(api: Probe, session: ActiveAccount) = coroutineScope {
    val before = session.authorization
    val refreshed = CompletableDeferred<Long>()
    session.trustChanged = { refreshed.complete((System.nanoTime() - api.started) / 1000) }
    val watcher = session.monitor(this) { refreshed.completeExceptionally(it) }
    try {
        val us = withTimeout(40_000) { refreshed.await() }
        check(session.authorization !== before)
        val oldLeft = minOf(before.until - ticks(), before.wallUntilMs - System.currentTimeMillis())
        check(oldLeft > 0)
        println("PASS scheduled_refresh_us=$us old_left_ms=$oldLeft new_left_ms=${session.trust().until - ticks()}")
    } finally {
        watcher.cancelAndJoin()
        session.trustChanged = {}
    }
}

private suspend fun failedRefreshes(
    api: Probe, session: ActiveAccount, pins: Pins, added: DeviceRef,
) {
    val before = session.snapshot()
    val previous = session.authorization
    for ((fault, code) in listOf(
        Fault.Truncated to "DIRECTORY_INVALID", Fault.Omitted to "DIRECTORY_INVALID",
        Fault.Replay to "NATIVE_REJECTED",
        Fault.Signature to "NATIVE_REJECTED", Fault.Sync to "BUSY",
    )) {
        api.fault = fault
        rejects(code) { session.refreshTrust() }
        check(session.snapshot() == before && session.authorization === previous) { "Published on $fault" }
        check(pins.history(api.site, added.account) == History())
        if (fault == Fault.Truncated || fault == Fault.Omitted) check(api.challenges == 0)
        check(api.syncReads == if (fault == Fault.Sync) 1 else 0)
    }
    api.replace = previous.allowed.keys.first { it != session.local.id }
    api.fault = Fault.Root
    rejects("IDENTITY_CHANGED") { session.refreshTrust() }
    check(session.authorization.conflicts.isNotEmpty() && session.authorization.until == previous.until &&
        session.authorization.wallUntilMs == previous.wallUntilMs && api.syncReads == 0)
    check(pins.history(api.site, added.account) == History())
    api.fault = null
    println("PASS incomplete, omitted, substituted root, nonce replay, signature and sync failures never renew the grant")
}

private suspend fun withdraw(
    live: Gateway, owner: LocalDevice, banned: DeviceRef, revoked: DeviceRef,
) {
    // Independent of the observing session's history. It must learn both denials from /status.
    val pins = Pins(MemoryRecords())
    pins.remember(live.site, live.generation)
    val target = live.devices(owner.account).single { it.id == revoked.id }
    live.revoke(owner, target, Authority(live, pins, ::ticks))
    Administration(live, ::ticks).use { admin ->
        val row = admin.read().devices.single { it.id == banned.id }
        admin.confirm(admin.prepare(AdminAction.Member(row, AdminAction.Member.Operation.Ban)))
    }
}

internal suspend fun directoryInterop(http: ChirpHttp, initial: Tunnel, owner: LocalDevice, singleAccount: Boolean) {
    val site = initial.site
    val members = mutableListOf(owner.ref)
    var current = initial
    val blocked = mutableMapOf<String, BlockedDevice>()
    try {
        http.connect(site, initial.generation).use { issuer ->
            val cases = if (singleAccount) listOf(1 to 33) else listOf(97 to 97, 98 to 98, 100 to 100, 100 to 132)
            for ((accounts, n) in cases) {
                Administration(current, ::ticks).use { admin ->
                    if (members.size == 1 && !singleAccount) admin.confirm(admin.prepare(AdminAction.Registration(true)))
                    while (members.size < accounts) members.add(enroll(issuer, admin, members.size))
                    while (members.size < n) members.add(enrollChild(current, owner))
                }

                // New tunnel and empty history for every cold login. Exclude discovery and setup.
                val fresh = http.connect(site, initial.generation)
                current.close()
                current = fresh
                val api = Probe(current)
                val pins = Pins(MemoryRecords())
                pins.remember(site, api.generation)
                val denied = mutableSetOf<Pair<String, String?>>()
                val start = System.nanoTime()
                val login = api.login(owner, clockCheck = {})
                val session = ActiveAccount(api, owner, login, pins, ::ticks) { account, id -> denied.add(account to id) }
                try {
                    check(session.load().ref == owner.ref)
                    val coldUs = (System.nanoTime() - start) / 1000
                    val expected = members.associateBy { it.id }
                    fun inspect(reads: Int = 1) {
                        val state = session.snapshot()
                        check(api.challenges == n && api.syncReads == reads)
                        check(state.allowed == expected - blocked.keys && state.blocked == blocked)
                        check(session.trust().until - ticks() in 1..60_000)
                    }
                    inspect(2)
                    println("PASS accounts=$accounts devices=$n cold_us=$coldUs left_ms=${session.trust().until - ticks()}")
                    if (n == 132) {
                        val banned = members[1]
                        val revoked = members.last()
                        check(members.count { it.account == owner.account } == 33)
                        withdraw(current, owner, banned, revoked)
                        blocked[banned.id] = BlockedDevice(banned, banned = true, revoked = false)
                        blocked[revoked.id] = BlockedDevice(revoked, banned = false, revoked = true)
                        val previous = session.authorization
                        val revision = pins.history(site, owner.account).revision
                        api.fault = Fault.Sync
                        rejects("BUSY") { session.refreshTrust() }
                        api.fault = null
                        inspect()
                        check(session.authorization.until == previous.until &&
                            session.authorization.wallUntilMs == previous.wallUntilMs)
                        check(banned.account to null in denied && revoked.account to revoked.id in denied)
                        check(pins.history(site, owner.account).revision == revision)
                        check(pins.history(site, banned.account).banned && pins.history(site, owner.account).denies(revoked.id))
                        println("PASS signed account ban and child revocation survive failed sync with both fingerprints")
                    }
                    repeat(3) {
                        val before = session.trust().until
                        val us = measureNanoTime { session.refreshTrust() } / 1000
                        val oldLeft = before - ticks()
                        inspect()
                        println("PASS devices=$n refresh_us=$us old_left_ms=$oldLeft new_left_ms=${session.trust().until - ticks()}")
                    }
                    session.refreshProfiles()
                    check(session.snapshot().profiles.size == accounts - blocked.values.count { it.banned })
                    for (ref in members) {
                        val history = pins.history(site, ref.account)
                        check(history.revision > 0 && history.denies(ref.id) == (ref.id in blocked))
                    }
                    if (singleAccount) {
                        val empty = Pins(MemoryRecords())
                        empty.remember(site, api.generation)
                        val cold = ActiveAccount(api, owner, login, empty, ::ticks) { _, _ -> error("unexpected denial") }
                        try {
                            for ((fault, code) in listOf(Fault.Truncated to "DIRECTORY_INVALID", Fault.Signature to "NATIVE_REJECTED")) {
                                api.fault = fault
                                rejects(code) { cold.load() }
                                rejects("AUTHORIZATION_STALE") { cold.check() }
                                check(api.syncReads == (if (fault == Fault.Truncated) 0 else 1) &&
                                    empty.history(site, owner.account) == History())
                            }
                            println("PASS cold load rejects incomplete directory and bad signature without history or final sync")
                        } finally {
                            api.fault = null
                            cold.retire(retainDevice = true)
                        }
                    }
                    if (n == 97) {
                        val next = enroll(issuer, checkNotNull(session.administration), members.size)
                        members.add(next)
                        failedRefreshes(api, session, pins, next)
                    }
                    if (n == 132) {
                        scheduledRefresh(api, session)
                        inspect()
                    }
                } finally {
                    session.retire(retainDevice = true)
                    login.continuity.fill(0)
                }
            }
        }
    } finally { current.close() }
}
