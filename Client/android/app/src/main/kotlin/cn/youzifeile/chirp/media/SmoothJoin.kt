package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class Admission(val room: String, val entry: String) {
    init { verify(roomIDPattern.matches(room) && entryIDPattern.matches(entry)) }
    val fields get() = fields("room" to room, "entry_id" to entry)
}
internal class Preflight(val api: Gateway, val room: String, val fields: Fields)

/** Snapshot both jobs before the task releases its account. A replacement task may already
 * have started its own call by the time the original reservation returns. */
internal class RoomExit(private val reservation: Job?, private val withdrawal: Job?) {
    suspend fun awaitRelease() {
        withTimeoutOrNull(3_000) {
            reservation?.join()
            withdrawal?.join()
        }
    }
}

// Recheck identity and policy after media cleanup. Capacity is resolved by
// /room/reserve atomically with this login's own entry, even in a full room.
internal fun LobbyRoom.reservationIn(lobby: Lobby): LobbyRoom {
    verify(!lobby.maintenance.active, "MAINTENANCE")
    val target = lobby.rooms.singleOrNull { it.id == id } ?: invalid("GROUP_STATE_CHANGED")
    verify(name == target.name && passwordRequired == target.passwordRequired, "GROUP_STATE_CHANGED")
    return target
}

// While the original room is still connected, never release it for a
// destination that changed since the user confirmed the switch.
internal fun LobbyRoom.destinationIn(lobby: Lobby): LobbyRoom {
    val target = reservationIn(lobby)
    verify(hasPlace || !target.hasPlace, "GROUP_STATE_CHANGED")
    verify(target.canRequestPlace, "ROOM_FULL")
    return target
}

internal class RoomSwitch(val source: Admission, val target: LobbyRoom, val password: String) {
    fun validate(current: Admission?, lobby: Lobby) {
        verify(current == source && source.room != target.id, "GROUP_STATE_CHANGED")
        target.destinationIn(lobby)
    }

    fun invalidReason(current: Admission?, lobby: Lobby): String? = try {
        validate(current, lobby)
        null
    } catch (e: ChirpException) {
        e.code
    }
}
// A successful preflight doesn't lock the password. Either request can be denied.
private inline fun <T> roomEntry(options: Fields, send: () -> T): T = try {
    send()
} catch (e: ChirpException) {
    if (e.status == 403 && e.code == "DENIED" && "password" in options)
        throw ChirpException("CLIENT_ROOM_ENTRY_DENIED", e.status)
    throw e
}

internal suspend fun Gateway.preflight(room: String, password: String): Preflight {
    verify(roomIDPattern.matches(room))
    val options = fields("room" to room, "voice_profile" to VOICE_PROFILE).toMutableMap()
    if (password.isNotEmpty()) options["password"] = password
    roomEntry(options) { post("/room/preflight", options) }
    currentCoroutineContext().ensureActive()
    return Preflight(this, room, options)
}
internal suspend fun Gateway.reserve(request: Preflight): Admission {
    verify(request.api === this, "GROUP_STATE_CHANGED")
    val caller = currentCoroutineContext()
    caller.ensureActive()
    // Keep the receipt even if the user backs out while the POST is in flight.
    val place = withContext(NonCancellable) {
        val id = roomEntry(request.fields) { post("/room/reserve", request.fields) }
        Admission(request.room, id.str())
    }
    try {
        caller.ensureActive()
        return place
    } catch (e: Throwable) {
        releaseReservation(place)
        throw e
    }
}

// Until the controller takes ownership, cancellation and initialization failures
// both have to account for the exact reservation returned by the server.
internal suspend fun Gateway.releaseReservation(place: Admission) {
    withContext(NonCancellable) {
        try { leaveRoom(place) } catch (_: Exception) { invalid("RESERVATION_RELEASE_UNKNOWN") }
    }
}

internal enum class WaitingStatus { checking, verification, queued, preparing }
internal data class WaitingPair(val member: RoomMember, val memberResult: TrustResult?, val waitingResult: TrustResult?) {
    val needsVerification get() = memberResult == TrustResult.missing || waitingResult == TrustResult.missing
    val complete get() = memberResult == TrustResult.trusted && waitingResult == TrustResult.trusted
}
internal data class WaitingRequest(
    val applicant: RoomMember, val status: WaitingStatus, val pairs: List<WaitingPair>, val expires: Long, val expiring: Boolean,
) {
    val id get() = applicant.entry
    fun validate(visible: List<RoomMember>, total: Int, preparing: Boolean) {
        verify(pairs.map { it.member }.sameDevices(visible) && (status == WaitingStatus.preparing) == preparing)
        val missing = pairs.any { it.needsVerification }
        val all = total > 0 && pairs.all { it.complete }
        verify(when (status) {
            WaitingStatus.preparing -> total == 0 || all
            WaitingStatus.verification -> missing || visible.size < total
            WaitingStatus.queued -> all
            WaitingStatus.checking -> !missing && (!all || visible.size < total)
        })
    }
    companion object {
        fun parse(row: Fields, members: List<RoomMember>, now: Long): WaitingRequest {
            verify(row.keys == setOf("entry_id", "account", "device", "admitted", "status", "pairs", "expires_in_ms", "expiring"))
            val status = WaitingStatus.entries.firstOrNull { it.name == row.text("status") } ?: invalid()
            val ms = row.long("expires_in_ms")
            verify(ms <= Long.MAX_VALUE / 1_000_000 && now <= Long.MAX_VALUE - ms)
            val pairs = row.items("pairs").map {
                val pair = it.obj()
                verify(pair.keys.all { k -> k in setOf("peer", "member_result", "waiting_result") })
                val peer = members.firstOrNull { m -> m.entry == pair.id("peer") } ?: invalid()
                fun result(k: String) = pair.optionalText(k)?.let { name -> TrustResult.entries.find { t -> t.name == name } ?: invalid() }
                WaitingPair(peer, result("member_result"), result("waiting_result"))
            }
            return WaitingRequest(RoomMember.parse(row, false), status, pairs, now + ms, row.flag("expiring"))
        }
    }
}
internal enum class RoundKind { first, rebuild, rotate, add }

/** Only [switched] can produce switchGrace, including zero. An ordinary snapshot cannot authorize a cutover. */
internal class GroupSnapshot private constructor(
    val session: String, val revision: Long, val members: List<RoomMember>, val requests: List<WaitingRequest>,
    val reservations: List<RoomMember>, val active: String?, val hash: String?, val kind: RoundKind? = null,
    val candidate: String? = null, val target: List<RoomMember> = emptyList(), val verifyReady: Boolean = false,
    val switchGrace: Long? = null,
) {
    fun recipient(entry: String): RoomMember {
        members.find { it.entry == entry }?.let { me ->
            verify(kind != RoundKind.add || active != null)
            for (r in requests) r.validate(listOf(me), members.size, r.applicant in target)
            return me
        }
        val r = requests.singleOrNull() ?: invalid()
        verify(r.id == entry && active == null && members.none { it.alias != null } && (target.isEmpty() || r.applicant in target))
        r.validate(members, members.size, target.isNotEmpty())
        return r.applicant
    }
    fun switched(event: Fields): GroupSnapshot {
        verify(event.keys.all { it in setOf("kind", "session", "roster_revision", "round", "candidate_kind", "target",
            "members", "hash", "base", "old_receive_ms") })
        verify(kind != null && verifyReady && event.text("kind") == "switch" && event.text("candidate_kind") == kind.name &&
            event.id("round") == candidate && event.bin("session", 32).hex() == session && event.optionalText("base") == active &&
            event.items("target") == target.map { it.entry })
        val grace = event.optionalLong("old_receive_ms")
        verify(grace == null || active != null && grace in 1..1000)
        val formal = formal(event)
        verify(formal.sameDevices(target))
        val next = event.long("roster_revision")
        val promoted = kind == RoundKind.add || kind == RoundKind.first
        verify(if (promoted) revision < Long.MAX_VALUE && next == revision + 1 else next == revision)
        return GroupSnapshot(session, next, formal, if (promoted) emptyList() else requests,
            reservations.filterNot { r -> formal.any { it.entry == r.entry } }, candidate, event.bin("hash", 48).hex(),
            switchGrace = grace ?: 0)
    }

    companion object {
        private fun formal(value: Fields): List<RoomMember> {
            val members = value.items("members").map { item ->
                val row = item.obj()
                verify(row.keys.all { it in setOf("entry_id", "account", "device", "admitted", "alias") })
                RoomMember.parse(row, true)
            }
            val aliases = members.mapNotNull { it.alias }
            verify(aliases.distinct().size == aliases.size)
            return members
        }
        fun parse(row: Fields, now: Long): GroupSnapshot {
            verify(row.text("voice_profile") == VOICE_PROFILE && row.keys.all {
                it in setOf("voice_profile", "session", "roster_revision", "members", "waiting", "active", "hash",
                    "candidate", "candidate_kind", "target", "creator", "base", "verify_ready")
            })
            val session = row.bin("session", 32).hex()
            val revision = row.long("roster_revision")
            val members = formal(row)
            val requests = row.items("waiting").map { WaitingRequest.parse(it.obj(), members, now) }
            val reservations = requests.map { it.applicant }
            val all = members + reservations
            fun sorted(list: List<RoomMember>) = list.zipWithNext().all { (a, b) -> a.entry < b.entry }
            verify(revision > 0 && all.size in 1..10 && sorted(members) && sorted(reservations) &&
                all.distinctBy { it.entry }.size == all.size && all.distinctBy { it.account }.size == all.size &&
                all.distinctBy { it.device }.size == all.size)
            val active = if ("active" in row) row.id("active") else null
            val hash = if ("hash" in row) row.bin("hash", 48).hex() else null
            verify(if (active == null) hash == null else hash != null && members.isNotEmpty())
            if ("candidate" !in row) {
                verify(row.keys.none { it in setOf("candidate_kind", "creator", "target", "base", "verify_ready") })
                return GroupSnapshot(session, revision, members, requests, reservations, active, hash)
            }
            val id = row.id("candidate")
            val ready = row.optionalFlag("verify_ready")
            verify(ready || "verify_ready" !in row)
            val kind = RoundKind.entries.find { it.name == row.text("candidate_kind") } ?: invalid()
            val base = row.optionalText("base")
            val target = when (kind) {
                RoundKind.first -> {
                    verify(members.isEmpty() && reservations.size == 1 && base == null)
                    reservations
                }
                RoundKind.rebuild -> { verify(active == null && base == null); members }
                RoundKind.rotate -> { verify(active != null && base == active); members }
                RoundKind.add -> {
                    verify(members.isNotEmpty() && base == active)
                    val adding = requests.singleOrNull { it.status == WaitingStatus.preparing } ?: invalid()
                    (members + adding.applicant).sortedBy { it.entry }
                }
            }
            verify(id != active && target.isNotEmpty() && row.id("creator") == target.first().entry &&
                row.items("target") == target.map { it.entry })
            return GroupSnapshot(session, revision, members, requests, reservations, active, hash, kind, id, target, ready)
        }
    }
}
