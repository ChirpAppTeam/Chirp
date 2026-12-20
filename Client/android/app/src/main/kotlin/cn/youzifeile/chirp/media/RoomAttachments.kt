package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal enum class TransferPhase { Waiting, Reserving, Sending, Downloading, Verifying, Paused, Retryable,
    Available, Cancelling, Cancelled, Expired, Failed }

internal data class TransferState(
    val info: AttachmentInfo, val scope: MessageScope, val phase: TransferPhase, val progress: Int = 0,
    val cached: Boolean = false, val remote: FileState? = null, val expires: Long? = null,
    val delivery: DeliveryCount? = null, val pendingReceipt: Boolean = false, val unpublished: Boolean = false,
    val error: String? = null, val saved: Boolean = false,
    val retryAtMillis: Long? = null, val waitingForUpload: Boolean = false,
) {
    init { verify(scope.matches(info), "ATTACHMENT_INVALID") }
    val outgoing get() = scope.author.own
    // A completed sender may need a download if Android reclaimed its local ciphertext.
    val isUpload get() = outgoing && remote?.uploaded != true && remote?.ended != true
}
internal data class FilePanel(
    val items: Map<String, TransferState> = emptyMap(), val senderBusy: Boolean = false,
    val policy: AttachmentPolicy = AttachmentPolicy.Normal,
    val upload: TransferState? = null,
    val reserved: Long = 0,
) {
    val preparing get() = senderBusy && upload == null

    /** A provider with unknown length is counted again while preparing, before reservation. */
    fun canFit(sizes: List<Long>) = sizes.size in 1..16 && sizes.size + items.size <= MAX_CHAT_ITEMS &&
        sizes.all { it <= FILE_LIMIT } && sizes.sumOf { sealedFileSize(it.coerceAtLeast(0)) } <= CACHE_LIMIT - reserved
}
internal data class AttachmentSelection(
    val version: UUID, val audience: RoomAudience, val entry: String, val id: String = UUID.randomUUID().toString(),
)

internal fun interface AttachmentSource {
    suspend fun seal(id: String, audience: RoomAudience, place: Admission, lease: AttachmentLease): AttachmentInfo
}

/** The transfer queue needs the live admission and the ability to publish exactly one file descriptor. */
internal interface AttachmentSession {
    val api: Gateway
    val place: Admission
    val stopped: Boolean
    val permitted: Boolean
    val hasPeers: Boolean
    val audience: RoomAudience?
    val active: String?
    suspend fun announce(audience: RoomAudience, packet: ByteArray)
}

/** One transfer queue per admission. Only the owner dispatcher mutates item state. */
internal class RoomAttachments(
    private val cache: AttachmentCache, private val group: AttachmentSession,
    private val parent: CoroutineScope, private val chat: RoomChat, private val policy: () -> AttachmentPolicy,
    private val publish: (FilePanel) -> Unit, private val failure: (String) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : Closeable {
    constructor(cache: AttachmentCache, group: GroupSession, parent: CoroutineScope, chat: RoomChat,
        policy: () -> AttachmentPolicy, publish: (FilePanel) -> Unit, failure: (String) -> Unit,
        dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate) : this(cache, object : AttachmentSession {
            override val api get() = group.api
            override val place get() = group.place
            override val stopped get() = group.stopped
            override val permitted get() = group.permitted
            override val hasPeers get() = group.activeMembers.size > 1
            override val audience get() = group.audience
            override val active get() = group.active
            override suspend fun announce(audience: RoomAudience, packet: ByteArray) {
                group.send(audience, packet, file = true)
            }
        }, parent, chat, policy, publish, failure, dispatcher)

    private inner class Item(var state: TransferState) {
        val info get() = state.info
        val generation = rosterVersion
        val reports = FileReports(state.info, state.scope.recipients.size.takeIf { state.outgoing })
        val report get() = reports.latest
        var attempted = false
        var sealed = false
        var confirmed = false
        var job: Job? = null
        var cancelling: Job? = null
        var receipt: Job? = null
        var acknowledged = false
        var opening = false
        var exportID: String? = null
        var automatic = false
        var resumeWhenDrained = false
    }
    private val owner = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(owner + dispatcher)
    private val lease = cache.lease()
    private val place = group.place
    private val transport = AttachmentTransport(group.api, place)
    private val items = linkedMapOf<String, Item>()
    private val refresh = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var directoryRevision = -1L
    private var version = UUID.randomUUID()
    private var lastAudience: RoomAudience? = null
    private var rosterVersion = 0L
    private var choice: AttachmentSelection? = null
    private var sending: Job? = null
    private var closed = false
    private var watching = false
    private var maintenance = false
    private fun refreshPanel() {
        if (closed) return
        val batch = sending
        val active = batch?.let { job -> items.values.firstOrNull { it.job === job }?.state }
        publish(FilePanel(items.mapValues { it.value.state }, batch != null, transport.bandwidth.policy, active, lease.reservedBytes()))
    }
    private fun Item.update(phase: TransferPhase, error: String? = null, retryAtMillis: Long? = null) {
        state = state.copy(phase = phase, error = error, retryAtMillis = retryAtMillis,
            waitingForUpload = phase == TransferPhase.Downloading && state.remote != FileState.completed)
        refreshPanel()
    }
    fun selection(): AttachmentSelection {
        verify(!maintenance, "MAINTENANCE")
        verify(!closed && !group.stopped && group.api.isOpen, "CHAT_NOT_READY")
        val audience = group.audience ?: invalid("CHAT_NOT_READY")
        observe(audience)
        return AttachmentSelection(version, audience, place.entry).also { choice = it }
    }
    private fun observe(audience: RoomAudience?) {
        if (audience == null) return
        if (lastAudience != null && lastAudience != audience) {
            version = UUID.randomUUID()
            rosterVersion++
            choice = null
        }
        lastAudience = audience
    }
    fun update(inMaintenance: Boolean) {
        if (closed) return
        observe(group.audience)
        if (!maintenance && inMaintenance) {
            version = UUID.randomUUID()
            choice = null
            val batch = sending
            val current = if (batch == null) null else items.values.firstOrNull { it.job === batch }
            // A submitted reservation may already exist. Only stop work without an attempt.
            if (batch != null && current?.attempted != true) {
                batch.cancel()
                if (current != null) {
                    items.remove(current.info.id)
                    discard(current, TransferPhase.Cancelled)
                }
                refreshPanel()
            }
        }
        maintenance = inMaintenance
        val next = policy()
        if (next != transport.bandwidth.policy) {
            transport.bandwidth.policy = next
            refreshPanel()
        }
        if (group.permitted) {
            if (!watching) watch()
            schedule()
        }
    }
    private fun Item.hide(read: FileReports.Read? = null): Boolean {
        if (!reports.hide(read)) return false
        state = state.copy(delivery = null, expires = null)
        return true
    }
    private fun missing(item: Item, read: FileReports.Read) {
        if (!item.hide(read) || item.state.isUpload || item.state.remote?.ended == true) return
        if (!item.state.cached) {
            discard(item, TransferPhase.Expired)
            return
        }
        // A verified copy survives a skipped delivery. The gateway will no longer
        // accept a receipt from this admission. Do not count the receipt as acknowledged.
        item.receipt?.cancel()
        item.state = item.state.copy(remote = FileState.expired, pendingReceipt = false,
            error = null, retryAtMillis = null)
    }
    private fun lostAccess(error: Exception): Boolean {
        if (error !is ChirpException || error.status !in setOf(401, 403)) return false
        close()
        publish(FilePanel())
        failure(error.clientFailure().code)
        return true
    }
    private fun watch() {
        watching = true
        scope.launch {
            var attempts = 0
            while (isActive) {
                refresh.trySend(Unit)
                try {
                    transport.events {
                        attempts = 0
                        if (it > directoryRevision) refresh.trySend(Unit)
                    }
                } catch (e: Exception) {
                    ensureActive()
                    if (lostAccess(e)) break
                    for (item in items.values) item.hide()
                    refreshPanel()
                    delay(listOf(500L, 1000L, 2000L, 5000L)[attempts])
                    attempts = minOf(3, attempts + 1)
                }
            }
        }
        scope.launch {
            while (isActive) {
                try {
                    // Catalog revisions are process-local. The per-file revision orders concurrent replies.
                    withTimeoutOrNull(15_000) { refresh.receive() }
                    if (!group.permitted) continue
                    // A response can retire only the exact items that existed before the request.
                    val reads = items.values.associateWith { it.reports.begin() }
                    val snapshot = transport.catalog()
                    ensureActive()
                    if (snapshot.revision < directoryRevision) continue
                    directoryRevision = snapshot.revision
                    val seen = snapshot.files.associateBy { it.id }
                    for ((item, read) in reads) {
                        if (items[item.info.id] !== item) continue
                        val remote = seen[item.info.id]
                        if (remote != null) apply(item, remote, read) else missing(item, read)
                    }
                    refreshPanel()
                    schedule()
                } catch (e: Exception) {
                    ensureActive()
                    if (lostAccess(e)) break
                    for (item in items.values) item.hide()
                    refreshPanel()
                    if (!e.retryTransfer) failure(e.clientFailure().code)
                    delay(2000)
                }
            }
        }
        refresh.trySend(Unit)
    }

    /** Distribution records can be collected independently of a file revision. Owned by the visible row. */
    suspend fun inspectDelivery(info: AttachmentInfo) = withContext(dispatcher) {
        val item = items[info.id] ?: return@withContext
        while (!closed && item.info == info && item.state.outgoing && item.state.delivery != null &&
            item.report?.state?.ended == true) {
            val read = item.reports.begin()
            try {
                val detail = transport.state(info)
                ensureActive()
                if (closed || item.state.delivery == null) return@withContext
                apply(item, detail, read)
                refreshPanel()
                return@withContext
            } catch (e: Exception) {
                ensureActive()
                if (closed) return@withContext
                if (e is ChirpException && (e.status in setOf(401, 403, 404, 410) || e.code == "CONFLICT")) {
                    item.hide(read)
                    refreshPanel()
                    return@withContext
                }
                if (!e.retryTransfer) return@withContext
                delay(4000)
            }
        }
    }

    private fun apply(item: Item, report: RemoteFile, read: FileReports.Read? = null) {
        if ((item.state.phase == TransferPhase.Cancelled || item.state.phase == TransferPhase.Expired) &&
            !report.state.ended) return
        if (!item.reports.accept(report, read)) return
        val wasUploading = item.state.isUpload
        item.state = item.state.copy(remote = report.state, expires = item.reports.expires, delivery = item.reports.delivery)
        if (report.state.ended && item.state.pendingReceipt) {
            item.receipt?.cancel()
            item.state = item.state.copy(pendingReceipt = false, error = null, retryAtMillis = null)
        }
        when {
            report.state == FileState.cancelled -> discard(item, TransferPhase.Cancelled)
            report.state == FileState.expired && (!item.state.cached || report.completed == 0L) ||
                report.state == FileState.delivered && !item.state.cached -> discard(item, TransferPhase.Expired)
            report.completed > 0 && item.state.outgoing && item.state.cached -> item.state = item.state.copy(
                phase = TransferPhase.Available, progress = 100, error = null, retryAtMillis = null)
            report.state == FileState.completed && wasUploading -> item.state = item.state.copy(
                phase = TransferPhase.Retryable, progress = 0, error = "ATTACHMENT_CACHE_FAILED", retryAtMillis = null)
        }
    }
    private fun discard(item: Item, phase: TransferPhase, cancelJob: Boolean = true) {
        if (cancelJob) item.job?.cancel()
        item.receipt?.cancel()
        val id = item.info.id
        val hadFile = lease.contains(id)
        lease.discard(id)
        // Cancelled before the message was sealed. There is no chat bubble referencing this file.
        if (item.state.unpublished) items.remove(id)
        val terminal = when (phase) {
            TransferPhase.Cancelled -> FileState.cancelled
            TransferPhase.Expired -> item.state.remote?.takeIf { it.ended } ?: FileState.expired
            else -> item.state.remote
        }
        item.state = item.state.copy(phase = phase, remote = terminal, cached = false, pendingReceipt = false,
            unpublished = false, error = null, retryAtMillis = null, waitingForUpload = false)
        if (!hadFile) return
        scope.launch(Dispatchers.IO) {
            File(lease.directory, id).delete()
            File(lease.directory, "$id.part").delete()
        }
    }

    fun receive(desc: AttachmentDescriptor): Boolean {
        if (closed) return false
        verify(desc.info.sender != place.entry && desc.info.room == place.room && desc.info.id !in items, "ATTACHMENT_INVALID")
        verify(group.audience == desc.info.audience && !group.stopped && group.api.isOpen, "ATTACHMENT_INVALID")
        return chat.receiveAttachment(desc.info) { scope -> register(desc, scope) }
    }

    private fun register(desc: AttachmentDescriptor, scope: MessageScope): Boolean {
        if (cache.unavailable) {
            failure("CLIENT_ATTACHMENT_MISSED_CACHE")
            return false
        }
        if (items.size >= MAX_CHAT_ITEMS) {
            failure("CLIENT_ATTACHMENT_MISSED_QUOTA")
            return false
        }
        try { lease.register(desc, incoming = true) } catch (e: ChirpException) {
            when (e.code) {
                "ATTACHMENT_CACHE_FULL" -> failure("CLIENT_ATTACHMENT_MISSED_QUOTA")
                "ATTACHMENT_CLEARED" -> failure("CLIENT_ATTACHMENT_MISSED_CACHE")
                else -> throw e
            }
            return false
        }
        items[desc.info.id] = Item(TransferState(desc.info, scope, TransferPhase.Waiting))
        refresh.trySend(Unit)
        refreshPanel()
        return true
    }

    private suspend fun authorized() = withContext(dispatcher) {
        while (true) {
            ensureActive()
            verify(!closed && !group.stopped && group.api.isOpen, "ATTACHMENT_CLEARED")
            if (group.permitted && policy() != AttachmentPolicy.Paused) break
            delay(50)
        }
    }
    private fun requireSelection(selection: AttachmentSelection) {
        verify(!maintenance, "MAINTENANCE")
        observe(group.audience)
        verify(!closed && selection.entry == place.entry && selection.version == version &&
            group.audience == selection.audience, "RECIPIENTS_CHANGED")
    }

    private suspend fun prepare(source: AttachmentSource, selected: AttachmentSelection): AttachmentInfo {
        val id = randomBytes(16).hex()
        try {
            cache.prepare(lease)
            return withContext(Dispatchers.IO) {
                source.seal(id, selected.audience, place, lease).also {
                    verify(it.id == id && it.audience == selected.audience && it.sender == place.entry &&
                        it.room == place.room && lease.contains(id), "ATTACHMENT_INVALID")
                }
            }
        } catch (e: Throwable) {
            // withContext may drop a successfully sealed result if the picker batch was cancelled.
            lease.discard(id)
            withContext(NonCancellable + Dispatchers.IO) { File(lease.directory, id).delete() }
            throw e
        }
    }

    fun send(sources: List<AttachmentSource>, selected: AttachmentSelection) {
        verify(group.permitted && group.hasPeers, "CHAT_NOT_READY")
        requireSelection(selected)
        verify(sending == null && sources.size in 1..16, "ATTACHMENT_BUSY")
        verify(choice == selected, "RECIPIENTS_CHANGED")
        choice = null
        launchSender {
            for (source in sources) {
                requireSelection(selected)
                verify(items.size < MAX_CHAT_ITEMS, "ATTACHMENT_CACHE_FULL")
                verify(items.values.count { it.state.isUpload && !it.state.phase.finished } < 16, "ATTACHMENT_BUSY")
                authorized()
                requireSelection(selected)
                val info = LogEvent.prepareAttachment.measure { prepare(source, selected) }
                val planned = try {
                    requireSelection(selected)
                    // Incoming descriptors may have filled the last slot while sealing.
                    verify(items.size < MAX_CHAT_ITEMS, "ATTACHMENT_CACHE_FULL")
                    verify(info.id !in items, "ATTACHMENT_INVALID")
                    chat.outgoing(info.audience).also { verify(it.matches(info), "ATTACHMENT_INVALID") }
                } catch (e: Exception) {
                    lease.discard(info.id)
                    scope.launch(Dispatchers.IO) { File(lease.directory, info.id).delete() }
                    throw e
                }
                val item = Item(TransferState(info, planned, TransferPhase.Reserving, cached = true, unpublished = true))
                items[info.id] = item
                publishFile(item)
            }
        }
    }
    private val TransferPhase.finished get() = this in setOf(TransferPhase.Available, TransferPhase.Cancelled, TransferPhase.Expired)
    private fun launchSender(action: suspend () -> Unit) {
        // Enter the try/finally on the owner dispatcher before exposing the job. A cancel
        // before the first dispatch of a lazy coroutine would never clear senderBusy.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            sending = coroutineContext.job
            try {
                refreshPanel()
                ensureActive()
                action()
            } catch (e: Exception) { if (isActive) failure(e.clientFailure("ATTACHMENT_TRANSFER_FAILED").code) }
            finally { sending = null; refreshPanel() }
        }
    }

    private suspend fun reserve(item: Item): RemoteFile {
        val info = item.info
        verify(group.audience == info.audience && item.generation == rosterVersion && group.permitted, "RECIPIENTS_CHANGED")
        // After an uncertain reservation, even a manual retry is only a lookup.
        // A missing reservation requires a fresh selection, ID and key.
        if (item.attempted) return transport.state(info)
        verify(!maintenance, "MAINTENANCE")
        val round = group.active ?: invalid("CHAT_NOT_READY")
        currentCoroutineContext().ensureActive()
        item.attempted = true
        return try { withContext(NonCancellable) { transport.reserve(info, round) } }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!e.retryTransfer) throw e
            transport.state(info)
        }
    }
    private suspend fun publishFile(item: Item) {
        val info = item.info
        item.job = currentCoroutineContext()[Job]
        try {
            if (!item.confirmed) {
                item.update(TransferPhase.Reserving)
                authorized()
                if (!item.attempted) verify(!maintenance, "MAINTENANCE")
                val remote = reserve(item)
                currentCoroutineContext().ensureActive()
                apply(item, remote)
                remote.requireActive()
                refresh.trySend(Unit)
                do {
                    while (chat.state.pending) delay(25)
                    authorized()
                } while (chat.state.pending)
                currentCoroutineContext().ensureActive()
                // The preceding chat receipt or a paused call can outlive this reservation.
                (item.report ?: remote).requireActive()
                verify(!item.sealed && item.generation == rosterVersion && group.audience == info.audience &&
                    group.permitted, "RECIPIENTS_CHANGED")
                lease.descriptor(info).use { it.packet() }.using { packet ->
                    chat.submitAttachment(info) { snapshot ->
                        item.sealed = true
                        item.state = item.state.copy(scope = snapshot, unpublished = false)
                        refreshPanel()
                        LogEvent.sendAttachment.measure { group.announce(info.audience, packet) }
                        item.confirmed = true
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            item.update(TransferPhase.Sending)
            val result = LogEvent.upload.measure(started = true) {
                transport.upload(info, lease, ::authorized) { progress(item, it) }
            }
            apply(item, result)
            refresh.trySend(Unit)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (item.state.phase.finished || !item.state.isUpload) return
            val problem = e.clientFailure("ATTACHMENT_TRANSFER_FAILED").code
            when {
                // A reservation for a superseded round can be denied while older published files remain valid.
                !item.attempted || !item.sealed && e is ChirpException &&
                    (e.status in setOf(401, 403, 404) || e.code == "MAINTENANCE") -> {
                    discard(item, TransferPhase.Failed, cancelJob = false)
                    items.remove(info.id)
                }
                !item.sealed && e.retryTransfer -> {
                    // No descriptor was submitted. A timeout does not authorize an upload or another reserve.
                    item.update(TransferPhase.Retryable, problem)
                }
                item.sealed && !item.confirmed || !e.retryTransfer -> {
                    item.update(TransferPhase.Failed, problem)
                    // Cancellation joins this job. Publish the cause before that cancellation
                    // can suppress the batch error or discard an unpublished reservation.
                    failure(problem)
                    cancelUpload(info.id)
                    throw CancellationException("Publication failed")
                }
                else -> {
                    // The gateway returns its existing terminal state if the completion
                    // was committed but its reply was lost. A catalog can also win this race.
                    try {
                        val paused = transport.pause(info)
                        currentCoroutineContext().ensureActive()
                        apply(item, paused)
                        refresh.trySend(Unit)
                    } catch (_: Exception) {
                        // Without a confirmed pause, retain the original retry reason.
                        currentCoroutineContext().ensureActive()
                    }
                    if (item.state.phase.finished || !item.state.isUpload) return
                    item.update(TransferPhase.Retryable, problem, (e as? AttachmentHttpFailure)?.retryAtMillis)
                }
            }
            throw e
        } finally {
            item.job = null
            refreshPanel()
        }
    }
    private suspend fun progress(item: Item, value: Float) = withContext(dispatcher) {
        if (item.state.phase.finished || item.state.phase == TransferPhase.Paused || item.state.phase == TransferPhase.Cancelling) return@withContext
        val percent = (value * 100).toInt().coerceIn(0, 100)
        val verifying = value >= 1 && !item.state.isUpload
        if (percent == item.state.progress && !item.state.waitingForUpload && !verifying) return@withContext
        item.state = item.state.copy(progress = percent, waitingForUpload = false)
        if (verifying) item.update(TransferPhase.Verifying) else refreshPanel()
    }

    fun cancelPreparation() {
        val batch = sending ?: return
        // An old tap can arrive after sealing. From reservation onwards cancellation
        // requires the separate confirmation bound to that file ID.
        if (items.values.any { it.job === batch }) return
        LogEvent.cancelPreparation.record()
        batch.cancel()
    }
    fun cancelUpload(id: String) {
        val item = items[id] ?: return
        if (!item.state.isUpload || item.state.phase.finished || item.cancelling?.isActive == true) return
        LogEvent.cancelUpload.record()
        val old = item.job
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            item.cancelling = coroutineContext.job
            try {
                item.update(TransferPhase.Cancelling)
                // If the reservation is in flight, retain its response before asking for a cancellation.
                old?.cancelAndJoin()
                ensureActive()
                if (item.attempted) {
                    val remote = transport.cancel(item.info)
                    verify(remote.state.uploaded || remote.state.ended, "ATTACHMENT_INVALID")
                    apply(item, remote)
                } else discard(item, TransferPhase.Cancelled)
                refresh.trySend(Unit)
            } catch (e: Exception) {
                if (isActive && !item.state.phase.finished) {
                    if (e is ChirpException && e.status == 404 && !item.sealed) discard(item, TransferPhase.Cancelled)
                    else item.update(TransferPhase.Cancelling, e.clientFailure().code)
                }
            } finally { item.cancelling = null; refreshPanel() }
        }
    }
    fun pause(id: String) {
        val item = items[id] ?: return
        if (item.state.isUpload || item.state.phase !in setOf(TransferPhase.Waiting, TransferPhase.Downloading, TransferPhase.Verifying)) return
        LogEvent.pauseDownload.record()
        item.update(TransferPhase.Paused)
        item.job?.cancel()
    }
    fun retry(id: String) {
        val item = items[id] ?: invalid("ATTACHMENT_CLEARED")
        if (item.state.pendingReceipt && item.state.cached) { receipt(item); return }
        if (!item.state.isUpload && item.state.phase == TransferPhase.Paused && item.job?.isCancelled == true) {
            // The picker can deliver Resume before the cancelled range request has closed its file.
            item.resumeWhenDrained = true
            return
        }
        verify(item.job == null && item.state.phase in setOf(TransferPhase.Retryable, TransferPhase.Waiting, TransferPhase.Paused),
            "ATTACHMENT_BUSY")
        if (item.state.isUpload) {
            verify(sending == null && (!item.sealed || item.confirmed), "ATTACHMENT_BUSY")
            LogEvent.retryUpload.record()
            launchSender { publishFile(item) }
        } else {
            requireDownloadSlot()
            LogEvent.retryDownload.record()
            download(item, false)
        }
    }

    private fun requireDownloadSlot() {
        verify(items.values.count { !it.state.isUpload && it.job != null } < 2, "ATTACHMENT_BUSY")
    }

    /** Join a running download or claim the manual slot. A row owns at most one pending
     * preview/export. Cancelling the UI wait never restarts a paused transfer. */
    suspend fun ensureDownloaded(info: AttachmentInfo): Boolean = withContext(dispatcher) {
        val item = items[info.id] ?: return@withContext false
        val audience = group.audience ?: return@withContext false
        val generation = rosterVersion
        // A manual download may queue across a permit gap. Only a live
        // download with the same audience may complete the pending UI action.
        fun current() = !closed && !group.stopped && group.api.isOpen && generation == rosterVersion && group.audience == audience &&
            items[info.id] === item && item.info == info && lease.contains(info.id)
        if (item.opening || !current()) return@withContext false
        item.opening = true
        try {
            val wasCached = item.state.cached
            if (wasCached && hasCachedFile(item)) return@withContext current() && group.permitted
            if (!current() || item.state.isUpload) return@withContext false
            if (item.job == null) {
                val evicted = wasCached && item.state.phase == TransferPhase.Retryable &&
                    item.state.error == "ATTACHMENT_CACHE_FAILED"
                if ((!evicted && item.state.phase != TransferPhase.Waiting) || item.state.remote != FileState.completed)
                    return@withContext false
                requireDownloadSlot()
                download(item, false)
            }
            val job = item.job
            if (job != null) {
                if (item.state.phase !in setOf(TransferPhase.Downloading, TransferPhase.Verifying))
                    return@withContext false
                job.join()
                if (job.isCancelled) return@withContext false
            }
            current() && item.state.cached && hasCachedFile(item) && current() && group.permitted
        } finally {
            item.opening = false
        }
    }

    private fun schedule() {
        if (closed || !group.permitted) return
        val running = items.values.filter { !it.state.isUpload && it.job != null }
        if (running.size >= 2 || running.any { it.automatic }) return
        val next = items.values.firstOrNull { !it.state.outgoing && it.job == null &&
            it.state.phase == TransferPhase.Waiting && it.state.remote == FileState.completed } ?: return
        download(next, true)
    }
    private fun download(item: Item, automatic: Boolean) {
        item.automatic = automatic
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            item.job = coroutineContext.job
            try {
                item.update(TransferPhase.Downloading)
                ensureActive()
                cache.prepare(lease)
                LogEvent.download.measure(started = true) {
                    transport.download(item.info, lease, ::authorized) { progress(item, it) }
                }
                ensureActive()
                lease.check(item.info.id)
                item.state = item.state.copy(phase = TransferPhase.Available, cached = true, progress = 100,
                    waitingForUpload = false, pendingReceipt = !item.state.outgoing && !item.acknowledged)
                receipt(item)
            } catch (e: Exception) {
                if (!isActive) return@launch
                when (val code = e.clientFailure("ATTACHMENT_TRANSFER_FAILED").code) {
                    "ATTACHMENT_CANCELLED" -> discard(item, TransferPhase.Cancelled)
                    "ATTACHMENT_EXPIRED" -> discard(item, TransferPhase.Expired)
                    "ATTACHMENT_PENDING" -> item.update(TransferPhase.Retryable, code)
                    else -> item.update(if (e.retryTransfer) TransferPhase.Retryable else TransferPhase.Failed, code,
                        (e as? AttachmentHttpFailure)?.retryAtMillis)
                }
            } finally {
                item.job = null
                if (!closed && item.resumeWhenDrained && item.state.phase == TransferPhase.Paused) {
                    item.resumeWhenDrained = false
                    LogEvent.retryDownload.record()
                    download(item, false)
                }
                refreshPanel()
                schedule()
            }
        }
    }

    private fun receipt(item: Item) {
        if (item.receipt?.isActive == true || item.state.outgoing || !item.state.pendingReceipt || !item.state.cached) return
        item.receipt = scope.launch {
            try {
                item.state = item.state.copy(error = null)
                refreshPanel()
                withinTransferLimit {
                    while (isActive) {
                        authorized()
                        lease.check(item.info.id)
                        item.report?.requireActive()
                        if (!hasCachedFile(item)) return@withinTransferLimit
                        try {
                            val r = transport.received(item.info)
                            ensureActive()
                            lease.check(item.info.id)
                            apply(item, r)
                            item.acknowledged = true
                            item.state = item.state.copy(pendingReceipt = false, error = null)
                            refresh.trySend(Unit)
                            return@withinTransferLimit
                        } catch (e: Exception) {
                            ensureActive()
                            if (!e.retryTransfer) throw e
                            delay(2000)
                        }
                    }
                }
            } catch (e: Exception) {
                if (isActive) item.state = item.state.copy(error = e.clientFailure().code)
            } finally { refreshPanel() }
        }
    }

    /** Eviction may happen between a verified download and a retried receipt. */
    private suspend fun hasCachedFile(item: Item): Boolean {
        val info = item.info
        val exists = withContext(Dispatchers.IO) {
            val path = lease.file(info.id)
            Files.isRegularFile(path.toPath(), NOFOLLOW_LINKS) && path.length() == info.ciphertextSize
        }
        if (closed || !item.state.cached) return false
        if (exists) return true
        item.receipt?.cancel()
        item.state = item.state.copy(cached = false, pendingReceipt = false)
        when {
            item.state.remote?.ended == true -> {
                discard(item, TransferPhase.Expired)
                refreshPanel()
            }
            !item.state.isUpload -> item.update(TransferPhase.Retryable, "ATTACHMENT_CACHE_FAILED")
            else -> refreshPanel()
        }
        return false
    }

    suspend fun <T> read(info: AttachmentInfo, thumbnail: Boolean = false, block: suspend (AttachmentLease) -> T): T =
        withContext(dispatcher) {
            val item = items[info.id] ?: invalid("ATTACHMENT_CLEARED")
            verify(item.info == info && !closed && (if (thumbnail) info.hasThumbnail else item.state.cached),
                "ATTACHMENT_CLEARED")
            if (!thumbnail) verify(hasCachedFile(item), "ATTACHMENT_CACHE_FAILED")
            // Cache reset can outlive the calling screen and vice versa. Keep the reader under
            // the lease owner so cleanup also drains a document provider that is slow to cancel.
            val reader = scope.async(Dispatchers.IO) {
                lease.check(info.id)
                block(lease).also { lease.check(info.id) }
            }
            try { reader.await().also { verify(!closed, "ATTACHMENT_CLEARED") } }
            finally { reader.cancel() }
        }

    fun clearSavedCopyNotice(info: AttachmentInfo) {
        val item = items[info.id]?.takeIf { !closed && it.info == info && it.exportID == null } ?: return
        if (item.state.saved) {
            item.state = item.state.copy(saved = false)
            refreshPanel()
        }
    }

    fun beginExport(info: AttachmentInfo, id: String) {
        val item = items[info.id] ?: invalid("ATTACHMENT_CLEARED")
        verify(!closed && item.info == info && item.state.cached && lease.contains(info.id), "ATTACHMENT_CLEARED")
        clearSavedCopyNotice(info)
        item.exportID = id
    }

    /** A prior picker result cannot acknowledge a later save of the same attachment. */
    fun finishExport(info: AttachmentInfo, id: String, succeeded: Boolean): Boolean {
        val item = items[info.id]?.takeIf { !closed && it.info == info && it.exportID == id } ?: return false
        item.exportID = null
        if (!succeeded || !lease.contains(info.id)) return false
        item.state = item.state.copy(saved = true)
        refreshPanel()
        return true
    }

    fun release(cancelTransfers: Boolean) {
        if (closed) return
        closed = true
        val cancel = if (cancelTransfers) items.values.filter {
            it.attempted && it.state.isUpload && !it.state.phase.finished
        }.map { it.info to listOfNotNull(it.job, it.cancelling) } else emptyList()
        choice = null
        owner.cancel()
        cache.clean(lease, owner)
        items.clear()
        refresh.close()
        if (cancel.isNotEmpty()) {
            // A cache reset can revoke uploads only while the same admission lives.
            // Only outstanding publications or cancellations can race that request.
            // A blocked export to an unrelated provider must not delay it.
            parent.launch(Dispatchers.IO) {
                withTimeoutOrNull(35_000) {
                    cancel.flatMap { it.second }.joinAll()
                    withTimeoutOrNull(5_000) {
                        for ((info, _) in cancel) { ensureActive(); runCatching { transport.cancel(info) } }
                    }
                }
            }
        }
    }
    override fun close() = release(cancelTransfers = false)
}
