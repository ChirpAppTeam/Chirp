package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class SecureGroupTest {
    private val switch by lazy { samples("switch") }

    @Test fun aRoomLinkBindsTheEntireCertificateChainAndAccount() {
        fun credential(vararg entries: Int, ref: DeviceRef = bob) =
            Authorized(ref, DeviceBundle(ref.account, ref.root, entries.map { byteArrayOf(it.toByte()) }))
        val pinned = credential(1, 2, 3)
        assertTrue(pinned.sameCredential(credential(1, 2, 3)))
        assertFalse(pinned.sameCredential(credential(1, 4, 3)))
        assertFalse(pinned.sameCredential(credential(2, 3)))
        assertFalse(pinned.sameCredential(credential(1, 2, 3, ref = alice)))
        assertFalse(pinned.sameCredential(null))
        val directory = Directory(mapOf(bob.id to pinned), 60_000)
        val peer = RoomMember(hexId(23), bob.account, bob.id, false, null)
        fun trust(saved: DeviceRef) = RoomTrust(fixture, directory, FriendList(1, listOf(Friend(saved, "Bob"))), { 0 })
        assertSame(pinned, trust(bob).trusted(peer))
        assertNull(trust(bob.copy(root = alice.root)).trusted(peer))
        assertNull(trust(bob.copy(fingerprint = alice.fingerprint)).trusted(peer))
        assertNull(trust(bob).trusted(peer.copy(account = alice.account)))
        rejects("IDENTITY_CHANGED") { trust(bob).requireValid(fixture.copy(origin = "https://other.test:443"), bob, 0) }
    }

    @Test fun candidateVisibilityIsScopedToTheTwoSelectedSides() {
        val adding = samples("adding")
        val member = GroupSnapshot.parse(adding.getValue("member_state"), 0)
        val selected = GroupSnapshot.parse(adding.getValue("selected_state"), 0)
        val other = GroupSnapshot.parse(adding.getValue("other_state"), 0)
        assertTrue(member.recipient(hexId(2)).admitted)
        assertFalse(selected.recipient(hexId(1)).admitted)
        assertFalse(other.recipient(hexId(3)).admitted)
        assertEquals(member.candidate, selected.candidate)
        assertEquals(RoundKind.add, member.kind)
        assertEquals(listOf(hexId(1), hexId(2)), member.target.map { it.entry })
        assertNull(selected.active)
        assertNull(other.candidate)
        assertNull(other.active)
        assertTrue(other.target.isEmpty())
        rejects { selected.recipient(hexId(3)) }
        rejects { other.recipient(hexId(1)) }
        val event = adding.getValue("pair_event")
        assertEquals(member.candidate, event.id("round"))
        assertEquals(hexId(1), event.id("from"))
        assertArrayEquals(adding.getValue("pair_request").bin("data"), event.bin("data"))
    }

    @Test fun switchBindsRoundRevisionOrderedTargetAndTheOriginalRecipients() {
        for (side in listOf("member", "selected")) {
            val row = switch.getValue("${side}_state")
            val before = GroupSnapshot.parse(row, 1000)
            assertTrue(before.verifyReady)
            val event = switch.getValue("${side}_switch")
            val applied = before.switched(event)
            val after = GroupSnapshot.parse(switch.getValue("${side}_after"), 1280)
            assertEquals(before.revision + 1, applied.revision)
            assertEquals(after.revision, applied.revision)
            assertEquals(after.active, applied.active)
            assertEquals(after.hash, applied.hash)
            assertTrue(after.members.sameDevices(applied.members))
            assertEquals(4, applied.members.size)
            assertNull(after.switchGrace)
            assertNotNull(applied.switchGrace)
            if (side == "selected") assertEquals(0L, applied.switchGrace)
            rejects { before.switched(event + ("round" to hexId(120))) }
            rejects { before.switched(event + ("roster_revision" to before.revision)) }
            rejects { before.switched(event + ("target" to event.items("target").reversed())) }
            rejects { before.switched(event + ("old_receive_ms" to 1001L)) }
            rejects { before.switched(event + ("session" to randomBytes())) }
            rejects { GroupSnapshot.parse(row - "verify_ready", 0).switched(event) }
            rejects { GroupSnapshot.parse(row + ("creator" to before.target.last().entry), 0) }
            rejects { GroupSnapshot.parse(row + ("voice_profile" to "unknown"), 0) }
        }
    }

    @Test fun waitingReportsMatchTheDirectedGoRequestAndNeedAcknowledgement() = runTest {
        val sample = samples("waiting")
        val member = GroupSnapshot.parse(sample.getValue("member_state"), 0)
        val waiting = GroupSnapshot.parse(sample.getValue("waiting_state"), 0)
        val peer = waiting.recipient(hexId(4))
        val me = member.recipient(hexId(1))
        val request = member.requests.single()
        assertTrue(request.pairs.single().needsVerification)
        assertNull(request.pairs.single().waitingResult)
        val ref = DeviceRef(peer.account, bob.root, peer.device, bob.fingerprint)
        val directory = Directory(mapOf(ref.id to Authorized(ref, DeviceBundle(ref.account, ref.root, emptyList()))), 30_000)
        val place = Admission(sample.getValue("report").text("room"), me.entry)
        val posts = mutableListOf<Fields>()
        val reports = WaitingReports(member, this, TestGateway { path, wire, _ ->
            assertEquals("/room/group/report", path)
            posts.add(Cbor.decode(wire).obj())
            Reply(200, fields())
        }, place, { 0 }, { throw it })
        var wall = 50_000L
        val expiring = RoomTrust(fixture, directory.copy(wallUntil = 60), FriendList(), { 0 }, { wall })
        assertEquals(10_000L, expiring.until)
        wall = 10_000L
        assertEquals(10_000L, expiring.until)
        wall = 60_000L
        assertNull(expiring.authorized(peer))
        wall = 50_000L
        assertEquals(0L, expiring.until)
        assertEquals(TrustResult.unavailable, expiring.result(peer, 0))
        rejects("AUTHORIZATION_STALE") { expiring.requireValid(fixture, ref, 0) }
        val trust = RoomTrust(fixture, directory, FriendList(), { 0 })
        reports.update(request, trust, emptySet(), false)
        reports.requireMissing(peer.entry)
        assertArrayEquals(Cbor.encode(sample.getValue("report")), Cbor.encode(posts.single()))
        val trusted = RoomTrust(fixture, directory, FriendList(1, listOf(Friend(ref, "Bob"))), { 0 })
        reports.update(request, trusted, setOf(peer.entry), false)
        reports.requireMissing(peer.entry)
        assertEquals(1, posts.size)
        reports.update(request, trusted, emptySet(), false)
        rejects("GROUP_STATE_CHANGED") { reports.requireMissing(peer.entry) }
        val result = posts.last().items("results").single().obj()
        assertEquals("trusted", result.text("result"))
        assertEquals(2L, result.long("seq"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun changedWaitingDirectionsKeepTheirOwnSequencesAndIgnoreLateReplies() = runTest {
        val snapshot = GroupSnapshot.parse(switch.getValue("selected_state"), 0)
        val request = snapshot.requests.single()
        val place = Admission("friends", request.id)
        val devices = request.pairs.map { pair ->
            val m = pair.member
            val ref = DeviceRef(m.account, bob.root, m.device, bob.fingerprint)
            Authorized(ref, DeviceBundle(ref.account, ref.root, emptyList()))
        }
        assertEquals(3, devices.size)
        fun trust(missing: Int? = null, unavailable: Int? = null): RoomTrust {
            val allowed = devices.filterIndexed { i, _ -> i != unavailable }.associateBy { it.ref.id }
            val friends = devices.mapIndexedNotNull { i, d -> if (i == missing) null else Friend(d.ref, "Friend $i") }
            return RoomTrust(fixture, Directory(allowed, 30_000), FriendList(1, friends), { 0 })
        }
        val delayed = CompletableDeferred<Reply>()
        val posts = mutableListOf<List<Fields>>()
        val alerts = mutableListOf<Exception>()
        val reports = WaitingReports(snapshot, this, TestGateway { _, wire, _ ->
            posts += Cbor.decode(wire).obj().items("results").map { it.obj() }
            if (posts.size == 1) withContext(NonCancellable) { delayed.await() } else Reply(200, fields())
        }, place, { 0 }, { alerts += it })
        try {
            reports.update(request, trust(), emptySet(), false)
            runCurrent()
            assertEquals(request.pairs.map { it.member.entry }, posts.single().map { it.id("peer") })
            assertEquals(listOf(1L, 1L, 1L), posts.single().map { it.long("seq") })
            reports.update(request, trust(missing = 0, unavailable = 1), emptySet(), false)
            reports.requireMissing(request.pairs.first().member.entry)
            assertEquals(listOf(2L, 2L, 1L), posts.last().map { it.long("seq") })
            assertEquals(listOf("missing", "unavailable", "trusted"), posts.last().map { it.text("result") })
        } finally {
            delayed.complete(Reply(409, "LOGIN_EXPIRED"))
        }
        runCurrent()
        assertTrue(alerts.isEmpty())
        reports.update(request, trust(unavailable = 1), emptySet(), false)
        runCurrent()
        assertEquals(3, posts.size)
        assertEquals(request.pairs.first().member.entry, posts.last().single().id("peer"))
        assertEquals(3L, posts.last().single().long("seq"))
        reports.update(request, trust(), emptySet(), false)
        runCurrent()
        assertEquals(request.pairs[1].member.entry, posts.last().single().id("peer"))
        assertEquals(3L, posts.last().single().long("seq"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aBusyWaitingReportRetriesIdenticalBytesOnlyBeforeExpiry() = runTest {
        val snapshot = GroupSnapshot.parse(samples("waiting").getValue("member_state"), 0)
        val request = snapshot.requests.single().copy(expires = 5_000)
        var now = 0L
        val trust = RoomTrust(fixture, Directory(emptyMap(), 30_000), FriendList(), { now })
        val posts = mutableListOf<ByteArray>()
        val reports = WaitingReports(snapshot, this, TestGateway { _, wire, _ ->
            posts += wire.copyOf()
            Reply(429, "BUSY")
        }, Admission("friends", snapshot.members.single().entry), { now }, { throw it })
        reports.update(request, trust, emptySet(), false)
        runCurrent()
        reports.update(request, trust, emptySet(), false)
        runCurrent()
        assertEquals(1, posts.size)
        now = 2_000
        reports.update(request, trust, emptySet(), true)
        runCurrent()
        assertEquals(2, posts.size)
        assertArrayEquals(posts.first(), posts.last())
        now = request.expires
        reports.update(request, trust, emptySet(), true)
        runCurrent()
        assertEquals(2, posts.size)
    }
}
