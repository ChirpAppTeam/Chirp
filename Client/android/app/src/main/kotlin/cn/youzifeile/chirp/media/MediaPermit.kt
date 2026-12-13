package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal data class RoomAudioStatus(val microphone: Boolean, val listening: Boolean) {
    val code get() = 1 + (if (microphone) 1 else 0) + (if (listening) 2 else 0)
    companion object {
        fun parse(code: Long): RoomAudioStatus {
            verify(code in 1..4)
            return RoomAudioStatus(code % 2 == 0L, code >= 3)
        }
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

    fun current(state: GroupSnapshot, now: Long) = candidate == state.candidate && kind == state.kind &&
        verifying == state.verifyReady && remainingSeconds(now, state.members.size) != null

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
                interval in 1000..86400000 && interval % 1000 == 0L && remaining <= interval)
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
            } else verify(keys.none { it in setOf("candidate_kind", "base", "target_count", "ready", "accepted", "verify_ready") })
            Rotation(number, reason, first, last, interval, started + remaining, members, candidate, kind, count, checking,
                ready, accepted, started, expires)
        }
    }
}

internal inline fun <T> permitFields(read: () -> T): T = try { read() } catch (e: ChirpException) {
    if (e.code == "INVALID_RESPONSE") invalid("INVALID_MEDIA_LEASE")
    throw e
}

internal data class MediaPermit(val deadline: Long, val ttl: Long, val boxes: List<Any?>, val rotation: Rotation) {
    companion object {
        fun parse(row: Fields, round: String, peers: Int, started: Long, now: Long): MediaPermit = permitFields {
            val ttl = row.long("ttl_ms")
            val boxes = row.items("audio_boxes")
            verify(row.id("round") == round && row.long("refresh_ms") == 1000L && peers in 0..9 &&
                boxes.size == peers && boxes.all { it == null || it is ByteArray && it.size == 37 } &&
                started in 0..now && ttl in 1..3000 && started <= Long.MAX_VALUE - ttl, "INVALID_MEDIA_LEASE")
            val deadline = started + ttl
            verify(deadline > now, "GROUP_LEASE_EXPIRED")
            MediaPermit(deadline, ttl, boxes, Rotation.parse(row["rotation"].obj(), round, started, deadline))
        }
    }
}

internal fun captureAfterHandoff(boundary: Long, timestamp: Long, now: Long, firstFrame: Long, firstSafeFrame: Long) =
    timestamp in boundary..now && firstSafeFrame > 0 && firstFrame >= firstSafeFrame
