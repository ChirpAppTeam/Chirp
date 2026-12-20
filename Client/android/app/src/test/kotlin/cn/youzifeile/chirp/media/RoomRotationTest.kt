package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RoomRotationTest {
    private fun cases(file: String, key: String) =
        Json.parseToJsonElement(vector("room-security-v1/$file.json").textUtf8()).jsonObject.getValue(key).jsonArray
            .map { it.jsonObject }
    private fun JsonObject.bytes(name: String) = getValue(name).jsonPrimitive.content.hexToByteArray()
    private fun JsonObject.message(name: String) = Cbor.decode(bytes(name)).obj()
    private fun JsonObject.buffers(name: String) = getValue(name).jsonArray.map { it.jsonPrimitive.content.hexToByteArray() }
    private val vectors by lazy { cases("rotation", "cases") }

    @Test fun canonicalRelayAndNativeBuffersForEveryRosterSize() {
        assertEquals(listOf(1, 2, 10), vectors.map { it.getValue("n").jsonPrimitive.int })
        for (case in vectors) {
            val http = case.getValue("http").jsonObject
            val abi = case.getValue("abi").jsonObject
            val query = http.message("readies")
            val place = Admission(query.text("room"), query.id("entry_id"))
            val round = query.id("round")
            val state = GroupSnapshot.parse(http.message("state")["state"].obj(), 590)
            val n = state.members.size
            val me = case.getValue("me").jsonPrimitive.int
            val exchange = RotationExchange()
            val q = abi.bytes("out74")
            val header = place.fields + ("round" to round)
            assertEquals(round, abi.buffers("op74").single().hex())
            assertArrayEquals(http.bytes("readies"), Cbor.encode(header + exchange.request(0) { q }, 4096))
            assertArrayEquals(q, exchange.request(10) { error("second 74") }.bin("challenge"))
            assertEquals(0L, exchange.requested)
            exchange.observe(state.challenges, me)
            exchange.observe(state.challenges, me)
            val op75 = abi.buffers("op75")
            assertEquals(3, op75.size)
            assertEquals(round, op75[0].hex())
            assertArrayEquals(op75[1], Cbor.encode(exchange.challenges))
            assertEquals(1, op75[2].size)
            val boxes = exchange.freeze(300) { Cbor.decode(abi.bytes("out75")).array().map { it.bytes(35) } }
            val inbox = Readies.parse(http.message("reply"), n - 1)
            val decision = http.message("switch")
            val installed = state.switched(decision)
            val op76 = abi.buffers("op76")
            assertEquals(5, op76.size)
            assertEquals(installed.active, op76[0].hex())
            assertEquals(installed.hash, op76[1].hex())
            assertArrayEquals(inbox.data, op76[2])
            val body = header + fields("hash" to op76[1], "rotate_boxes" to boxes)
            assertArrayEquals(http.bytes("accept"), Cbor.encode(body, 4096))
            val window = RotationWindow(0, 300, 590, 600, 20_000, 30_000, 3000, 3000,
                checkNotNull(installed.switchGrace), true)
            assertArrayEquals(op76[3], window.graceMs.be())
            for (absent in listOf(false, true)) {
                if (absent && "switch_null" !in http) continue
                val event = if (absent) http.message("switch_null") else decision
                val init = RotationInit.parse(event["rotate_init"], place, round, q, n - 1, exchange.frozen)
                assertArrayEquals(if (absent) abi.bytes("init_null") else op76[4], window.encode(init))
                val result = parseRotationResult(abi.bytes(if (absent) "out76_null" else "out76"), n - 1)
                val first = window.installed(init.ttl, result, 620)
                assertEquals(if (absent) null else 3280L, first.deadline)
                assertEquals(if (absent || n == 1) 0L else 1570L, first.proof)
            }
        }
    }

    @Test fun challengeArrayIsCompleteImmutableAndBoundToSelf() {
        val row = vectors[1].getValue("http").jsonObject.message("state")["state"].obj()
        val array = checkNotNull(GroupSnapshot.parse(row, 0).challenges)
        val missing = row - "rotate_challenges"
        val exchange = RotationExchange()
        rejects { exchange.observe(array, 1) }
        exchange.request(1) { array.last() }
        rejects { exchange.observe(array.reversed(), 1) }
        exchange.observe(array, 1)
        rejects { exchange.observe(null, 1) }
        rejects { exchange.observe(listOf(randomBytes(), array.last()), 1) }
        for (bad in listOf(null, array.take(1), listOf(array.first(), null), listOf(array.first(), ByteArray(31)),
            listOf(array.first(), array.first()))) rejects { GroupSnapshot.parse(row + ("rotate_challenges" to bad), 0) }
        rejects { GroupSnapshot.parse(row - "verify_ready", 0) }
        rejects { GroupSnapshot.parse(row + ("rotate_init" to null), 0) }
        rejects { GroupSnapshot.parse(missing, 0).switched(vectors[1].getValue("http").jsonObject.message("switch")) }
        val add = samples("switch")
        rejects { GroupSnapshot.parse(add.getValue("member_state") + ("rotate_challenges" to array), 0) }
        rejects { GroupSnapshot.parse(add.getValue("member_state"), 0).switched(add.getValue("member_switch") + ("rotate_init" to null)) }
    }

    @Test fun malformedSwitchCannotBeDowngradedToAnEmptyGrant() {
        val http = vectors[1].getValue("http").jsonObject
        val event = http.message("switch")
        val state = GroupSnapshot.parse(http.message("state")["state"].obj(), 0)
        val init = event["rotate_init"].obj()
        val place = Admission("room_lab", init.id("entry_id"))
        val grant = init["grant"].obj()
        val rotation = grant["rotation"].obj()
        fun parse(value: Fields) = RotationInit.parse(value, place, event.id("round"), init.bin("challenge"), 1, 10)
        for (bad in listOf(init - "grant", init + ("challenge" to randomBytes()), init + ("entry_id" to hexId(8)),
            init + ("extra" to 1L), init + ("rotate_boxes" to listOf(null)), init + ("rotate_boxes" to emptyList<Any>()),
            init + ("rotate_boxes" to listOf(ByteArray(34))))) rejects { parse(bad) }
        for (bad in listOf(grant + ("ttl_ms" to 0L), grant + ("ttl_ms" to 3001L), grant + ("refresh_ms" to 999L),
            grant - "rotation", grant + ("other" to null), grant + ("rotation" to rotation + ("members" to 3L)),
            grant + ("rotation" to rotation + ("reason" to "recovery")))) rejects { parse(init + ("grant" to bad)) }
        assertNull(parse(init + ("grant" to null)).ttl)
        for (bad in listOf(event - "rotate_init", event + ("base" to hexId(2)), event + ("old_receive_ms" to 0L),
            event + ("roster_revision" to 1L), event + ("members" to event.items("members").reversed())))
            rejects { state.switched(bad) }
        assertNotEquals(state.switchDigest(event), state.switchDigest(http.message("switch_null")))
    }

    @Test fun strictResultSlotsAndNoGrantResurrection() {
        for (bad in listOf(listOf(1000, 1, listOf(3)), listOf(3001, 0, listOf(null)), listOf(0, 1, listOf(null)),
            listOf(2500, 0, listOf(3)), listOf(2500, 1, listOf(0)), listOf(2500, 1, listOf(5)),
            listOf(2500, 1001, listOf(null)), listOf(2500, 1, emptyList<Any>()), listOf(0, 0, null),
            listOf(true, 0, listOf(null)))) rejects("TRUST_REPORT_INVALID") { parseRotationResult(Cbor.encode(bad), 1) }
        val w = RotationWindow(0, 1, 100, 101, 3000, 3000, 2500, 2400, 1000, true, 102)
        assertEquals(998L, w.graceMs)
        rejects { w.installed(null, RotationResult(2000, 0, listOf(null)), 102) }
        rejects { w.installed(2000, RotationResult(2000, 0, listOf(null)), 102) }
        rejects("GROUP_LEASE_EXPIRED") { w.installed(3000, RotationResult(2000, 0, listOf(null)), 2101) }
    }

    @Test fun allR02ActivationDecisionsUseTheFirstAnchorsAndCommitTime() {
        val samples = cases("rotation-clock", "activation")
        assertEquals(26, samples.size)
        for (sample in samples) {
            fun number(key: String) = sample[key]?.jsonPrimitive?.longOrNull
            val (q, a, s) = sample.getValue("ages_ms").jsonArray.map { it.jsonPrimitive.long }
            val h = 200_000L
            val delay = checkNotNull(number("delay_ms"))
            val ttl = number("ttl_ms")
            val now = h + delay
            val base = h + (number("base_ms") ?: 2200)
            val want = sample.getValue("result").jsonPrimitive.content
            val activation = try {
                val continuous = (number("old_409_ms") ?: Long.MAX_VALUE) > delay &&
                    sample["veto"]?.jsonPrimitive?.boolean != true && sample["recovery"]?.jsonPrimitive?.boolean != true
                val w = RotationWindow(h - q, h - a, h - s, h, h + (number("auth_ms") ?: 30_000),
                    h + (number("hard_ms") ?: 108_000), base, base, 1000, continuous)
                // Stand in for Rust's commit clock only. 76 is exercised separately on desktop JNI.
                val limit = w.grantLimit(ttl)
                val grant = (limit - now).takeIf { it > 1000 } ?: 0
                val proof = if (grant == 0L) 0 else (w.proofLimit(limit) - now).coerceAtLeast(0)
                val result = parseRotationResult(Cbor.encode(listOf(grant, proof, listOf(null))), 1)
                w.installed(ttl, result, now)
                val left = listOf(grant, proof, (w.oldUntil - now).coerceAtLeast(0))
                assertEquals(sample["name"].toString(), sample.getValue("left_ms").jsonArray.map { it.jsonPrimitive.long }, left)
                if (grant > 0) "install" else "ordinary"
            } catch (_: ChirpException) { "reject" }
            assertEquals(sample["name"].toString(), want, activation)
        }
    }

    @Test fun controlsInsertedAfterSamplingAreObservedBeforeEitherAllocation() {
        for (mute in listOf(true, false)) for (op in listOf(64, 75)) {
            val audio = AudioReports()
            var value = RoomAudioStatus(true, true)
            var samples = 0
            val calls = mutableListOf<Pair<Int, Int>>()
            audio.freeze({
                val read = value
                if (++samples == 1) {
                    value = RoomAudioStatus(!mute, mute)
                    audio.changed()
                }
                read
            }) { calls.add(op to it) }
            assertEquals(listOf(op to if (mute) 3 else 2), calls)
            assertEquals(2, samples)
        }
    }

    @Test fun quickRequestsMergeWakeupsRespectSlowerCompletionsAndStopOnErrors() {
        val loops = cases("rotation-clock", "echo")
        assertEquals(4, loops.size)
        for (sample in loops) for (peer in 0..1) {
            val trace = sample.getValue("trace").jsonArray.map { it.jsonArray.map { v -> v.jsonPrimitive.long } }
                .filter { it.first() == peer.toLong() }
            val loop = PermitLoop(true, 1)
            for ((i, step) in trace.withIndex()) {
                if (i != 0) assertEquals(step[1], loop.next)
                loop.begin()
                if (i != 3) {
                    loop.notifyChange()
                    assertTrue(loop.wake.tryReceive().isFailure)
                }
                loop.complete(step[1], step[3], true, null)
                if (i < 3) {
                    loop.notifyChange()
                    assertTrue(loop.wake.tryReceive().isFailure)
                }
            }
            assertEquals(trace.last()[1] + 1000, loop.next)
            assertEquals(4L, loop.sequence)
        }
        for (loop in listOf(PermitLoop(true, 0), PermitLoop(false, 1))) {
            loop.begin()
            loop.complete(0, 5, true, null)
            assertEquals(1000L, loop.next)
            assertFalse(loop.dueSoon(699, 3000))
            assertTrue(loop.dueSoon(700, 3000))
            assertTrue(loop.dueSoon(0, 1300))
        }
        for (loop in listOf(PermitLoop(true, 0), PermitLoop(false, 1), PermitLoop(true, 1))) {
            loop.begin()
            loop.complete(0, 5, false, null)
            loop.notifyChange()
            assertTrue(loop.wake.tryReceive().isFailure)
            assertEquals(1000L, loop.next)
            loop.begin()
            loop.complete(1000, 1010, true, 2100L)
            assertEquals(1800L, loop.next)
        }
    }

    @Test fun queuedAcceptAndOldTransportCompletionCannotConfirmAnotherAttempt() = runTest {
        val ack = RoundConfirmation()
        val sent = CompletableDeferred<Unit>()
        val write = CompletableDeferred<Unit>()
        val worker = launch {
            ack.confirm({}) { written ->
                val body = byteArrayOf(1)
                val receipt = RequestWritten("accept", body, written)
                receipt.submitted("accept", byteArrayOf(2))
                receipt.submitted("readies", body)
                sent.complete(Unit)
                write.await()
                receipt.submitted("accept", body)
            }
        }
        sent.await()
        assertFalse(ack.possible)
        write.complete(Unit)
        worker.join()
        assertTrue(ack.possible && ack.finished)
    }

    @Test fun definiteBusyRetiresOnlyItsOwnWriteReceipt() = runTest {
        val ack = RoundConfirmation()
        var late: (() -> Unit)? = null
        ack.confirm({}) { written ->
            if (late == null) {
                late = written
                written()
                throw ChirpException("BUSY", 429)
            }
            checkNotNull(late).invoke()
            assertFalse(ack.possible)
            written()
        }
        assertTrue(ack.possible && ack.finished)
    }
}
