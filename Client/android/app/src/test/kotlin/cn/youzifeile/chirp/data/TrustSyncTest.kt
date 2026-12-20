package cn.youzifeile.chirp.data

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TrustSyncTest {
    private val key = ByteArray(32) { 42 }
    private val seen = TrustBook().pin(listOf(bob))
    private val book = seen.verified(bob, "old", "macos")
    private val friend = Friend(bob, "old", "macos")
    private val added = bob.copy(id = hexId(21), fingerprint = hexId(22, 48))
    private fun row(version: Long, next: TrustBook) =
        TrustSnapshot(version - 1).seal(fixture, alice, key, next) + ("version" to version)

    private inner class Peer(records: Records = MemoryRecords()) {
        var remote = row(1, book)
        var invalid = false
        var published: TrustSnapshot? = null
        var read: () -> Fields = { remote }
        var put: suspend (Fields) -> Fields = { commit(it) }
        val calls = mutableListOf<String>()
        var live = true
        private val api = TestGateway { path, wire, _ ->
            calls += path
            when (path) {
                "/sync/get" -> Reply(200, read())
                "/sync/put" -> Reply(200, put(Cbor.decode(wire).obj()))
                else -> error(path)
            }
        }
        private val sync = TrustSync(api, alice, key, Pins(records)) { invalid = true }
        fun commit(request: Fields): Fields {
            assertEquals(remote.long("version"), request.long("version"))
            val updated = request + ("version" to request.long("version") + 1)
            remote = updated
            return updated
        }
        suspend fun edit(change: (TrustBook) -> TrustBook = { it.rename(friend, "new") }) =
            sync.change({ verify(live, "GROUP_STATE_CHANGED") }, { published = it }, edit = change)
        suspend fun pin() = sync.change({ verify(live, "GROUP_STATE_CHANGED") }, { published = it },
            pinning = true) { it.pin(listOf(added)) }
    }

    @Test fun lostReceiptIsResolvedByExactCiphertextWithoutAnotherPut() = runTest {
        val peer = Peer()
        peer.put = {
            peer.commit(it)
            throw IOException("reply lost")
        }
        assertEquals(2L, peer.edit())
        assertEquals(book.rename(friend, "new"), peer.published?.book)
        assertEquals(listOf("/sync/get", "/sync/put", "/sync/get"), peer.calls)
        assertFalse(peer.invalid)
    }

    @Test fun identicalPlaintextAtTargetVersionDoesNotProveTheLostWrite() = runTest {
        for (version in listOf(2L, 3L)) {
            val peer = Peer()
            peer.put = {
                peer.remote = row(version, book.rename(friend, "new"))
                throw ChirpException("BUSY", 503)
            }
            rejects("TRUST_CHANGED") { peer.edit() }
            assertEquals(version, peer.published?.version)
            assertEquals(1, peer.calls.count { it == "/sync/put" })
        }
    }

    @Test fun lostRequestOrDefinitiveFailureDoesNotGrantTheEdit() = runTest {
        for (status in listOf(403, 503)) {
            val peer = Peer()
            peer.put = { throw ChirpException("DENIED", status) }
            rejects("DENIED") { peer.edit() }
            assertEquals(if (status == 403) 2 else 3, peer.calls.size)
            assertEquals(book, peer.published?.book)
            assertFalse(peer.invalid)
        }
    }

    @Test fun malformedReceiptRollbackAndSameVersionSubstitutionRetireTheGrant() = runTest {
        for (fault in listOf("receipt", "rollback", "equivocation", "damaged")) {
            val peer = Peer()
            peer.put = {
                val prior = peer.remote
                val reply = peer.commit(it)
                when (fault) {
                    "receipt" -> reply + ("sealed" to ByteArray(12))
                    "rollback" -> reply.also { peer.remote = prior }
                    "equivocation" -> reply.also { peer.remote = row(2, book) }
                    else -> reply.also {
                        peer.remote = row(3, book)
                        peer.remote.bin("sealed")[0]++
                    }
                }
            }
            rejects(if (fault in setOf("receipt", "damaged")) "TRUST_SYNC_INVALID" else "AUTHORIZATION_STALE") { peer.edit() }
            assertTrue(fault, peer.invalid)
            assertEquals(book, peer.published?.book)
            assertEquals(1, peer.calls.count { it == "/sync/put" })
        }
    }

    @Test fun evenASuccessfulReceiptRequiresReadbackBeforeReportingSuccess() = runTest {
        for (lost in listOf(false, true)) {
            val peer = Peer()
            peer.put = {
                val receipt = peer.commit(it)
                peer.read = { throw ChirpException("BUSY", 503) }
                if (lost) throw IOException("lost")
                receipt
            }
            rejects("BUSY") { peer.edit() }
            assertEquals(book, peer.published?.book)
            assertEquals(listOf("/sync/get", "/sync/put", "/sync/get"), peer.calls)
        }
    }

    @Test fun disappearingOrDamagedLocalFloorCannotTurnAReadIntoAnEmptyStore() = runTest {
        for (missing in listOf(false, true)) {
            val records = MemoryRecords()
            val peer = Peer(records)
            assertEquals(1L, peer.edit { it })
            val key = records.values.keys.single()
            records.set(key, if (missing) null else Cbor.encode(listOf(1L, ByteArray(48))))
            peer.remote = fields("version" to 0L, "sealed" to null)
            rejects("AUTHORIZATION_STALE") { peer.edit() }
            assertTrue(peer.invalid)
            assertFalse(peer.calls.contains("/sync/put"))
        }
    }

    @Test fun concurrentAccountRenameWinsAndUnrelatedPinMergesWithoutDowngrading() = runTest {
        val renamed = book.rename(friend, "concurrent")
        val peer = Peer()
        peer.put = {
            peer.remote = row(2, renamed)
            throw ChirpException("CONFLICT", 409)
        }
        rejects("TRUST_CHANGED") { peer.edit() }
        assertEquals(renamed, peer.published?.book)
        assertEquals(2L, peer.published?.version)
        assertEquals(1, peer.calls.count { it == "/sync/put" })

        val retry = Peer()
        retry.put = {
            retry.remote = row(2, renamed)
            retry.put = { request -> retry.commit(request) }
            throw ChirpException("CONFLICT", 409)
        }
        assertEquals(3L, retry.edit { it.pin(listOf(bob, added)) })
        assertEquals(renamed.pin(listOf(added)), retry.published?.book)
        assertEquals(2, retry.calls.count { it == "/sync/put" })
        assertEquals(3L, retry.edit { it.pin(listOf(added)) })
        assertEquals(2, retry.calls.count { it == "/sync/put" })
    }

    @Test fun concurrentVerificationWinsOverFirstPinEvenIfTheEditBecomesANoOp() = runTest {
        val peer = Peer()
        peer.remote = fields("version" to 0L, "sealed" to null)
        peer.put = {
            peer.remote = row(1, book)
            throw ChirpException("CONFLICT", 409)
        }
        assertEquals(1L, peer.edit { it.pin(listOf(bob)) })
        assertEquals(book, peer.published?.book)
        assertEquals(listOf("/sync/get", "/sync/put", "/sync/get"), peer.calls)
    }

    @Test fun repeatedCasConflictsAreBoundedAndEndWithARead() = runTest {
        val peer = Peer()
        peer.put = { throw ChirpException("CONFLICT", 409) }
        rejects("TRUST_CHANGED") { peer.edit() }
        assertEquals(3, peer.calls.count { it == "/sync/put" })
        assertEquals(4, peer.calls.count { it == "/sync/get" })
        assertEquals("/sync/get", peer.calls.last())
        assertFalse(peer.invalid)
    }

    @Test fun persistenceFailureCannotAdvancePublicationOrRetryTheWrite() = runTest {
        for (failAt in 1..2) {
            val records = MemoryRecords()
            var writes = 0
            val peer = Peer(object : Records by records {
                override suspend fun set(key: String, value: ByteArray?) {
                    if (++writes == failAt) invalid("VAULT_UNAVAILABLE")
                    records.set(key, value)
                }
            })
            rejects("VAULT_UNAVAILABLE") { peer.edit() }
            assertTrue(peer.invalid)
            assertEquals(failAt - 1, peer.calls.count { it == "/sync/put" })
            assertEquals(if (failAt == 1) null else book, peer.published?.book)
        }
    }

    @Test fun pinFailureKeepsTheOriginalGrantButCannotForgetAnAuthenticatedReceipt() = runTest {
        for (mode in listOf("retry", "rollback", "substitute")) {
            val records = MemoryRecords()
            var writes = 0
            val peer = Peer(object : Records by records {
                override suspend fun set(key: String, value: ByteArray?) {
                    if (++writes == 2) invalid("VAULT_UNAVAILABLE")
                    records.set(key, value)
                }
            })
            val original = peer.remote
            rejects("VAULT_UNAVAILABLE") { peer.pin() }
            assertFalse(peer.invalid)
            assertEquals(book, peer.published?.book)
            assertEquals(2, peer.remote.long("version"))
            if (mode == "retry") {
                assertEquals(2L, peer.pin())
                assertEquals(book.pin(listOf(added)), peer.published?.book)
            } else {
                peer.remote = if (mode == "rollback") original else row(2, book)
                rejects("AUTHORIZATION_STALE") { peer.pin() }
                assertTrue(peer.invalid)
            }
            assertEquals(1, peer.calls.count { it == "/sync/put" })
        }
    }

    @Test fun cancellationAfterSubmissionSettlesTheWriteButNeverSignalsCandidateSuccess() = runTest {
        val peer = Peer()
        val sent = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        peer.put = {
            peer.commit(it)
            sent.complete(Unit)
            finish.await()
            throw IOException("lost")
        }
        var ready = false
        val job = launch { peer.edit(); ready = true }
        sent.await()
        job.cancel()
        finish.complete(Unit)
        job.join()
        assertFalse(ready)
        assertEquals(2L, peer.published?.version)
        assertEquals("/sync/get", peer.calls.last())
    }

    @Test fun staleCandidateAndFullVersionAreCheckedEvenOnIdempotentAttempts() = runTest {
        val peer = Peer()
        peer.put = { peer.live = false; peer.commit(it) }
        rejects("GROUP_STATE_CHANGED") { peer.edit() }
        assertEquals(2L, peer.published?.version)
        rejects("GROUP_STATE_CHANGED") { peer.edit { it } }
        val full = Peer()
        full.remote = row(Long.MAX_VALUE, book)
        assertEquals(Long.MAX_VALUE, full.edit { it })
        rejects("TRUST_STORE_FULL") { full.edit() }
        assertFalse(full.calls.contains("/sync/put"))
    }
}
