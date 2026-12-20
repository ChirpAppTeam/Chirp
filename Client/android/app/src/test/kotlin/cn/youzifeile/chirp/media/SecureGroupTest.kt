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

    @Test fun busyCanRetryOnlyAfterRecheckingAndNeverErasesAnUncertainAccept() = runTest {
        for (first in listOf(java.net.SocketTimeoutException(), ChirpException("CONFLICT", 409),
            ChirpException("INTERNAL", 500), ChirpException("CLIENT_HTTP_FAILURE", 502),
            ChirpException("MAINTENANCE", 503))) {
            val ack = RoundConfirmation()
            var checks = 0
            var sent = 0
            ack.confirm({ checks++ }) {
                if (sent == 0) assertFalse(ack.possible)
                it()
                assertTrue(ack.possible)
                if (++sent == 1) throw first
                throw ChirpException("BUSY", 429)
            }
            assertTrue(ack.unresolved && ack.finished)
            ack.confirm({ fail() }) { fail() }
            assertEquals(2, sent)
            assertEquals(2, checks)
        }
        val busy = RoundConfirmation()
        var checked = 0
        var sent = 0
        busy.confirm({
            assertFalse(busy.possible)
            checked++
        }) { it(); if (++sent == 1) throw ChirpException("BUSY", 429) }
        assertTrue(busy.finished && busy.possible && !busy.unresolved)
        assertEquals(2, checked)
        assertEquals(2, sent)
    }

    @Test fun failedRecheckStopsAnIdempotentRetryAndLoginDenialIsTerminal() = runTest {
        val pending = RoundConfirmation()
        var sent = 0
        rejects("GROUP_STATE_CHANGED") {
            pending.confirm({ verify(sent == 0, "GROUP_STATE_CHANGED") }) {
                it()
                sent++
                throw java.io.IOException()
            }
        }
        assertTrue(pending.unresolved)
        assertEquals(1, sent)
        for (failure in listOf(ChirpException("DENIED", 403), ChirpException("LOGIN_EXPIRED", 409))) {
            var attempts = 0
            rejects(failure.code) { RoundConfirmation().confirm({}) { attempts++; throw failure } }
            assertEquals(1, attempts)
        }
    }

    @Test fun aRoomLinkBindsTheEntireCertificateChainAndAccount() {
        fun credential(vararg entries: Int, ref: DeviceRef = bob) =
            Authorized(ref, DeviceBundle(ref.account, ref.root, entries.map { byteArrayOf(it.toByte()) }))
        val pinned = credential(1, 2, 3)
        val mutable = credential(1, 2, 3)
        val frozen = mutable.frozen()
        mutable.bundle.chain.first()[0] = 4
        assertFalse(frozen.sameCredential(mutable))
        assertTrue(frozen.sameCredential(pinned))
        assertTrue(pinned.sameCredential(credential(1, 2, 3)))
        assertFalse(pinned.sameCredential(credential(1, 4, 3)))
        assertFalse(pinned.sameCredential(credential(2, 3)))
        assertFalse(pinned.sameCredential(credential(1, 2, 3, ref = alice)))
        assertFalse(pinned.sameCredential(null))
        val directory = Directory(mapOf(bob.id to pinned), 60_000)
        val peer = RoomMember(hexId(23), bob.account, bob.id, false, null)
        fun trust(saved: DeviceRef) = RoomTrust(fixture, directory, FriendList(), { 0 },
            book = TrustBook().pin(listOf(saved)))
        val removed = RoomTrust(fixture, directory, FriendList(), { 0 }, book = TrustBook().verified(bob, "Bob", "ios"))
        val member = peer.copy(admitted = true)
        assertSame(pinned, removed.established(member, pinned))
        assertNull(removed.friend(member))
        assertSame(pinned, removed.eligible(peer))
        assertEquals(TrustResult.eligible, removed.result(peer, 0))
        assertEquals(TrustResult.blocked, trust(bob.copy(account = alice.account)).result(peer, 0))
        assertEquals(TrustResult.blocked, trust(bob).result(peer.copy(account = alice.account), 0))
        assertEquals(TrustResult.eligible, trust(bob.copy(id = hexId(19))).result(peer, 0))
        fun result(d: Directory) = RoomTrust(fixture, d, FriendList(), { 0 }).result(peer, 0)
        assertEquals(TrustResult.blocked, result(directory.quarantine(bob.account, null)))
        assertEquals(TrustResult.blocked, result(directory.restrict(setOf(bob.account), emptySet())))
        assertEquals(TrustResult.blocked, result(directory.restrict(emptySet(), setOf(bob.id))))
        assertEquals(TrustResult.unavailable, result(directory.copy(allowed = emptyMap())))
        assertNull(removed.established(peer, pinned))
        assertNull(removed.established(member, null))
        assertNull(removed.established(member, credential(1, 4, 3)))
        val first = RoomTrust(fixture, directory, FriendList(), { 0 })
        assertNull(first.established(member, pinned))
        assertSame(pinned, first.eligible(peer))
        assertEquals(TrustResult.blocked, RoomTrust(fixture, Directory(emptyMap(), 60_000), FriendList(), { 0 },
            deniedAccounts = setOf(bob.account)).result(peer, 0))
        assertSame(pinned, trust(bob).eligible(peer))
        assertNull(trust(bob.copy(root = alice.root)).eligible(peer))
        assertNull(trust(bob.copy(fingerprint = alice.fingerprint)).eligible(peer))
        assertNull(trust(bob).eligible(peer.copy(account = alice.account)))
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
            rejects { GroupSnapshot.parse(row + ("voice_profile" to "chirp-voice-tree-v1"), 0) }
            rejects { GroupSnapshot.parse(row + ("voice_profile" to "unknown"), 0) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun waitingReportsMatchTheDirectedGoRequestAndNeedAcknowledgement() = runTest {
        val sample = samples("waiting")
        val member = GroupSnapshot.parse(sample.getValue("member_state"), 0)
        val waiting = GroupSnapshot.parse(sample.getValue("waiting_state"), 0)
        val peer = waiting.recipient(hexId(4))
        val me = member.recipient(hexId(1))
        val request = member.requests.single()
        assertEquals(TrustResult.unavailable, request.pairs.single().memberResult)
        assertNull(request.pairs.single().waitingResult)
        val ref = DeviceRef(peer.account, bob.root, peer.device, bob.fingerprint)
        val directory = Directory(mapOf(ref.id to Authorized(ref, DeviceBundle(ref.account, ref.root, listOf(byteArrayOf(1))))), 30_000)
        val place = Admission(sample.getValue("report").text("room"), me.entry)
        val posts = mutableListOf<Fields>()
        val reports = WaitingReports(member, this, TestGateway { path, wire, _ ->
            assertEquals("/room/group/report", path)
            posts.add(Cbor.decode(wire).obj())
            Reply(200, fields())
        }, place, { 0 }, { throw it })
        var wall = 50_000L
        val expiring = RoomTrust(fixture, directory.copy(wallUntilMs = 60_000), FriendList(), { 0 }, { wall })
        assertEquals(10_000L, expiring.until)
        wall = 10_000L
        assertEquals(10_000L, expiring.until)
        wall = 60_000L
        assertNull(expiring.authorized(peer))
        wall = 50_000L
        assertEquals(0L, expiring.until)
        assertEquals(TrustResult.unavailable, expiring.result(peer, 0))
        rejects("AUTHORIZATION_STALE") { expiring.requireValid(fixture, ref, 0) }
        val pending = RoomTrust(fixture, directory.copy(allowed = emptyMap()), FriendList(), { 0 })
        reports.update(request, pending, false)
        runCurrent()
        assertArrayEquals(Cbor.encode(sample.getValue("report")), Cbor.encode(posts.single()))
        val contact = RoomTrust(fixture, directory, FriendList(), { 0 })
        reports.update(request, contact, false)
        runCurrent()
        val result = posts.last().items("results").single().obj()
        assertEquals("eligible", result.text("result"))
        assertEquals(2L, result.long("seq"))
        val verified = RoomTrust(fixture, directory, FriendList(1, listOf(Friend(ref, "Bob"))), { 0 })
        reports.update(request, verified, true)
        reports.update(request, contact, true)
        runCurrent()
        assertEquals(2, posts.size)
        reports.update(request, contact, false, denied = setOf(peer.entry))
        runCurrent()
        assertEquals("blocked", posts.last().items("results").single().obj().text("result"))
        assertEquals(3L, posts.last().items("results").single().obj().long("seq"))
        assertEquals(peer.entry, posts.last().id("request_id"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun changedWaitingDirectionsKeepTheirOwnSequencesAndIgnoreLateReplies() = runTest {
        val snapshot = GroupSnapshot.parse(switch.getValue("selected_state"), 0)
        val request = snapshot.requests.single()
        val place = Admission("friends", request.id)
        val devices = request.pairs.map { pair ->
            val m = pair.member
            val ref = DeviceRef(m.account, bob.root, m.device, bob.fingerprint)
            Authorized(ref, DeviceBundle(ref.account, ref.root, listOf(byteArrayOf(1))))
        }
        assertEquals(3, devices.size)
        fun trust(vararg unavailable: Int): RoomTrust {
            val allowed = devices.filterIndexed { i, _ -> i !in unavailable }.associateBy { it.ref.id }
            return RoomTrust(fixture, Directory(allowed, 30_000), FriendList(), { 0 })
        }
        val delayed = CompletableDeferred<Reply>()
        val posts = mutableListOf<List<Fields>>()
        val alerts = mutableListOf<Exception>()
        val reports = WaitingReports(snapshot, this, TestGateway { _, wire, _ ->
            posts += Cbor.decode(wire).obj().items("results").map { it.obj() }
            if (posts.size == 1) withContext(NonCancellable) { delayed.await() } else Reply(200, fields())
        }, place, { 0 }, { alerts += it })
        try {
            reports.update(request, trust(), false)
            runCurrent()
            assertEquals(request.pairs.map { it.member.entry }, posts.single().map { it.id("peer") })
            assertEquals(listOf(1L, 1L, 1L), posts.single().map { it.long("seq") })
            reports.update(request, trust(0, 1), false)
            runCurrent()
            assertEquals(listOf(2L, 2L, 1L), posts.last().map { it.long("seq") })
            assertEquals(listOf("unavailable", "unavailable", "eligible"), posts.last().map { it.text("result") })
        } finally {
            delayed.complete(Reply(409, "LOGIN_EXPIRED"))
        }
        runCurrent()
        assertTrue(alerts.isEmpty())
        reports.update(request, trust(1), false)
        runCurrent()
        assertEquals(3, posts.size)
        assertEquals(request.pairs.first().member.entry, posts.last().single().id("peer"))
        assertEquals(3L, posts.last().single().long("seq"))
        reports.update(request, trust(), false)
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
        reports.update(request, trust, false)
        runCurrent()
        reports.update(request, trust, false)
        runCurrent()
        assertEquals(1, posts.size)
        now = 2_000
        reports.update(request, trust, true)
        runCurrent()
        assertEquals(2, posts.size)
        assertArrayEquals(posts.first(), posts.last())
        now = request.expires
        reports.update(request, trust, true)
        runCurrent()
        assertEquals(2, posts.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun refreshPrecedesUnknownBatchAndNeverHoldsOtherRequests() = runTest {
        val snapshot = GroupSnapshot.parse(samples("adding").getValue("member_state"), 0)
        val place = Admission("friends", hexId(2))
        val requests = snapshot.requests
        assertEquals(2, requests.size)
        var clock = 0L
        var scans = 0
        val proceed = CompletableDeferred<Unit>()
        val peers = requests.map {
            val ref = bob.copy(account = it.applicant.account, id = it.applicant.device)
            Authorized(ref, DeviceBundle(ref.account, ref.root, listOf(byteArrayOf(1))))
        }
        val posts = mutableListOf<Fields>()
        val api = TestGateway { _, wire, _ -> posts += Cbor.decode(wire).obj(); Reply(200, fields()) }
        val senders = requests.associateWith { WaitingReports(snapshot, this, api, place, { clock }, { throw it }) }
        val initial = Directory(mapOf(peers[0].ref.id to peers[0]), 30_000)
        var trust = RoomTrust(fixture, initial, FriendList(), { clock }, refreshDirectory = { scans++; proceed.await() })
        fun report(refreshing: Boolean) {
            senders.forEach { (r, sender) -> sender.update(r, trust, true, refreshing = refreshing) }
        }
        val refresh = WaitingRefresh(this, { clock }, { report(false) }, { throw it })
        repeat(2) { report(refresh.pending(trust, requests, place.entry, emptySet())) }
        runCurrent()
        assertEquals(1, scans)
        assertEquals(requests.first().id, posts.single().id("request_id"))
        // The new signed directory also revoked the first device.
        trust = RoomTrust(fixture, initial.copy(allowed = peers.associateBy { it.ref.id })
            .restrict(emptySet(), setOf(peers.first().ref.id)), FriendList(), { clock })
        proceed.complete(Unit)
        runCurrent()
        assertEquals(listOf("eligible", "blocked", "eligible"), posts.map { it.items("results").single().obj().text("result") })
        assertEquals(listOf(1L, 2L, 1L), posts.map { it.items("results").single().obj().long("seq") })
    }

    @Test fun oldVocabularyAndUnilateralQualificationCannotQueue() {
        val sample = samples("waiting").getValue("waiting_state")
        val row = sample.items("waiting").single().obj()
        val pair = row.items("pairs").single().obj()
        fun read(status: String, pairs: List<Fields>) = GroupSnapshot.parse(sample + ("waiting" to
            listOf(row + fields("status" to status, "pairs" to pairs))), 0).recipient(hexId(4))
        rejects { read("verification", listOf(pair)) }
        for (word in listOf("trusted", "missing", "unknown", "")) {
            rejects { read("checking", listOf(pair + ("member_result" to word))) }
        }
        val one = pair + ("member_result" to "eligible")
        val both = one + ("waiting_result" to "eligible")
        rejects { read("queued", listOf(one)) }
        rejects { read("queued", listOf(pair + ("waiting_result" to "eligible"))) }
        rejects { read("checking", listOf(both)) }
        rejects { read("queued", listOf(both, both)) }
        rejects { read("checking", emptyList()) }
        assertFalse(read("queued", listOf(both)).admitted)
        val formal = switch.getValue("member_state")
        val member = GroupSnapshot.parse(formal, 0)
        val local = member.requests.first().pairs.single().member.entry
        assertTrue(member.recipient(local).admitted)
        rejects { member.recipient(member.members.first { it.entry != local }.entry) }
        val selected = GroupSnapshot.parse(switch.getValue("selected_state"), 0)
        assertEquals(selected.members, selected.requests.single().pairs.map { it.member })
        assertFalse(selected.recipient(selected.requests.single().id).admitted)
    }

    @Test fun unselectedApplicantWaitsForFirstAndYieldsToRotationBeforeAnotherSession() {
        val waiting = samples("waiting").getValue("waiting_state")
        val row = waiting.items("waiting").single().obj() + fields("pairs" to emptyList<Any>(), "expiring" to true,
            "expires_in_ms" to 50L)
        val empty = waiting + fields("members" to emptyList<Any>(), "waiting" to listOf(row),
            "session" to hexId(9).unhex(), "roster_revision" to 1L)
        val before = GroupSnapshot.parse(empty, 20)
        val me = before.recipient(hexId(4))
        assertTrue(before.requests.single().expiring)
        assertEquals(70L, before.requests.single().expires)
        assertNull(before.candidate)
        val first = GroupSnapshot.parse(empty + fields("candidate_kind" to "first", "candidate" to hexId(12),
            "target" to listOf(me.entry), "creator" to me.entry, "waiting" to listOf(row + ("status" to "preparing"))), 25)
        assertFalse(first.recipient(me.entry).admitted)
        assertEquals(listOf(me), first.target)
        val adding = switch.getValue("selected_state")
        val selected = GroupSnapshot.parse(adding, 0)
        val queued = GroupSnapshot.parse((adding - setOf("target", "candidate_kind", "creator", "candidate", "verify_ready")) +
            ("waiting" to listOf(adding.items("waiting").single().obj() + ("status" to "queued"))), 0)
        assertFalse(queued.recipient(selected.requests.single().id).admitted)
        assertNull(queued.active)
        assertNull(queued.candidate)
        assertEquals(selected.revision, queued.revision)
        assertNotEquals(first.session, queued.session)
    }

    @Test fun platformFollowsOnlyFormalViewsAndCannotChangeTheDecision() {
        val before = switch.getValue("member_state")
        val event = switch.getValue("member_switch")
        fun withPlatform(value: Fields, platform: String) = value + ("members" to
            value.items("members").map { it.obj() + ("platform" to platform) })
        val member = GroupSnapshot.parse(withPlatform(before, "windows"), 0)
        assertTrue(member.members.all { it.platform == "windows" })
        for (hint in listOf("android", "macos", "ios", "unknown")) {
            val decision = withPlatform(event, hint)
            assertNotEquals(member.switchDigest(event), member.switchDigest(decision))
            val after = member.switched(decision)
            assertTrue(after.members.all { it.platform == devicePlatform(hint) })
            assertTrue(after.members.sameDevices(member.target))
            assertEquals(member.switched(event).hash, after.hash)
        }
        val waiting = switch.getValue("selected_state")
        val place = Admission("friends", waiting.items("waiting").single().obj().id("entry_id"))
        assertEquals(place.fields + ("platform" to "android"), place.eventFields)
        rejects { GroupSnapshot.parse(withPlatform(waiting, "android"), 0).recipient(place.entry) }
        rejects { GroupSnapshot.parse(waiting + ("waiting" to listOf(
            waiting.items("waiting").single().obj() + ("platform" to "android"))), 0) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun slowUnsuccessfulRefreshReportsUnavailableBeforeRetryingAndDoesNotExtendExpiry() = runTest {
        val snapshot = GroupSnapshot.parse(samples("waiting").getValue("member_state"), 0)
        val request = snapshot.requests.single().copy(expires = 12_000)
        val place = Admission("friends", snapshot.members.single().entry)
        var now = 0L
        var scans = 0
        val trust = RoomTrust(fixture, Directory(emptyMap(), 30_000), FriendList(), { now },
            refreshDirectory = { scans++; now += 6_000; throw java.io.IOException() })
        val posts = mutableListOf<Fields>()
        val sender = WaitingReports(snapshot, this, TestGateway { _, wire, _ ->
            posts += Cbor.decode(wire).obj()
            Reply(429, "BUSY")
        }, place, { now }, { throw it })
        lateinit var refresh: WaitingRefresh
        fun send() {
            val pending = refresh.pending(trust, listOf(request), place.entry, emptySet())
            sender.update(request, trust, retry = true, refreshing = pending)
        }
        refresh = WaitingRefresh(this, { now }, ::send, { throw it })
        send()
        runCurrent()
        assertEquals(1, scans)
        assertEquals("unavailable", posts.single().items("results").single().obj().text("result"))
        now = 10_999
        send()
        runCurrent()
        assertArrayEquals(Cbor.encode(posts.first()), Cbor.encode(posts.last()))
        now = 11_000
        send()
        runCurrent()
        assertEquals(2, scans)
        assertEquals(2, posts.size)
        assertTrue(now > request.expires)
    }
}
