package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.GroupSession
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class CrossedInvitation(val offer: Invitation) : ChirpException("SAS_PEER_BUSY", 409)

internal fun Fields.confirmationTag(): ByteArray {
    val tag = get("wire") as? ByteArray
    if (get("kind") != "tag" || tag == null || tag.size != 48) invalid("SAS_TAG_INVALID")
    return tag
}

internal sealed interface SasResult {
    class Trusted(val id: String, val peer: DeviceRef, val invited: VerificationStart) : SasResult
    class Paired(val child: LocalDevice) : SasResult
    data object Issued : SasResult
}

/** Sealed across an interrupted /pair/pickup so the new device can collect its certificate later. */
internal class PendingPickup(
    val issuer: DeviceBundle,
    private val claim: ByteArray,
    private val boxKey: ByteArray,
    val device: String,
    private val keys: DeviceKeys,
) : Closeable {
    init {
        verify(claim.size == 32 && boxKey.size == 32 && entryIDPattern.matches(device))
    }

    val account get() = issuer.account
    private var closed = false

    @Synchronized fun encode(): ByteArray {
        verify(!closed, "IDENTITY_CLOSED")
        return keys.copyBytes().using { secret ->
            Cbor.encode(listOf(6, issuer.row, claim, boxKey, device.unhex(), secret))
        }
    }

    suspend fun collect(api: Gateway, core: NativeCore): LocalDevice {
        val (claimCopy, keyCopy, keysCopy) = synchronized(this) {
            verify(!closed, "IDENTITY_CLOSED")
            Triple(claim.copyOf(), boxKey.copyOf(), keys.copy())
        }
        try {
            val row = claimCopy.using { api.post("/pair/pickup", fields("claim" to it)).obj() }
            val bundle = DeviceBundle.read(listOf(row["account"], row["root"], row["chain"]))
            verify(bundle.account == issuer.account && bundle.root == issuer.root &&
                bundle.chain.size == issuer.chain.size + 1 &&
                issuer.chain.indices.all { issuer.chain[it].contentEquals(bundle.chain[it]) } &&
                bundle.verifyWith(core, keysCopy).id == device, "IDENTITY_CHANGED")
            val sync = keyCopy.using { aesBox(it, device.unhex(), row.bin("box", 60), true) }
            return LocalDevice.validated(core, keysCopy, sync, bundle)
        } catch (e: Throwable) {
            claimCopy.fill(0)
            keyCopy.fill(0)
            keysCopy.close()
            throw e
        }
    }

    @Synchronized override fun close() {
        closed = true
        claim.fill(0)
        boxKey.fill(0)
        keys.close()
    }

    companion object {
        fun decode(bytes: ByteArray): PendingPickup {
            val row = Cbor.decode(bytes).array()
            try {
                verify(row.size == 6 && row[0].number() == 6L)
                return PendingPickup(
                    DeviceBundle.read(row[1]),
                    row[2].bytes(32),
                    row[3].bytes(32),
                    row[4].bytes(32).hex(),
                    DeviceKeys(row[5].bytes(160)),
                )
            } catch (e: Throwable) {
                (row.getOrNull(2) as? ByteArray)?.fill(0)
                (row.getOrNull(3) as? ByteArray)?.fill(0)
                (row.getOrNull(5) as? ByteArray)?.fill(0)
                throw e
            }
        }
    }
}

/** A join binds the known offer before the reply arrives. Release just that
 * exchange on an uncertain reply or a local failure after admission. */
internal suspend fun <T> Gateway.joinExchange(offer: SasJoin, accept: (ByteArray) -> T): T {
    val id = offer.id
    var joined = false
    try {
        val response = post("/sas/join", offer.body())
        joined = true
        currentCoroutineContext().ensureActive()
        val initial = response.bytes()
        if (offer is SasJoin.Pairing) verify(sha384(initial).contentEquals(offer.hash), "IDENTITY_CHANGED")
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
    val deadline: Long,
    private val owner: LocalDevice? = null,
    private val candidate: ByteArray? = null,
    private val newKeys: DeviceKeys? = null,
    val newId: String? = null,
    private val initial: ByteArray? = null,
    private val authority: Authority? = null,
    private val checkIssuerRoot: (suspend (DeviceBundle) -> Unit)? = null,
) : Closeable {
    private sealed interface Purpose {
        class Friend(val account: ActiveAccount, val invited: VerificationStart, val platform: String) : Purpose
        data object NewDevice : Purpose
        data object Authorize : Purpose
    }
    private enum class Phase { Waiting, Comparing, Confirming, Rejected, Finished, Cancelled }
    @Volatile private var phase = Phase.Waiting
    private val core = NativeCore(api.site)
    val target get() = (purpose as? Purpose.Friend)?.invited?.room
    val qr = if (purpose == Purpose.NewDevice)
        api.site.pairingCode(session.unhex(), sha384(checkNotNull(candidate)))
        else null
    private var issuer: DeviceBundle? = null
    var peer: DeviceRef? = null
        private set
    private var code: String? = null

    private fun requireOpen() {
        verify(api.isOpen && elapsed() < deadline && phase != Phase.Cancelled && phase != Phase.Rejected, "VERIFICATION_ENDED")
        if (purpose is Purpose.Friend) purpose.invited.checkId(session)
    }
    // Also checked on account/roster notifications while /sas/next is asleep.
    // Once the proof is complete our own save can legitimately change the book.
    fun recheckFriend() {
        val friend = purpose as? Purpose.Friend ?: return
        requireOpen()
        if (phase == Phase.Finished) friend.invited.requireLive() else friend.invited.requireCurrent()
    }
    private suspend fun live(ready: Boolean = false) {
        currentCoroutineContext().ensureActive()
        requireOpen()
        if (purpose is Purpose.Friend) {
            if (ready) purpose.invited.awaitReady(::requireOpen) else purpose.invited.requireCurrent()
        }
    }
    private suspend fun send(wire: ByteArray, kind: String = "flight") {
        live(ready = true)
        verify(wire.size in 1..4096 && (kind != "tag" || wire.size == 48))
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
            if (msg["kind"] == "wait") continue
            if (kind == "tag" && purpose is Purpose.Friend) return msg.confirmationTag()
            verify(msg.text("kind") == kind)
            return msg.bin("wire").also { verify(it.isNotEmpty() && (kind != "tag" || it.size == 48)) }
        }
    }
    suspend fun watch() {
        while (phase == Phase.Comparing) verify(poll(true).text("kind") == "wait")
    }

    /** Latch on the actor before cancelling the watch. No tag or trust edit follows. */
    fun rejectFriend(id: String, compared: String): Boolean {
        if (purpose !is Purpose.Friend || phase != Phase.Comparing || id != session ||
            compared != code || elapsed() >= deadline) return false
        phase = Phase.Rejected
        code = null
        return true
    }

    suspend fun compare(): String {
        verify(phase == Phase.Waiting)
        live()
        val initiator = when (purpose) {
            is Purpose.Friend -> {
                val own = checkNotNull(owner)
                val other = DeviceBundle.read(Cbor.decode(initial ?: next("peer")))
                val ref = purpose.account.checkPeer(other, purpose.invited)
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
                checkNotNull(checkIssuerRoot)(other)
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
        live(ready = true)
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
        deferPickup: (suspend (PendingPickup) -> Unit)? = null,
    ): SasResult {
        live()
        verify(phase == Phase.Comparing && compared == code, "VERIFICATION_ENDED")
        phase = Phase.Confirming
        code = null
        beforeTag()
        live(ready = true)
        core.call(Op.SAS_CONFIRM, compared.utf8()).using { send(it, "tag") }
        val proof = next("tag").using {
            try { core.call(Op.SAS_FINISH, it) }
            catch (e: ChirpException) {
                if (purpose is Purpose.Friend && e.code == "NATIVE_REJECTED") invalid("SAS_TAG_INVALID")
                throw e
            }
        }
        val result = proof.using {
            when (purpose) {
                is Purpose.Friend -> {
                    val ref = checkNotNull(peer)
                    verify(it.size == 48 && it.hex() == ref.fingerprint && ref == purpose.invited.room.peer,
                        "SAS_TAG_INVALID")
                    live(ready = true)
                    SasResult.Trusted(session, ref, purpose.invited)
                }
                Purpose.NewDevice -> pickup(it, deferPickup)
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

    /** Called only after an explicit comparison. A proof is single-use and
     * cannot be redirected to another invitation, device or platform. */
    suspend fun confirmFriend(compared: String, label: String, current: () -> Unit = {}) {
        val friend = purpose as? Purpose.Friend ?: invalid("VERIFICATION_ENDED")
        verify(Friend.validLabel(label.trim()), "INVALID_LABEL")
        val result = confirm(compared, current, { invalid() }, { invalid() }) as SasResult.Trusted
        friend.account.save(result, label, friend.platform) {
            requireOpen()
            current()
        }
    }

    private suspend fun pickup(proof: ByteArray, deferPickup: (suspend (PendingPickup) -> Unit)?): SasResult.Paired {
        val parent = checkNotNull(issuer)
        val id = checkNotNull(newId)
        verify(proof.size == 80 && proof.copyOfRange(0, 48).hex() == peer?.fingerprint, "IDENTITY_CHANGED")
        val claim = next("claim")
        val pending = try {
            verify(claim.size == 32)
            PendingPickup(parent, claim, proof.copyOfRange(48, 80), id, checkNotNull(newKeys).copy())
        } catch (e: Throwable) {
            claim.fill(0)
            throw e
        }
        return pending.use { ticket ->
            try {
                val child = ticket.collect(api, core)
                try {
                    live()
                    SasResult.Paired(child)
                } catch (e: Throwable) {
                    child.close()
                    throw e
                }
            } catch (e: Throwable) {
                // If /pair/pickup failed after receiving the claim, persist the sealed pickup
                // ticket so the user can collect the issued certificate without re-pairing.
                if (deferPickup != null && (e !is ChirpException || e.status != 404 && e.code != "IDENTITY_CHANGED")) {
                    withContext(NonCancellable) { deferPickup(ticket) }
                }
                throw e
            }
        }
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
        if (purpose is Purpose.Friend) purpose.invited.close()
        newKeys?.close()
        core.close()
    }

    companion object {
        private fun begin(account: ActiveAccount, group: GroupSession, room: RoomVerification): Purpose.Friend {
            val platform = group.platform(room)
            val invited = account.beginVerification(room) { group.verificationState(room) }
            return Purpose.Friend(account, invited, platform)
        }

        suspend fun openFriend(
            account: ActiveAccount, group: GroupSession, room: RoomVerification, elapsed: () -> Long,
        ): DevicePairing {
            val friend = begin(account, group, room)
            try {
                val deadline = elapsed() + FRIEND_LIFETIME_MS
                val id = try { account.api.post("/sas/open", room.openBody()).bytes(32).hex() }
                catch (e: ChirpException) {
                    if (e.status != 409 || e.code != "SAS_PEER_BUSY") throw e
                    val reverse = account.findInvitation(room) ?: throw e
                    verify(friend.invited.requireCurrent() == VerificationState.Ready, "VERIFICATION_ENDED")
                    throw CrossedInvitation(reverse)
                }
                friend.invited.bind(id)
                val exchange = DevicePairing(account.api, id, elapsed, friend, deadline, account.local)
                try {
                    exchange.live()
                    return exchange
                } catch (e: Throwable) {
                    withContext(NonCancellable) { runCatching { withTimeoutOrNull(2_000) { exchange.cancel() } } }
                    throw e
                }
            } catch (e: Throwable) { friend.invited.close(); throw e }
        }

        suspend fun joinFriend(
            account: ActiveAccount, group: GroupSession, room: RoomVerification, invitation: Invitation,
            elapsed: () -> Long,
        ): DevicePairing {
            val offer = room.join(invitation)
            val friend = begin(account, group, room)
            try {
                val deadline = account.requireInvitation(room, invitation)
                friend.invited.bind(invitation.id)
                verify(elapsed() < deadline && friend.invited.requireCurrent() == VerificationState.Ready,
                    "VERIFICATION_ENDED")
                return account.api.joinExchange(offer) { initial ->
                    friend.invited.requireCurrent()
                    verify(initial.isNotEmpty() && elapsed() < deadline, "VERIFICATION_ENDED")
                    account.consumeInvitation(invitation.id)
                    DevicePairing(account.api, invitation.id, elapsed, friend, deadline, account.local, initial = initial)
                }
            } catch (e: Throwable) { friend.invited.close(); throw e }
        }

        suspend fun request(api: Gateway, elapsed: () -> Long, checkIssuerRoot: suspend (DeviceBundle) -> Unit): DevicePairing {
            val keys = DeviceKeys(api.core.call(Op.DEVICE_NEW))
            try {
                val device = randomBytes()
                val tuple = Cbor.encode(listOf(6, "pair-candidate", api.site.sid.unhex(), api.site.origin, device) + keys.publicKeys(api.core))
                val deadline = elapsed() + 300_000L
                val id = api.post("/sas/open", fields("candidate" to tuple)).bytes(32).hex()
                return DevicePairing(api, id, elapsed, Purpose.NewDevice, deadline, candidate = tuple, newKeys = keys,
                    newId = device.hex(), checkIssuerRoot = checkIssuerRoot)
            } catch (e: Throwable) { keys.close(); throw e }
        }
        suspend fun authorize(api: Gateway, own: LocalDevice, code: String, authority: Authority,
                              elapsed: () -> Long): DevicePairing {
            val offer = api.site.readPairingCode(code)
            val deadline = elapsed() + 300_000L
            return api.joinExchange(offer) { tuple ->
                DevicePairing(api, offer.id.hex(), elapsed, Purpose.Authorize, deadline, own, candidate = tuple, authority = authority)
            }
        }
        suspend fun decline(account: ActiveAccount, group: GroupSession, room: RoomVerification, invitation: Invitation) {
            verify(group.verificationState(room) == VerificationState.Ready, "VERIFICATION_ENDED")
            account.requireInvitation(room, invitation)
            verify(group.verificationState(room) == VerificationState.Ready, "VERIFICATION_ENDED")
            account.api.post("/sas/decline", fields("id" to invitation.id.unhex()))
            account.consumeInvitation(invitation.id)
        }
    }
}
