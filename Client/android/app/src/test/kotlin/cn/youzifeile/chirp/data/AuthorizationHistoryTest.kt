package cn.youzifeile.chirp.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AuthorizationHistoryTest {
    @Test fun generationCannotDecreaseOrCrossAnAuthorityChange() = runTest {
        val records = MemoryRecords()
        val pins = Pins(records)
        assertEquals(0L, pins.floor(fixture))
        pins.remember(fixture, 7)
        rejects("AUTHORIZATION_STALE") { pins.remember(fixture, 6) }
        rejects("SERVER_CONFIGURATION_CHANGED") { pins.floor(fixture.copy(pin = hexId(13, 48))) }
        rejects("SERVER_CONFIGURATION_CHANGED") { pins.floor(fixture.copy(sid = hexId(13))) }
        assertEquals(7L, Pins(records).floor(fixture.copy(origin = "https://FIXTURE.TEST")))
        assertEquals(0L, pins.floor(fixture.copy(origin = "https://fixture.test:8443")))
        pins.remember(fixture, 8)
        rejects("AUTHORIZATION_STALE") { pins.record(TestGateway(), alice.account, alice.id, 99, false, false) }
        assertEquals(History(), pins.history(fixture, alice.account))
    }

    @Test fun lateResponsesCannotReopenARevokedDeviceOrBannedAccount() = runTest {
        val records = MemoryRecords()
        val pins = Pins(records)
        val api = TestGateway()
        pins.remember(fixture, 7)
        pins.record(api, alice.account, alice.id, 12L, false, false)
        rejects("AUTHORIZATION_STALE") { pins.record(api, alice.account, alice.id, 11L, false, true) }
        rejects("IDENTITY_BLACKLISTED") { pins.record(api, alice.account, alice.id, 13L, false, false) }
        val persisted = Pins(records).history(fixture, alice.account)
        assertEquals(13L, persisted.revision)
        assertTrue(persisted.denies(alice.id))
        assertFalse(persisted.denies(hexId(14)))
        pins.record(api, alice.account, null, null, true, false)
        rejects("IDENTITY_BLACKLISTED") { pins.record(api, alice.account, hexId(14), 15L, false, false) }
        assertTrue(Pins(records).history(fixture, alice.account).banned)
        assertEquals(History(), pins.history(fixture, bob.account))
    }

    @Test fun denialSurvivesAScreenClosingAndStorageFailureStopsTheOwner() = runTest {
        val records = MemoryRecords()
        val pins = Pins(records)
        pins.remember(fixture, 7)
        var failure: Exception? = null
        val authority = Authority(TestGateway(), pins, { 0 }, onFailure = { failure = it }) { _, _ ->
            throw ChirpException("SESSION_ENDED")
        }
        rejects("SESSION_ENDED") { authority.denied(alice.account, alice.id) }
        assertEquals("SESSION_ENDED", (failure as? ChirpException)?.code)
        assertTrue(Pins(records).history(fixture, alice.account).denies(alice.id))

        val broken = object : Records by records {
            override suspend fun set(key: String, value: ByteArray?) = invalid("VAULT_UNAVAILABLE")
        }
        var notified = false
        val blocked = Authority(TestGateway(), Pins(broken), { 0 }, onFailure = { failure = it }) { id, device ->
            assertEquals(bob.account, id)
            assertNull(device)
            notified = true
        }
        rejects("VAULT_UNAVAILABLE") { blocked.denied(bob.account, null) }
        assertTrue(notified)
        assertEquals("VAULT_UNAVAILABLE", (failure as? ChirpException)?.code)
    }

    @Test fun interruptedDirectoryReadIsDistinctFromInvalidDataOrDenial() {
        assertTrue(ChirpException("UNAVAILABLE", 503).interruption)
        assertTrue(ChirpException("CLIENT_NETWORK_TIMEOUT").interruption)
        assertFalse(ChirpException("ACCESS_DENIED", 403).interruption)
        assertFalse(ChirpException("INVALID_RESPONSE").interruption)
        assertFalse(ChirpException("VAULT_UNAVAILABLE").interruption)
    }

    @Test fun closingAComparisonCannotDiscardAConfirmedRevocationOrStartItsNextRequest() = runTest {
        val pins = Pins(MemoryRecords())
        val api = TestGateway()
        pins.remember(fixture, api.generation)
        val verifying = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var notified = false
        var continued = false
        val authority = Authority(api, pins, { 0 }) { _, _ -> notified = true }
        val check = launch {
            commitAuthorization {
                verifying.complete(Unit)
                finish.await()
                authority.denied(bob.account, bob.id)
            }
            continued = true
        }
        verifying.await()
        check.cancel()
        finish.complete(Unit)
        check.join()
        assertTrue(notified)
        assertTrue(pins.history(fixture, bob.account).denies(bob.id))
        assertFalse(continued)
    }

    @Test fun rejectsTruncatedHistoryAndAmbiguousFriendChanges() {
        rejects { History.read(Cbor.encode(listOf(1, false))) }
        rejects { History.read(Cbor.encode(listOf(1, false, listOf(alice.id.unhex(), alice.id.unhex())))) }
        val friend = Friend(bob, "小山")
        val list = FriendList(3, listOf(friend))
        assertEquals(friend, list.known(bob))
        val changed = bob.copy(fingerprint = alice.fingerprint)
        assertNull(list.known(changed))
        rejects("IDENTITY_CHANGED") { list.adding(Friend(changed, "小山")) }
        rejects("IDENTITY_CHANGED") { list.adding(Friend(bob.copy(id = alice.id, root = alice.root), "小山")) }
        rejects("IDENTITY_CHANGED") { list.editing(friend.copy(label = "old"), "new") }
        rejects("IDENTITY_CHANGED") { list.editing(friend.copy(ref = changed), null) }
        val removed = list.editing(friend.copy(label = "old"), null)
        assertTrue(removed.entries.isEmpty())
        assertEquals(removed, removed.editing(friend, null))
        assertEquals("小海", list.editing(friend, " 小海 ").entries.single().label)
        assertTrue(list.editing(friend, null).entries.isEmpty())
        for (name in listOf("", "\ud800", "\u200d", "明\u202e录", "山".repeat(22), "a\nb", "   ", "\ufe0f",
            "\u3164", "\u17b4\u17b5", "\uffa0", "\u180b", "\udb40\udc66", "\u034f\u00a0\u034f")) {
            rejects("INVALID_LABEL") { Friend(bob, name) }
        }
        assertTrue(Friend.validLabel("🌈".repeat(16)))
        assertTrue(Friend.validLabel("A\u200dB"))
    }

    @Test fun friendListReportsCapacityBeforeExceedingTheWireLimit() {
        val peers = (1..100).map { Friend(bob.copy(id = hexId(it)), "小山") }
        val encoded = FriendList(3, peers.take(90)).encode()
        assertEquals(90, Cbor.decode(encoded).array().size)
        rejects("FRIEND_LIST_FULL") { FriendList(3, peers).encode() }
    }

    @Test fun candidateConsentRejectsKnownRevocationsAndIdentityReuse() {
        val child = hexId(91)
        assertEquals(PairingAttempt(alice.account, child), PairingAttempt.checked(alice, child, History()))
        rejects("IDENTITY_CHANGED") { PairingAttempt.checked(alice, alice.id, History()) }
        for (history in listOf(History(2, true), History(3, revoked = setOf(alice.id)), History(4, revoked = setOf(child)))) {
            rejects("IDENTITY_BLACKLISTED") { PairingAttempt.checked(alice, child, history) }
        }
    }
}
