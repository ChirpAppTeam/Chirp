package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.GroupSnapshot
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TrustStoreTest {
    private val key = ByteArray(32) { 0x43 }
    private val other = bob.copy(id = hexId(17), fingerprint = hexId(18, 48))
    private val seen = TrustBook().pin(listOf(bob, other))
    private val book = seen.verified(bob, "小林", "windows")

    @Test fun sharedVectorMatchesEveryByteAndRejectsEveryNegative() {
        val json = Json.parseToJsonElement(vector("room-security-v1/trust-store.json").textUtf8()).jsonObject
        fun value(k: String) = json.getValue(k).jsonPrimitive.content
        fun bytes(k: String) = value(k).hexToByteArray()
        val site = Site(value("origin"), value("sid_hex"), value("pin_hex"))
        val owner = alice.copy(account = value("owner_hex"))
        val version = value("target_version").toLong()
        val refs = List(4) { i ->
            DeviceRef(hexId(0x12 + i / 2), hexId(0x52 + i / 2, 2592), hexId(0x21 + i),
                sha384(ByteArray(193) { (0x31 + i).toByte() }).hex())
        }
        val expected = TrustBook().pin(refs.reversed()).verified(refs[1], "小林", "windows")
        val plain = expected.encode(owner)
        assertEquals(560, plain.size)
        assertArrayEquals(bytes("plain_hex"), plain)
        assertEquals(expected, TrustBook.decode(owner, plain))
        val aad = trustAAD(site, owner.account, version)
        assertArrayEquals(bytes("aad_hex"), aad)
        // Only this test supplies an IV. Production writes always use a fresh random nonce.
        val nonce = bytes("nonce_hex")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(bytes("sync_key_hex"), "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val sealed = nonce + cipher.doFinal(plain)
        assertArrayEquals(bytes("sealed_hex"), sealed)
        assertArrayEquals(bytes("put_hex"), Cbor.encode(trustPut(version - 1, sealed)))
        assertArrayEquals(bytes("digest_hex"), sha384(sealed))
        assertEquals(8L, version)
        val opened = TrustSnapshot.open(site, owner, bytes("sync_key_hex"),
            fields("version" to version, "sealed" to sealed), 0, null)
        assertEquals(TrustSnapshot(version, value("digest_hex"), expected, plain.size), opened)
        val negative = json.getValue("negative").jsonArray
        assertEquals(9, negative.size)
        for (row in negative) rejects {
            TrustBook.decode(owner, row.jsonObject.getValue("plain_hex").jsonPrimitive.content.hexToByteArray())
        }
    }

    @Test fun onlyExactProfileAndAccountLayoutAreAccepted() {
        fun wire(label: Any? = null, platform: Any? = "", state: Long = 1, id: String = bob.id,
                 root: ByteArray = ByteArray(48), hash: ByteArray = ByteArray(48)) =
            Cbor.encode(listOf(APPLICATION_PROFILE, listOf(listOf(bob.account.unhex(), root, label,
                listOf(listOf(id.unhex(), hash, state, platform))))))
        for (bad in listOf(wire(""), wire(platform = "android"), wire(platform = null),
            wire(" ", state = 2), wire("x\u2066", state = 2), wire("x".repeat(81), state = 2),
            wire("x", state = 258), wire(id = alice.id), wire(root = ByteArray(2592)),
            wire(hash = ByteArray(47)), wire() + 0, Cbor.encode(listOf("v6", emptyList<Any>())),
            Cbor.encode(emptyList<Any>()), Cbor.encode(listOf(APPLICATION_PROFILE, null)),
            Cbor.encode(listOf(listOf(bob.account.unhex(), bob.root.unhex(2592), bob.id.unhex(),
                bob.fingerprint.unhex(48), "note"))))) rejects { TrustBook.decode(alice, bad) }
        val unknown = TrustBook.decode(alice, wire("x", "unknown", 2))
        assertEquals("", unknown.accounts.getValue(bob.account).devices.getValue(bob.id).platform)
        rejects { TrustBook().pin(listOf(alice)).encode(alice) }
        rejects { TrustBook().pin(listOf(bob.copy(id = alice.id))).encode(alice) }
    }

    @Test fun verifiedAccountNoteIsNeverDisplayedOnANewOrLocallyRemovedDevice() {
        val d = Directory(listOf(bob, other).associate {
            it.id to Authorized(it, DeviceBundle(it.account, it.root, emptyList()))
        }, 60_000)
        val friend = Friend(bob, "小林", "windows")
        assertEquals(listOf(friend), book.friends(4, d, emptyMap()).entries)
        assertEquals(book, book.pin(listOf(other, bob)))
        assertTrue(book.friends(4, d, mapOf(bob.id to bob.fingerprint)).entries.isEmpty())
        val both = book.verified(other, "小林", "android")
        val next = both.rename(friend, "小海")
        val friends = next.friends(5, d, emptyMap())
        assertEquals(listOf("小海", "小海"), friends.entries.map { it.label })
        assertEquals(listOf("windows", "android"), friends.entries.map { it.platform })
        assertEquals(listOf(other), next.friends(5, d, mapOf(bob.id to bob.fingerprint)).entries.map { it.ref })
        rejects("TRUST_CHANGED") { next.rename(friend, "lost update") }
        rejects("TRUST_CHANGED") { book.rename(Friend(other, "小林"), "new") }
        assertEquals("", next.verified(other, "小海", "new-os").friends(6, d, emptyMap()).known(other)?.platform)
    }

    @Test fun formalPlatformIsOnlyAHintAndAnUnknownPlatformStaysEmpty() {
        fun member(platform: String) = GroupSnapshot.parse(fields(
            "voice_profile" to VOICE_PROFILE, "session" to ByteArray(32), "roster_revision" to 1L,
            "members" to listOf(fields("entry_id" to hexId(11), "account" to bob.account,
                "device" to bob.id.unhex(), "admitted" to true, "platform" to platform)),
            "waiting" to emptyList<Any>(),
        ), 0).members.single()
        val unknown = member("future")
        assertEquals("", unknown.platform)
        for (hint in listOf("windows", "android", "macos", "ios")) {
            val device = member(hint)
            assertEquals(hint, device.platform)
            assertTrue(unknown.same(device))
        }
    }

    @Test fun highBitIdsSortAsUnsignedBytesAndDuplicatesNeverOverwrite() {
        val refs = listOf(255, 128, 127, 0).map { bob.copy(account = hexId(it), id = hexId(it)) }
        val expected = refs.reversed().map { it.account }
        val result = TrustBook.decode(alice, TrustBook().pin(refs).encode(alice))
        assertEquals(expected, result.accounts.keys.toList())
        val same = refs.map { it.copy(account = bob.account) }
        val grouped = TrustBook.decode(alice, TrustBook().pin(same).encode(alice))
        assertEquals(expected, grouped.accounts.getValue(bob.account).devices.keys.toList())
        rejects("IDENTITY_CHANGED") { TrustBook().pin(listOf(bob, bob.copy(fingerprint = alice.fingerprint))) }
    }

    @Test fun fixedIdentityAndVerifiedStateCannotBeReplacedByAnotherBook() {
        val refs = listOf(bob, other).associateBy { it.id }
        for (ref in listOf(bob.copy(account = hexId(11)), bob.copy(root = alice.root), bob.copy(fingerprint = alice.fingerprint))) {
            rejects("IDENTITY_CHANGED") { book.pin(listOf(ref)) }
            rejects("IDENTITY_CHANGED") { book.verified(ref, "label", "ios") }
            val bad = TrustBook().verified(ref, "label", "ios")
            var blocked = false
            rejects("IDENTITY_CHANGED") { bad.bind(book, refs) { _, _ -> blocked = true } }
            assertTrue(blocked)
        }
        rejects("IDENTITY_CHANGED") { seen.bind(book, refs) { _, _ -> } }
        rejects("IDENTITY_CHANGED") { TrustBook().bind(book, refs) { _, _ -> } }
        rejects("DIRECTORY_INVALID") { book.bind(book, refs - other.id) { _, _ -> } }
    }

    @Test fun siteOriginRootAccountAndTargetVersionAllAuthenticateTheCiphertext() {
        val body = TrustSnapshot().seal(fixture, alice, key, book) + ("version" to 1L)
        for (site in listOf(fixture.copy(sid = hexId(41)), fixture.copy(pin = hexId(42, 48)),
            fixture.copy(origin = "https://FIXTURE.test:443"), fixture.copy(origin = "https://fixture.test"))) {
            rejects("TRUST_SYNC_INVALID") { TrustSnapshot.open(site, alice, key, body, 0, null) }
        }
        rejects("TRUST_SYNC_INVALID") { TrustSnapshot.open(fixture, alice.copy(account = hexId(33)), key, body, 0, null) }
        rejects("TRUST_SYNC_INVALID") { TrustSnapshot.open(fixture, alice, ByteArray(32), body, 0, null) }
        rejects("TRUST_SYNC_INVALID") { TrustSnapshot.open(fixture, alice, key, body + ("version" to 2L), 0, null) }
        assertEquals(book, TrustSnapshot.open(fixture, alice.copy(id = hexId(12)), key, body, 0, null).book)
    }

    @Test fun sameVaultGuardsReplacementsButFreshVaultCannotProveFreshness() = runTest {
        val storage = MemoryRecords()
        val zero = fields("version" to 0L, "sealed" to null)
        fun row(v: Long) = TrustSnapshot(v - 1).seal(fixture, alice, key, book) + ("version" to v)
        val old = row(2)
        val latest = row(4)
        val pins = Pins(storage)
        assertEquals(TrustSnapshot(), pins.acceptTrust(fixture, alice, key, zero))
        pins.acceptTrust(fixture, alice, key, latest)
        val paired = alice.copy(id = hexId(22))
        val reopened = Pins(storage)
        for (bad in listOf(zero, old, row(4))) rejects("AUTHORIZATION_STALE") {
            reopened.acceptTrust(fixture, paired, key, bad)
        }
        val broken = row(5)
        broken.bin("sealed")[12]++
        rejects("TRUST_SYNC_INVALID") { reopened.acceptTrust(fixture, paired, key, broken) }
        assertEquals(book, reopened.acceptTrust(fixture, paired, key, latest).book)
        assertEquals(2L, Pins(MemoryRecords()).acceptTrust(fixture, paired, key, old).version)
        assertEquals(0L, reopened.acceptTrust(fixture.copy(origin = "https://fixture.test"), alice, key, zero).version)
        assertEquals(0L, reopened.acceptTrust(fixture, alice.copy(account = hexId(32)), key, zero).version)
        for (raw in listOf(zero - "sealed", zero + ("other" to null), zero + ("sealed" to byteArrayOf()),
            zero + ("version" to 1L), zero + ("version" to "0"))) rejects {
            Pins(MemoryRecords()).acceptTrust(fixture, alice, key, raw)
        }
    }

    @Test fun localSuppressionIsScopedToSiteAccountAndDeviceAndDoesNotChangeSync() = runTest {
        val records = MemoryRecords()
        val pins = Pins(records)
        val row = TrustSnapshot().seal(fixture, alice, key, book) + ("version" to 1L)
        pins.acceptTrust(fixture, alice, key, row)
        val expected = mapOf(bob.id to bob.fingerprint)
        pins.setRemoved(fixture, alice, bob, true)
        val next = Pins(records)
        assertEquals(expected, next.removals(fixture, alice))
        assertEquals(book, next.acceptTrust(fixture, alice, key, row).book)
        assertTrue(next.removals(fixture.copy(pin = hexId(27, 48)), alice).isEmpty())
        assertTrue(next.removals(fixture, alice.copy(account = hexId(27))).isEmpty())
        assertTrue(next.removals(fixture, alice.copy(id = hexId(27))).isEmpty())
        rejects("IDENTITY_CHANGED") { next.setRemoved(fixture, alice, bob.copy(fingerprint = alice.fingerprint), false) }
        assertTrue(next.setRemoved(fixture, alice, bob, false).isEmpty())
    }

    private fun sample(count: Int, devices: Int, label: String?): TrustBook {
        fun id(n: Int) = (ByteArray(24) + n.toLong().be()).hex()
        val state = if (label == null) TrustState.Seen else TrustState.Verified
        val dev = TrustDevice(bob.fingerprint, state, if (label == null) "" else "windows")
        val hash = rootHash(bob.root)
        return TrustBook((1..count).associate { n ->
            id(n) to TrustAccount(hash, label, (1..devices).associate { id(n * 2 + it) to dev })
        })
    }

    @Test fun fullStoreAllowsDurableLocalRemovalWithoutTouchingTheSharedBook() = runTest {
        val base = sample(1506, 1, null)
        val row = base.accounts.entries.first()
        val peer = bob.copy(account = row.key, id = row.value.devices.keys.single())
        val full = base.verified(peer, "x".repeat(9), "")
        val data = full.encode(alice)
        assertEquals(TRUST_LIMIT, data.size)
        val directory = Directory(mapOf(peer.id to Authorized(peer, DeviceBundle(peer.account, peer.root, emptyList()))), 1000)
        val snapshot = TrustSnapshot(1, null, full, data.size)
        val records = MemoryRecords()
        assertNotNull(full.friends(1, directory, emptyMap()).known(peer))
        Pins(records).setRemoved(fixture, alice, peer, true)
        assertEquals(setOf(removalKey(fixture, alice)), records.values.keys)
        val local = Pins(records).removals(fixture, alice)
        assertNull(full.friends(1, directory, local).known(peer))
        assertTrue(snapshot.usage(alice, directory, local, emptySet()).devices.isEmpty())
        assertArrayEquals(data, full.encode(alice))
        val paired = alice.copy(id = hexId(30))
        assertNotNull(full.friends(1, directory, Pins(records).removals(fixture, paired)).known(peer))
    }

    @Test fun actualCborSizeDeterminesCapacityAndGcmAndRequestBoundaries() {
        for ((count, devices, label) in listOf(Triple(1506, 1, null), Triple(1065, 1, "a".repeat(64)),
            Triple(1004, 2, null), Triple(770, 2, "a".repeat(64)))) {
            assertTrue(sample(count, devices, label).encode(alice).size <= TRUST_LIMIT)
            rejects("TRUST_STORE_FULL") { sample(count + 1, devices, label).encode(alice) }
        }
        val base = sample(1506, 1, null)
        val first = base.accounts.entries.first()
        fun filled(n: Int) = TrustBook(base.accounts + (first.key to first.value.copy(label = "x".repeat(n),
            devices = first.value.devices.mapValues { it.value.copy(state = TrustState.Verified) })))
        val exact = filled(9)
        assertEquals(262080, exact.encode(alice).size)
        val request = TrustSnapshot(Long.MAX_VALUE - 1).seal(fixture, alice, key, exact)
        assertEquals(262108, request.bin("sealed").size)
        assertEquals(262138, Cbor.encode(request).size)
        val last = request + ("version" to Long.MAX_VALUE)
        assertEquals(exact, TrustSnapshot.open(fixture, alice, key, last, 0, null).book)
        rejects("TRUST_STORE_FULL") { filled(10).encode(alice) }
        rejects("TRUST_STORE_FULL") { TrustSnapshot(Long.MAX_VALUE).seal(fixture, alice, key, exact) }
        val limit = trustPut(Long.MAX_VALUE - 1, ByteArray(262144 - 30))
        assertEquals(262144, Cbor.encode(limit).size)
        rejects("TRUST_STORE_FULL") { trustPut(Long.MAX_VALUE - 1, ByteArray(262144 - 29)) }
        rejects("TRUST_STORE_FULL") { trustPut(1, ByteArray(262145)) }
        rejects { TrustSnapshot.open(fixture, alice, key, last + ("sealed" to ByteArray(262145)), 0, null) }
        rejects { TrustBook.decode(alice, exact.encode(alice) + 0) }
    }
}
