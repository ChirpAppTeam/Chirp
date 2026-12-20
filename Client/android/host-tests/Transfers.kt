package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*

/** Distinct caches and receipts for every recipient of one authenticated descriptor. */
internal suspend fun groupFile(from: GroupSession, to: List<GroupSession>, audience: RoomAudience) {
    val dir = Files.createTempDirectory("chirp-trio-").toFile()
    val stores = (to + from).associateWith { AttachmentLease(dir.resolve(it.place.entry).apply { check(mkdir()) }) }
    val callbacks = to.associateWith { it.received }
    try {
        val sender = stores.getValue(from)
        val data = randomBytes(RECORD_SIZE + 7)
        val draft = AttachmentInfo(audience, randomBytes(16).hex(), from.place.room, from.place.entry,
            "group.bin", "application/octet-stream", data.size.toLong(), "0".repeat(96), false)
        randomBytes().using { sender.register(AttachmentDescriptor(draft, it, null), false) }
        val info = AttachmentCrypto.encrypt(draft, sender, data.inputStream()) {}
        val upload = AttachmentTransport(from.api, from.place)
        check(upload.reserve(info, checkNotNull(from.active)).delivery?.pending == to.size)
        for (peer in to) peer.received = { author, file, bytes ->
            check(file && author.entry == from.place.entry)
            AttachmentDescriptor.open(bytes, checkNotNull(peer.audience), peer.place.room, author.entry).use {
                check(it.info == info)
                stores.getValue(peer).register(it, true)
            }
        }
        sender.descriptor(info).use { it.packet().using { packet -> from.send(audience, packet, true) } }
        withTimeout(5000) { while (to.any { !stores.getValue(it).contains(info.id) }) delay(10) }
        upload.upload(info, sender, {}) {}
        for (peer in to) {
            val download = AttachmentTransport(peer.api, peer.place)
            val receiver = stores.getValue(peer)
            download.download(info, receiver, {}) {}
            val plain = ByteArrayOutputStream()
            AttachmentCrypto.decrypt(info, receiver, consume = { plain.write(it) })
            check(plain.toByteArray().contentEquals(data))
            check(download.received(info).state.uploaded)
        }
        check(upload.state(info).delivery == DeliveryCount(0, to.size, 0))
    } finally {
        callbacks.forEach { (peer, callback) -> peer.received = callback }
        stores.values.forEach { it.close() }
        check(dir.deleteRecursively())
    }
}

/** Same publication queue and catalog callbacks as the Android UI. Only the file picker is synthetic. */
internal suspend fun transferQueue(a: GroupSession, b: GroupSession, shared: RoomAudience) = coroutineScope {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val dir = Files.createTempDirectory("chirp-queue-").toFile()
    val cache = AttachmentCache(dir)
    val failures = mutableListOf<String>()
    val chatA = a.transcript {}
    val chatB = b.transcript {}
    var sent = FilePanel()
    var got = FilePanel()
    var policy = AttachmentPolicy.Paused
    val sender = RoomAttachments(cache, a, this, chatA, { AttachmentPolicy.Normal }, { sent = it }, { failures += it }, dispatcher)
    val receiver = RoomAttachments(cache, b, this, chatB, { policy }, { got = it }, { failures += it }, dispatcher)
    suspend fun awaitState(step: String, ok: () -> Boolean) {
        val ready = withTimeoutOrNull(12_000) {
            while (!ok()) {
                check(failures.isEmpty()) { failures }
                delay(15)
            }
            true
        }
        check(ready == true) {
            "Timed out during $step, sender=${sent.items.values.map { it.phase }}, receiver=${got.items.values.map { it.phase }}"
        }
    }
    val data = randomBytes(350_000)
    val source = AttachmentSource { id, audience, place, lease ->
        val info = AttachmentInfo(audience, id, place.room, place.entry, "data.bin", "application/octet-stream",
            data.size.toLong(), "0".repeat(96), false)
        randomBytes().using { lease.register(AttachmentDescriptor(info, it, null), incoming = false) }
        AttachmentCrypto.encrypt(info, lease, data.inputStream()) {}
    }
    val previous = b.received
    b.received = { peer, file, payload ->
        check(file && peer.entry == a.place.entry)
        AttachmentDescriptor.open(payload, shared, b.place.room, peer.entry).use {
            check(receiver.receive(it))
        }
    }
    try {
        sender.update(false)
        receiver.update(false)
        // Cancel on the same dispatcher turn, with no yield between the two UI actions.
        val immediate = sender.selection()
        sender.send(listOf(AttachmentSource { _, _, _, _ -> awaitCancellation() }), immediate)
        check(sent.preparing)
        sender.cancelPreparation()
        awaitState("cancel in the same turn") { !sent.senderBusy && sent.items.isEmpty() && sent.reserved == 0L }
        val entered = CompletableDeferred<Unit>()
        val stale = sender.selection()
        sender.send(listOf(AttachmentSource { _, _, _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }), stale)
        withTimeout(5_000) { entered.await() }
        check(sent.preparing && sent.senderBusy)
        sender.update(true)
        awaitState("stop preparation") { !sent.senderBusy }
        rejects("MAINTENANCE") { sender.selection() }
        sender.update(false)
        rejects("RECIPIENTS_CHANGED") { sender.send(listOf(source), stale) }
        check(sent.items.isEmpty())

        // Do not send or replay the descriptor if a text receipt delays sealing.
        chatA.edit("held locally", shared)
        val blocker = chatA.start(audience = shared)
        sender.send(listOf(source), sender.selection())
        awaitState("hold before publication") { sent.items.values.singleOrNull()?.remote == FileState.reserved }
        val held = sent.items.values.single()
        val cancelled = held.info.id
        check(held.unpublished && held.cached && sent.reserved == held.info.ciphertextSize)
        check(!sent.preparing && sent.upload?.info?.id == cancelled)
        sender.cancelPreparation() // stale tap must not bypass the per-file decision
        yield()
        check(sent.upload?.phase == TransferPhase.Reserving && sent.senderBusy)
        sender.cancelUpload(cancelled)
        // There is no message to point to this file. Retire the local record and its
        // entire cache reservation, but require a terminal report at the gateway.
        awaitState("cancel unpublished file") { !sent.senderBusy && cancelled !in sent.items && sent.reserved == 0L }
        check(AttachmentTransport(a.api, a.place).state(held.info).state == FileState.cancelled)
        check(got.items.isEmpty() && chatB.state.messages.isEmpty())
        rejects("ATTACHMENT_CLEARED") { sender.read(held.info) { error("cancelled file still readable") } }
        chatA.finish(blocker, false)
        println("PASS maintenance during preparation, invalidated picker and cancellation before descriptor publication")

        sender.send(listOf(source), sender.selection())
        awaitState("start automatic download") { got.items.values.singleOrNull()?.phase == TransferPhase.Downloading }
        val id = got.items.keys.single()
        val info = got.items.getValue(id).info
        check(sent.items[id]?.info == info && chatB.state.unread == 1 && chatB.state.messages.single().attachment == info)
        receiver.pause(id)
        check(got.items[id]?.phase == TransferPhase.Paused)
        receiver.retry(id)
        policy = AttachmentPolicy.Normal
        receiver.update(false)
        awaitState("resume and acknowledge") {
            got.items[id]?.let { it.cached && !it.pendingReceipt } == true && sent.items[id]?.remote == FileState.delivered
        }
        check(sent.items[id]?.delivery == DeliveryCount(0, 1, 0))
        receiver.read(info) { lease ->
            val plain = ByteArrayOutputStream()
            AttachmentCrypto.decrypt(info, lease, consume = { plain.write(it) })
            check(plain.toByteArray().contentEquals(data))
            // Simulate OS cache eviction after the last recipient's receipt.
            check(lease.file(id).delete())
        }
        rejects("ATTACHMENT_CACHE_FAILED") { receiver.read(info) { error("evicted cache was still readable") } }
        check(got.items[id]?.cached == false && got.items[id]?.phase == TransferPhase.Expired)
        sender.release(cancelTransfers = true)
        rejects("ATTACHMENT_CLEARED") { sender.read(info) { error("retired lease") } }
        check(failures.isEmpty()) { failures }
        println("PASS automatic download, immediate pause/resume, receipt summary, cache eviction and lease retirement")
    } finally {
        b.received = previous
        sender.close()
        receiver.close()
        cache.clearIdle()
        check(cache.bytes() == 0L)
        check(dir.deleteRecursively())
    }
}
