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
    val eventFields get() = fields + ("platform" to "android")
}
/** Only the login which performed this check may consume it, at most once. */
internal class Preflight(private val api: Gateway, val room: String, options: Fields, val previous: Admission?) {
    private var fields: Fields? = options
    fun take(owner: Gateway): Fields {
        verify(api === owner, "GROUP_STATE_CHANGED")
        return fields?.also { discard() } ?: invalid("GROUP_STATE_CHANGED")
    }
    fun discard() { fields = null }
}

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

internal class RoomSwitch(val source: Admission, val target: LobbyRoom) {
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

/** Owned by one login and one selection. Only the non-secret preview goes into UI state. */
internal class RoomAttempt(
    private val api: Gateway, val target: LobbyRoom, source: Admission?, password: String,
    private val elapsed: () -> Long, private val lobby: () -> Lobby, private val current: () -> Admission?,
) {
    val preview = source?.let { RoomSwitch(it, target) }
    val microphone = CallMicrophone(api, target.id)
    val expires = elapsed() + 60_000L
    private val secret = password.toCharArray()
    private var closed = false
    private enum class Stage { New, Checking, Checked, Joining }
    private var stage = Stage.New
    var releasing = false
        private set
    var released = false
        private set

    fun close() {
        closed = true
        secret.fill('\u0000')
    }

    fun invalidReason(snapshot: Lobby): String? = try {
        verify(elapsed() < expires, "CONFIRMATION_EXPIRED")
        verify(!closed && api.isOpen, "GROUP_STATE_CHANGED")
        if (preview != null && !releasing) preview.validate(current(), snapshot)
        else target.reservationIn(snapshot)
        null
    } catch (e: ChirpException) { e.code }

    private fun validate(): Lobby {
        val snapshot = lobby()
        invalidReason(snapshot)?.let { invalid(it) }
        if (preview == null || released) verify(current() == null, "GROUP_STATE_CHANGED")
        return snapshot
    }

    private suspend fun preflight(): Preflight {
        validate()
        verify(target.canRequestPlace, "ROOM_FULL")
        verify(target.passwordRequired == secret.isNotEmpty(), "GROUP_STATE_CHANGED")
        val result = api.preflight(target.id, secret.concatToString(), preview?.source)
        try {
            validate()
            return result
        } catch (e: Throwable) {
            result.discard()
            throw e
        }
    }

    suspend fun inspect(): RoomSwitch {
        verify(stage == Stage.New && preview != null, "GROUP_STATE_CHANGED")
        stage = Stage.Checking
        try {
            preflight().discard()
            stage = Stage.Checked
            return checkNotNull(preview)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    // First entry checks once. A switch must have a completed preview and a
    // second successful check before handing the source to the release path.
    suspend fun enter(
        confirmation: RoomSwitch?, release: suspend (Admission) -> Boolean,
        join: suspend (Preflight, () -> LobbyRoom) -> Admission?,
    ): Admission? {
        verify(confirmation === preview && stage == (if (preview == null) Stage.New else Stage.Checked), "GROUP_STATE_CHANGED")
        stage = Stage.Joining
        try {
            val check = preflight()
            try {
                currentCoroutineContext().ensureActive()
                if (preview != null) {
                    releasing = true
                    // Once local teardown begins, cancellation cannot skip the receipt.
                    if (!withContext(NonCancellable) { release(preview.source) }) return null
                    released = true
                    currentCoroutineContext().ensureActive()
                }
                validate()
                return join(check) { target.reservationIn(validate()) }
            } finally {
                check.discard()
            }
        } finally {
            close()
        }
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

internal suspend fun Gateway.preflight(room: String, password: String, previous: Admission? = null): Preflight {
    verify(roomIDPattern.matches(room))
    val options = fields("room" to room, "voice_profile" to VOICE_PROFILE).toMutableMap()
    if (password.isNotEmpty()) options["password"] = password
    verify(roomEntry(options) { post("/room/preflight", options) }.obj().isEmpty())
    currentCoroutineContext().ensureActive()
    return Preflight(this, room, options, previous)
}
internal suspend fun Gateway.reserve(request: Preflight): Admission {
    val options = request.take(this)
    val caller = currentCoroutineContext()
    caller.ensureActive()
    // Keep the receipt even if the user backs out while the POST is in flight.
    val place = withContext(NonCancellable) {
        val id = roomEntry(options) { post("/room/reserve", options) }
        Admission(request.room, id.str())
    }
    try {
        caller.ensureActive()
        verify(place.entry != request.previous?.entry, "GROUP_STATE_CHANGED")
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

internal enum class WaitingStatus { checking, queued, preparing }
internal data class WaitingPair(val member: RoomMember, val memberResult: TrustResult?, val waitingResult: TrustResult?) {
    val complete get() = memberResult == TrustResult.eligible && waitingResult == TrustResult.eligible
}
internal data class WaitingRequest(
    val applicant: RoomMember, val status: WaitingStatus, val pairs: List<WaitingPair>, val expires: Long, val expiring: Boolean,
) {
    val id get() = applicant.entry
    fun peers(local: String) = if (id == local) pairs.map { it.member } else listOf(applicant)
    fun validate(visible: List<RoomMember>, total: Int, preparing: Boolean) {
        verify(pairs.map { it.member }.sameDevices(visible) && (status == WaitingStatus.preparing) == preparing)
        val all = total > 0 && pairs.all { it.complete }
        verify(when (status) {
            WaitingStatus.preparing -> total == 0 || all
            WaitingStatus.queued -> all
            WaitingStatus.checking -> !all || visible.size < total
        })
    }
    companion object {
        fun parse(row: Fields, members: List<RoomMember>, now: Long): WaitingRequest {
            verify(row.keys == setOf("entry_id", "account", "device", "admitted", "status", "pairs", "expires_in_ms", "expiring"))
            val status = WaitingStatus.entries.firstOrNull { it.name == row.text("status") } ?: invalid()
            val ms = row.long("expires_in_ms")
            verify(ms in 0..Long.MAX_VALUE / 1_000_000 && now <= Long.MAX_VALUE - ms)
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
    val switchGrace: Long? = null, val challenges: List<ByteArray>? = null,
) {
    fun recipient(entry: String): RoomMember {
        members.find { it.entry == entry }?.let { me ->
            verify(kind != RoundKind.add || active != null)
            for (r in requests) r.validate(listOf(me), members.size, target.any { it.same(r.applicant) })
            return me
        }
        val r = requests.singleOrNull() ?: invalid()
        verify(r.id == entry && active == null && members.none { it.alias != null || it.platform.isNotEmpty() } &&
            (target.isEmpty() || target.any { it.same(r.applicant) }))
        r.validate(members, members.size, target.isNotEmpty())
        return r.applicant
    }
    // A platform hint carries no authority, but replay must match the entire ordered decision.
    fun switchDigest(event: Fields) = sha384(Cbor.encode(event)).hex()

    fun switched(event: Fields): GroupSnapshot {
        verify(event.keys.all { it in setOf("kind", "session", "roster_revision", "round", "candidate_kind", "target",
            "members", "hash", "base", "old_receive_ms", "rotate_init") })
        verify(("rotate_init" in event) == (kind == RoundKind.rotate))
        if (kind == RoundKind.rotate) verify(challenges != null && event["rotate_init"] != null)
        verify(kind != null && verifyReady && event.text("kind") == "switch" && event.text("candidate_kind") == kind.name &&
            event.id("round") == candidate && event.bin("session", 32).hex() == session && event.optionalText("base") == active &&
            event.items("target") == target.map { it.entry })
        val grace = event.optionalLong("old_receive_ms")
        verify(grace == null || active != null && grace in 1..1000)
        val formal = formal(event)
        verify(formal.sameDevices(target) && target.indices.all { i ->
            target[i].alias == null || formal[i].alias == target[i].alias
        })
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
                verify(row.keys.all { it in setOf("entry_id", "account", "device", "admitted", "alias", "platform") })
                RoomMember.parse(row, true)
            }
            val aliases = members.mapNotNull { it.alias }
            verify(aliases.distinct().size == aliases.size)
            return members
        }
        fun parse(row: Fields, now: Long): GroupSnapshot {
            verify(row.text("voice_profile") == VOICE_PROFILE && row.keys.all {
                it in setOf("voice_profile", "session", "roster_revision", "members", "waiting", "active", "hash",
                    "candidate", "candidate_kind", "target", "creator", "base", "verify_ready", "rotate_challenges")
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
                verify(row.keys.none { it in setOf("candidate_kind", "creator", "target", "base", "verify_ready", "rotate_challenges") })
                return GroupSnapshot(session, revision, members, requests, reservations, active, hash)
            }
            val id = row.id("candidate")
            val ready = row.optionalFlag("verify_ready")
            verify(ready || "verify_ready" !in row)
            val kind = RoundKind.entries.find { it.name == row.text("candidate_kind") } ?: invalid()
            val base = row.optionalText("base")
            val target = when (kind) {
                RoundKind.first -> {
                    verify(revision == 1L && members.isEmpty() && reservations.size == 1 && base == null)
                    reservations
                }
                RoundKind.rebuild -> { verify(active == null && base == null); members }
                RoundKind.rotate -> { verify(active != null && base == active); members }
                RoundKind.add -> {
                    verify(members.isNotEmpty() && revision < Long.MAX_VALUE && base == active)
                    val adding = requests.singleOrNull { it.status == WaitingStatus.preparing } ?: invalid()
                    (members + adding.applicant).sortedBy { it.entry }
                }
            }
            verify(id != active && target.isNotEmpty() && row.id("creator") == target.first().entry &&
                row.items("target") == target.map { it.entry })
            val challenges = if ("rotate_challenges" in row) {
                verify(kind == RoundKind.rotate && ready)
                rotationChallenges(row["rotate_challenges"], target.size)
            } else null
            return GroupSnapshot(session, revision, members, requests, reservations, active, hash, kind, id, target, ready,
                challenges = challenges)
        }
    }
}
