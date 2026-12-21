package cn.youzifeile.chirp.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TrustCleanupTest {
    private val sibling = bob.copy(id = hexId(11), fingerprint = hexId(12, 48))
    private val third = bob.copy(account = hexId(14), id = hexId(15), root = hexId(16, 2592))
    private val all = listOf(bob, sibling, third)
    private val book = TrustBook().pin(all)
    private val version = 7L
    private fun TrustBook.snapshot() = TrustSnapshot(version, null, this, encode(alice).size)
    private fun directory(refs: List<DeviceRef> = all) = Directory(refs.associate { ref ->
        ref.id to Authorized(ref, DeviceBundle(ref.account, ref.root, emptyList()))
    }, Long.MAX_VALUE)
    private fun TrustBook.usage(d: Directory = directory(), busy: Set<String> = emptySet(),
                                removed: Map<String, String> = emptyMap()) = snapshot().usage(alice, d, removed, busy)

    @Test fun groupingNeverInheritsTrustOrExposesTheLabelOnRemovedDevices() {
        val verified = book.verified(bob, "Private", "windows").verified(sibling, "Private", "android")
        val d = directory().restrict(emptySet(), setOf(sibling.id))
        val profile = Profile(alice.account, "A", 1, null)
        val lobby = Lobby(profile, emptyList(), emptyList(), Maintenance.Off)
        val signed = SignedIn(alice, true, lobby, mapOf(bob.account to Profile(bob.account, "B", 2, null)),
            d.allowed.mapValues { it.value.ref }, verified.friends(version, d, emptyMap()), null, d.blocked)
        val group = signed.friendAccounts().single()
        assertEquals("Private", group.label)
        assertEquals("B", signed.profiles.getValue(group.account).name)
        assertEquals(listOf("windows", "android"), group.devices.map { it.platform })
        assertEquals(listOf(true, false), group.devices.map(signed::trusted))
        val hidden = mapOf(bob.id to bob.fingerprint)
        val renamed = verified.rename(group.devices.last(), "Remote")
        assertEquals(listOf(Friend(sibling, "Remote", "android")), renamed.friends(8, d, hidden).entries)
        assertTrue(signed.copy(friends = book.friends(9, d, emptyMap())).friendAccounts().isEmpty())
        assertEquals(listOf(third.id), verified.usage(d, removed = hidden).devices.map { it.id })
    }

    @Test fun onlyIdleContinuousSeenRowsAreOffered() {
        assertEquals(all.map { it.id }, book.usage().devices.map { it.id })
        assertTrue(book.usage(busy = all.map { it.id }.toSet()).devices.isEmpty())
        val denied = directory().restrict(setOf(bob.account), setOf(sibling.id, third.id))
        assertEquals(BlockedDevice(bob, true, false), denied.blocked[bob.id])
        assertEquals(BlockedDevice(sibling, true, true), denied.blocked[sibling.id])
        assertEquals(BlockedDevice(third, false, true), denied.blocked[third.id])
        assertTrue(book.usage(denied).devices.isEmpty())
        val removed = mapOf(bob.id to bob.fingerprint)
        assertTrue(book.usage(directory().quarantine(third.account, null), setOf(sibling.id), removed).devices.isEmpty())
        for (changed in listOf(bob.copy(root = alice.root), bob.copy(fingerprint = alice.fingerprint),
            bob.copy(account = alice.account), bob.copy(id = alice.id))) {
            assertTrue(book.usage(directory(listOf(changed))).devices.isEmpty())
        }
        val sameAccount = alice.copy(id = hexId(52))
        val reusedId = third.copy(id = alice.id)
        for (own in listOf(alice, sameAccount, reusedId)) {
            val snapshot = TrustSnapshot(version, null, TrustBook().pin(listOf(own)))
            assertTrue(snapshot.usage(alice, directory(listOf(own)), emptyMap(), emptySet()).devices.isEmpty())
        }
    }

    @Test fun spaceSummaryMeasuresAllEligibleRowsOnceAndKeepsProtectedSiblings() {
        val snapshot = book.snapshot()
        val allRows = book.usage().measured(snapshot, alice)
        assertEquals(snapshot.used - TrustBook().encode(alice).size, allRows.reclaimable)
        val busy = book.usage(busy = setOf(sibling.id)).measured(snapshot, alice)
        assertEquals(snapshot.used - TrustBook().pin(listOf(sibling)).encode(alice).size, busy.reclaimable)
        val none = book.usage(busy = all.map { it.id }.toSet()).measured(snapshot, alice)
        assertEquals(snapshot.used, none.used)
        assertEquals(0, none.reclaimable)
        rejects("TRUST_CHANGED") { allRows.measured(snapshot.copy(version = version + 1), alice) }
    }

    @Test fun exactReleaseIncludesOnlyTheRootsActuallyForgotten() {
        val usage = book.usage()
        val single = usage.devices.take(1)
        val preview = book.snapshot().preview(alice, usage, single)
        assertEquals(version, preview.version)
        assertTrue(preview.lostRoots.isEmpty())
        assertEquals(book.encode(alice).size - book.forget(usage, single).encode(alice).size, preview.released)
        val pair = usage.devices.take(2)
        val both = book.snapshot().preview(alice, usage, pair)
        assertEquals(setOf(bob.account), both.lostRoots)
        assertTrue(both.released > preview.released * 2)
        assertEquals(TrustBook().pin(listOf(third)), book.forget(usage, pair))
        val verified = book.verified(sibling, "B", "ios")
        val safe = verified.usage()
        val remove = safe.devices.filter { it.id == bob.id }
        assertTrue(verified.snapshot().preview(alice, safe, remove).lostRoots.isEmpty())
        assertEquals(verified, verified.forget(safe, remove).pin(listOf(bob)))
        rejects("TRUST_CHANGED") { verified.forget(usage, pair) }
    }

    @Test fun emptyDuplicateSubstitutionConflictOrStaleSelectionIsRejected() {
        val usage = book.usage()
        val row = usage.devices.first()
        for (bad in listOf(emptyList(), listOf(row, row), listOf(row.copy(fingerprint = alice.fingerprint)),
            listOf(row.copy(account = alice.account)), listOf(row.copy(id = alice.id)))) {
            rejects("TRUST_CHANGED") { book.snapshot().preview(alice, usage, bad) }
        }
        val selection = listOf(row)
        rejects("TRUST_CHANGED") { book.snapshot().preview(alice, usage.copy(version = 6), selection) }
        rejects("TRUST_CHANGED") { book.forget(book.usage(busy = setOf(row.id)), selection) }
        rejects("TRUST_CHANGED") { book.forget(book.usage(directory().quarantine(bob.account, bob.id)), selection) }
        rejects("TRUST_CHANGED") { book.forget(book.usage(directory().restrict(setOf(bob.account), emptySet())), selection) }
    }

    @Test fun aComparisonConflictReloadsOnceAndNeverRetriesDeletion() = runTest {
        val key = ByteArray(32) { 23 }
        fun row(version: Long, book: TrustBook) =
            TrustSnapshot(version - 1).seal(fixture, alice, key, book) + ("version" to version)
        for (changedBeforeRead in listOf(false, true)) {
            val calls = mutableListOf<String>()
            val verified = book.verified(bob, "Concurrent", "android")
            val latest = row(version + 1, verified)
            val api = TestGateway { path, _, _ ->
                calls += path
                when (path) {
                    "/sync/get" -> Reply(200, if (changedBeforeRead || calls.size > 1) latest else row(version, book))
                    "/sync/put" -> Reply(409, "CONFLICT")
                    else -> error(path)
                }
            }
            var published: TrustSnapshot? = null
            val sync = TrustSync(api, alice, key, Pins(MemoryRecords())) { fail() }
            val usage = book.usage()
            rejects("TRUST_CHANGED") {
                sync.change({}, { published = it }, expectedVersion = version) { it.forget(usage, usage.devices) }
            }
            assertEquals(verified, published?.book)
            assertEquals(if (changedBeforeRead) listOf("/sync/get") else listOf("/sync/get", "/sync/put", "/sync/get"), calls)
        }
    }
}
