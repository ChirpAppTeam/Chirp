package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RoomReportsTest {
    private fun sample(name: String) = Json.parseToJsonElement(vector("room-security-v1/$name.json").textUtf8()).jsonObject
    private fun JsonObject.hex(key: String) = getValue(key).jsonPrimitive.content.hexToByteArray()
    private fun JsonObject.rows(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content.hexToByteArray() }
    private val reports by lazy { sample("reports") }
    private val lab = fixture.copy(sid = hexId(0x41))
    private val session = hexId(0x42)
    private val refs = List(10) { DeviceRef(hexId(0x11 + it), alice.root, hexId(0x21 + it), hexId(0x31 + it, 48)) }
    private val members = refs.mapIndexed { i, ref -> RoomMember(hexId(1 + i), ref.account, ref.id, true, null) }
    private fun input(n: Int, me: Int = 0, round: String = hexId(0x43), current: Long = n.toLong()): RoundInputs {
        val rows = members.take(n).mapIndexed { i, m -> m.copy(admitted = i != n - 1) }
        return RoundInputs(lab, Admission("room_lab", rows[me].entry), session, round,
            if (n == 1) RoundKind.first else RoundKind.add, if (me == n - 1) null else hexId(0x40),
            current, rows, refs.take(n))
    }

    @Test fun frozenInputsAndBothReportDirectionsMatchAllEightCases() {
        val three = sample("three")
        val scope = listOf(APPLICATION_PROFILE, lab.sid.unhex(), lab.origin, "room_lab", session.unhex())
        assertArrayEquals(reports.hex("site_cbor"), Cbor.encode(scope))
        val cases = reports.getValue("cases").jsonArray
        assertEquals(8, cases.size)
        for ((index, item) in cases.withIndex()) {
            val case = item.jsonObject
            val n = case.getValue("masks").jsonArray.size
            val round = input(n, n - 1, hexId(0x43 + index))
            assertArrayEquals(case.hex("round"), round.round)
            assertArrayEquals(case.hex("roster_cbor"), round.roster)
            assertArrayEquals(case.hex("target_cbor"), round.target)
            assertArrayEquals(case.hex("roster_hash"), round.rosterHash)
            val rows = Cbor.decode(round.roster).array(n)
            val voice = rows.map { r -> r.array(4).let { listOf(it[0], it[2], it[3]) } }
            val join = sha384(Cbor.encode(listOf(VOICE_PROFILE, lab.sid.unhex(), lab.origin, "room_lab",
                session.unhex(), round.round, voice)))
            val binding = sha384(Cbor.encode(listOf("round", scope, round.round, Cbor.decode(round.target), rows, join)))
            assertArrayEquals(case.hex("context_hash"), binding)
            val received = case.rows("inbound_at_last_cbor")
            for ((phase, name) in listOf("candidate", "active").withIndex()) {
                val outgoing = case.rows(name + "_rows_cbor").map { wire ->
                    val decoded = Cbor.decode(wire)
                    val boxes = if (phase == 0) candidateBoxes(decoded, n - 1)
                        else PermitUpload(List(n - 1) { null }, decoded, n - 1).trust
                    assertArrayEquals(wire, Cbor.encode(boxes))
                    boxes
                }
                assertEquals(n, outgoing.size)
                assertArrayEquals(received[phase], Cbor.encode(outgoing.dropLast(1).map { it.last() }))
                if (index == 0) {
                    val example = three.getValue(name + "_ab").jsonObject
                    val direction = listOf(scope, binding, reports.hex("confirmation"), round.round, name,
                        hexId(1).unhex(), hexId(2).unhex())
                    val seq = if (phase == 0) 0L else 7L
                    assertArrayEquals(example.hex("aad_sha384"), sha384(Cbor.encode(listOf("trust-aad", direction, seq))))
                    assertArrayEquals(example.hex("nonce"), ByteArray(4) + seq.be())
                    assertArrayEquals(example.hex("box"), outgoing[0][0])
                }
            }
            if (index == 0) {
                val expected = three.getValue("input_cbor").jsonObject
                assertArrayEquals(expected.hex("site"), Cbor.encode(scope))
                assertArrayEquals(expected.hex("roster"), round.roster)
                assertArrayEquals(expected.hex("add"), round.target)
                assertArrayEquals(three.hex("roster_hash"), round.rosterHash)
                assertArrayEquals(three.hex("add_context_hash"), binding)
            }
        }
    }

    @Test fun fourTargetsKeepTheEventBaseSeparateAndRejectInvalidTransitions() {
        val place = Admission("room_lab", members[0].entry)
        fun existing(kind: RoundKind, base: String?, list: List<RoomMember> = members.take(3),
                     identities: List<DeviceRef> = refs.take(3)) =
            RoundInputs(lab, place, session, hexId(0x43), kind, base, 23L, list, identities)
        val active = hexId(0xa1)
        assertEquals("83656669727374f602", input(1).target.hex())
        assertEquals("8363616464f61818", input(3, current = 23).target.hex())
        assertArrayEquals(input(3).target, input(3, 2).target)
        assertEquals("8366726f746174655820" + active + "17", existing(RoundKind.rotate, active).target.hex())
        assertEquals("836772656275696c64f617", existing(RoundKind.rebuild, null).target.hex())
        rejects { input(1, current = 2) }
        rejects { input(2, current = Long.MAX_VALUE) }
        rejects { input(3, current = 2) }
        rejects { existing(RoundKind.rotate, null) }
        rejects { existing(RoundKind.rotate, hexId(0x43)) }
        rejects { existing(RoundKind.rebuild, active) }
        rejects { existing(RoundKind.add, null, input(3).members) }
        rejects { existing(RoundKind.rotate, active, members.take(3).reversed(), refs.take(3).reversed()) }
        rejects { existing(RoundKind.rotate, active, members.take(3).map { it.copy(entry = place.entry) }) }
        rejects { existing(RoundKind.rotate, active, members.take(3).map { it.copy(account = refs.first().account) }) }
        rejects { existing(RoundKind.rotate, active, members.take(3).map { it.copy(device = refs.first().id) }) }
        rejects("IDENTITY_CHANGED") { existing(RoundKind.rotate, active, identities = refs.take(3).reversed()) }
        val high = listOf(members[0], members[1].copy(entry = hexId(127)), members[2].copy(entry = hexId(128)))
        assertEquals(hexId(128), Cbor.decode(existing(RoundKind.rotate, active, high).roster).array()[2].array()[0].bytes().hex())
    }

    @Test fun goSnapshotsBindTheSameAddOnBothSidesButOnlyOldMembersSeeTheBase() {
        fun build(s: GroupSnapshot, me: String): RoundInputs {
            val ids = s.target.map { alice.copy(account = it.account, id = it.device, fingerprint = sha384(it.device.unhex()).hex()) }
            return RoundInputs(lab, Admission("friends", me), s.session, checkNotNull(s.candidate),
                checkNotNull(s.kind), s.active, s.revision, s.target, ids)
        }
        val sample = samples("switch")
        val row = sample.getValue("member_state")
        val formal = GroupSnapshot.parse(row, 0)
        val joining = GroupSnapshot.parse(sample.getValue("selected_state"), 0)
        val before = build(formal, formal.members.first().entry)
        val after = build(joining, joining.reservations.single().entry)
        val installed = formal.switched(sample.getValue("member_switch"))
        assertTrue(before.matches(installed, before.place))
        assertTrue(after.matches(installed, after.place))
        assertFalse(before.matches(formal, before.place))
        assertFalse(before.matches(installed, after.place))
        assertFalse(before.matches(installed, before.place.copy(room = "other")))
        fun different(session: String = before.session, revision: Long = formal.revision, id: String = before.id) =
            RoundInputs(lab, before.place, session, id, RoundKind.add, formal.active, revision, formal.target,
                formal.target.map { alice.copy(account = it.account, id = it.device) })
        assertFalse(different(session = hexId(51)).matches(installed, before.place))
        assertFalse(different(revision = formal.revision + 1).matches(installed, before.place))
        assertFalse(different(id = hexId(111)).matches(installed, before.place))
        assertArrayEquals(before.target, after.target)
        assertArrayEquals(before.roster, after.roster)
        assertEquals("8363616464f608", before.target.hex())
        rejects { GroupSnapshot.parse(row - "base", 0) }
        rejects { GroupSnapshot.parse(row + ("base" to hexId(111)), 0) }
        rejects { formal.switched(sample.getValue("member_switch") - "base") }
        rejects { joining.switched(sample.getValue("selected_switch") + ("base" to formal.active)) }
        // Go's small visibility fixture starts with an existing member at revision 1.
        // It is readable as state but cannot supply a valid add target to the core.
        val visible = GroupSnapshot.parse(samples("adding").getValue("selected_state"), 0)
        rejects { build(visible, hexId(1)) }
    }

    @Test fun onlyPersistedExactCredentialsCanSetBitsInRosterOrder() = runTest {
        val input = input(10, 4)
        val originals = input.members.mapIndexed { i, m ->
            m.entry to Authorized(refs[i], DeviceBundle(m.account, refs[i].root, listOf(byteArrayOf(i.toByte()))))
        }.toMap()
        val directory = Directory(originals.values.associateBy { it.ref.id }, 1000)
        fun trust(book: TrustBook, removed: Map<String, String> = emptyMap()) =
            RoomTrust(lab, directory, book.friends(1, directory, removed), { 0L }, book = book)
        val empty = trust(TrustBook())
        rejects("GROUP_STATE_CHANGED") { empty.pinBuilt(input.batch) { input.batch } }
        rejects("IDENTITY_CHANGED") { empty.reportMask(input, originals) }
        val seen = TrustBook().pin(input.batch.peers.map { it.ref })
        assertEquals(0, trust(seen).reportMask(input, originals))
        val saved = seen.verified(refs[9], "last", "android").verified(refs[0], "first", "windows")
        assertEquals(0x201, trust(saved).reportMask(input, originals))
        assertEquals("0201", input.maskBytes(trust(saved).reportMask(input, originals)).hex())
        for (bad in listOf(-1, 1 shl input.self, 1024, 65536)) {
            rejects("TRUST_REPORT_INVALID") { input.maskBytes(bad) }
        }
        assertEquals(1, trust(saved, mapOf(refs[9].id to refs[9].fingerprint)).reportMask(input, originals))
        rejects("IDENTITY_CHANGED") { trust(saved).reportMask(input, originals - members[0].entry) }
        val other = Authorized(refs[0], DeviceBundle(refs[0].account, refs[0].root, listOf(byteArrayOf(123))))
        rejects("IDENTITY_CHANGED") { trust(saved).reportMask(input, originals + (members[0].entry to other)) }
    }

    @Test fun projectionBindsTheRevisionHashSenderBitsAndLocalRow() {
        val input = input(3, 1)
        val fresh = listOf(1, 6, 5000, "fresh")
        val own = listOf(2, 5, 0, "local")
        val pending = listOf(0, null, 0, "pending")
        val rows = listOf(fresh, own, pending)
        fun view(items: List<*> = rows, revision: Long = 4, hash: ByteArray = input.rosterHash) =
            Cbor.encode(listOf(revision, hash, items))
        assertEquals(listOf("fresh", "local", "pending"), parseTrustView(view(), input, 5).map { it.status })
        val conflict = listOf(1, null, 0, "conflict")
        assertNull(parseTrustView(view(listOf(conflict, own, pending)), input, 5).first().mask)
        val high = view(listOf(listOf(Long.MAX_VALUE, 6, 1, "fresh"), own, pending)).hex()
            .replace("1b7fffffffffffffff", "1bffffffffffffffff").hexToByteArray()
        assertEquals(ULong.MAX_VALUE, parseTrustView(high, input, 5).first().revision)
        rejects { Cbor.decode(high) }
        for (bad in listOf(view(revision = 3), view(hash = ByteArray(48)), view(rows.dropLast(1)),
            view(listOf(own, fresh, pending)), view() + 0.toByte())) {
            rejects("TRUST_REPORT_INVALID") { parseTrustView(bad, input, 5) }
        }
        rejects("TRUST_REPORT_INVALID") { parseTrustView(view(), input, 0) }
        for (bad in listOf(listOf(1, 1, 100, "fresh"), listOf(1, 8, 100, "fresh"), listOf(0, 0, 1, "fresh"),
            listOf(1, null, 1, "fresh"), listOf(1, 0, 5001, "fresh"), listOf(1, 0, 0, "pending"),
            listOf(1, null, 1, "conflict"), listOf(0, null, 0, "conflict"), listOf(1, null, 0, "other"),
            listOf(1, 0, 0, "fresh"), listOf(1, null, 1, "pending"), listOf(1, 0, 0, "local"))) {
            rejects("TRUST_REPORT_INVALID") { parseTrustView(view(listOf(bad, own, pending)), input, 5) }
        }
    }

    @Test fun relayRequestsAndResponsesAreByteExactForOneTwoThreeAndTen() = runTest {
        val cases = reports.getValue("cases").jsonArray.associateBy { it.jsonObject["name"] }
        val fixtures = sample("relay").getValue("cases").jsonArray
        assertEquals(4, fixtures.size)
        for (item in fixtures) {
            val relay = item.jsonObject
            val case = cases.getValue(relay["name"]).jsonObject
            val me = relay.getValue("recipient").jsonPrimitive.int
            val n = case.getValue("masks").jsonArray.size
            val place = Admission("room_lab", members[me].entry)
            val round = case.hex("round").hex()
            val others = (0 until n).filter { it != me }
            fun marker(a: Int, b: Int, len: Int) = ByteArray(len) { (a * 10 + b).toByte() }
            val tags = others.fold(byteArrayOf()) { row, peer -> row + marker(me, peer, 32) }
            val outgoing = case.rows("candidate_rows_cbor")
            val active = case.rows("active_rows_cbor")
            fun inbound(rows: List<ByteArray>) = others.map { sender ->
                Cbor.decode(rows[sender]).array()[if (sender < me) me - 1 else me].bytes()
            }
            val gateway = TestGateway(site = lab) { path, wire, _ ->
                when (path) {
                    "/room/group/ready" -> {
                        assertArrayEquals(relay.hex("ready_cbor"), wire)
                        Reply(200, fields())
                    }
                    "/room/group/readies" -> {
                        assertEquals(place.fields + ("round" to round), Cbor.decode(wire))
                        Reply(200, Cbor.decode(relay.hex("readies_cbor")))
                    }
                    "/room/group/permit" -> {
                        assertArrayEquals(relay.hex("permit_cbor"), wire)
                        Reply(200, Cbor.decode(relay.hex("permit_reply_cbor")))
                    }
                    else -> error(path)
                }
            }
            val ready = readyFields(reports.hex("confirmation"), tags, Cbor.decode(outgoing[me]), n - 1)
            assertEquals(n > 1, "data" in ready)
            repeat(2) { gateway.group(place, "ready", round, ready) }
            val inbox = Readies.parse(gateway.group(place, "readies", round), n - 1)
            assertArrayEquals(others.fold(byteArrayOf()) { row, peer -> row + marker(peer, me, 32) }, inbox.data)
            assertArrayEquals(Cbor.encode(inbound(outgoing)), Cbor.encode(inbox.trustBoxes))
            assertArrayEquals(relay.hex("readies_cbor"), Cbor.encode(fields("data" to inbox.data, "trust_boxes" to inbox.trustBoxes)))
            val begin = Cbor.encode(listOf(ByteArray(32) { 55 }, others.map { marker(me, it, 37) }, Cbor.decode(active[me])))
            val request = PermitRequest.parse(begin, n - 1)
            assertArrayEquals(ByteArray(begin.size), begin)
            request.use {
                val grant = gateway.permit(place, session, round, it.upload, 100) { 200 }
                assertArrayEquals(Cbor.encode(others.map { peer -> marker(peer, me, 37) }), Cbor.encode(grant.boxes))
                assertArrayEquals(Cbor.encode(inbound(active)), Cbor.encode(grant.trustBoxes))
                assertEquals(3100L, grant.deadline)
            }
            assertArrayEquals(ByteArray(32), request.ticket)
        }
    }

    @Test fun malformedRelaySamplesAndBareOrIncompleteReadiesStop() {
        for (item in sample("relay").getValue("negative").jsonArray) {
            val c = item.jsonObject
            val row = Cbor.decode(c.hex("request_cbor")).obj()
            when (c.getValue("op").jsonPrimitive.content) {
                "ready" -> rejects("TRUST_REPORT_INVALID") { readyFields(row.bin("hash"), row.bin("data"), row["trust_boxes"], 1) }
                "permit" -> rejects("INVALID_MEDIA_LEASE") { PermitUpload(row["audio_boxes"], row["trust_boxes"], 1) }
                else -> fail()
            }
        }
        val solo = fields("data" to byteArrayOf(), "trust_boxes" to emptyList<Any>())
        for (bad in listOf(byteArrayOf(), null, solo - "data", solo - "trust_boxes", solo + ("data" to null),
            solo + ("trust_boxes" to null), solo + ("data" to emptyList<Any>()), solo + ("extra" to 1L))) {
            rejects("TRUST_REPORT_INVALID") { Readies.parse(bad, 0) }
        }
        val tags = ByteArray(32)
        for (bad in listOf(null, byteArrayOf(), listOf(null), listOf(ByteArray(25)), listOf(ByteArray(27)),
            listOf(ByteArray(42)), listOf(ByteArray(26), ByteArray(26)))) {
            rejects("TRUST_REPORT_INVALID") { Readies.parse(fields("data" to tags, "trust_boxes" to bad), 1) }
            rejects("TRUST_REPORT_INVALID") { readyFields(ByteArray(48), tags, bad, 1) }
        }
        rejects("TRUST_REPORT_INVALID") { readyFields(ByteArray(47), tags, listOf(ByteArray(26)), 1) }
        rejects("TRUST_REPORT_INVALID") { readyFields(ByteArray(48), tags, emptyList<Any>(), 0) }
    }
}
