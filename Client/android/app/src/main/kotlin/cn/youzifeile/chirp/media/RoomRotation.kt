package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal fun rotationChallenges(value: Any?, count: Int): List<ByteArray> {
    verify(count in 1..10)
    val row = value.array(count).map { it.bytes(32) }
    verify(row.distinctBy { it.hex() }.size == count)
    return row
}

/** The stream may deliver the complete array before the readies POST returns. */
internal class RotationExchange {
    var challenge: ByteArray? = null
        private set
    var challenges: List<ByteArray>? = null
        private set
    var requested = -1L
        private set
    var frozen = -1L
        private set

    fun request(now: Long, generate: () -> ByteArray): Fields {
        if (challenge == null) {
            requested = now
            challenge = generate().bytes(32)
        }
        return fields("challenge" to checkNotNull(challenge).copyOf())
    }

    fun observe(row: List<ByteArray>?, self: Int) {
        val previous = challenges
        if (previous != null) {
            verify(row != null && row.size == previous.size && row.indices.all { row[it].contentEquals(previous[it]) })
        } else if (row != null) {
            verify(self in row.indices && row[self].contentEquals(challenge))
            challenges = row.map { it.copyOf() }
        }
    }

    fun freeze(now: Long, seal: (List<ByteArray>) -> List<ByteArray>): List<ByteArray> {
        val row = challenges ?: invalid()
        verify(frozen < 0 && requested in 0..now)
        frozen = now
        return seal(row).also { verify(it.size == row.size - 1 && it.all { box -> box.size == 35 }) }
    }
}

/** The outer switch and the candidate's authenticated binding are checked separately. */
internal class RotationInit private constructor(
    val entry: String, val challenge: ByteArray, val boxes: List<ByteArray>, val ttl: Long?, val rotation: Rotation?,
) {
    companion object {
        fun parse(value: Any?, place: Admission, round: String, expected: ByteArray, peers: Int, frozen: Long): RotationInit {
            val row = value.obj()
            verify(row.keys == setOf("entry_id", "challenge", "rotate_boxes", "grant") &&
                row.id("entry_id") == place.entry && row.bin("challenge", 32).contentEquals(expected) &&
                peers in 0..9 && frozen in 0..Long.MAX_VALUE - 3000)
            val boxes = row["rotate_boxes"].array(peers).map { it.bytes(35) }
            val grant = row["grant"]?.obj()
            val ttl = grant?.long("ttl_ms")
            val rotation = if (grant == null) null else {
                verify(grant.keys == setOf("ttl_ms", "refresh_ms", "rotation") &&
                    ttl != null && ttl in 1..3000 && grant.long("refresh_ms") == 1000L)
                Rotation.parse(grant["rotation"].obj(), round, frozen, frozen + checkNotNull(ttl)).also {
                    verify(it.reason == "scheduled_rotation" && it.members == peers + 1)
                }
            }
            return RotationInit(place.entry, expected, boxes, ttl, rotation)
        }
    }
}

/** All absolute times are elapsed milliseconds. h is sampled immediately after 68.
 * Keep the earlier local bounds even when 76, 73 or publication takes time. */
internal class RotationWindow(
    private val requested: Long, private val frozen: Long, private val arrived: Long, private val h: Long,
    authorization: Long, hard: Long, private val baseEnd: Long, receiveEnd: Long, grace: Long,
    private val continuous: Boolean, ceil: Long = h,
) {
    private val end = minOf(authorization, hard)
    private val cap = minOf(3000L, end - ceil)
    private val age = ceil - requested
    val graceMs: Long
    val oldUntil: Long

    init {
        verify(requested in 0..frozen && frozen <= arrived && arrived <= h && h in 0..Long.MAX_VALUE - 5000 &&
            ceil in h..h + 1 && age <= 120_000 && grace in 0..1000 && end > ceil && baseEnd > ceil && receiveEnd >= 0)
        graceMs = (minOf(arrived + grace, receiveEnd, baseEnd, end) - ceil).coerceAtLeast(0)
        oldUntil = if (graceMs == 0L) 0 else h + graceMs
    }

    fun encode(init: RotationInit): ByteArray = Cbor.encode(listOf(init.entry.unhex(), init.challenge, init.boxes,
        init.ttl?.let { listOf(it, 1000L) }, age, age - (frozen - requested), age - (arrived - requested),
        cap, if (continuous) 1 else 0))

    fun grantLimit(ttl: Long?): Long {
        verify(ttl == null || ttl in 1..3000)
        return if (!continuous || ttl == null) 0 else minOf(h + cap, frozen + ttl)
    }

    fun proofLimit(grant: Long) = minOf(grant, requested + 5000, arrived + 1000)

    // Only Rust decides at commit whether to install. In particular a live grant
    // returned by 76 must not be reclassified as absent on its way to the caller.
    fun installed(ttl: Long?, result: RotationResult, now: Long): FirstPermit {
        val limit = grantLimit(ttl)
        verify(now in h until minOf(end, baseEnd), "GROUP_LEASE_EXPIRED")
        verify(result.grantMs == 0L || result.grantMs in 1001..minOf(cap, limit - h))
        val grant = if (result.grantMs == 0L) null else h + result.grantMs
        verify(grant == null || grant > now, "GROUP_LEASE_EXPIRED")
        verify(result.proofMs == 0L || result.proofMs in 1..proofLimit(grant ?: 0) - h)
        val proof = if (result.proofMs == 0L) 0 else h + result.proofMs
        return FirstPermit(grant, proof, result.audio)
    }
}

internal class FirstPermit(val deadline: Long?, val proof: Long, val audio: List<RoomAudioStatus?>)
