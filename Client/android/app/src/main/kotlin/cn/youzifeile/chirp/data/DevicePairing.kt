package cn.youzifeile.chirp.data

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class PeerTarget(
    val account: String, val id: String? = null, val fingerprint: String? = null, val invitation: String? = null,
) {
    init {
        verify(entryIDPattern.matches(account) && (id == null) == (fingerprint == null) &&
            (id == null || entryIDPattern.matches(id)) && (fingerprint == null || digestPattern.matches(fingerprint)) &&
            (invitation == null || (id != null && entryIDPattern.matches(invitation))))
    }
    fun matches(ref: DeviceRef) = account == ref.account && (id == null || id == ref.id && fingerprint == ref.fingerprint)
    fun matches(row: Invitation) = account == row.account && (id == null || id == row.device && fingerprint == row.fingerprint) &&
        (invitation == null || invitation == row.id)
    companion object {
        fun parse(site: Site, value: String): PeerTarget {
            val items = site.readCode(value, "verify", "account", "device", "fingerprint")
            return PeerTarget(items.getValue("account").from64(32).hex(), items.getValue("device").from64(32).hex(),
                items.getValue("fingerprint").from64(48).hex())
        }
        fun from(row: Invitation) = PeerTarget(row.account, row.device, row.fingerprint, row.id)
    }
}

internal sealed interface SasResult {
    class Trusted(val peer: DeviceRef) : SasResult
    class Paired(val child: LocalDevice) : SasResult
    data object Issued : SasResult
}

/** A join binds the known offer before the reply arrives. Release just that
 * exchange on an uncertain reply or a local failure after admission. */
internal suspend fun <T> Gateway.joinExchange(id: ByteArray, hash: ByteArray? = null, accept: (ByteArray) -> T): T {
    val body = if (hash == null) fields("id" to id) else fields("id" to id, "hash" to hash)
    var joined = false
    try {
        val response = post("/sas/join", body)
        joined = true
        currentCoroutineContext().ensureActive()
        val initial = response.bytes()
        if (hash != null) verify(sha384(initial).contentEquals(hash), "IDENTITY_CHANGED")
        return accept(initial)
    } catch (e: Exception) {
        val uncertain = e is CancellationException || e.interruption || e.clientFailure().code == "INVALID_RESPONSE"
        if (isOpen && (joined || uncertain)) withContext(NonCancellable) {
            // Preserve the original result even if cleanup itself times out.
            runCatching { withTimeoutOrNull(2_000) { post("/sas/cancel", fields("id" to id)) } }
        }
        throw e
    }
}

/** One purpose, relay id and ephemeral native context per attempt. No cross-tunnel continuation. */
internal class DevicePairing private constructor(
    private val api: Gateway,
    val session: String,
    private val elapsed: () -> Long,
    private val purpose: Purpose,
    private val owner: LocalDevice? = null,
    val target: PeerTarget? = null,
    private val candidate: ByteArray? = null,
    private val newKeys: DeviceKeys? = null,
    val newId: String? = null,
    private val initial: ByteArray? = null,
    private val authority: Authority? = null,
) : Closeable {
    enum class Purpose { Friend, NewDevice, Authorize }
    private enum class Phase { Waiting, Comparing, Confirming, Finished, Cancelled }
    @Volatile private var phase = Phase.Waiting
    private val core = NativeCore(api.site)
    val deadline = elapsed() + if (purpose == Purpose.Friend) 600_000L else 300_000L
    val qr = if (purpose == Purpose.NewDevice)
        api.site.code("pair", "session" to session.unhex().url64(), "hash" to sha384(checkNotNull(candidate)).url64())
        else null
    private var issuer: DeviceBundle? = null
    var peer: DeviceRef? = null
        private set
    private var code: String? = null

    private suspend fun live() {
        currentCoroutineContext().ensureActive()
        verify(api.isOpen && elapsed() < deadline && phase != Phase.Cancelled, "VERIFICATION_ENDED")
    }
    private suspend fun send(wire: ByteArray, kind: String = "flight") {
        live()
        api.post("/sas/send", fields("id" to session.unhex(), "kind" to kind, "wire" to wire))
    }
    private suspend fun poll(watch: Boolean): Fields {
        live()
        val fields = fields("id" to session.unhex()).toMutableMap()
        if (watch) fields["watch"] = true
        val row = try { api.post("/sas/next", fields).obj() }
            catch (e: ChirpException) { if (e.status == 403) invalid("VERIFICATION_ENDED") else throw e }
        live()
        return row
    }
    private suspend fun next(kind: String): ByteArray {
        while (true) {
            val msg = poll(false)
            if (msg.text("kind") == "wait") continue
            verify(msg.text("kind") == kind)
            return msg.bin("wire")
        }
    }
    suspend fun watch() {
        while (phase == Phase.Comparing) verify(poll(true).text("kind") == "wait")
    }

    suspend fun compare(): String {
        verify(phase == Phase.Waiting)
        live()
        val initiator = when (purpose) {
            Purpose.Friend -> {
                val own = checkNotNull(owner)
                val other = DeviceBundle.read(Cbor.decode(initial ?: next("peer")))
                val ref = other.verifyWith(core)
                verify(ref.account != own.account && checkNotNull(target).matches(ref), "IDENTITY_CHANGED")
                checkNotNull(authority).requireCurrent(ref)
                peer = ref
                if (initial == null) {
                    send(own.keys.peer().using { core.call(Op.SAS_START, own.bundle.wire, other.wire, it) })
                } else {
                    val first = next("flight")
                    send(own.keys.peer().using { core.call(Op.SAS_REPLY, own.bundle.wire, other.wire, it, first) })
                }
                initial == null
            }
            Purpose.NewDevice -> {
                val other = DeviceBundle.read(Cbor.decode(next("peer")))
                peer = other.verifyWith(core)
                issuer = other
                send(checkNotNull(newKeys).peer().using {
                    core.call(Op.CANDIDATE_START, checkNotNull(candidate), other.wire, it, session.unhex())
                })
                true
            }
            Purpose.Authorize -> {
                val own = checkNotNull(owner)
                val first = next("flight")
                send(own.keys.peer().using {
                    core.call(Op.CANDIDATE_REPLY, own.bundle.wire, checkNotNull(candidate), it, first, session.unhex())
                })
                false
            }
        }
        send(core.call(Op.SAS_RECEIVE, next("flight")))
        if (initiator) verify(core.call(Op.SAS_RECEIVE, next("flight")).isEmpty())
        live()
        val result = core.call(Op.SAS_CODE).textUtf8()
        verify(result.matches(Regex("[0-9]{4}-[0-9]{4}-[0-9]{4}")))
        phase = Phase.Comparing
        code = result
        return result
    }

    suspend fun confirm(
        compared: String,
        beforeTag: suspend () -> Unit,
        unlockIssuer: suspend () -> LocalDevice,
        rememberIssued: suspend (String) -> Unit,
        checkIssuer: () -> Unit = {},
    ): SasResult {
        live()
        verify(phase == Phase.Comparing && compared == code, "VERIFICATION_ENDED")
        phase = Phase.Confirming
        code = null
        beforeTag()
        live()
        core.call(Op.SAS_CONFIRM, compared.utf8()).using { send(it, "tag") }
        val proof = next("tag").using { core.call(Op.SAS_FINISH, it) }
        val result = proof.using {
            when (purpose) {
                Purpose.Friend -> {
                    val ref = checkNotNull(peer)
                    verify(it.size == 48 && it.hex() == ref.fingerprint, "IDENTITY_CHANGED")
                    checkNotNull(authority).requireCurrent(ref)
                    live()
                    SasResult.Trusted(ref)
                }
                Purpose.NewDevice -> pickup(it)
                Purpose.Authorize -> {
                    issue(it, unlockIssuer, checkIssuer, rememberIssued)
                    SasResult.Issued
                }
            }
        }
        try {
            live()
            phase = Phase.Finished
            return result
        } catch (e: Throwable) {
            (result as? SasResult.Paired)?.child?.close()
            throw e
        }
    }

    private suspend fun pickup(proof: ByteArray): SasResult.Paired {
        val parent = checkNotNull(issuer)
        val id = checkNotNull(newId)
        verify(proof.size == 80 && proof.copyOfRange(0, 48).hex() == peer?.fingerprint, "IDENTITY_CHANGED")
        val row = next("claim").using { claim ->
            verify(claim.size == 32)
            api.post("/pair/pickup", fields("claim" to claim)).obj()
        }
        live()
        val bundle = DeviceBundle.read(listOf(row["account"], row["root"], row["chain"]))
        verify(bundle.account == parent.account && bundle.root == parent.root && bundle.chain.size == parent.chain.size + 1 &&
            parent.chain.indices.all { parent.chain[it].contentEquals(bundle.chain[it]) } &&
            bundle.verifyWith(core, newKeys).id == id, "IDENTITY_CHANGED")
        val keys = checkNotNull(newKeys).copy()
        try {
            val sync = proof.copyOfRange(48, 80).using { aesBox(it, id.unhex(), row.bin("box", 60), true) }
            return SasResult.Paired(LocalDevice.validated(core, keys, sync, bundle))
        } catch (e: Throwable) { keys.close(); throw e }
    }
    private suspend fun issue(proof: ByteArray, unlockIssuer: suspend () -> LocalDevice,
                              checkIssuer: () -> Unit, remember: suspend (String) -> Unit) {
        val tuple = checkNotNull(candidate)
        verify(proof.size == 80 && proof.copyOfRange(0, 48).contentEquals(sha384(tuple)), "IDENTITY_CHANGED")
        val row = Cbor.decode(tuple).array(8)
        verify(row[0].number() == 6L && row[1].str() == "pair-candidate" &&
            row[2].bytes(32).hex() == api.site.sid && row[3].str() == api.site.origin)
        val id = row[4].bytes(32)
        val publicKeys = row.takeLast(3).map { it.bytes() }
        // Validate the peer's proof and candidate before asking for local presence.
        unlockIssuer().use { own ->
            verify(own.ref == checkNotNull(owner).ref, "IDENTITY_CHANGED")
            live()
            checkNotNull(authority).requireCurrent(own.ref)
            live()
            checkIssuer()
            val child = own.keys.signing().using { own.bundle.issue(core, it, id, publicKeys) }
            val cert = child.chain.last()
            val box = proof.copyOfRange(48, 80).using { aesBox(it, id, own.sync, false) }
            // Pair can commit even if the reply or the claim is lost.
            remember(sha384(cert).hex())
            live()
            checkIssuer()
            api.post("/pair", fields("cert" to cert, "box" to box)).bytes(32).using { send(it, "claim") }
        }
    }

    suspend fun cancel() {
        val notify = phase != Phase.Finished && phase != Phase.Cancelled
        close()
        if (notify) api.post("/sas/cancel", fields("id" to session.unhex()))
    }
    override fun close() {
        if (phase != Phase.Finished) phase = Phase.Cancelled
        code = null
        newKeys?.close()
        core.close()
    }

    companion object {
        suspend fun friend(api: Gateway, own: LocalDevice, target: PeerTarget, authority: Authority,
                           elapsed: () -> Long): DevicePairing {
            verify(target.account != own.account, "IDENTITY_CHANGED")
            val invitation = target.invitation
            if (invitation != null) return api.joinExchange(invitation.unhex()) { initial ->
                DevicePairing(api, invitation, elapsed, Purpose.Friend, own, target, initial = initial, authority = authority)
            }
            val args = fields("target" to target.account.unhex()).toMutableMap()
            target.id?.let { args["target_device"] = it.unhex() }
            val id = api.post("/sas/open", args).bytes(32).hex()
            return DevicePairing(api, id, elapsed, Purpose.Friend, own, target, authority = authority)
        }
        suspend fun request(api: Gateway, elapsed: () -> Long): DevicePairing {
            val keys = DeviceKeys(api.core.call(Op.DEVICE_NEW))
            try {
                val device = randomBytes()
                val tuple = Cbor.encode(listOf(6, "pair-candidate", api.site.sid.unhex(), api.site.origin, device) + keys.publicKeys(api.core))
                val id = api.post("/sas/open", fields("candidate" to tuple)).bytes(32).hex()
                return DevicePairing(api, id, elapsed, Purpose.NewDevice, candidate = tuple, newKeys = keys, newId = device.hex())
            } catch (e: Throwable) { keys.close(); throw e }
        }
        suspend fun authorize(api: Gateway, own: LocalDevice, code: String, authority: Authority,
                              elapsed: () -> Long): DevicePairing {
            val items = api.site.readCode(code, "pair", "session", "hash")
            val hash = items.getValue("hash").from64(48)
            val session = items.getValue("session").from64(32)
            return api.joinExchange(session, hash) { tuple ->
                DevicePairing(api, session.hex(), elapsed, Purpose.Authorize, own, candidate = tuple, authority = authority)
            }
        }
        suspend fun decline(api: Gateway, invitation: Invitation) {
            api.post("/sas/decline", fields("id" to invitation.id.unhex()))
        }
    }
}
