package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentResumeTest {
    private val roster = formalRoom(listOf(4 to bob, 6 to alice, 24 to carol), owner = 6)
    @get:Rule val tmp = TemporaryFolder()

    /** All requests end at this in-process interceptor. The bytes and lease use real per-record authentication. */
    private class FileGateway(val info: AttachmentInfo, val bytes: ByteArray) : Gateway by TestGateway(), Closeable {
        val requests = CopyOnWriteArrayList<Request>()
        var tickets = 0
        @Volatile var permitted = true
        @Volatile var audience = info.audience
        var state = FileState.completed
        var firstError: Pair<Int, String>? = null
        var retryAfter: String? = null
        var damage = false
        var otherFiles = emptyList<AttachmentInfo>()
        var listed = true
        var hold: CompletableDeferred<Unit>? = null
        var receipts = 0
        var onReceipt: suspend () -> Unit = {}
        private val transfer = hexId(7)
        private val expires = 253402300799L

        private fun report(file: AttachmentInfo) = fields(
            "room_id" to file.room, "id" to file.id, "transfer_id" to transfer,
            "ciphertext_sha384" to file.digest, "ciphertext_size" to file.ciphertextSize,
            "updated_at" to 2L, "completed_at" to 1L, "uploaded_chunks" to 1L, "revision" to 3L,
            "expires_at" to expires, "state" to state.name)

        override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
            awaitCancellation()

        override suspend fun post(path: String, body: Fields): Any {
            if (path == "/files/catalog") {
                val visible = if (listed) otherFiles + info else otherFiles
                return fields("revision" to if (listed) 1L else 2L, "files" to visible.map(::report))
            }
            if (path == "/files/state" && otherFiles.any { it.id == body.text("id") }) awaitCancellation()
            assertEquals(info.id, body.text("id"))
            return when (path) {
                "/files/state" -> {
                    hold?.await()
                    fields("chunk_sha384" to listOf(sha384(bytes).hex()), "file" to report(info))
                }
                "/files/received" -> { receipts++; onReceipt(); report(info) }
                "/files/ticket" -> {
                    assertEquals("GET", body.text("method"))
                    tickets++
                    fields("transfer_id" to transfer, "expires_at" to expires,
                        "token" to ByteArray(48) { tickets.toByte() }.url64())
                }
                else -> error("Unexpected control operation")
            }
        }

        override val outer = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val builder = Response.Builder().request(request).protocol(Protocol.HTTP_2).message("")
            val failure = firstError
            if (requests.size == 1 && failure != null) {
                retryAfter?.let { builder.header("Retry-After", it) }
                builder.code(failure.first).body(failure.second.toResponseBody()).build()
            } else {
                val range = checkNotNull(request.header("Range")).removePrefix("bytes=")
                val start = range.substringBefore('-').toInt()
                val end = range.substringAfter('-').toInt()
                val part = bytes.copyOfRange(start, end + 1)
                if (damage) part[0] = part[0].inc()
                builder.code(206).header("Content-Range", "bytes $range/${bytes.size}")
                    .header("Content-Length", part.size.toString()).header("Content-Type", "application/octet-stream")
                    .body(part.toResponseBody()).build()
            }
        }.build()

        override fun close() {
            outer.dispatcher.executorService.shutdown()
            outer.connectionPool.evictAll()
        }
    }

    private fun download(test: suspend (FileGateway, AttachmentLease, AttachmentTransport) -> Unit) = runBlocking {
        val plain = ByteArray(110_000) { it.toByte() }
        val draft = AttachmentInfo(roster.audience, hexId(3, 16),
            "room_A", hexId(4), "document", "application/octet-stream", plain.size.toLong(), hexId(5, 48), false)
        AttachmentLease(tmp.newFolder()).use { lease ->
            AttachmentDescriptor(draft, randomBytes(), null).use { lease.register(it, incoming = false) }
            val file = AttachmentCrypto.encrypt(draft, lease, plain.inputStream()) {}
            val path = lease.file(file.id)
            val bytes = path.readBytes()
            check(path.delete())
            FileGateway(file, bytes).use { gateway ->
                test(gateway, lease, AttachmentTransport(gateway, Admission(file.room, hexId(6))))
            }
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) delay(5)
    }

    private fun waitingRow(test: suspend CoroutineScope.(RoomAttachments, FileGateway, () -> FilePanel) -> Unit) =
        download { api, source, _ ->
            coroutineScope {
                val cache = AttachmentCache(tmp.newFolder())
                val session = object : AttachmentSession {
                    override val api = api
                    override val place = Admission(api.info.room, hexId(6))
                    override val stopped = false
                    override val permitted get() = api.permitted
                    override val hasPeers = true
                    override val audience get() = api.audience
                    override val active = hexId(9)
                    override suspend fun announce(audience: RoomAudience, packet: ByteArray) = error("Unexpected upload")
                }
                var panel = FilePanel()
                val failures = mutableListOf<String>()
                val queue = RoomAttachments(cache, session, this, roster.chat(),
                    { AttachmentPolicy.Normal }, { panel = it }, { failures += it },
                    coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
                try {
                    // Hold the automatic slot. Another completed file remains eligible for manual open or save.
                    api.otherFiles = listOf(api.info.copy(id = hexId(8, 16)), api.info.copy(id = hexId(9, 16)))
                    for (other in api.otherFiles)
                        AttachmentDescriptor(other, randomBytes(), null).use { assertTrue(queue.receive(it)) }
                    source.descriptor(api.info).use { assertTrue(queue.receive(it)) }
                    queue.update(false)
                    waitUntil { panel.items[api.otherFiles.first().id]?.phase == TransferPhase.Downloading &&
                        panel.items[api.info.id]?.remote == FileState.completed }
                    assertEquals(TransferPhase.Waiting, panel.items[api.info.id]?.phase)
                    test(queue, api) { panel }
                    assertTrue(failures.isEmpty())
                } finally {
                    queue.close()
                    cache.clearIdle()
                }
            }
        }

    @Test fun downloadCanQueueAcrossARekeyButNoRequestStartsWithoutAPermit() = waitingRow { queue, api, panel ->
        api.permitted = false
        val pending = async { queue.ensureDownloaded(api.info) }
        waitUntil { panel().items[api.info.id]?.phase == TransferPhase.Downloading }
        delay(150)
        assertFalse(pending.isCompleted)
        assertEquals(0, api.tickets)
        assertTrue(api.requests.isEmpty())
        api.permitted = true
        assertTrue(withTimeout(5000) { pending.await() })
        assertTrue(panel().items.getValue(api.info.id).cached)
        assertEquals(1, api.requests.size)
    }

    @Test fun anAudienceChangeDuringTheWaitCannotLaunchADeferredViewerOrPicker() = waitingRow { queue, api, panel ->
        api.permitted = false
        val pending = async { queue.ensureDownloaded(api.info) }
        waitUntil { panel().items[api.info.id]?.phase == TransferPhase.Downloading }
        api.audience = api.audience.copy(roster = hexId(17, 48))
        api.permitted = true
        assertFalse(withTimeout(5000) { pending.await() })
        assertTrue(panel().items.getValue(api.info.id).cached)
        assertTrue(queue.ensureDownloaded(api.info))
    }

    @Test fun losingDeliveryEligibilityStopsTheReceiptButKeepsTheVerifiedCopy() = waitingRow { queue, api, panel ->
        val info = api.info
        fun row() = panel().items.getValue(info.id)
        val cancelled = CompletableDeferred<Unit>()
        api.onReceipt = {
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        assertTrue(queue.ensureDownloaded(info))
        waitUntil { api.receipts == 1 && row().pendingReceipt }
        api.listed = false
        // A new descriptor requests a fresh catalog without waiting for the periodic refresh.
        val next = info.copy(id = hexId(10, 16))
        api.otherFiles += next
        AttachmentDescriptor(next, randomBytes(), null).use { assertTrue(queue.receive(it)) }
        withTimeout(5000) { cancelled.await() }
        assertFalse(row().pendingReceipt)
        assertNull(row().error)
        assertEquals(TransferPhase.Available, row().phase)
        assertEquals(FileState.expired, row().remote)
        assertTrue(queue.ensureDownloaded(info))
        rejects("ATTACHMENT_BUSY") { queue.retry(info.id) }
        assertEquals(1, api.receipts)
        queue.read(info) { lease -> check(lease.file(info.id).delete()) }
        assertFalse(queue.ensureDownloaded(info))
        assertEquals(TransferPhase.Expired, row().phase)
        assertEquals(1, api.requests.size)
    }

    @Test fun onlyTheLatestSuccessfulExportAcknowledgesASavedCopy() = waitingRow { queue, api, panel ->
        val info = api.info
        fun saved() = panel().items.getValue(info.id).saved
        rejects("ATTACHMENT_CLEARED") { queue.beginExport(info, "not-downloaded") }
        assertTrue(queue.ensureDownloaded(info))
        queue.beginExport(info, "first")
        assertTrue(queue.finishExport(info, "first", succeeded = true))
        assertTrue(saved())
        queue.clearSavedCopyNotice(info.copy(name = "stale"))
        assertTrue(saved())
        queue.clearSavedCopyNotice(info)
        assertFalse(saved())
        queue.beginExport(info, "cancelled")
        assertFalse(saved())
        assertFalse(queue.finishExport(info, "cancelled", succeeded = false))
        assertFalse(queue.finishExport(info, "cancelled", succeeded = true))
        queue.beginExport(info, "failed")
        assertFalse(queue.finishExport(info, "first", succeeded = true))
        assertFalse(queue.finishExport(info, "failed", succeeded = false))
        queue.pause(api.otherFiles.last().id) // Refresh the panel from the queue.
        assertFalse(saved())
        queue.beginExport(info, "retry")
        assertFalse(queue.finishExport(info.copy(name = "stale"), "retry", succeeded = true))
        assertTrue(queue.finishExport(info, "retry", succeeded = true))
        assertTrue(saved())
        queue.beginExport(info, "retired")
        queue.close()
        assertFalse(queue.finishExport(info, "retired", succeeded = true))
        assertFalse(saved())
    }

    @Test fun cancellingAViewerStopsOnlyItsReaderAndLeavesTheVerifiedFileOpenable() =
        waitingRow { queue, api, _ ->
            assertTrue(queue.ensureDownloaded(api.info))
            val entered = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val viewer = launch {
                queue.read<Unit>(api.info) {
                    entered.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }
            }
            withTimeout(5000) {
                entered.await()
                viewer.cancelAndJoin()
                stopped.await()
            }
            assertTrue(queue.ensureDownloaded(api.info))
            queue.read(api.info) { lease -> assertTrue(lease.contains(api.info.id)) }
            assertEquals(1, api.requests.size)
        }

    @Test fun openClaimsTheManualSlotDeduplicatesTapsAndRecoversAnEvictedCopyWithoutASecondReceipt() =
        waitingRow { queue, api, panel ->
            val hold = CompletableDeferred<Unit>()
            api.hold = hold
            val pending = async { queue.ensureDownloaded(api.info) }
            waitUntil { panel().items[api.info.id]?.phase == TransferPhase.Downloading }
            assertFalse(queue.ensureDownloaded(api.info))
            rejects("ATTACHMENT_BUSY") { queue.ensureDownloaded(api.otherFiles.last()) }
            hold.complete(Unit)
            assertTrue(pending.await())
            waitUntil { panel().items[api.info.id]?.pendingReceipt == false }
            assertEquals(1, api.receipts)
            assertEquals(1, api.requests.size)
            queue.read(api.info) { check(it.file(api.info.id).delete()) }
            assertTrue(queue.ensureDownloaded(api.info))
            assertEquals(2, api.requests.size)
            assertEquals(1, api.receipts)
            assertEquals(TransferPhase.Available, panel().items[api.info.id]?.phase)
            assertTrue(panel().items[api.info.id]?.cached == true)
        }

    @Test fun pausingOrLeavingRevokesDeferredOpenEvenIfTheFileLaterFinishes() = waitingRow { queue, api, panel ->
        api.hold = CompletableDeferred()
        val pending = async { queue.ensureDownloaded(api.info) }
        waitUntil { panel().items[api.info.id]?.phase == TransferPhase.Downloading }
        queue.pause(api.info.id)
        assertFalse(pending.await())
        assertFalse(queue.ensureDownloaded(api.info))
        assertEquals(TransferPhase.Paused, panel().items[api.info.id]?.phase)
        queue.retry(api.info.id)
        val joined = async(start = CoroutineStart.UNDISPATCHED) { queue.ensureDownloaded(api.info) }
        assertFalse(joined.isCompleted)
        queue.close()
        assertFalse(joined.await())
        assertFalse(queue.ensureDownloaded(api.info))
        assertEquals(0, api.receipts)
    }

    @Test fun dismissedPreviewDoesNotLeaveAnOpenIntentOrCancelTheRoomDownload() = waitingRow { queue, api, panel ->
        val hold = CompletableDeferred<Unit>()
        api.hold = hold
        val pending = async { queue.ensureDownloaded(api.info) }
        waitUntil { panel().items[api.info.id]?.phase == TransferPhase.Downloading }
        pending.cancelAndJoin()
        hold.complete(Unit)
        waitUntil { panel().items[api.info.id]?.cached == true }
        assertFalse(queue.ensureDownloaded(api.info.copy(name = "stale")))
        assertTrue(queue.ensureDownloaded(api.info))
        assertEquals(1, api.requests.size)
    }

    @Test fun failedOpenNeedsExplicitRetryAndDoesNotReopenThePickerOnSuccess() = waitingRow { queue, api, panel ->
        api.firstError = 429 to ""
        api.retryAfter = "60"
        assertFalse(queue.ensureDownloaded(api.info))
        val failed = panel().items.getValue(api.info.id)
        assertEquals(TransferPhase.Retryable, failed.phase)
        assertNotNull(failed.retryAtMillis)
        assertFalse(queue.ensureDownloaded(api.info))
        queue.retry(api.info.id)
        waitUntil { panel().items[api.info.id]?.cached == true }
        assertNull(panel().items.getValue(api.info.id).retryAtMillis)
        assertTrue(queue.ensureDownloaded(api.info))
        assertEquals(2, api.requests.size)
    }

    @Test fun resumedUploadVerifiesTheCommittedPrefixAndSendsOnlyTheOriginalCiphertextTail() = runBlocking {
        val plain = ByteArray(NETWORK_CHUNK + 31) { it.toByte() }
        val sender = formalRoom()
        val draft = AttachmentInfo(sender.audience, hexId(3, 16), sender.place.room, sender.place.entry,
            "tail.bin", "application/octet-stream", plain.size.toLong(), hexId(5, 48), false)
        AttachmentLease(tmp.newFolder()).use { lease ->
            AttachmentDescriptor(draft, randomBytes(), null).use { lease.register(it, incoming = false) }
            val file = AttachmentCrypto.encrypt(draft, lease, plain.inputStream()) {}
            val sealed = lease.file(file.id).readBytes()
            val transfer = hexId(88)
            val expires = 253402300799L
            var prefix = hexId(81, 48)
            val calls = mutableListOf<String>()
            val puts = CopyOnWriteArrayList<ByteArray>()
            fun report(complete: Boolean) = fields(
                "room_id" to file.room, "id" to file.id, "transfer_id" to transfer,
                "ciphertext_sha384" to file.digest, "ciphertext_size" to file.ciphertextSize,
                "updated_at" to 2L, "completed_at" to if (complete) 2L else 0L,
                "uploaded_chunks" to if (complete) 2L else 1L, "revision" to if (complete) 4L else 3L,
                "expires_at" to expires, "state" to if (complete) "completed" else "paused")
            val gateway = object : Gateway by TestGateway() {
                override val outer = OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    check(request.method == "PUT" && request.url.encodedPath == "/v6/transfers/$transfer/chunks/1")
                    val buffer = okio.Buffer()
                    checkNotNull(request.body).writeTo(buffer)
                    puts.add(buffer.readByteArray())
                    Response.Builder().request(request).protocol(Protocol.HTTP_2).code(204)
                        .message("").body(byteArrayOf().toResponseBody()).build()
                }.build()
                override suspend fun post(path: String, body: Fields): Any {
                    check(body.text("entry_id") == sender.place.entry && body.text("id") == file.id)
                    calls += path
                    return when (path) {
                        "/files/state" -> fields("file" to report(false), "chunk_sha384" to listOf(prefix))
                        "/files/ticket" -> {
                            check(body["index"] == 1 && body.text("method") == "PUT")
                            fields("transfer_id" to transfer, "expires_at" to expires, "token" to ByteArray(48).url64())
                        }
                        "/files/complete" -> report(true)
                        else -> error("Unexpected operation $path")
                    }
                }
            }
            try {
                val transport = AttachmentTransport(gateway, sender.place)
                rejects("ATTACHMENT_INTEGRITY") { transport.upload(file, lease, {}) {} }
                assertTrue(puts.isEmpty())
                prefix = sha384(sealed.copyOf(NETWORK_CHUNK)).hex()
                val done = transport.upload(file, lease, {}) {}
                assertEquals(FileState.completed, done.state)
                assertEquals(listOf("/files/state", "/files/state", "/files/ticket", "/files/complete"), calls)
                assertArrayEquals(sealed.copyOfRange(NETWORK_CHUNK, sealed.size), puts.single())
                val reentry = Admission(file.room, hexId(22))
                rejects { AttachmentTransport(gateway, reentry).upload(file, lease, {}) {} }
                assertEquals(1, puts.size)
            } finally {
                gateway.outer.dispatcher.executorService.shutdown()
                gateway.outer.connectionPool.evictAll()
            }
        }
    }

    @Test fun corruptAlignedTailIsReplacedOnceAndCannotBecomeAnExportableFile() = download { api, lease, transport ->
        val path = lease.file(api.info.id)
        val partial = lease.file(api.info.id, partial = true)
        partial.writeBytes(api.bytes.copyOf(65536 + 92).also { it[13] = it[13].inc() })
        val progress = mutableListOf<Float>()
        transport.download(api.info, lease, {}) { progress += it }
        assertEquals(2, api.tickets)
        assertEquals(listOf("bytes=65536-110015", "bytes=0-110015"), api.requests.map { it.header("Range") })
        assertArrayEquals(api.bytes, path.readBytes())
        assertEquals(1f, progress.last())
        assertFalse(partial.exists())
    }

    @Test fun freshCorruptionNeverReachesTheDestination() = download { api, lease, transport ->
        api.damage = true
        rejects("ATTACHMENT_INTEGRITY") { transport.download(api.info, lease, {}) {} }
        assertEquals(1, api.requests.size)
        assertFalse(lease.file(api.info.id).exists())
        assertEquals(0L, lease.file(api.info.id, partial = true).length())
        // Even if the reported network-chunk hash matches, the sealed records must authenticate.
        api.damage = false
        api.bytes[15] = api.bytes[15].inc()
        rejects("ATTACHMENT_INTEGRITY") { transport.download(api.info, lease, {}) {} }
        assertFalse(lease.file(api.info.id).exists())
        assertFalse(lease.file(api.info.id, partial = true).exists())
    }

    @Test fun linkedPartialCannotTruncateAnUnrelatedFile() = download { api, lease, transport ->
        val unrelated = tmp.newFile().apply { writeText("keep") }
        val part = lease.file(api.info.id, partial = true)
        Files.createSymbolicLink(part.toPath(), unrelated.toPath())
        try {
            rejects("ATTACHMENT_CACHE_FAILED") { transport.download(api.info, lease, {}) {} }
            assertEquals("keep", unrelated.readText())
            assertEquals(0, api.tickets)
        } finally { Files.deleteIfExists(part.toPath()) }
    }

    @Test fun aRevokedMediaPermitStopsAnInFlightRangeBeforeDiskWrite() = download { api, lease, transport ->
        rejects("GROUP_LEASE_LOST") {
            transport.download(api.info, lease, { verify(api.requests.isEmpty(), "GROUP_LEASE_LOST") }) {}
        }
        assertEquals(1, api.requests.size)
        assertFalse(lease.file(api.info.id).exists())
        assertEquals(0L, lease.file(api.info.id, partial = true).length())
    }

    @Test fun transientErrorsConsumeAnotherTicketForTheSameRange() = download { api, lease, transport ->
        api.firstError = 503 to "retry"
        transport.download(api.info, lease, {}) {}
        assertEquals(2, api.requests.size)
        assertEquals(2, api.tickets)
        assertEquals(1, api.requests.map { it.header("Range") }.distinct().size)
        assertEquals(2, api.requests.map { it.header("Authorization") }.distinct().size)
        assertArrayEquals(api.bytes, lease.file(api.info.id).readBytes())
    }

    @Test fun maintenanceAndLongBackoffReturnImmediatelyWithoutAutomaticReplay() {
        for ((status, body, expected) in listOf(Triple(503, "MAINTENANCE\n", "MAINTENANCE"),
            Triple(429, "", "ATTACHMENT_BUSY"), Triple(409, "", "ATTACHMENT_CONFLICT"))) {
            download { api, lease, transport ->
                api.firstError = status to body
                api.retryAfter = "60"
                val failure = runCatching { transport.download(api.info, lease, {}) {} }.exceptionOrNull() as AttachmentHttpFailure
                assertEquals(expected, failure.code)
                assertEquals(status == 429, failure.retryTransfer)
                assertEquals(status != 409, failure.retryAtMillis != null)
                assertEquals(1, api.requests.size)
                assertFalse(lease.file(api.info.id).exists())
            }
        }
    }

    @Test fun expiredOrAlreadyDistributedFilesDoNotAcquireARangeTicket() = download { api, lease, transport ->
        for (state in listOf(FileState.expired, FileState.delivered)) {
            api.state = state
            rejects("ATTACHMENT_EXPIRED") { transport.download(api.info, lease, {}) {} }
        }
        assertEquals(0, api.tickets)
        assertTrue(api.requests.isEmpty())
    }

    @Test fun keepsOnlyVerifiedCompleteChunksAndTruncatesCorruptOrTornPrefixes() {
        val first = ByteArray(NETWORK_CHUNK) { 1 }
        val second = ByteArray(NETWORK_CHUNK) { 2 }
        val tail = ByteArray(37) { 3 }
        val hashes = listOf(first, second, tail).map { sha384(it).toHexString() }
        val file = File.createTempFile("chirp-prefix", ".part")
        try {
            file.writeBytes(first + second.copyOf(100))
            RandomAccessFile(file, "rw").use { handle ->
                assertEquals(AttachmentPrefix(NETWORK_CHUNK.toLong(), 1), verifiedAttachmentPrefix(handle, 2L * NETWORK_CHUNK + 37, hashes) {})
                assertEquals(NETWORK_CHUNK.toLong(), handle.length())
            }
            file.writeBytes(first + second + tail)
            RandomAccessFile(file, "rw").use { handle ->
                handle.seek(NETWORK_CHUNK.toLong()); handle.write(9)
                assertEquals(AttachmentPrefix(NETWORK_CHUNK.toLong(), 1), verifiedAttachmentPrefix(handle, 2L * NETWORK_CHUNK + 37, hashes) {})
            }
            file.writeBytes(first + second + tail)
            RandomAccessFile(file, "rw").use { handle ->
                assertEquals(AttachmentPrefix(2L * NETWORK_CHUNK + 37, 3), verifiedAttachmentPrefix(handle, 2L * NETWORK_CHUNK + 37, hashes) {})
            }
        } finally { file.delete() }
    }
}
