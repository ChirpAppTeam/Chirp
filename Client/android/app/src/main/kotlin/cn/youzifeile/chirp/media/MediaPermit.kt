package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel

internal data class RoomAudioStatus(val microphone: Boolean, val listening: Boolean) {
    val code get() = 1 + (if (microphone) 1 else 0) + (if (listening) 2 else 0)
    companion object {
        // "off" requires an actual closed switch. A pending start alone says
        // nothing about capture. A handoff can only carry an established on.
        fun confirmed(listening: Boolean, off: Boolean, on: Boolean, capturing: Boolean, handingOff: Boolean) = when {
            off -> RoomAudioStatus(false, listening)
            on && (capturing || handingOff) -> RoomAudioStatus(true, listening)
            else -> null
        }

        fun parse(code: Long): RoomAudioStatus {
            verify(code in 1..4)
            return RoomAudioStatus(code % 2 == 0L, code >= 3)
        }
    }
}

/** UI controls, 64 and 75 all run on the room actor. No suspension between
 * sampling and allocation. Also handle a control re-entering the sampler. */
internal class AudioReports {
    private var revision = 0L
    fun changed() { revision++ }

    fun <T> freeze(sample: () -> RoomAudioStatus?, allocate: (Int) -> T): T {
        while (true) {
            val before = revision
            val state = sample()?.code ?: 0
            if (before == revision) return allocate(state)
        }
    }
}

/** An old request can never consume a new round's wakeup or install its reply. */
internal class PermitLoop(continuous: Boolean, peers: Int) {
    lateinit var job: Job
    val wake = Channel<Unit>(Channel.CONFLATED)
    var completion = CompletableDeferred<Unit>()
        private set
    var sequence = 0L
        private set
    var inFlight = false
        private set
    var next = 0L
        private set
    private var quick = if (continuous && peers > 0) 4 else 0
    private var backoff = false

    fun notifyChange() {
        if (!backoff && (quick == 0 || quick == 1 && inFlight)) wake.trySend(Unit)
    }

    fun dueSoon(now: Long, lease: Long?) =
        inFlight || next - now <= 300 || (lease ?: 0) - now <= 1300

    fun begin(): Long {
        check(!inFlight)
        wake.tryReceive()
        inFlight = true
        backoff = false
        return ++sequence
    }

    fun complete(start: Long, done: Long, success: Boolean, evidence: Long?) {
        verify(inFlight && start in 0..done && done <= Long.MAX_VALUE - 1000)
        inFlight = false
        backoff = !success
        if (quick > 1 && success) {
            quick--
            next = maxOf(done, start + (4 - quick) * 100L)
        } else {
            next = maxOf(done + 150, start + 1000)
            if (quick == 0 && success && evidence != null && evidence - 300 > done)
                next = minOf(next, maxOf(done + 150, evidence - 300))
            quick = 0
            if (backoff) wake.tryReceive()
        }
        val prior = completion
        completion = CompletableDeferred()
        prior.complete(Unit)
    }
}

/** A schedule can remain useful while two sources of data catch up. It is never a grant. */
internal enum class ScheduleMode { Confirmed, UpdatingReports, Previous }
internal enum class KeyProgress { Preparing, Ready, Confirming, Waiting }
internal data class KeySchedule(val sample: Rotation, val mode: ScheduleMode) {
    val previous get() = mode == ScheduleMode.Previous
    val progress get() = when {
        mode != ScheduleMode.Confirmed || sample.candidate == null -> null
        sample.accepted == sample.count -> KeyProgress.Waiting
        sample.verifying -> KeyProgress.Confirming
        sample.ready == sample.count -> KeyProgress.Ready
        else -> KeyProgress.Preparing
    }
    fun countdown(now: Long) = if (previous) null else sample.remainingSeconds(now, sample.members)
}

internal data class Rotation(
    val number: Long, val reason: String, val established: Long, val switched: Long, val interval: Long, val target: Long,
    val members: Int, val candidate: String?, val kind: RoundKind?, val count: Int, val verifying: Boolean, val ready: Int,
    val accepted: Int, val started: Long, val expires: Long,
) {
    fun remainingSeconds(now: Long, size: Int): Long? =
        if (now in started until expires && members == size) ((target - now).coerceAtLeast(0) + 999) / 1000 else null

    // Equal counts alone do not identify a roster. A join, removal or rebuild invalidates the bridge.
    fun schedule(now: Long, size: Int, ordered: String?, orderedKind: RoundKind?, verifyReady: Boolean,
                 permitted: Boolean, switching: Boolean): KeySchedule? {
        if (remainingSeconds(now, size) == null) return null
        val sameRoster = (kind == null || kind == RoundKind.rotate) &&
            (orderedKind == null || orderedKind == RoundKind.rotate)
        val mode = when {
            !permitted -> if (switching && sameRoster) ScheduleMode.Previous else return null
            candidate == ordered && kind == orderedKind && verifying == verifyReady -> ScheduleMode.Confirmed
            sameRoster && (kind == RoundKind.rotate || orderedKind == RoundKind.rotate) -> ScheduleMode.UpdatingReports
            else -> return null
        }
        return KeySchedule(this, mode)
    }

    companion object {
        fun parse(row: Fields, round: String, started: Long, expires: Long): Rotation = row.run {
            val fixed = setOf("number", "reason", "established_at_ms", "switched_at_ms", "server_time_ms",
                "interval_ms", "next_in_ms", "members")
            val progress = setOf("candidate", "candidate_kind", "base", "target_count", "ready", "accepted", "verify_ready")
            verify(keys == if ("candidate" in this) fixed + progress else fixed)
            val first = long("established_at_ms")
            val last = long("switched_at_ms")
            val now = long("server_time_ms")
            val interval = long("interval_ms")
            val remaining = long("next_in_ms")
            val members = int("members")
            val number = long("number")
            val reason = text("reason")
            verify(members in 1..10 && number > 0 && reason in setOf("initial_connection", "members_changed", "scheduled_rotation", "recovery") &&
                ((number == 1L) == (reason == "initial_connection" || reason == "members_changed")) &&
                first > 0 && first <= last && last <= now && now < 253402300800000L && (number > 1 || first == last) &&
                interval in 1000..86400000 && interval % 1000 == 0L && remaining in 0..interval &&
                started <= Long.MAX_VALUE - remaining)
            val candidate = if ("candidate" in this) id("candidate") else null
            var kind: RoundKind? = null
            var count = members
            var ready = 0
            var accepted = 0
            var checking = false
            if (candidate != null) {
                kind = RoundKind.entries.find { it.name == text("candidate_kind") } ?: invalid()
                count = int("target_count")
                ready = int("ready")
                accepted = int("accepted")
                checking = flag("verify_ready")
                verify(candidate != round && id("base") == round && (kind == RoundKind.add || kind == RoundKind.rotate) &&
                    count == members + (if (kind == RoundKind.add) 1 else 0) && count <= 10 && ready <= count && accepted <= ready &&
                    if (checking) ready == count && (kind == RoundKind.add || remaining == 0L) else accepted == 0)
            }
            Rotation(number, reason, first, last, interval, started + remaining, members, candidate, kind, count, checking,
                ready, accepted, started, expires)
        }
    }
}

internal inline fun <T> permitFields(read: () -> T): T = try { read() } catch (e: ChirpException) {
    if (e.code == "INVALID_RESPONSE") invalid("INVALID_MEDIA_LEASE")
    throw e
}

private fun Any?.activeBox(): ByteArray = bytes(42).also { box ->
    // UInt64 sequence, including values with the high bit set.
    verify((0..7).any { box[it] != 0.toByte() })
}

/** This is the only part of PERMIT_BEGIN that goes to the relay. */
internal class PermitUpload(audioBoxes: Any?, trustBoxes: Any?, peers: Int) {
    val audio = permitFields {
        verify(peers in 0..9)
        audioBoxes.array(peers).map { it?.bytes(37) }.also { row ->
            verify(row.all { it == null } || row.none { it == null })
        }
    }
    val trust = permitFields { trustBoxes.array(peers).map { it.activeBox() } }
}

internal class PermitRequest private constructor(val ticket: ByteArray, val upload: PermitUpload) : AutoCloseable {
    override fun close() = ticket.fill(0)

    companion object {
        fun parse(wire: ByteArray, peers: Int): PermitRequest = permitFields {
            wire.using {
                val row = Cbor.decode(it).array()
                val ticket = row.firstOrNull().bytes()
                try {
                    verify(row.size == 3 && ticket.size == 32)
                    PermitRequest(ticket, PermitUpload(row[1], row[2], peers))
                } catch (e: Throwable) {
                    ticket.fill(0)
                    throw e
                }
            }
        }
    }
}

internal fun NativeCore.beginPermit(input: RoundInputs, state: Int): PermitRequest {
    verify(state in 0..4, "INVALID_MEDIA_LEASE")
    return PermitRequest.parse(call(Op.PERMIT_BEGIN, input.round, byteArrayOf(state.toByte())), input.peers)
}

internal class MediaPermit private constructor(
    val session: String, val entry: String, val round: String, val deadline: Long, val ttl: Long, val boxes: List<ByteArray?>,
    val trustBoxes: List<ByteArray?>, val rotation: Rotation,
) {
    companion object {
        fun parse(row: Fields, round: String, peers: Int, started: Long, now: Long): MediaPermit = permitFields {
            val ttl = row.long("ttl_ms")
            val session = row.bin("session", 32).hex()
            val entry = row.id("entry_id")
            verify(row.keys == setOf("session", "entry_id", "round", "ttl_ms", "refresh_ms", "rotation", "audio_boxes", "trust_boxes") &&
                row.id("round") == round && row.long("refresh_ms") == 1000L && peers in 0..9 &&
                started in 0..now && ttl in 1..3000 && started <= Long.MAX_VALUE - ttl, "INVALID_MEDIA_LEASE")
            val boxes = row["audio_boxes"].array(peers).map { it?.bytes(37) }
            val trust = row["trust_boxes"].array(peers).map { it?.activeBox() }
            val deadline = started + ttl
            val rotation = Rotation.parse(row["rotation"].obj(), round, started, deadline)
            verify(rotation.members == peers + 1)
            verify(deadline > now, "GROUP_LEASE_EXPIRED")
            MediaPermit(session, entry, round, deadline, ttl, boxes, trust, rotation)
        }
    }
}

internal fun NativeCore.finishPermit(input: RoundInputs, ticket: ByteArray, grant: MediaPermit): List<Pair<RoomAudioStatus, Long>?> =
    permitFields {
        verify(grant.session == input.session && grant.entry == input.place.entry && grant.round == input.id &&
            grant.boxes.size == input.peers && grant.trustBoxes.size == input.peers)
        call(Op.PERMIT_FINISH, input.round, ticket.bytes(32), grant.ttl.be(), 1000L.be(),
            Cbor.encode(grant.boxes), Cbor.encode(grant.trustBoxes)).using { permitAudio(it, input.peers) }
    }

internal fun permitAudio(wire: ByteArray, peers: Int): List<Pair<RoomAudioStatus, Long>?> = permitFields {
    val result = Cbor.decode(wire).array(3)
    verify(!result[1].bool() && result[2].array().isEmpty())
    result[0].array(peers).map { item ->
        if (item == null) return@map null
        val row = item.array(2)
        val state = row[0].number()
        val remaining = row[1].number()
        verify(state in 0..4 && remaining in 1..3000)
        if (state == 0L) null else RoomAudioStatus.parse(state) to remaining
    }
}

internal fun captureAfterHandoff(boundary: Long, timestamp: Long, now: Long, firstFrame: Long, firstSafeFrame: Long) =
    timestamp in boundary..now && now - timestamp < 500_000_000L && firstSafeFrame > 0 && firstFrame >= firstSafeFrame
