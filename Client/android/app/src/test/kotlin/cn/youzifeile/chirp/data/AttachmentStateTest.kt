package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentStateTest {
    @get:Rule val tmp = TemporaryFolder()
    private val roster = formalRoom()
    private val info = AttachmentInfo(roster.audience,
        hexId(3, 16), "room_A", hexId(4), "sample", "text/plain", 60, hexId(5, 48), false)
    private val done = RemoteFile(info.id, info.room, hexId(8), info.ciphertextSize, info.digest, 1,
        FileState.delivered, 4, 6, 5, 253402300799, emptyList(), DeliveryCount(0, 1, 0))
    private val active = done.copy(revision = 3, state = FileState.completed, delivery = DeliveryCount(1, 0, 0))

    private fun response(code: Int, text: String) = Response.Builder()
        .request(Request.Builder().url(fixture.origin).build()).protocol(Protocol.HTTP_2)
        .message("").code(code).body(text.toResponseBody())

    @Test fun chunkErrorsRetainOnlyExpectedCodesAndDistinguishTerminalStates() {
        fun error(status: Int, text: String) = response(status, text).build().use { it.attachmentFailure() }
        val maintenance = error(503, "MAINTENANCE\n")
        assertEquals("MAINTENANCE", maintenance.code)
        assertFalse(maintenance.retryTransfer)
        assertTrue(error(503, "backend unavailable").retryTransfer)
        assertEquals("ATTACHMENT_CANCELLED", error(410, """{"error":{"code":"ATTACHMENT_CANCELLED"}}""").code)
        assertEquals("ATTACHMENT_EXPIRED", error(410, """{"error":{"code":"ATTACHMENT_EXPIRED"}}""").code)
        assertEquals("ATTACHMENT_UNAVAILABLE", error(410, "arbitrary text").code)
        assertEquals("ATTACHMENT_PENDING", error(409, """{"error":{"code":"ATTACHMENT_PENDING"}}""").code)
        assertEquals("ATTACHMENT_CONFLICT", error(409, """{"error":{"code":"ATTACHMENT_CANCELLED"}}""").code)
        assertEquals("ATTACHMENT_INVALID", error(416, "").code)
        assertEquals("ATTACHMENT_INVALID", error(410, "A".repeat(4097)).code)
        assertEquals("UPLOAD_TIMEOUT", error(408, "UPLOAD_TIMEOUT\n").code)
        assertFalse(error(413, "").retryTransfer)
    }

    @Test fun retryAfterUsesServerDelayAndTheSameMonotonicDeadlineForAllAttempts() {
        val now = Instant.parse("2026-01-01T00:00:00.350Z").toEpochMilli()
        fun error(status: Int, header: String) = response(status, "")
            .header("Retry-After", header).build().use { it.attachmentFailure(now) }
        val busy = error(429, "7")
        assertEquals(now + 7000, busy.retryAtMillis)
        assertEquals(7100L, busy.chunkRetryDelay(0, 30_000, 100))
        assertNull(busy.chunkRetryDelay(1, 7100, 100))
        assertNull(busy.chunkRetryDelay(3, 30_000, 0))
        val unavailable = error(503, "Thu, 01 Jan 2026 00:00:04 GMT")
        assertEquals(now + 3650, unavailable.retryAtMillis)
        assertEquals(3650L, unavailable.chunkRetryDelay(2, 30_000, 0))
        assertNull(error(503, "Thu, 01 Jan 2026 00:00:00 GMT").retryAtMillis)
        assertNull(error(403, "7").retryAtMillis)
        for (bad in listOf("-1", "0", "+1", "1.5", Long.MAX_VALUE.toString(), "1".repeat(1024)))
            assertNull(error(429, bad).retryAtMillis)
        assertEquals(1000L, error(429, "invalid").chunkRetryDelay(0, 30_000, 0))
        assertEquals(250L, error(502, "invalid").chunkRetryDelay(0, 30_000, 0))
        assertNull(error(429, "60").chunkRetryDelay(0, 30_000, 0))
    }

    @Test fun fileRangesRejectDuplicateMismatchedAndTruncatedMetadata() {
        fun range(body: String = "abc", status: Int = 206) = response(status, body)
            .header("Content-Length", "3").header("Content-Type", "application/octet-stream")
            .header("Content-Range", "bytes 4-6/8")
        fun read(builder: Response.Builder) = builder.build().use { it.attachmentRange(4, 3, 8) }
        assertArrayEquals("abc".utf8(), read(range()))
        rejects("ATTACHMENT_INTEGRITY") { read(range(status = 200)) }
        rejects("ATTACHMENT_INTEGRITY") { read(range("ab")) }
        rejects("ATTACHMENT_INTEGRITY") { read(range("abcd")) }
        rejects("ATTACHMENT_INTEGRITY") { read(range().addHeader("Content-Type", "application/octet-stream")) }
        rejects("ATTACHMENT_INTEGRITY") { read(range().addHeader("Content-Length", "3")) }
        rejects("ATTACHMENT_INTEGRITY") { read(range().header("Content-Range", "bytes 0-2/8")) }
        rejects("ATTACHMENT_INTEGRITY") { read(range().header("Content-Encoding", "gzip")) }
    }

    @Test fun aSenderWithAnEvictedCompletedCopyMustDownloadInsteadOfRepublishingIt() {
        val row = TransferState(info, roster.message(info.sender), TransferPhase.Retryable)
        assertTrue(row.isUpload)
        assertTrue(row.copy(remote = FileState.paused).isUpload)
        assertFalse(row.copy(remote = FileState.completed).isUpload)
        assertFalse(row.copy(remote = FileState.expired).isUpload)
        assertFalse(row.copy(remote = FileState.delivered).isUpload)
        assertFalse(row.copy(scope = formalRoom(owner = 18).message(info.sender)).isUpload)
    }

    @Test fun slowListsCannotRetireNewFilesOrRestoreHiddenCounts() {
        val reports = FileReports(info, 1)
        val early = reports.begin()
        assertTrue(reports.accept(active))
        assertFalse(reports.hide(early))
        val known = reports.begin()
        assertTrue(reports.accept(done, reports.begin()))
        assertFalse(reports.hide(known))
        assertEquals(done.delivery, reports.delivery)
        val stale = reports.begin()
        assertTrue(reports.hide(reports.begin()))
        assertFalse(reports.accept(done, stale))
        assertNull(reports.delivery)
        assertNull(reports.expires)
        assertTrue(reports.accept(done, reports.begin()))
        assertEquals(done.delivery, reports.delivery)
        reports.hide()
        assertNull(reports.delivery)
    }

    @Test fun firstCatalogCanRetireOnlyAnAlreadyReceivedDescriptorAndOnlyWhileCurrent() {
        val sender = FileReports(info, 1)
        assertFalse(sender.hide(sender.begin()))
        val incoming = FileReports(info, null)
        val delayed = incoming.begin()
        incoming.hide() // The events stream disconnected while the catalog was in flight.
        assertFalse(incoming.hide(delayed))
        val missing = incoming.begin()
        assertTrue(incoming.accept(active.copy(delivery = null)))
        assertFalse(incoming.hide(missing))
        assertEquals(active.expires, incoming.expires)

        val skipped = FileReports(info, null)
        val stale = skipped.begin()
        assertTrue(skipped.hide(skipped.begin()))
        assertFalse(skipped.accept(active, stale))
    }

    @Test fun readsAndWritesHaveDifferentSummarySemantics() {
        val reports = FileReports(info, 1)
        assertTrue(reports.accept(active, reports.begin()))
        assertEquals(active.delivery, reports.delivery)
        assertTrue(reports.accept(active.copy(delivery = null)))
        assertEquals(active.delivery, reports.delivery)
        assertTrue(reports.accept(done.copy(delivery = null)))
        assertNull(reports.delivery)
        assertTrue(reports.accept(done, reports.begin()))
        rejects("ATTACHMENT_INVALID") { reports.accept(done.copy(delivery = null), reports.begin()) }
        rejects("ATTACHMENT_INVALID") { reports.accept(done.copy(delivery = DeliveryCount(0, 2, 0)), reports.begin()) }
        assertEquals(done.delivery, reports.delivery)
        val received = FileReports(info, null)
        rejects("ATTACHMENT_INVALID") { received.accept(done, received.begin()) }
        assertTrue(received.accept(done.copy(delivery = null), received.begin()))
        assertNull(received.delivery)
    }

    @Test fun deliveryCannotRegressOrBeReassignedToAnotherTransfer() {
        val reports = FileReports(info, 1)
        reports.accept(active, reports.begin())
        assertFalse(reports.accept(active.copy(revision = 5, state = FileState.paused)))
        rejects("ATTACHMENT_INVALID") { reports.accept(done.copy(transfer = hexId(6))) }
        rejects("ATTACHMENT_INVALID") { reports.accept(done.copy(digest = hexId(6, 48))) }
        rejects("ATTACHMENT_INVALID") { reports.accept(done.copy(uploaded = 0)) }
        reports.accept(done, reports.begin())
        assertFalse(reports.accept(active))
        assertFalse(reports.accept(done.copy(revision = 5, state = FileState.expired)))
        assertEquals(done, reports.latest)
    }

    @Test fun sameRevisionPermitsProjectedExpiryButNotEditedTransferProgress() {
        val reports = FileReports(info, 1)
        reports.accept(active, reports.begin())
        rejects("ATTACHMENT_INVALID") { reports.accept(active.copy(state = FileState.delivered)) }
        rejects("ATTACHMENT_INVALID") { reports.accept(active.copy(completed = 9L)) }
        assertTrue(reports.accept(active.copy(state = FileState.expired, delivery = DeliveryCount(0, 0, 1))))
        assertFalse(reports.accept(active))
        rejects("ATTACHMENT_EXPIRED") { active.copy(expires = nowSeconds() - 2).check(info) }
        rejects("ATTACHMENT_CANCELLED") { done.copy(state = FileState.cancelled).requireActive() }
    }

    private class Publication(private val original: AttachmentInfo, val cache: AttachmentCache) : AttachmentSession, Gateway by TestGateway() {
        override val api: Gateway get() = this
        override val place = Admission(original.room, original.sender)
        override val stopped = false
        override var permitted = true
        override val hasPeers = true
        override var audience = original.audience
        override val active = hexId(20)
        var live = formalRoom()
        val chat = RoomChat(place, alice, { live }) {}
        var panel = FilePanel()
        val errors = mutableListOf<String>()
        var reserves = 0
        var announcements = 0
        @Volatile var cancellations = 0
        var onReserve: () -> Unit = {}
        var onAnnounce: () -> Unit = {}
        var lookupFailure: Exception? = null
        val published = mutableSetOf<String>()
        var catalog: suspend () -> Fields = { fields("revision" to 1L, "files" to emptyList<Any>()) }
        var loseFirstCancel = false
        var losePauseReply = false
        private var state = FileState.reserved
        private val transfer = hexId(23)
        private val expires = 253402300799L
        lateinit var file: AttachmentInfo
        val source = AttachmentSource { id, selected, _, lease ->
            val draft = original.copy(id = id, audience = selected)
            AttachmentDescriptor(draft, randomBytes(), null).use { lease.register(it, incoming = false) }
            AttachmentCrypto.encrypt(draft, lease, ByteArray(draft.size.toInt()).inputStream()) {}.also { file = it }
        }
        override suspend fun announce(audience: RoomAudience, packet: ByteArray) {
            announcements++
            check(published.add(file.id))
            AttachmentDescriptor.open(packet, audience, place.room, place.entry).use { assertEquals(file, it.info) }
            onAnnounce()
        }
        private fun report() = fields("id" to file.id, "room_id" to file.room, "transfer_id" to transfer,
            "ciphertext_sha384" to file.digest, "ciphertext_size" to file.ciphertextSize, "state" to state.name,
            "revision" to if (state == FileState.reserved) 1L else 2L, "updated_at" to 2L, "expires_at" to expires,
            "uploaded_chunks" to if (state.uploaded) 1L else 0L, "completed_at" to if (state.uploaded) 2L else 0L)

        override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
            awaitCancellation()
        override suspend fun post(path: String, body: Fields): Any {
            if (path == "/files/catalog") return catalog()
            assertEquals(file.id, body.text("id"))
            return when (path) {
                "/files/reserve" -> {
                    reserves++
                    state = FileState.reserved
                    onReserve()
                    fields("transfer_id" to transfer, "expires_at" to expires, "token" to ByteArray(48).url64())
                }
                "/files/state" -> {
                    lookupFailure?.let { throw it }
                    if (file.id in published && !state.uploaded) throw IOException()
                    fields("file" to report(), "chunk_sha384" to if (state.uploaded) listOf(file.digest) else emptyList())
                }
                // The server already committed completion before the connection broke.
                "/files/pause" -> {
                    state = FileState.completed
                    if (losePauseReply) throw IOException()
                    report()
                }
                "/files/cancel" -> {
                    cancellations++
                    if (loseFirstCancel && cancellations == 1) throw IOException()
                    state = FileState.cancelled
                    report()
                }
                else -> error("Unexpected control operation")
            }
        }

        suspend fun await(condition: () -> Boolean) = withTimeout(5000) {
            while (!condition()) delay(5)
        }
    }

    private fun publication(test: suspend Publication.(RoomAttachments) -> Unit) = runBlocking {
        val cache = AttachmentCache(tmp.newFolder())
        val host = Publication(info, cache)
        val queue = RoomAttachments(cache, host, this, host.chat, { AttachmentPolicy.Normal },
            { host.panel = it }, { host.errors += it }, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try { host.test(queue) }
        finally { queue.close(); cache.clearIdle() }
    }

    @Test fun retiringTheCacheCancelsReadersAndReportsUploadsBeforeAStalledProviderDrains() = publication { queue ->
        losePauseReply = true
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        assertEquals(TransferPhase.Retryable, panel.items.getValue(file.id).phase)
        coroutineScope {
            val started = CompletableDeferred<AttachmentLease>()
            val stopping = CompletableDeferred<Unit>()
            val drain = CompletableDeferred<Unit>()
            val reader = launch {
                queue.read<Unit>(file) { lease ->
                    started.complete(lease)
                    try { awaitCancellation() }
                    finally {
                        stopping.complete(Unit)
                        withContext(NonCancellable) { drain.await() }
                    }
                }
            }
            try {
                val lease = withTimeout(5000) { started.await() }
                queue.release(cancelTransfers = true)
                assertFalse(lease.active())
                val clearing = async(start = CoroutineStart.UNDISPATCHED) { cache.clearIdle() }
                withTimeout(5000) { stopping.await() }
                await { cancellations == 1 }
                assertFalse(clearing.isCompleted)
                assertTrue(lease.directory.exists())
                drain.complete(Unit)
                withTimeout(5000) { reader.join(); clearing.await() }
                assertTrue(reader.isCancelled)
                assertFalse(lease.directory.exists())
            } finally {
                drain.complete(Unit)
                reader.cancel()
            }
        }
    }

    @Test fun simultaneousIncomingAndBatchOutgoingFilesKeepTheirOwnOriginalScope() = publication { queue ->
        val choice = queue.selection()
        val bobEntry = hexId(18)
        val carolEntry = hexId(24)
        fun incoming(sender: String, id: Int) {
            val file = info.copy(sender = sender, id = hexId(id, 16), name = "same.png", mime = "image/png")
            AttachmentDescriptor(file, randomBytes(), null).use { assertTrue(queue.receive(it)) }
        }
        onReserve = {
            if (reserves == 1) {
                incoming(bobEntry, 61)
                live = formalRoom(verified = listOf(Friend(bob, "first")))
            } else {
                live = formalRoom(verified = listOf(Friend(bob, "next")))
                incoming(carolEntry, 62)
            }
        }
        queue.send(listOf(source, source), choice)
        await { !panel.senderBusy }
        assertEquals(2, announcements)
        assertEquals(2, reserves)
        assertEquals(4, panel.items.size)
        assertEquals(2, chat.state.unread)
        val rows = chat.state.messages
        assertEquals(listOf(bobEntry, place.entry, carolEntry, place.entry), rows.map { it.author.entry })
        assertTrue(rows[0].attachment!!.isImage && rows[2].attachment!!.isImage)
        assertNull(rows[0].author.label)
        assertEquals("first", rows[1].scope.recipients.first().label)
        assertEquals("next", rows[2].scope.recipients.last().label)
        assertEquals("next", rows[3].scope.recipients.first().label)
        for (row in rows) {
            val item = panel.items.getValue(checkNotNull(row.attachment).id)
            assertSame(row.scope, item.scope)
            assertEquals(row.own, item.outgoing)
            assertEquals(2, item.scope.recipients.size)
            assertFalse(item.scope.recipients.any { it.entry == item.info.sender })
        }
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), choice) }
        live = formalRoom(listOf(4 to alice, 19 to bob, 24 to carol))
        audience = live.audience
        rejects("ATTACHMENT_INVALID") { incoming(bobEntry, 63) }
        assertEquals(4, panel.items.size)
        assertEquals(bobEntry, rows[1].scope.recipients.first().entry)
        assertTrue(errors.isEmpty())
    }

    @Test fun timeoutBeforePublicationNeverReplaysEvenAfterAMissingLookup() = publication { queue ->
        val choice = queue.selection()
        lookupFailure = ChirpException("CLIENT_NETWORK_TIMEOUT")
        onReserve = { throw IOException() }
        queue.send(listOf(source, source), choice)
        await { !panel.senderBusy }
        val row = panel.items.values.single()
        assertTrue(row.unpublished)
        assertEquals(TransferPhase.Retryable, row.phase)
        lookupFailure = ChirpException("NOT_FOUND", 404)
        queue.retry(row.info.id)
        await { !panel.senderBusy }
        assertEquals(1, reserves)
        assertEquals(0, announcements)
        assertTrue(chat.state.messages.isEmpty())
        assertTrue(panel.items.isEmpty())
        assertEquals(0L, panel.reserved)
    }

    @Test fun staleReservationDenialDoesNotRevokePreviousDeliveries() = publication { queue ->
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        val previous = panel.items.values.single()
        onReserve = { throw ChirpException("DENIED", 403) }
        queue.send(listOf(source, source), queue.selection())
        await { !panel.senderBusy }
        assertEquals(2, reserves)
        assertEquals(1, announcements)
        assertEquals(previous, panel.items.values.single())
        assertEquals(previous.info.ciphertextSize, panel.reserved)
        rejects("ATTACHMENT_CLEARED") { queue.read(file) {} }
        assertEquals(previous.scope, chat.state.messages.single().scope)
    }

    @Test fun losingAccessToTheWholeCatalogRetiresTheCacheAndStopsNewWork() = publication { queue ->
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        val old = queue.selection()
        catalog = { throw ChirpException("DENIED", 403) }
        queue.update(false)
        await { panel.items.isEmpty() }
        rejects("CHAT_NOT_READY") { queue.selection() }
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), old) }
        rejects("ATTACHMENT_CLEARED") { queue.read(file) {} }
        assertEquals(1, reserves)
        assertEquals(1, announcements)
        assertEquals(listOf("DENIED"), errors)
    }

    @Test fun reviewingDuringKeyRotationCannotPublishOrFollowNewRecipients() = publication { queue ->
        permitted = false
        val chosen = queue.selection()
        assertEquals(audience, chosen.audience)
        rejects("CHAT_NOT_READY") { queue.send(listOf(source), chosen) }
        assertFalse(panel.senderBusy)
        assertEquals(0, reserves)
        assertEquals(0, announcements)
        val original = audience
        audience = original.copy(roster = hexId(17, 48))
        permitted = true
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), chosen) }
        assertEquals(0, reserves)
        audience = original
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), chosen) }
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        assertEquals(1, reserves)
        assertEquals(1, announcements)
    }

    @Test fun reviewNextBatchWhilePreparingButNeverRunTwoSenders() = publication { queue ->
        val first = queue.selection()
        val started = CompletableDeferred<Unit>()
        queue.send(listOf(AttachmentSource { _, _, _, _ -> started.complete(Unit); awaitCancellation() }), first)
        withTimeout(5000) { started.await() }
        val next = queue.selection()
        assertNotEquals(first.id, next.id)
        assertEquals(first.audience, next.audience)
        rejects("ATTACHMENT_BUSY") { queue.send(listOf(source), next) }
        assertEquals(0, reserves)
        assertTrue(panel.preparing)
        queue.cancelPreparation()
        await { !panel.senderBusy }
        queue.send(listOf(source), next)
        await { !panel.senderBusy }
        assertEquals(1, reserves)
        assertEquals(1, announcements)
    }

    @Test fun reviewsMadeDuringReservationExpireOnAudienceChangeAndMaintenance() = publication { queue ->
        var next: AttachmentSelection? = null
        onReserve = { next = queue.selection() }
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        val selected = checkNotNull(next)
        val original = audience
        audience = original.copy(roster = hexId(17, 48))
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), selected) }
        audience = original
        queue.update(true)
        rejects("MAINTENANCE") { queue.send(listOf(source), selected) }
        queue.update(false)
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), selected) }
        assertEquals(1, reserves)
        assertEquals(1, announcements)
    }

    @Test fun maintenanceInvalidatesSelectionAndStopsOnlyUnsubmittedPreparation() = publication { queue ->
        val choice = queue.selection()
        val started = CompletableDeferred<Unit>()
        queue.send(listOf(AttachmentSource { _, _, _, _ -> started.complete(Unit); awaitCancellation() }), choice)
        withTimeout(5000) { started.await() }
        queue.update(true)
        await { !panel.senderBusy }
        rejects("MAINTENANCE") { queue.selection() }
        queue.update(false)
        rejects("RECIPIENTS_CHANGED") { queue.send(listOf(source), choice) }
        assertEquals(0, reserves)
        assertTrue(panel.items.isEmpty())
        assertEquals(0L, panel.reserved)
    }

    @Test fun localQuotaDoesNotCreateAPhantomTransferOrReportAStaleFailureAfterLeaving() = publication { queue ->
        fun receive(index: Int) = AttachmentDescriptor(info.copy(sender = hexId(18), id = hexId(index, 16),
            size = FILE_LIMIT), randomBytes(), null).use(queue::receive)
        repeat(5) { assertTrue(receive(it)) }
        assertFalse(receive(5))
        assertEquals(5, panel.items.size)
        assertEquals(5 * sealedFileSize(FILE_LIMIT), panel.reserved)
        queue.close()
        assertFalse(receive(6))
        assertEquals(listOf("CLIENT_ATTACHMENT_MISSED_QUOTA"), errors)
    }

    @Test fun recipientSkippedBeforeTheFirstReportReleasesQuotaOnlyAfterAFreshCatalog() = publication { queue ->
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        var requests = 0
        catalog = {
            when (++requests) {
                1 -> first.await()
                2 -> second.await()
            }
            fields("revision" to 1L, "files" to emptyList<Any>())
        }
        queue.update(false)
        await { requests == 1 }
        val received = info.copy(sender = hexId(18))
        AttachmentDescriptor(received, randomBytes(), null).use { assertTrue(queue.receive(it)) }
        first.complete(Unit)
        await { requests == 2 }
        assertEquals(TransferPhase.Waiting, panel.items.getValue(received.id).phase)
        assertEquals(received.ciphertextSize, panel.reserved)
        second.complete(Unit)
        await { panel.items.getValue(received.id).phase == TransferPhase.Expired }
        assertEquals(0L, panel.reserved)
        assertFalse(queue.ensureDownloaded(received))
        assertTrue(errors.isEmpty())
        assertEquals(2, requests)
    }

    @Test fun changedRecipientsAfterReservationCancelBeforeAnyKeyPublication() = publication { queue ->
        onReserve = { audience = audience.copy(roster = hexId(17, 48)) }
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy && panel.items.isEmpty() }
        assertEquals(1, reserves)
        assertEquals(1, cancellations)
        assertEquals(0, announcements)
        assertEquals(listOf("RECIPIENTS_CHANGED"), errors)
        assertEquals(0L, panel.reserved)
    }

    @Test fun uncertainAnnouncementAndCancelCanOnlyRetryCancellation() = publication { queue ->
        onAnnounce = { throw IOException() }
        loseFirstCancel = true
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy && panel.items.values.singleOrNull()?.error != null }
        assertEquals(TransferPhase.Cancelling, panel.items.getValue(file.id).phase)
        rejects("ATTACHMENT_BUSY") { queue.retry(file.id) }
        queue.cancelUpload(file.id)
        await { panel.items.getValue(file.id).phase == TransferPhase.Cancelled }
        assertEquals(1, reserves)
        assertEquals(1, announcements)
        assertEquals(2, cancellations)
        assertEquals(0L, panel.reserved)
    }

    @Test fun pauseCanConfirmAnUploadWhoseCompletionReplyWasLost() = publication { queue ->
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        val row = panel.items.getValue(file.id)
        assertEquals(TransferPhase.Available, row.phase)
        assertEquals(FileState.completed, row.remote)
        assertEquals(100, row.progress)
        assertNull(row.error)
        assertTrue(errors.isEmpty())
        assertEquals(1, reserves)
        assertEquals(1, announcements)
        assertEquals(0, cancellations)
    }

    @Test fun retryAfterConfirmedPublicationDuringMaintenanceUsesOnlyTheImmutableOriginal() = publication { queue ->
        losePauseReply = true
        onReserve = { queue.update(true) }
        onAnnounce = { audience = audience.copy(roster = hexId(17, 48)) }
        queue.send(listOf(source), queue.selection())
        await { !panel.senderBusy }
        assertEquals(TransferPhase.Retryable, panel.items.getValue(file.id).phase)
        queue.retry(file.id)
        await { !panel.senderBusy }
        assertEquals(TransferPhase.Available, panel.items.getValue(file.id).phase)
        assertEquals(1, reserves)
        assertEquals(1, announcements)
        assertEquals(0, cancellations)
    }
}
