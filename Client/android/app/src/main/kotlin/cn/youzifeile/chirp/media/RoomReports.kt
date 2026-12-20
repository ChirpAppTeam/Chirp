package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.nio.ByteBuffer

/** Frozen at ROUND_START. Only the event stream carries the old members' add base. */
internal class RoundInputs(
    site: Site, val place: Admission, val session: String, val id: String, val kind: RoundKind, val base: String?,
    current: Long, members: List<RoomMember>, identities: List<DeviceRef>,
) {
    val members = members.toList()
    val round = id.unhex()
    val self = members.indexOfFirst { it.entry == place.entry }
    val peers = members.size - 1
    val revision: Long
    val roster: ByteArray
    val target: ByteArray
    val rosterHash: ByteArray
    val batch: PinBatch

    init {
        // Canonical x32 text has exactly the unsigned byte order of the raw entries.
        verify(peers in 0..9 && self >= 0 && identities.size == members.size && current > 0 &&
            members.zipWithNext().all { (a, b) -> a.entry < b.entry } &&
            members.distinctBy { it.account }.size == members.size && members.distinctBy { it.device }.size == members.size)
        val rows = members.mapIndexed { i, m ->
            val ref = identities[i]
            verify(m.account == ref.account && m.device == ref.id, "IDENTITY_CHANGED")
            listOf(m.entry.unhex(), ref.account.unhex(), ref.id.unhex(), ref.fingerprint.unhex(48))
        }
        verify(base == null || entryIDPattern.matches(base) && base != id)
        revision = when (kind) {
            RoundKind.first -> {
                verify(current == 1L && peers == 0 && base == null && !members[self].admitted)
                2L
            }
            RoundKind.add -> {
                verify(peers > 0 && current >= members.size && current < Long.MAX_VALUE &&
                    members.count { !it.admitted } == 1 && members[self].admitted == (base != null))
                current + 1
            }
            RoundKind.rotate, RoundKind.rebuild -> {
                verify(members.all { it.admitted } && (kind == RoundKind.rotate) == (base != null))
                current
            }
        }
        roster = Cbor.encode(rows)
        target = Cbor.encode(listOf(kind.name, if (kind == RoundKind.rotate) base?.unhex() else null, revision))
        val scope = listOf(APPLICATION_PROFILE, site.sid.unhex(), site.origin, place.room, session.unhex())
        rosterHash = sha384(Cbor.encode(listOf("roster", scope, revision, rows)))
        batch = PinBatch(site, identities[self].account, session, id, members.indices.filter { it != self }.map {
            PinPeer(members[it].entry, identities[it])
        })
    }

    fun validMask(index: Int, mask: Int) = mask in 0 until (1 shl (peers + 1)) && mask and (1 shl index) == 0

    fun matches(active: GroupSnapshot, admission: Admission) = place == admission && active.active == id &&
        active.session == session && active.revision == revision && active.members.sameDevices(members) &&
        active.members.all { it.admitted } && active.members[self].entry == admission.entry

    fun maskBytes(mask: Int): ByteArray {
        verify(validMask(self, mask), "TRUST_REPORT_INVALID")
        return byteArrayOf((mask ushr 8).toByte(), mask.toByte())
    }
}

internal fun NativeCore.startRound(input: RoundInputs) {
    verify(site == input.batch.site, "GROUP_STATE_CHANGED")
    callEmpty(Op.ROUND_START, input.round, input.roster, input.target)
}

internal inline fun <T> reportFields(read: () -> T): T = try { read() } catch (e: ChirpException) {
    if (e.code == "INVALID_RESPONSE") invalid("TRUST_REPORT_INVALID")
    throw e
}

internal fun NativeCore.setTrust(input: RoundInputs, mask: Int): ULong = reportFields {
    call(Op.TRUST_SET, input.round, input.maskBytes(mask)).using {
        verify(it.size == 8)
        ByteBuffer.wrap(it).long.toULong().also { revision -> verify(revision > 0uL) }
    }
}

internal fun NativeCore.trustReady(input: RoundInputs): List<ByteArray> = reportFields {
    call(Op.TRUST_READY, input.round).using { candidateBoxes(Cbor.decode(it), input.peers) }
}

internal fun NativeCore.verifyReady(input: RoundInputs, hash: ByteArray, inbox: Readies) = reportFields {
    callEmpty(Op.VERIFY_READY, input.round, hash.bytes(48), inbox.data.bytes(input.peers * 32),
        Cbor.encode(candidateBoxes(inbox.trustBoxes, input.peers)))
}

internal fun NativeCore.checkTrust(input: RoundInputs) = callEmpty(Op.TRUST_CHECK, input.round)

internal fun NativeCore.rotateChallenge(input: RoundInputs): ByteArray =
    reportFields {
        verify(input.kind == RoundKind.rotate)
        call(Op.ROTATE_CHALLENGE, input.round).bytes(32)
    }

// The caller serializes localAudio sampling through this call with beginPermit and controls.
internal fun NativeCore.rotateReport(input: RoundInputs, challenges: List<ByteArray>, state: Int): List<ByteArray> = reportFields {
    verify(input.kind == RoundKind.rotate && state in 0..4)
    rotationChallenges(challenges, input.peers + 1)
    call(Op.ROTATE_REPORT, input.round, Cbor.encode(challenges), byteArrayOf(state.toByte())).using { wire ->
        Cbor.decode(wire).array(input.peers).map { it.bytes(35) }
    }
}

internal class RotationResult(val grantMs: Long, val proofMs: Long, val audio: List<RoomAudioStatus?>)

// init is the nine-item CBOR array from the verified decision and first SWITCH_BEGIN sample.
internal fun NativeCore.rotateActivate(input: RoundInputs, hash: ByteArray, tags: ByteArray, graceMs: Long,
                                      init: ByteArray): RotationResult = reportFields {
    verify(input.kind == RoundKind.rotate && hash.size == 48 && tags.size == input.peers * 32 && graceMs in 0..1000)
    call(Op.ROTATE_ACTIVATE, input.round, hash, tags, graceMs.be(), init).using {
        parseRotationResult(it, input.peers)
    }
}

internal fun parseRotationResult(wire: ByteArray, peers: Int): RotationResult = reportFields {
    val result = Cbor.decode(wire).array(3)
    val grant = result[0].number()
    val proof = result[1].number()
    verify(peers in 0..9 && (grant == 0L || grant in 1001..3000) && proof in 0..minOf(1000L, grant))
    val audio = result[2].array(peers).map { it?.let { value -> RoomAudioStatus.parse(value.number()) } }
    verify(if (proof == 0L) audio.all { it == null } else peers > 0)
    RotationResult(grant, proof, audio)
}

internal data class TrustRow(val revision: ULong, val mask: Int?, val remainingMs: Long, val status: String)

/** Validate only the active projection. Neither candidate rows nor a display lifetime can grant media. */
internal fun NativeCore.trustView(input: RoundInputs, mask: Int): List<TrustRow> =
    call(Op.TRUST_VIEW, input.round).using { parseTrustView(it, input, mask) }

internal fun parseTrustView(wire: ByteArray, input: RoundInputs, localMask: Int): List<TrustRow> = reportFields {
    val view = Cbor.decode(wire, allowUInt64 = true).array(3)
    verify(view[0].number() == input.revision && view[1].bytes(48).contentEquals(input.rosterHash))
    view[2].array(input.peers + 1).mapIndexed { i, item ->
        val row = item.array(4)
        val revision = row[0] as? ULong ?: row[0].number().toULong()
        val mask = row[1]?.number()?.also { verify(it in 0..65535) }?.toInt()
        val ms = row[2].number()
        val status = row[3].str()
        if (mask != null) verify(revision > 0uL && input.validMask(i, mask))
        if (i == input.self) verify(status == "local" && mask == localMask && ms == 0L)
        else when (status) {
            "fresh" -> verify(mask != null && ms in 1..5000)
            "pending" -> verify(mask == null && ms == 0L)
            "conflict" -> verify(revision > 0uL && mask == null && ms == 0L)
            else -> invalid()
        }
        TrustRow(revision, mask, ms, status)
    }
}
